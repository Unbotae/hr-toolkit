package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.store.MaintenanceNodeDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Persists acceptance before any execution can start. A replay never receives a second NEW result. */
public final class NodeMaintenanceJournal implements AutoCloseable {
    public enum Acceptance { NEW, DUPLICATE, CONFLICT, INACTIVE }

    private static final int MAX_PENDING_RESULTS = 64;
    private final ToolkitDatabase database;
    private final String nodeId;
    private final String ownerId = UUID.randomUUID().toString();

    private NodeMaintenanceJournal(ToolkitDatabase database, String nodeId) {
        this.database = database;
        this.nodeId = nodeId;
    }

    public static NodeMaintenanceJournal open(Path privateDirectory, String nodeId) throws IOException, SQLException {
        String identity = MaintenanceTaskRequest.identifier(nodeId);
        ToolkitDatabase database = MaintenanceNodeDatabase.open(privateDirectory);
        try {
            database.transaction(c -> {
                String boundNode = lockIdentity(c);
                if (boundNode == null) {
                    try (PreparedStatement s = c.prepareStatement(
                            "UPDATE maintenance_node_identity SET node_id = ? WHERE lock_id = 1")) {
                        s.setString(1, identity);
                        s.executeUpdate();
                    }
                } else if (!identity.equals(boundNode)) {
                    throw new SQLException("Maintenance journal belongs to a different node");
                }
                return null;
            });
            return new NodeMaintenanceJournal(database, identity);
        } catch (SQLException | RuntimeException | Error failure) {
            try { database.close(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public String getNodeId() { return nodeId; }

    public Acceptance record(MaintenanceDispatch dispatch) throws SQLException {
        return record(dispatch, () -> true);
    }

    /** The eligibility check must be local and safe to call while holding the journal lock. */
    public Acceptance record(MaintenanceDispatch dispatch, BooleanSupplier stillEligible) throws SQLException {
        return record(dispatch, stillEligible, false);
    }

    /** Records a terminal scope refusal without assigning an execution handle. */
    public Acceptance refuseScopeMismatch(MaintenanceDispatch dispatch, BooleanSupplier stillEligible) throws SQLException {
        return record(dispatch, stillEligible, true);
    }

    private Acceptance record(MaintenanceDispatch dispatch, BooleanSupplier stillEligible, boolean refused) throws SQLException {
        checkDispatchNode(dispatch);
        Objects.requireNonNull(stillEligible, "stillEligible");
        try {
            return database.transaction(c -> {
                // The fixed row also serializes competing inserts when neither identifier exists yet.
                lockNode(c);
                if (!stillEligible.getAsBoolean()) return Acceptance.INACTIVE;
                try (PreparedStatement s = c.prepareStatement(
                        "SELECT task_id, dispatch_id, executor_node_id, executor_revision, executor_target_id, "
                                + "resource_id, operation_id, center_epoch, lease_sequence, scope_fingerprint "
                                + "FROM maintenance_node_acceptance "
                                + "WHERE task_id = ? OR dispatch_id = ?")) {
                    s.setString(1, dispatch.getTaskId());
                    s.setString(2, dispatch.getDispatchId());
                    try (ResultSet r = s.executeQuery()) {
                        if (r.next()) return matches(r, dispatch) ? Acceptance.DUPLICATE : Acceptance.CONFLICT;
                    }
                }
                insert(c, dispatch);
                String record = refused ? "INSERT INTO maintenance_node_refusal (task_id, reason) VALUES (?, ?)"
                        : "INSERT INTO maintenance_node_run (task_id, owner_id) VALUES (?, ?)";
                try (PreparedStatement s = c.prepareStatement(record)) {
                    s.setString(1, dispatch.getTaskId());
                    s.setString(2, refused ? Reason.SCOPE_MISMATCH.name() : ownerId);
                    s.executeUpdate();
                }
                if (!stillEligible.getAsBoolean()) throw new EligibilityExpired();
                return Acceptance.NEW;
            });
        } catch (EligibilityExpired inactive) {
            if (inactive.getSuppressed().length > 0) throw inactive;
            return Acceptance.INACTIVE;
        }
    }

    /** Starts an exact dispatch once, through the handle that recorded its acceptance. */
    public boolean begin(MaintenanceDispatch dispatch, BooleanSupplier stillEligible) throws SQLException {
        checkDispatchNode(dispatch);
        Objects.requireNonNull(stillEligible, "stillEligible");
        try {
            return database.transaction(c -> {
                lockNode(c);
                if (!stillEligible.getAsBoolean()) return false;
                Run run = readOwnedRun(c, dispatch);
                if (run == null || run.started) return false;
                try (PreparedStatement s = c.prepareStatement(
                        "UPDATE maintenance_node_run SET started_at = CURRENT_TIMESTAMP WHERE task_id = ?")) {
                    s.setString(1, dispatch.getTaskId());
                    if (s.executeUpdate() != 1) throw new SQLException("Missing maintenance journal execution");
                }
                if (!stillEligible.getAsBoolean()) throw new EligibilityExpired();
                return true;
            });
        } catch (EligibilityExpired inactive) {
            if (inactive.getSuppressed().length > 0) throw inactive;
            return false;
        }
    }

    /** Persists the terminal result and makes it eligible for delivery in the same transaction. */
    public boolean finish(MaintenanceDispatch dispatch, MaintenanceResult result) throws SQLException {
        checkDispatchNode(dispatch);
        Objects.requireNonNull(result, "result");
        if (result.getReason() != null || !dispatch.getTaskId().equals(result.getTaskId())
                || !dispatch.getDispatchId().equals(result.getDispatchId())) {
            return false;
        }
        return database.transaction(c -> {
            lockNode(c);
            Run run = readOwnedRun(c, dispatch);
            if (run == null || !run.started) return false;
            if (run.result != null) return run.result.equals(result);
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE maintenance_node_run SET finished_at = CURRENT_TIMESTAMP, outcome = ?, table_count = ? "
                            + "WHERE task_id = ?")) {
                s.setString(1, result.getOutcome().name());
                s.setObject(2, result.getTableCount(), Types.INTEGER);
                s.setString(3, result.getTaskId());
                if (s.executeUpdate() != 1) throw new SQLException("Missing maintenance journal execution");
            }
            return true;
        });
    }

    public List<MaintenanceResult> pendingResults(int limit) throws SQLException {
        return pendingResultsAfter(null, limit);
    }

    /** Stable cursor over unacknowledged results. A null cursor starts a new pass. */
    public List<MaintenanceResult> pendingResultsAfter(String taskId, int limit) throws SQLException {
        if (limit < 1 || limit > MAX_PENDING_RESULTS) throw new IllegalArgumentException("Invalid pending result limit");
        if (taskId != null) MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT task_id, dispatch_id, outcome, table_count, reason FROM ("
                        + "SELECT a.task_id, a.dispatch_id, r.outcome, r.table_count, CAST(NULL AS VARCHAR(32)) AS reason "
                        + "FROM maintenance_node_run r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
                        + "WHERE r.acknowledged_at IS NULL AND r.finished_at IS NOT NULL "
                        + "UNION ALL SELECT a.task_id, a.dispatch_id, 'FAILED_SAFE', CAST(NULL AS INTEGER), r.reason "
                        + "FROM maintenance_node_refusal r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
                        + "WHERE r.acknowledged_at IS NULL) pending "
                        + "WHERE (? IS NULL OR task_id > ?) ORDER BY task_id LIMIT ?")) {
            s.setString(1, taskId);
            s.setString(2, taskId);
            s.setInt(3, limit);
            List<MaintenanceResult> results = new ArrayList<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) results.add(readResult(r));
            }
            return results;
        }
    }

    /** Acknowledges an exact result after the center confirms acceptance. */
    public boolean acknowledge(MaintenanceResult result) throws SQLException {
        Objects.requireNonNull(result, "result");
        return database.transaction(c -> {
            lockNode(c);
            if (result.getReason() != null) return acknowledgeRefusal(c, result);
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE maintenance_node_run SET acknowledged_at = COALESCE(acknowledged_at, CURRENT_TIMESTAMP) "
                            + "WHERE task_id = (SELECT task_id FROM maintenance_node_acceptance "
                            + "WHERE task_id = ? AND dispatch_id = ?) AND outcome = ? "
                            + "AND table_count IS NOT DISTINCT FROM ?")) {
                s.setString(1, result.getTaskId());
                s.setString(2, result.getDispatchId());
                s.setString(3, result.getOutcome().name());
                s.setObject(4, result.getTableCount(), Types.INTEGER);
                return s.executeUpdate() == 1;
            }
        });
    }

    private static boolean acknowledgeRefusal(Connection c, MaintenanceResult result) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "UPDATE maintenance_node_refusal SET acknowledged_at = COALESCE(acknowledged_at, CURRENT_TIMESTAMP) "
                        + "WHERE task_id = (SELECT task_id FROM maintenance_node_acceptance "
                        + "WHERE task_id = ? AND dispatch_id = ?) AND reason = ?")) {
            s.setString(1, result.getTaskId());
            s.setString(2, result.getDispatchId());
            s.setString(3, result.getReason().name());
            return s.executeUpdate() == 1;
        }
    }

    private Run readOwnedRun(Connection c, MaintenanceDispatch dispatch) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT a.*, r.started_at, r.outcome, r.table_count "
                        + "FROM maintenance_node_run r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
                        + "WHERE a.task_id = ? AND r.owner_id = ?")) {
            s.setString(1, dispatch.getTaskId());
            s.setString(2, ownerId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next() || !matches(r, dispatch)) return null;
                MaintenanceResult result = r.getString("outcome") == null ? null : readResult(r, null);
                return new Run(r.getObject("started_at") != null, result);
            }
        }
    }

    private static MaintenanceResult readResult(ResultSet r) throws SQLException {
        String reason = r.getString("reason");
        return readResult(r, reason == null ? null : Reason.valueOf(reason));
    }

    private static MaintenanceResult readResult(ResultSet r, Reason reason) throws SQLException {
        return new MaintenanceResult(r.getString("task_id"), r.getString("dispatch_id"),
                Outcome.valueOf(r.getString("outcome")), r.getObject("table_count", Integer.class), reason);
    }

    private void checkDispatchNode(MaintenanceDispatch dispatch) {
        Objects.requireNonNull(dispatch, "dispatch");
        if (!nodeId.equals(dispatch.getExecutorNodeId())) {
            throw new IllegalArgumentException("Dispatch is addressed to a different maintenance node");
        }
    }

    private void lockNode(Connection c) throws SQLException {
        if (!nodeId.equals(lockIdentity(c))) throw new SQLException("Maintenance journal node identity changed");
    }

    private static String lockIdentity(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT node_id FROM maintenance_node_identity WHERE lock_id = 1 FOR UPDATE");
             ResultSet r = s.executeQuery()) {
            if (!r.next()) throw new SQLException("Missing maintenance journal node identity");
            return r.getString(1);
        }
    }

    private static boolean matches(ResultSet r, MaintenanceDispatch dispatch) throws SQLException {
        return dispatch.getTaskId().equals(r.getString("task_id"))
                && dispatch.getDispatchId().equals(r.getString("dispatch_id"))
                && dispatch.getExecutorNodeId().equals(r.getString("executor_node_id"))
                && dispatch.getExecutorRevision() == r.getLong("executor_revision")
                && dispatch.getExecutorTargetId().equals(r.getString("executor_target_id"))
                && dispatch.getResourceId().equals(r.getString("resource_id"))
                && dispatch.getOperation().name().equals(r.getString("operation_id"))
                && dispatch.getCenterEpoch().equals(r.getString("center_epoch"))
                && dispatch.getLeaseSequence() == r.getLong("lease_sequence")
                && Objects.equals(dispatch.getScopeFingerprint(), r.getString("scope_fingerprint"));
    }

    private static void insert(Connection c, MaintenanceDispatch dispatch) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "INSERT INTO maintenance_node_acceptance (task_id, dispatch_id, executor_node_id, executor_revision, "
                        + "executor_target_id, resource_id, operation_id, center_epoch, lease_sequence, scope_fingerprint) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            s.setString(1, dispatch.getTaskId());
            s.setString(2, dispatch.getDispatchId());
            s.setString(3, dispatch.getExecutorNodeId());
            s.setLong(4, dispatch.getExecutorRevision());
            s.setString(5, dispatch.getExecutorTargetId());
            s.setString(6, dispatch.getResourceId());
            s.setString(7, dispatch.getOperation().name());
            s.setString(8, dispatch.getCenterEpoch());
            s.setLong(9, dispatch.getLeaseSequence());
            s.setString(10, dispatch.getScopeFingerprint());
            s.executeUpdate();
        }
    }

    private static final class Run {
        private final boolean started;
        private final MaintenanceResult result;

        private Run(boolean started, MaintenanceResult result) {
            this.started = started;
            this.result = result;
        }
    }

    private static final class EligibilityExpired extends SQLException {
        private static final long serialVersionUID = 1L;

        private EligibilityExpired() {
            super("Dispatch became ineligible before journal commit");
        }
    }

    @Override public void close() throws SQLException {
        database.close();
    }
}
