package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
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
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;

/** Persists acceptance before any execution can start. A replay never receives a second NEW result. */
public final class NodeMaintenanceJournal implements AutoCloseable {
    public enum Acceptance { NEW, DUPLICATE, CONFLICT, INACTIVE }

    private enum RecordKind { LEGACY, OFFER, SCOPE_REFUSAL }

    private static final int MAX_PENDING_RESULTS = 64;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OUTBOX = "SELECT a.task_id, a.dispatch_id, a.operation_id, r.outcome, "
            + "r.table_count, CAST(NULL AS VARCHAR(32)) AS reason, CAST(NULL AS VARCHAR(65536)) AS result_json, "
            + "r.acknowledged_at, 'maintenance_node_run' AS result_table "
            + "FROM maintenance_node_run r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
            + "WHERE r.finished_at IS NOT NULL "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, r.outcome, CAST(NULL AS INTEGER), r.reason, "
            + "r.result_json, r.acknowledged_at, 'maintenance_node_backup_result' FROM maintenance_node_backup_result r "
            + "JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, r.outcome, CAST(NULL AS INTEGER), "
            + "CAST(NULL AS VARCHAR(32)), CAST(NULL AS VARCHAR(65536)), r.acknowledged_at, 'maintenance_node_middleware_result' "
            + "FROM maintenance_node_middleware_result r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, r.outcome, CAST(NULL AS INTEGER), "
            + "CAST(NULL AS VARCHAR(32)), r.previous_package, r.acknowledged_at, 'maintenance_node_frontend_result' "
            + "FROM maintenance_node_frontend_result r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, r.outcome, CAST(NULL AS INTEGER), "
            + "CAST(NULL AS VARCHAR(32)), CAST(NULL AS VARCHAR(65536)), r.acknowledged_at, 'maintenance_node_upgrade_result' "
            + "FROM maintenance_node_upgrade_result r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, r.outcome, CAST(NULL AS INTEGER), "
            + "CAST(NULL AS VARCHAR(32)), r.previous_package, r.acknowledged_at, 'maintenance_node_backend_result' "
            + "FROM maintenance_node_backend_result r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, r.outcome, CAST(NULL AS INTEGER), "
            + "CAST(NULL AS VARCHAR(32)), r.result_json, r.acknowledged_at, 'maintenance_node_relation_result' "
            + "FROM maintenance_node_relation_result r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, r.outcome, CAST(NULL AS INTEGER), CAST(NULL AS VARCHAR(32)), "
            + "CAST(NULL AS VARCHAR(65536)), r.acknowledged_at, 'maintenance_node_previous_delete_result' "
            + "FROM maintenance_node_previous_delete_result r JOIN maintenance_node_acceptance a ON r.task_id=a.task_id "
            + "UNION ALL SELECT a.task_id,a.dispatch_id,a.operation_id,r.outcome,CAST(NULL AS INTEGER),CAST(NULL AS VARCHAR(32)), "
            + "r.previous_package,r.acknowledged_at,'maintenance_node_previous_rollback_result' "
            + "FROM maintenance_node_previous_rollback_result r JOIN maintenance_node_acceptance a ON r.task_id=a.task_id "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, 'FAILED_SAFE', CAST(NULL AS INTEGER), r.reason, "
            + "CAST(NULL AS VARCHAR(65536)), r.acknowledged_at, 'maintenance_node_refusal' "
            + "FROM maintenance_node_refusal r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
            + "UNION ALL SELECT a.task_id, a.dispatch_id, a.operation_id, 'FAILED_SAFE', CAST(NULL AS INTEGER), "
            + "CAST(NULL AS VARCHAR(32)), CAST(NULL AS VARCHAR(65536)), o.acknowledged_at, 'maintenance_node_offer' "
            + "FROM maintenance_node_offer o JOIN maintenance_node_acceptance a ON o.task_id = a.task_id "
            + "WHERE o.failed_at IS NOT NULL";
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

    /** Settles abandoned offers and unfinished runs under the exclusive work-directory lock. */
    public int settleAbandonedRuns() throws SQLException {
        return database.transaction(c -> {
            lockNode(c);
            int offers;
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE maintenance_node_offer SET failed_at = CURRENT_TIMESTAMP WHERE failed_at IS NULL "
                            + "AND EXISTS (SELECT 1 FROM maintenance_node_run r "
                            + "WHERE r.task_id = maintenance_node_offer.task_id AND r.owner_id <> ? AND r.started_at IS NULL)")) {
                s.setString(1, ownerId);
                offers = s.executeUpdate();
            }
            // Starting precedes handoff, so a previous process may have begun an unfinished backup mutation.
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO maintenance_node_backup_result (task_id, outcome) "
                            + "SELECT a.task_id, CASE WHEN a.operation_id IN ('BACKUP_PLAN_UPDATE', 'BACKUP_ARTIFACT_DELETE', 'BACKUP_EXPORT_START') "
                            + "AND r.started_at IS NOT NULL THEN 'UNKNOWN' ELSE 'FAILED_SAFE' END "
                            + "FROM maintenance_node_run r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
                            + "WHERE r.owner_id <> ? AND a.operation_id IN ('BACKUP_PLAN_READ', 'BACKUP_PLAN_UPDATE', "
                            + "'BACKUP_HISTORY', 'BACKUP_ARTIFACT_DELETE', 'BACKUP_ARTIFACT_DOWNLOAD', 'BACKUP_EXPORT_START', 'BACKUP_EXPORT_STATUS') "
                            + "AND (r.started_at IS NOT NULL OR NOT EXISTS "
                            + "(SELECT 1 FROM maintenance_node_offer o WHERE o.task_id = a.task_id)) "
                            + "AND NOT EXISTS (SELECT 1 FROM maintenance_node_backup_result b WHERE b.task_id = a.task_id)")) {
                s.setString(1, ownerId);
                offers += s.executeUpdate();
            }
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO maintenance_node_middleware_result (task_id, outcome) "
                            + "SELECT a.task_id, 'UNKNOWN' FROM maintenance_node_run r "
                            + "JOIN maintenance_node_acceptance a ON r.task_id=a.task_id "
                            + "WHERE r.owner_id<>? AND r.started_at IS NOT NULL "
                            + "AND a.operation_id IN ('MIDDLEWARE_START','MIDDLEWARE_STOP','MIDDLEWARE_RESTART') "
                            + "AND NOT EXISTS (SELECT 1 FROM maintenance_node_middleware_result m WHERE m.task_id=a.task_id)")) {
                s.setString(1, ownerId);
                offers += s.executeUpdate();
            }
            for (Operation operation : Operation.values()) {
                if (operation.isPreviousPackageDeletion()) {
                    offers += settleAbandonedRun(c, operation, "maintenance_node_previous_delete_result", Outcome.UNKNOWN);
                } else if (operation.isPreviousPackageRollback()) {
                    offers += settleAbandonedRun(c, operation, "maintenance_node_previous_rollback_result", Outcome.UNKNOWN);
                }
            }
            offers += settleAbandonedRun(c, Operation.FRONTEND_PUBLISH, "maintenance_node_frontend_result", Outcome.UNKNOWN);
            offers += settleAbandonedRun(c, Operation.DATABASE_UPGRADE, "maintenance_node_upgrade_result", Outcome.UNKNOWN);
            offers += settleAbandonedRun(c, Operation.RELATIONS_ANALYSIS, "maintenance_node_relation_result", Outcome.FAILED_SAFE);
            offers += settleAbandonedRun(c, Operation.RELATIONS_SOURCE, "maintenance_node_relation_result", Outcome.FAILED_SAFE);
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO maintenance_node_backend_result (task_id,outcome) "
                            + "SELECT r.task_id, CASE WHEN r.backend_stop_intent_at IS NULL "
                            + "THEN 'FAILED_SAFE' ELSE 'UNKNOWN' END FROM maintenance_node_run r "
                            + "JOIN maintenance_node_acceptance a ON a.task_id=r.task_id "
                            + "WHERE r.owner_id<>? AND r.started_at IS NOT NULL "
                            + "AND a.operation_id IN ('WAR_PUBLISH','INTERFACE_PUBLISH') "
                            + "AND NOT EXISTS (SELECT 1 FROM maintenance_node_backend_result p WHERE p.task_id=r.task_id)")) {
                s.setString(1, ownerId);
                return offers + s.executeUpdate();
            }
        });
    }

    private int settleAbandonedRun(Connection c, Operation operation, String table, Outcome outcome) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("INSERT INTO " + table + " (task_id, outcome) "
                + "SELECT a.task_id, ? FROM maintenance_node_run r "
                + "JOIN maintenance_node_acceptance a ON r.task_id=a.task_id "
                + "WHERE r.owner_id<>? AND r.started_at IS NOT NULL AND a.operation_id=? "
                + "AND NOT EXISTS (SELECT 1 FROM " + table + " f WHERE f.task_id=a.task_id)")) {
            s.setString(1, outcome.name());
            s.setString(2, ownerId);
            s.setString(3, operation.name());
            return s.executeUpdate();
        }
    }

    public Acceptance record(MaintenanceDispatch dispatch) throws SQLException {
        return record(dispatch, () -> true);
    }

    /** The eligibility check must be local and safe to call while holding the journal lock. */
    public Acceptance record(MaintenanceDispatch dispatch, BooleanSupplier stillEligible) throws SQLException {
        return record(dispatch, stillEligible, RecordKind.LEGACY);
    }

    /** Persists an offer before the caller requests authorization from the center. */
    public Acceptance recordOffer(MaintenanceDispatch dispatch, BooleanSupplier stillEligible) throws SQLException {
        return record(dispatch, stillEligible, RecordKind.OFFER);
    }

    /** Records a terminal scope refusal without assigning an execution handle. */
    public Acceptance refuseScopeMismatch(MaintenanceDispatch dispatch, BooleanSupplier stillEligible) throws SQLException {
        return record(dispatch, stillEligible, RecordKind.SCOPE_REFUSAL);
    }

    private Acceptance record(MaintenanceDispatch dispatch, BooleanSupplier stillEligible, RecordKind kind) throws SQLException {
        checkDispatchNode(dispatch);
        Objects.requireNonNull(stillEligible, "stillEligible");
        try {
            return database.transaction(c -> {
                // The fixed row also serializes competing inserts when neither identifier exists yet.
                lockNode(c);
                if (!stillEligible.getAsBoolean()) return Acceptance.INACTIVE;
                try (PreparedStatement s = c.prepareStatement(
                        "SELECT task_id, dispatch_id, executor_node_id, executor_revision, executor_target_id, "
                                + "resource_id, operation_id, center_epoch, lease_sequence, scope_fingerprint, update_json "
                                + "FROM maintenance_node_acceptance "
                                + "WHERE task_id = ? OR dispatch_id = ?")) {
                    s.setString(1, dispatch.getTaskId());
                    s.setString(2, dispatch.getDispatchId());
                    try (ResultSet r = s.executeQuery()) {
                        if (r.next()) return matches(r, dispatch) ? Acceptance.DUPLICATE : Acceptance.CONFLICT;
                    }
                }
                insert(c, dispatch);
                boolean refused = kind == RecordKind.SCOPE_REFUSAL;
                String record = refused ? "INSERT INTO maintenance_node_refusal (task_id, reason) VALUES (?, ?)"
                        : "INSERT INTO maintenance_node_run (task_id, owner_id) VALUES (?, ?)";
                try (PreparedStatement s = c.prepareStatement(record)) {
                    s.setString(1, dispatch.getTaskId());
                    s.setString(2, refused ? Reason.SCOPE_MISMATCH.name() : ownerId);
                    s.executeUpdate();
                }
                if (kind == RecordKind.OFFER) {
                    try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_node_offer (task_id) VALUES (?)")) {
                        s.setString(1, dispatch.getTaskId());
                        s.executeUpdate();
                    }
                }
                if (!stillEligible.getAsBoolean()) throw new EligibilityExpired();
                return Acceptance.NEW;
            });
        } catch (EligibilityExpired inactive) {
            if (inactive.getSuppressed().length > 0) throw inactive;
            return Acceptance.INACTIVE;
        }
    }

    /** Persists authorization for an exact owned offer after the center confirms it. */
    public boolean authorizeOffer(MaintenanceDispatch dispatch, BooleanSupplier stillEligible) throws SQLException {
        checkDispatchNode(dispatch);
        Objects.requireNonNull(stillEligible, "stillEligible");
        try {
            return database.transaction(c -> {
                lockNode(c);
                if (!stillEligible.getAsBoolean()) return false;
                Run run = readOwnedRun(c, dispatch);
                if (run == null || !run.offered || run.started || run.result != null) return false;
                try (PreparedStatement s = c.prepareStatement(
                        "UPDATE maintenance_node_offer SET authorized_at = COALESCE(authorized_at, CURRENT_TIMESTAMP) "
                                + "WHERE task_id = ?")) {
                    s.setString(1, dispatch.getTaskId());
                    if (s.executeUpdate() != 1) throw new SQLException("Missing maintenance journal offer");
                }
                if (!stillEligible.getAsBoolean()) throw new EligibilityExpired();
                return true;
            });
        } catch (EligibilityExpired inactive) {
            if (inactive.getSuppressed().length > 0) throw inactive;
            return false;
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
                if (run == null || run.started || run.result != null || (run.offered && !run.authorized)) return false;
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

    /** Records the last point from which this run may have handed stop to the service manager. */
    public boolean recordBackendStopIntent(MaintenanceDispatch dispatch) throws SQLException {
        checkDispatchNode(dispatch);
        Operation operation = dispatch.getOperation();
        if (!operation.isBackendPublication() && !(operation.isPreviousPackageRollback()
                && operation.publicationForHistoryMutation().isBackendPublication())) return false;
        return database.transaction(c -> {
            lockNode(c);
            Run run = readOwnedRun(c, dispatch);
            if (run == null || !run.started || !run.offered || !run.authorized || run.result != null) return false;
            try (PreparedStatement s = c.prepareStatement("UPDATE maintenance_node_run "
                    + "SET backend_stop_intent_at=CURRENT_TIMESTAMP WHERE task_id=? AND backend_stop_intent_at IS NULL")) {
                s.setString(1, dispatch.getTaskId());
                return s.executeUpdate() == 1;
            }
        });
    }

    /** Settles an exact backup dispatch owned by this handle when it cannot start. */
    public Optional<MaintenanceResult> failUnstartedBackup(MaintenanceDispatch dispatch) throws SQLException {
        checkDispatchNode(dispatch);
        if (!dispatch.getOperation().isBackup()) return Optional.empty();
        return failUnstarted(dispatch, false);
    }

    /** Settles an exact unstarted offer and enqueues its typed failure in the same transaction. */
    public Optional<MaintenanceResult> failUnstartedOffer(MaintenanceDispatch dispatch) throws SQLException {
        checkDispatchNode(dispatch);
        return failUnstarted(dispatch, true);
    }

    private Optional<MaintenanceResult> failUnstarted(MaintenanceDispatch dispatch, boolean requireOffer) throws SQLException {
        return database.transaction(c -> {
            lockNode(c);
            Run run = readOwnedRun(c, dispatch);
            if (run == null || run.started || run.result != null || (requireOffer && !run.offered)) {
                return Optional.empty();
            }
            Operation operation = dispatch.getOperation();
            MaintenanceResult result = operation.isPreviousPackageRollback()
                    ? MaintenanceResult.previousPackageRollback(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                            Outcome.FAILED_SAFE, null, null)
                    : operation.isPreviousPackageDeletion()
                    ? MaintenanceResult.previousPackageDeletion(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                            Outcome.FAILED_SAFE, null)
                    : operation == Operation.DATABASE_UPGRADE
                    ? MaintenanceResult.databaseUpgrade(dispatch.getTaskId(), dispatch.getDispatchId(), Outcome.FAILED_SAFE, null)
                    : operation == Operation.FRONTEND_PUBLISH
                    ? MaintenanceResult.frontend(dispatch.getTaskId(), dispatch.getDispatchId(), Outcome.FAILED_SAFE, null)
                    : operation.isBackendPublication()
                    ? MaintenanceResult.backendPublication(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                            Outcome.FAILED_SAFE, null)
                    : operation.isRelationDetail()
                    ? MaintenanceResult.relationDetail(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                            Outcome.FAILED_SAFE, null, null)
                    : operation.isBackup()
                    ? MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                            Outcome.FAILED_SAFE, null, null)
                    : operation.isMiddleware()
                            ? MaintenanceResult.middleware(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                                    Outcome.FAILED_SAFE, null)
                            : new MaintenanceResult(dispatch.getTaskId(), dispatch.getDispatchId(), Outcome.FAILED_SAFE, null);
            if (run.offered) {
                try (PreparedStatement s = c.prepareStatement(
                        "UPDATE maintenance_node_offer SET failed_at = CURRENT_TIMESTAMP WHERE task_id = ?")) {
                    s.setString(1, dispatch.getTaskId());
                    if (s.executeUpdate() != 1) throw new SQLException("Missing maintenance journal offer");
                }
            } else {
                insertBackupResult(c, result);
            }
            return Optional.of(result);
        });
    }

    /** Returns successful replacements whose saved scope matches the current binding at their original revision. */
    public List<UUID> previousPackageTasks(Operation operation, String target, String resource, long latestRevision,
                                           LongFunction<String> expectedScope, int limit) throws SQLException {
        if (limit < 1 || limit > 128) throw new IllegalArgumentException("Invalid package history limit");
        return previousPackageTasks(operation, target, resource, latestRevision, expectedScope, limit, null);
    }

    public boolean hasPreviousPackageTask(Operation operation, String target, String resource, long latestRevision,
                                          LongFunction<String> expectedScope, UUID taskId) throws SQLException {
        return !previousPackageTasks(operation, target, resource, latestRevision, expectedScope, 1,
                Objects.requireNonNull(taskId, "taskId")).isEmpty();
    }

    /** Retention must consider available copies beyond the bounded history UI. */
    public List<UUID> retainedPackagesForPruning(Operation operation, String target, String resource, long latestRevision,
                                                LongFunction<String> expectedScope) throws SQLException {
        return previousPackageTasks(operation, target, resource, latestRevision, expectedScope, Integer.MAX_VALUE, null);
    }

    private List<UUID> previousPackageTasks(Operation operation, String target, String resource, long latestRevision,
                                            LongFunction<String> expectedScope, int limit, UUID taskId) throws SQLException {
        final String outcomes;
        if (operation == Operation.FRONTEND_PUBLISH) outcomes = "maintenance_node_frontend_result";
        else if (operation.isBackendPublication()) outcomes = "maintenance_node_backend_result";
        else throw new IllegalArgumentException("Expected a publication operation");
        if (latestRevision < 1 || expectedScope == null) {
            throw new IllegalArgumentException("Invalid package history scope or limit");
        }
        String sql = "SELECT a.task_id,a.executor_revision,a.scope_fingerprint FROM maintenance_node_acceptance a "
                + "JOIN maintenance_node_offer o ON o.task_id=a.task_id AND o.authorized_at IS NOT NULL "
                + "JOIN maintenance_node_run r ON r.task_id=a.task_id AND r.started_at IS NOT NULL "
                + "JOIN (SELECT task_id FROM " + outcomes + " WHERE outcome='SUCCEEDED' "
                + "UNION ALL SELECT task_id FROM maintenance_node_previous_rollback_result WHERE outcome='SUCCEEDED') p "
                + "ON p.task_id=a.task_id "
                + "WHERE a.executor_node_id=? AND a.operation_id IN (?,?) AND a.executor_target_id=? "
                + "AND a.resource_id=? AND a.executor_revision<=? "
                + (taskId == null ? "" : "AND a.task_id=? ")
                + "ORDER BY r.started_at DESC,a.task_id";
        List<UUID> results = new ArrayList<>();
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, nodeId);
            s.setString(2, operation.name());
            s.setString(3, operation.rollbackForPublication().name());
            s.setString(4, MaintenanceTaskRequest.identifier(target));
            s.setString(5, MaintenanceTaskRequest.identifier(resource));
            s.setLong(6, latestRevision);
            if (taskId != null) s.setString(7, taskId.toString());
            java.util.Map<Long, String> fingerprints = new java.util.HashMap<>();
            try (ResultSet rows = s.executeQuery()) {
                while (results.size() < limit && rows.next()) {
                    long revision = rows.getLong(2);
                    String stored = rows.getString(3);
                    String expected = fingerprints.computeIfAbsent(revision, expectedScope::apply);
                    if (stored != null && stored.equals(expected)) results.add(UUID.fromString(rows.getString(1)));
                }
            }
        }
        return results;
    }

    boolean hasAbandonedBackendStage(MaintenanceTargets.ExecutionTarget binding, long latestRevision,
                                     LongFunction<String> expectedScope, UUID task) throws SQLException {
        Operation publication = binding.getOperation();
        if (!publication.isBackendPublication()) return false;
        String sql = "SELECT a.executor_revision,a.scope_fingerprint FROM maintenance_node_acceptance a "
                + "JOIN maintenance_node_offer o ON o.task_id=a.task_id AND o.authorized_at IS NOT NULL "
                + "JOIN maintenance_node_run r ON r.task_id=a.task_id AND r.started_at IS NOT NULL "
                + "LEFT JOIN maintenance_node_backend_result p ON p.task_id=a.task_id "
                + "LEFT JOIN maintenance_node_previous_rollback_result b ON b.task_id=a.task_id "
                + "WHERE a.task_id=? AND a.executor_node_id=? AND a.executor_target_id=? AND a.resource_id=? "
                + "AND a.operation_id IN (?,?) AND a.executor_revision<=? AND r.owner_id<>? "
                + "AND COALESCE(p.outcome,b.outcome) IN ('UNKNOWN','FAILED_SAFE')";
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, task.toString());
            s.setString(2, nodeId);
            s.setString(3, binding.getTargetId());
            s.setString(4, binding.getResourceId());
            s.setString(5, publication.name());
            s.setString(6, publication.rollbackForPublication().name());
            s.setLong(7, latestRevision);
            s.setString(8, ownerId);
            try (ResultSet row = s.executeQuery()) {
                if (!row.next()) return false;
                String fingerprint = row.getString(2);
                return fingerprint != null && fingerprint.equals(expectedScope.apply(row.getLong(1)));
            }
        }
    }

    /** Persists the terminal result and makes it eligible for delivery in the same transaction. */
    public boolean finish(MaintenanceDispatch dispatch, MaintenanceResult result) throws SQLException {
        checkDispatchNode(dispatch);
        Objects.requireNonNull(result, "result");
        if (result.getReason() == Reason.SCOPE_MISMATCH || dispatch.getOperation() != result.getOperation()
                || !dispatch.getTaskId().equals(result.getTaskId())
                || !dispatch.getDispatchId().equals(result.getDispatchId())) {
            return false;
        }
        if (dispatch.getOperation().isRelationDetail() && result.getOutcome() == Outcome.SUCCEEDED
                && !MaintenanceResult.matchesRelationRequest(dispatch.getOperation(), dispatch.getUpdate(), result.getData())) return false;
        if (dispatch.getOperation() == Operation.BACKUP_ARTIFACT_DELETE && result.getOutcome() == Outcome.SUCCEEDED
                && !dispatch.getUpdate().path("attemptId").equals(result.getData().path("attemptId"))) {
            return false;
        }
        if (dispatch.getOperation() == Operation.BACKUP_ARTIFACT_DOWNLOAD && result.getOutcome() == Outcome.SUCCEEDED
                && !BackupTaskPayload.matchesDownload(dispatch.getUpdate(), result.getData())) return false;
        if (dispatch.getOperation().isBackupExport() && result.getOutcome() == Outcome.SUCCEEDED
                && !BackupTaskPayload.matchesExport(dispatch.getOperation(), dispatch.getTaskId(), dispatch.getUpdate(), result.getData())) return false;
        return database.transaction(c -> {
            lockNode(c);
            Run run = readOwnedRun(c, dispatch);
            if (run == null || !run.started) return false;
            if (run.result != null) return run.result.equals(result);
            if (result.getOperation().isRelationDetail()) {
                if (!run.offered || !run.authorized) return false;
                try (PreparedStatement statement = c.prepareStatement(
                        "INSERT INTO maintenance_node_relation_result (task_id,outcome,result_json) VALUES (?,?,?)")) {
                    statement.setString(1, result.getTaskId());
                    statement.setString(2, result.getOutcome().name());
                    ObjectNode data = result.getData();
                    statement.setString(3, data == null ? null : data.toString());
                    statement.executeUpdate();
                }
            } else if (result.getOperation().isBackup()) insertBackupResult(c, result);
            else if (result.getOperation() == Operation.FRONTEND_PUBLISH) {
                insertSimpleResult(c, result, "maintenance_node_frontend_result");
            } else if (result.getOperation() == Operation.DATABASE_UPGRADE) {
                insertSimpleResult(c, result, "maintenance_node_upgrade_result");
            } else if (result.getOperation().isBackendPublication()) {
                if (!run.offered || !run.authorized
                        || (!run.backendStopIntent && result.getOutcome() != Outcome.FAILED_SAFE)) return false;
                insertSimpleResult(c, result, "maintenance_node_backend_result");
            } else if (result.getOperation().isPreviousPackageRollback()) {
                if (!run.offered || !run.authorized) return false;
                insertSimpleResult(c, result, "maintenance_node_previous_rollback_result");
            } else if (result.getOperation().isPreviousPackageDeletion()) {
                if (!run.offered || !run.authorized) return false;
                insertSimpleResult(c, result, "maintenance_node_previous_delete_result");
            } else if (result.getOperation().isMiddleware()) {
                insertSimpleResult(c, result, "maintenance_node_middleware_result");
            }
            else finishRelationRead(c, result);
            return true;
        });
    }

    private static void insertSimpleResult(Connection c, MaintenanceResult result, String table) throws SQLException {
        boolean publication = result.getOperation().isPackagePublication() || result.getOperation().isPreviousPackageRollback();
        String columns = publication ? " (task_id,outcome,previous_package) VALUES (?,?,?)"
                : " (task_id,outcome) VALUES (?,?)";
        try (PreparedStatement s = c.prepareStatement("INSERT INTO " + table + columns)) {
            s.setString(1, result.getTaskId());
            s.setString(2, result.getOutcome().name());
            if (publication) {
                ObjectNode previous = result.getData();
                s.setString(3, previous == null ? null : previous.toString());
            }
            s.executeUpdate();
        }
    }

    private static void finishRelationRead(Connection c, MaintenanceResult result) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "UPDATE maintenance_node_run SET finished_at = CURRENT_TIMESTAMP, outcome = ?, table_count = ? "
                        + "WHERE task_id = ?")) {
            s.setString(1, result.getOutcome().name());
            s.setObject(2, result.getTableCount(), Types.INTEGER);
            s.setString(3, result.getTaskId());
            if (s.executeUpdate() != 1) throw new SQLException("Missing maintenance journal execution");
        }
    }

    private static void insertBackupResult(Connection c, MaintenanceResult result) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "INSERT INTO maintenance_node_backup_result (task_id, outcome, result_json, reason) VALUES (?, ?, ?, ?)")) {
            s.setString(1, result.getTaskId());
            s.setString(2, result.getOutcome().name());
            s.setString(3, json(result.getData()));
            s.setString(4, result.getReason() == null ? null : result.getReason().name());
            s.executeUpdate();
        }
    }

    public List<MaintenanceResult> pendingResults(int limit) throws SQLException {
        return pendingResultsAfter(null, limit);
    }

    /** The offline caller holds the node work-directory lock. This never changes the original journal. */
    public Optional<MaintenanceDispatch> findUnknownBackupMutation(String taskId) throws SQLException {
        return findUnknownMutation(taskId, false);
    }

    public Optional<MaintenanceDispatch> findUnknownDatabaseUpgrade(String taskId) throws SQLException {
        return findUnknownMutation(taskId, true);
    }

    private Optional<MaintenanceDispatch> findUnknownMutation(String taskId, boolean upgrade) throws SQLException {
        MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT a.* FROM maintenance_node_acceptance a "
                        + "JOIN maintenance_node_run r ON r.task_id=a.task_id AND r.started_at IS NOT NULL "
                        + "JOIN maintenance_node_offer o ON o.task_id=a.task_id AND o.authorized_at IS NOT NULL "
                        + "JOIN " + (upgrade ? "maintenance_node_upgrade_result" : "maintenance_node_backup_result")
                        + " b ON b.task_id=a.task_id AND b.outcome='UNKNOWN' "
                        + "WHERE a.task_id=? AND a.executor_node_id=? "
                        + (upgrade ? "AND a.operation_id='DATABASE_UPGRADE'"
                        : "AND a.operation_id IN ('BACKUP_PLAN_UPDATE','BACKUP_ARTIFACT_DELETE','BACKUP_EXPORT_START')"))) {
            s.setString(1, taskId);
            s.setString(2, nodeId);
            try (ResultSet row = s.executeQuery()) {
                if (!row.next()) return Optional.empty();
                return Optional.of(new MaintenanceDispatch(taskId, row.getString("dispatch_id"), nodeId,
                        row.getLong("executor_revision"), row.getString("executor_target_id"), row.getString("resource_id"),
                        Operation.valueOf(row.getString("operation_id")), row.getString("center_epoch"),
                        row.getLong("lease_sequence"), row.getString("scope_fingerprint"), JSON.readTree(row.getString("update_json"))));
            }
        } catch (IOException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored reconciliation dispatch");
        }
    }

    /** Stable cursor over unacknowledged results. A null cursor starts a new pass. */
    public List<MaintenanceResult> pendingResultsAfter(String taskId, int limit) throws SQLException {
        if (limit < 1 || limit > MAX_PENDING_RESULTS) throw new IllegalArgumentException("Invalid pending result limit");
        if (taskId != null) MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT * FROM (" + OUTBOX + ") pending "
                        + "WHERE acknowledged_at IS NULL AND (? IS NULL OR task_id > ?) ORDER BY task_id LIMIT ?")) {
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
            String table;
            try (PreparedStatement s = c.prepareStatement("SELECT * FROM (" + OUTBOX + ") stored WHERE task_id = ?")) {
                s.setString(1, result.getTaskId());
                try (ResultSet r = s.executeQuery()) {
                    if (!r.next() || !result.equals(readResult(r))) return false;
                    table = r.getString("result_table");
                    if (r.next()) return false;
                }
            }
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE " + table + " SET acknowledged_at = COALESCE(acknowledged_at, CURRENT_TIMESTAMP) "
                            + "WHERE task_id = ?")) {
                s.setString(1, result.getTaskId());
                return s.executeUpdate() == 1;
            }
        });
    }

    private Run readOwnedRun(Connection c, MaintenanceDispatch dispatch) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT a.*, r.started_at, r.backend_stop_intent_at, o.task_id AS offered_task_id, o.authorized_at, "
                        + "COALESCE(b.outcome, m.outcome, f.outcome, u.outcome, p.outcome, rr.outcome, pd.outcome, px.outcome, r.outcome, "
                        + "CASE WHEN o.failed_at IS NOT NULL THEN 'FAILED_SAFE' END) AS outcome, "
                        + "r.table_count, b.reason, COALESCE(b.result_json, rr.result_json, f.previous_package, p.previous_package, px.previous_package) AS result_json "
                        + "FROM maintenance_node_run r JOIN maintenance_node_acceptance a ON r.task_id = a.task_id "
                        + "LEFT JOIN maintenance_node_backup_result b ON b.task_id = r.task_id "
                        + "LEFT JOIN maintenance_node_middleware_result m ON m.task_id = r.task_id "
                        + "LEFT JOIN maintenance_node_frontend_result f ON f.task_id = r.task_id "
                        + "LEFT JOIN maintenance_node_upgrade_result u ON u.task_id = r.task_id "
                        + "LEFT JOIN maintenance_node_backend_result p ON p.task_id = r.task_id "
                        + "LEFT JOIN maintenance_node_relation_result rr ON rr.task_id = r.task_id "
                        + "LEFT JOIN maintenance_node_previous_rollback_result px ON px.task_id = r.task_id "
                        + "LEFT JOIN maintenance_node_previous_delete_result pd ON pd.task_id = r.task_id "
                        + "LEFT JOIN maintenance_node_offer o ON o.task_id = r.task_id "
                        + "WHERE a.task_id = ? AND r.owner_id = ?")) {
            s.setString(1, dispatch.getTaskId());
            s.setString(2, ownerId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next() || !matches(r, dispatch)) return null;
                MaintenanceResult result = r.getString("outcome") == null ? null : readResult(r);
                return new Run(r.getObject("started_at") != null, r.getString("offered_task_id") != null,
                        r.getObject("authorized_at") != null, r.getObject("backend_stop_intent_at") != null, result);
            }
        }
    }

    private static MaintenanceResult readResult(ResultSet r) throws SQLException {
        String taskId = r.getString("task_id");
        String dispatchId = r.getString("dispatch_id");
        try {
            String reasonText = r.getString("reason");
            Reason reason = reasonText == null ? null : Reason.valueOf(reasonText);
            Operation operation = Operation.valueOf(r.getString("operation_id"));
            Outcome outcome = Outcome.valueOf(r.getString("outcome"));
            if (operation.isRelationDetail()) {
                String data = r.getString("result_json");
                return MaintenanceResult.relationDetail(taskId, dispatchId, operation, outcome,
                        data == null ? null : JSON.readTree(data), reason);
            }
            if (operation.isBackup()) {
                String data = r.getString("result_json");
                return MaintenanceResult.backup(taskId, dispatchId, operation, outcome,
                        data == null ? null : JSON.readTree(data), reason);
            }
            if (operation.isPreviousPackageRollback()) {
                String previous = r.getString("result_json");
                return MaintenanceResult.previousPackageRollback(taskId, dispatchId, operation, outcome,
                        previous == null ? null : JSON.readTree(previous), reason);
            }
            if (operation.isPreviousPackageDeletion()) {
                return MaintenanceResult.previousPackageDeletion(taskId, dispatchId, operation, outcome, reason);
            }
            if (operation.isMiddleware()) return MaintenanceResult.middleware(taskId, dispatchId, operation, outcome, reason);
            if (operation.isPackagePublication()) {
                String previous = r.getString("result_json");
                return MaintenanceResult.publication(taskId, dispatchId, operation, outcome,
                        previous == null ? null : JSON.readTree(previous), reason);
            }
            if (operation == Operation.DATABASE_UPGRADE) {
                return MaintenanceResult.databaseUpgrade(taskId, dispatchId, outcome, reason);
            }
            return new MaintenanceResult(taskId, dispatchId, outcome, r.getObject("table_count", Integer.class), reason);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored maintenance result");
        }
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
                && Objects.equals(dispatch.getScopeFingerprint(), r.getString("scope_fingerprint"))
                && Objects.equals(json(dispatch.getUpdate()), r.getString("update_json"));
    }

    private static void insert(Connection c, MaintenanceDispatch dispatch) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "INSERT INTO maintenance_node_acceptance (task_id, dispatch_id, executor_node_id, executor_revision, "
                        + "executor_target_id, resource_id, operation_id, center_epoch, lease_sequence, scope_fingerprint, update_json) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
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
            s.setString(11, json(dispatch.getUpdate()));
            s.executeUpdate();
        }
    }

    private static String json(JsonNode value) {
        return value == null ? null : value.toString();
    }

    private static final class Run {
        private final boolean started;
        private final boolean offered;
        private final boolean authorized;
        private final boolean backendStopIntent;
        private final MaintenanceResult result;

        private Run(boolean started, boolean offered, boolean authorized, boolean backendStopIntent,
                    MaintenanceResult result) {
            this.started = started;
            this.offered = offered;
            this.authorized = authorized;
            this.backendStopIntent = backendStopIntent;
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
