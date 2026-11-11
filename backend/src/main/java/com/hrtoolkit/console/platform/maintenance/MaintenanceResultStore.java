package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Durable completion for trusted machine callers that have authenticated the executor. */
public final class MaintenanceResultStore {
    private static final Operation SUPPORTED_OPERATION = Operation.RELATIONS_OVERVIEW;
    private static final String DISPATCH =
            "SELECT m.account_id,m.node_id,m.resource_id,t.task_state,r.outcome,r.table_count,r.reason,"
            + "EXISTS (SELECT 1 FROM maintenance_resource_locks l "
            + "WHERE l.task_id=m.task_id AND l.node_id=m.node_id AND l.resource_id=m.resource_id),"
            + "EXISTS (SELECT 1 FROM account_active_tasks a WHERE a.task_id=m.task_id AND a.account_id=m.account_id),"
            + "EXISTS (SELECT 1 FROM maintenance_task_outbox o WHERE o.task_id=m.task_id) "
            + "FROM maintenance_task_dispatches d "
            + "JOIN maintenance_tasks m ON m.task_id=d.task_id "
            + "JOIN maintenance_task_bindings b ON b.task_id=m.task_id AND b.node_id=m.node_id "
            + "AND b.resource_id=m.resource_id AND b.operation_id=m.operation_id "
            + "JOIN tasks t ON t.id=m.task_id AND t.node_id=m.node_id AND t.account_id=m.account_id "
            + "LEFT JOIN maintenance_task_results r ON r.task_id=m.task_id "
            + "WHERE d.task_id=? AND d.dispatch_id=? AND b.executor_node_id=? "
            + "AND b.operation_id=? AND t.feature_id=?";

    private final AccountService accounts;
    private final JdbcAccountRepository repository;

    public MaintenanceResultStore(AccountService accounts, JdbcAccountRepository repository) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    /** Accepts the original result or an exact replay from the currently paired executor. */
    public boolean accept(String authenticatedNodeId, MaintenanceResult result) {
        return accept(authenticatedNodeId, result, () -> true);
    }

    public boolean accept(String authenticatedNodeId, MaintenanceResult result, BooleanSupplier leaseCurrent) {
        MaintenanceTaskRequest.identifier(authenticatedNodeId);
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(leaseCurrent, "leaseCurrent");
        try {
            return accounts.withTaskCompletion((session, complete) -> repository.withConnection(session,
                    c -> accept(c, authenticatedNodeId, result, complete, leaseCurrent)));
        } catch (LeaseExpired expired) {
            if (expired.getSuppressed().length != 0) throw expired;
            return false;
        }
    }

    private static boolean accept(Connection c, String executor, MaintenanceResult result,
                                  BiConsumer<String, String> complete, BooleanSupplier leaseCurrent)
            throws SQLException {
        // The account registry is already locked. Only the executing node has to remain paired.
        try {
            MaintenanceTargets.requirePaired(c, executor);
        } catch (IllegalStateException unpaired) {
            return false;
        }

        Dispatch dispatch = dispatch(c, executor, result);
        if (dispatch == null || !leaseCurrent.getAsBoolean()) return false;
        String outcome = result.getOutcome().name();
        boolean retainHolds = result.getOutcome() == Outcome.UNKNOWN;
        if (dispatch.outcome != null) {
            return outcome.equals(dispatch.outcome) && Objects.equals(result.getTableCount(), dispatch.tableCount)
                    && result.getReason() == dispatch.reason;
        }
        if (dispatch.queued || !"DISPATCHED".equals(dispatch.taskState) || !dispatch.resourceHeld || !dispatch.accountHeld) {
            return false;
        }

        recordResult(c, result);
        if (!retainHolds) {
            release(c, result.getTaskId(), dispatch);
            complete.accept(dispatch.accountId, result.getTaskId());
        }
        recordEvents(c, executor, result, dispatch);
        if (!leaseCurrent.getAsBoolean()) throw new LeaseExpired();
        return true;
    }

    private static Dispatch dispatch(Connection c, String executor, MaintenanceResult result) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(DISPATCH)) {
            s.setString(1, result.getTaskId());
            s.setString(2, result.getDispatchId());
            s.setString(3, executor);
            s.setString(4, SUPPORTED_OPERATION.name());
            s.setString(5, SUPPORTED_OPERATION.feature);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new Dispatch(r) : null;
            }
        }
    }

    private static void recordResult(Connection c, MaintenanceResult result) throws SQLException {
        String outcome = result.getOutcome().name();
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_task_results "
                + "(task_id,outcome,table_count,reason) VALUES (?,?,?,?)")) {
            s.setString(1, result.getTaskId());
            s.setString(2, outcome);
            if (result.getTableCount() == null) s.setNull(3, Types.INTEGER);
            else s.setInt(3, result.getTableCount());
            s.setString(4, result.getReason() == null ? null : result.getReason().name());
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("UPDATE tasks SET task_state=?, "
                + "updated_at=CURRENT_TIMESTAMP WHERE id=? AND task_state='DISPATCHED'")) {
            s.setString(1, outcome);
            s.setString(2, result.getTaskId());
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance task state changed during completion");
        }
    }

    private static void release(Connection c, String taskId, Dispatch dispatch) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("DELETE FROM maintenance_resource_locks "
                + "WHERE task_id=? AND node_id=? AND resource_id=?")) {
            s.setString(1, taskId);
            s.setString(2, dispatch.entry);
            s.setString(3, dispatch.resourceId);
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance resource hold changed during completion");
        }
    }

    private static void recordEvents(Connection c, String executor, MaintenanceResult result, Dispatch dispatch)
            throws SQLException {
        ObjectNode details = JsonNodeFactory.instance.objectNode()
                .put("taskId", result.getTaskId())
                .put("dispatchId", result.getDispatchId())
                .put("executorNodeId", executor)
                .put("outcome", result.getOutcome().name());
        if (result.getTableCount() != null) details.put("tableCount", result.getTableCount().intValue());
        if (result.getReason() != null) details.put("reason", result.getReason().name());
        String json = details.toString();
        try (PreparedStatement s = c.prepareStatement("INSERT INTO task_events "
                + "(task_id,event_sequence,event_type,details_json) VALUES (?,"
                + "(SELECT COALESCE(MAX(event_sequence),0)+1 FROM task_events WHERE task_id=?),?,?)")) {
            s.setString(1, result.getTaskId());
            s.setString(2, result.getTaskId());
            s.setString(3, result.getOutcome().name());
            s.setString(4, json);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO audit_events "
                + "(account_id,node_id,event_type,details_json) VALUES (?,?,'MAINTENANCE_TASK_RESULT_RECORDED',?)")) {
            s.setString(1, dispatch.accountId);
            s.setString(2, dispatch.entry);
            s.setString(3, json);
            s.executeUpdate();
        }
    }

    private static final class LeaseExpired extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class Dispatch {
        private final String accountId;
        private final String entry;
        private final String resourceId;
        private final String taskState;
        private final String outcome;
        private final Integer tableCount;
        private final Reason reason;
        private final boolean resourceHeld;
        private final boolean accountHeld;
        private final boolean queued;

        private Dispatch(ResultSet row) throws SQLException {
            accountId = row.getString(1);
            entry = row.getString(2);
            resourceId = row.getString(3);
            taskState = row.getString(4);
            outcome = row.getString(5);
            int count = row.getInt(6);
            tableCount = row.wasNull() ? null : count;
            String recordedReason = row.getString(7);
            reason = recordedReason == null ? null : Reason.valueOf(recordedReason);
            resourceHeld = row.getBoolean(8);
            accountHeld = row.getBoolean(9);
            queued = row.getBoolean(10);
        }
    }
}
