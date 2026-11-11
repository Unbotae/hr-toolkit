package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.platform.store.MaintenanceNodeDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Persists acceptance before any execution can start. A replay never receives a second NEW result. */
public final class NodeMaintenanceJournal implements AutoCloseable {
    public enum Acceptance { NEW, DUPLICATE, CONFLICT, INACTIVE }

    private final ToolkitDatabase database;
    private final String nodeId;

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
        Objects.requireNonNull(dispatch, "dispatch");
        Objects.requireNonNull(stillEligible, "stillEligible");
        if (!nodeId.equals(dispatch.getExecutorNodeId())) {
            throw new IllegalArgumentException("Dispatch is addressed to a different maintenance node");
        }
        try {
            return database.transaction(c -> {
                // The fixed row also serializes competing inserts when neither identifier exists yet.
                if (!nodeId.equals(lockIdentity(c))) throw new SQLException("Maintenance journal node identity changed");
                if (!stillEligible.getAsBoolean()) return Acceptance.INACTIVE;
                try (PreparedStatement s = c.prepareStatement(
                        "SELECT task_id, dispatch_id, executor_node_id, executor_revision, executor_target_id, "
                                + "resource_id, operation_id, center_epoch, lease_sequence FROM maintenance_node_acceptance "
                                + "WHERE task_id = ? OR dispatch_id = ?")) {
                    s.setString(1, dispatch.getTaskId());
                    s.setString(2, dispatch.getDispatchId());
                    try (ResultSet r = s.executeQuery()) {
                        if (r.next()) return matches(r, dispatch) ? Acceptance.DUPLICATE : Acceptance.CONFLICT;
                    }
                }
                insert(c, dispatch);
                if (!stillEligible.getAsBoolean()) throw new AcceptanceInactive();
                return Acceptance.NEW;
            });
        } catch (AcceptanceInactive inactive) {
            if (inactive.getSuppressed().length > 0) throw inactive;
            return Acceptance.INACTIVE;
        }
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
                && dispatch.getLeaseSequence() == r.getLong("lease_sequence");
    }

    private static void insert(Connection c, MaintenanceDispatch dispatch) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "INSERT INTO maintenance_node_acceptance (task_id, dispatch_id, executor_node_id, executor_revision, "
                        + "executor_target_id, resource_id, operation_id, center_epoch, lease_sequence) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            s.setString(1, dispatch.getTaskId());
            s.setString(2, dispatch.getDispatchId());
            s.setString(3, dispatch.getExecutorNodeId());
            s.setLong(4, dispatch.getExecutorRevision());
            s.setString(5, dispatch.getExecutorTargetId());
            s.setString(6, dispatch.getResourceId());
            s.setString(7, dispatch.getOperation().name());
            s.setString(8, dispatch.getCenterEpoch());
            s.setLong(9, dispatch.getLeaseSequence());
            s.executeUpdate();
        }
    }

    private static final class AcceptanceInactive extends SQLException {
        private static final long serialVersionUID = 1L;

        private AcceptanceInactive() {
            super("Dispatch became ineligible before journal commit");
        }
    }

    @Override public void close() throws SQLException {
        database.close();
    }
}
