package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Durable dispatch for trusted machine callers that have authenticated the executor. */
public final class MaintenanceClaimStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int OFFER_LIFETIME_SECONDS = 30;

    private static final String ELIGIBLE_TASKS =
            "SELECT m.task_id,m.node_id,m.account_id,m.resource_id,b.executor_revision,b.executor_target_id, "
            + "e.scope_fingerprint,b.operation_id,m.update_json,f.dispatch_id,f.expires_at,t.task_state "
            + "FROM maintenance_tasks m "
            + "JOIN tasks t ON t.id=m.task_id AND t.node_id=m.node_id AND t.account_id=m.account_id "
            + "JOIN maintenance_task_bindings b ON b.task_id=m.task_id AND b.node_id=m.node_id "
            + "AND b.resource_id=m.resource_id AND b.operation_id=m.operation_id "
            + "JOIN maintenance_target_bindings p ON p.node_id=m.node_id AND p.settings_revision=m.settings_revision "
            + "AND p.target_id=m.target_id AND p.operation_id=b.operation_id AND p.resource_id=b.resource_id "
            + "AND p.executor_node_id=b.executor_node_id AND p.executor_revision=b.executor_revision "
            + "AND p.executor_target_id=b.executor_target_id "
            + "JOIN maintenance_execution_targets e ON e.node_id=b.executor_node_id AND e.revision=b.executor_revision "
            + "AND e.target_id=b.executor_target_id AND e.operation_id=b.operation_id AND e.resource_id=b.resource_id "
            + "JOIN node_enrollments a ON a.node_id=m.node_id AND a.enrollment_state='PAIRED' "
            + "JOIN node_enrollments x ON x.node_id=b.executor_node_id AND x.enrollment_state='PAIRED' "
            + "JOIN account_active_tasks active ON active.task_id=m.task_id AND active.account_id=m.account_id "
            + "JOIN maintenance_resource_locks l ON l.task_id=m.task_id "
            + "AND l.node_id=m.node_id AND l.resource_id=m.resource_id "
            + "LEFT JOIN maintenance_task_outbox o ON o.task_id=m.task_id "
            + "LEFT JOIN maintenance_task_dispatches d ON d.task_id=m.task_id "
            + "LEFT JOIN maintenance_task_offers f ON f.task_id=m.task_id "
            + "WHERE b.executor_node_id=? "
            + "AND t.feature_id=CASE b.operation_id WHEN 'RELATIONS_OVERVIEW' THEN ? "
            + "WHEN 'BACKUP_PLAN_READ' THEN ? WHEN 'BACKUP_PLAN_UPDATE' THEN ? WHEN 'BACKUP_HISTORY' THEN ? "
            + "WHEN 'BACKUP_ARTIFACT_DELETE' THEN ? WHEN 'BACKUP_ARTIFACT_DOWNLOAD' THEN ? "
            + "WHEN 'MIDDLEWARE_START' THEN ? WHEN 'MIDDLEWARE_STOP' THEN ? WHEN 'MIDDLEWARE_RESTART' THEN ? "
            + "WHEN 'FRONTEND_PUBLISH' THEN ? WHEN 'DATABASE_UPGRADE' THEN ? "
            + "WHEN 'WAR_PUBLISH' THEN ? WHEN 'INTERFACE_PUBLISH' THEN ? WHEN 'RELATIONS_ANALYSIS' THEN ? WHEN 'RELATIONS_SOURCE' THEN ? "
            + "WHEN 'FRONTEND_PREVIOUS_DELETE' THEN ? WHEN 'WAR_PREVIOUS_DELETE' THEN ? "
            + "WHEN 'INTERFACE_PREVIOUS_DELETE' THEN ? "
            + "WHEN 'FRONTEND_PREVIOUS_ROLLBACK' THEN ? WHEN 'WAR_PREVIOUS_ROLLBACK' THEN ? "
            + "WHEN 'INTERFACE_PREVIOUS_ROLLBACK' THEN ? "
            + "WHEN 'BACKUP_EXPORT_START' THEN ? WHEN 'BACKUP_EXPORT_STATUS' THEN ? END "
            + "AND (b.operation_id='RELATIONS_OVERVIEW' OR e.scope_fingerprint IS NOT NULL) "
            + "AND m.settings_revision=(SELECT MAX(revision) FROM node_settings WHERE node_id=m.node_id) "
            + "AND b.executor_revision=(SELECT MAX(revision) FROM maintenance_execution_revisions "
            + "WHERE node_id=b.executor_node_id)";
    private static final String QUEUED =
            "t.task_state='QUEUED' AND o.task_id IS NOT NULL AND d.task_id IS NULL";
    private static final String LEGACY_CLAIM = " AND " + QUEUED + " AND f.task_id IS NULL "
            + "AND b.operation_id NOT LIKE 'MIDDLEWARE_%' "
            + "AND b.operation_id NOT IN ('FRONTEND_PREVIOUS_ROLLBACK','WAR_PREVIOUS_ROLLBACK','INTERFACE_PREVIOUS_ROLLBACK') "
            + "AND b.operation_id NOT IN ('FRONTEND_PREVIOUS_DELETE','WAR_PREVIOUS_DELETE','INTERFACE_PREVIOUS_DELETE') "
            + "AND b.operation_id NOT IN ('BACKUP_EXPORT_START','BACKUP_EXPORT_STATUS') "
            + "AND b.operation_id NOT IN ('FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH','INTERFACE_PUBLISH','RELATIONS_ANALYSIS','RELATIONS_SOURCE')";
    private static final String ACTIVE_OFFER = "f.center_epoch=? AND f.lease_id=? AND f.receiver_id=? AND f.expires_at>?";
    private static final String OFFERABLE = " AND " + QUEUED + " AND (f.task_id IS NULL OR (" + ACTIVE_OFFER + "))";
    private static final String AUTHORIZABLE = " AND ((" + QUEUED + ") OR (t.task_state='DISPATCHED' "
            + "AND o.task_id IS NULL AND d.dispatch_id=f.dispatch_id AND d.center_epoch=f.center_epoch)) "
            + "AND " + ACTIVE_OFFER + " AND m.task_id=? AND f.dispatch_id=?";
    private static final String FIRST_QUEUED = " ORDER BY o.queued_at,o.task_id FETCH FIRST 1 ROW ONLY";
    private static final String DISPATCH_SOURCE = " AND b.operation_id IN "
            + "('FRONTEND_PUBLISH','DATABASE_UPGRADE','WAR_PUBLISH','INTERFACE_PUBLISH') "
            + "AND t.task_state='DISPATCHED' AND o.task_id IS NULL AND d.dispatch_id=f.dispatch_id "
            + "AND d.center_epoch=f.center_epoch AND f.center_epoch=? AND f.lease_id=? "
            + "AND m.task_id=? AND d.dispatch_id=?";
    private static final String OFFER_ORDER =
            " ORDER BY CASE WHEN f.task_id IS NULL THEN 1 ELSE 0 END,o.queued_at,o.task_id";

    private final ToolkitDatabase database;
    private final String windowId;

    /** Unscoped access is for isolated store fixtures. */
    public MaintenanceClaimStore(ToolkitDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
        this.windowId = null;
    }

    public MaintenanceClaimStore(ToolkitDatabase database, String windowId) {
        this.database = Objects.requireNonNull(database, "database");
        this.windowId = MaintenanceQueueRetirement.requireWindowId(windowId);
    }

    /**
     * Claims at most one task, committing dispatch before the caller sends the response. A lost
     * response leaves the dispatch and resource lock in place. The lease check must be local and
     * safe to call while holding database locks.
     */
    public Optional<Claim> claim(String authenticatedExecutorNodeId, String centerEpoch, BooleanSupplier leaseCurrent)
            throws SQLException {
        MaintenanceTaskRequest.identifier(authenticatedExecutorNodeId);
        MaintenanceTaskRequest.identifier(centerEpoch);
        Objects.requireNonNull(leaseCurrent, "leaseCurrent");
        try {
            return database.transaction(c -> {
                lockRegistry(c);
                Candidate candidate = candidate(c, authenticatedExecutorNodeId, LEGACY_CLAIM + FIRST_QUEUED);
                if (candidate == null || !lockPaired(c, candidate.entryNodeId, authenticatedExecutorNodeId)) {
                    return Optional.empty();
                }
                // Enrollment locks serialize with publication and revocation. Re-read after taking them.
                Candidate current = candidate(c, authenticatedExecutorNodeId, LEGACY_CLAIM + " AND m.task_id=?",
                        candidate.taskId);
                if (current == null || !candidate.entryNodeId.equals(current.entryNodeId)
                        || !leaseCurrent.getAsBoolean()) {
                    return Optional.empty();
                }
                Claim claim = new Claim(current, authenticatedExecutorNodeId, centerEpoch, UUID.randomUUID().toString());
                dispatch(c, current, claim);
                if (!leaseCurrent.getAsBoolean()) throw new LeaseExpired();
                return Optional.of(claim);
            });
        } catch (LeaseExpired expired) {
            if (expired.getSuppressed().length > 0) throw expired;
            return Optional.empty();
        }
    }

    /** Reserves a queued task for one continuous receiver lease without allowing execution. */
    public Optional<Claim> offer(String executor, String centerEpoch, String leaseId, String receiverId,
                                 BooleanSupplier eligible) throws SQLException {
        return offer(executor, centerEpoch, leaseId, receiverId, eligible, taskId -> true, true, false, false, false, false, false, false);
    }

    Optional<Claim> offer(String executor, String centerEpoch, String leaseId, String receiverId,
                          BooleanSupplier eligible, java.util.function.Predicate<String> downloadWaiting,
                          boolean frontendEnabled, boolean databaseUpgradeEnabled, boolean backendPackageEnabled,
                          boolean relationAnalysisEnabled, boolean relationSourceEnabled, boolean previousDeletionEnabled,
                          boolean previousRollbackEnabled)
            throws SQLException {
        MaintenanceTaskRequest.identifier(executor);
        MaintenanceDispatch.canonicalUuid(centerEpoch, "center epoch");
        MaintenanceDispatch.canonicalUuid(leaseId, "lease ID");
        MaintenanceDispatch.canonicalUuid(receiverId, "receiver ID");
        Objects.requireNonNull(eligible, "eligible");
        try {
            return database.transaction(c -> {
                lockRegistry(c);
                String offerable = OFFERABLE + (frontendEnabled ? "" : " AND b.operation_id<>'FRONTEND_PUBLISH'")
                        + (databaseUpgradeEnabled ? "" : " AND b.operation_id<>'DATABASE_UPGRADE'")
                        + (backendPackageEnabled ? "" : " AND b.operation_id NOT IN ('WAR_PUBLISH','INTERFACE_PUBLISH')")
                        + (relationAnalysisEnabled ? "" : " AND b.operation_id<>'RELATIONS_ANALYSIS'")
                        + (relationSourceEnabled ? "" : " AND b.operation_id<>'RELATIONS_SOURCE'")
                        + (previousDeletionEnabled ? "" : " AND b.operation_id NOT IN "
                                + "('FRONTEND_PREVIOUS_DELETE','WAR_PREVIOUS_DELETE','INTERFACE_PREVIOUS_DELETE')")
                        + (previousRollbackEnabled ? "" : " AND b.operation_id NOT IN "
                                + "('FRONTEND_PREVIOUS_ROLLBACK','WAR_PREVIOUS_ROLLBACK','INTERFACE_PREVIOUS_ROLLBACK')");
                Candidate first = candidate(c, executor, offerable + OFFER_ORDER,
                        row -> row.operation != Operation.BACKUP_ARTIFACT_DOWNLOAD || downloadWaiting.test(row.taskId),
                        centerEpoch, leaseId, receiverId, databaseTime());
                if (first == null || !lockPaired(c, first.entryNodeId, executor)) return Optional.empty();
                Candidate current = candidate(c, executor, offerable + " AND m.task_id=?",
                        centerEpoch, leaseId, receiverId, databaseTime(), first.taskId);
                if (current == null || !first.entryNodeId.equals(current.entryNodeId) || !eligible.getAsBoolean()
                        || (current.operation == Operation.BACKUP_ARTIFACT_DOWNLOAD && !downloadWaiting.test(current.taskId))) {
                    return Optional.empty();
                }
                MaintenanceDispatch.canonicalUuid(current.taskId, "task ID");
                String dispatchId = current.offeredDispatchId;
                OffsetDateTime expiresAt = current.offerExpiresAt;
                if (dispatchId == null) {
                    dispatchId = UUID.randomUUID().toString();
                    expiresAt = databaseTime().plusSeconds(OFFER_LIFETIME_SECONDS);
                    insertOffer(c, current.taskId, dispatchId, centerEpoch, leaseId, receiverId, expiresAt);
                }
                if (!eligible.getAsBoolean() || !expiresAt.isAfter(databaseTime())) throw new LeaseExpired();
                return Optional.of(new Claim(current, executor, centerEpoch, dispatchId));
            });
        } catch (LeaseExpired expired) {
            if (expired.getSuppressed().length > 0) throw expired;
            return Optional.empty();
        }
    }

    /** Promotes the receiver's exact offer once it has been durably received. */
    public boolean authorize(String executor, String centerEpoch, String leaseId, String receiverId,
                             String taskId, String dispatchId, BooleanSupplier eligible) throws SQLException {
        return authorize(executor, centerEpoch, leaseId, receiverId, taskId, dispatchId, eligible,
                claim -> claim.getOperation() != Operation.DATABASE_UPGRADE && !claim.getOperation().isBackendPublication());
    }

    boolean authorize(String executor, String centerEpoch, String leaseId, String receiverId,
                      String taskId, String dispatchId, BooleanSupplier eligible,
                      java.util.function.Predicate<Claim> beforeDispatch) throws SQLException {
        MaintenanceTaskRequest.identifier(executor);
        MaintenanceDispatch.canonicalUuid(centerEpoch, "center epoch");
        MaintenanceDispatch.canonicalUuid(leaseId, "lease ID");
        MaintenanceDispatch.canonicalUuid(receiverId, "receiver ID");
        MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        MaintenanceDispatch.canonicalUuid(dispatchId, "dispatch ID");
        Objects.requireNonNull(eligible, "eligible");
        try {
            return database.transaction(c -> {
                lockRegistry(c);
                Candidate first = candidate(c, executor, AUTHORIZABLE, centerEpoch, leaseId, receiverId, databaseTime(),
                        taskId, dispatchId);
                if (first == null || !lockPaired(c, first.entryNodeId, executor)) return false;
                Candidate current = candidate(c, executor, AUTHORIZABLE, centerEpoch, leaseId, receiverId, databaseTime(),
                        taskId, dispatchId);
                if (current == null || !first.entryNodeId.equals(current.entryNodeId) || !eligible.getAsBoolean()
                        || !current.offerExpiresAt.isAfter(databaseTime())) return false;
                Claim claim = new Claim(current, executor, centerEpoch, dispatchId);
                if (!beforeDispatch.test(claim)) return false;
                if (!current.dispatched) dispatch(c, current, claim);
                if (!eligible.getAsBoolean() || !current.offerExpiresAt.isAfter(databaseTime())) throw new LeaseExpired();
                return true;
            });
        } catch (LeaseExpired expired) {
            if (expired.getSuppressed().length > 0) throw expired;
            return false;
        }
    }

    /** Resolves the package only for a committed dispatch on the original continuous machine lease. */
    public Optional<ObjectNode> dispatchSource(String executor, String centerEpoch, String leaseId,
                                               String taskId, String dispatchId, BooleanSupplier eligible)
            throws SQLException {
        MaintenanceTaskRequest.identifier(executor);
        MaintenanceDispatch.canonicalUuid(centerEpoch, "center epoch");
        MaintenanceDispatch.canonicalUuid(leaseId, "lease ID");
        MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        MaintenanceDispatch.canonicalUuid(dispatchId, "dispatch ID");
        if (!eligible.getAsBoolean()) return Optional.empty();
        try (Connection c = database.openConnection()) {
            Candidate source = candidate(c, executor, DISPATCH_SOURCE, centerEpoch, leaseId, taskId, dispatchId);
            return source != null && eligible.getAsBoolean() ? Optional.of(source.update.deepCopy()
                    .retain("sha256", "sizeBytes")) : Optional.empty();
        }
    }

    private OffsetDateTime databaseTime() throws SQLException {
        // H2's CURRENT_TIMESTAMP is fixed within a transaction. Read on an auto-commit connection
        // so time spent waiting for locks and rechecking eligibility counts against the offer.
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement("SELECT CURRENT_TIMESTAMP");
             ResultSet r = s.executeQuery()) {
            if (!r.next()) throw new SQLException("Database clock unavailable");
            return r.getObject(1, OffsetDateTime.class);
        }
    }

    private static void insertOffer(Connection c, String taskId, String dispatchId, String centerEpoch,
                                    String leaseId, String receiverId, OffsetDateTime expiresAt) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_task_offers "
                + "(task_id,dispatch_id,center_epoch,lease_id,receiver_id,expires_at) VALUES (?,?,?,?,?,?)")) {
            s.setString(1, taskId);
            s.setString(2, dispatchId);
            s.setString(3, centerEpoch);
            s.setString(4, leaseId);
            s.setString(5, receiverId);
            s.setObject(6, expiresAt);
            s.executeUpdate();
        }
    }

    private static void lockRegistry(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT id FROM account_registry_lock WHERE id=1 FOR UPDATE");
             ResultSet r = s.executeQuery()) {
            if (!r.next()) throw new SQLException("Account registry lock missing");
        }
    }

    private static boolean lockPaired(Connection c, String entry, String executor) throws SQLException {
        String first = entry.compareTo(executor) <= 0 ? entry : executor;
        String second = first.equals(entry) ? executor : entry;
        try {
            MaintenanceTargets.requirePaired(c, first);
            if (!first.equals(second)) MaintenanceTargets.requirePaired(c, second);
            return true;
        } catch (IllegalStateException unavailable) {
            return false;
        }
    }

    private Candidate candidate(Connection c, String executor, String criteria, Object... parameters) throws SQLException {
        return candidate(c, executor, criteria, row -> true, parameters);
    }

    private Candidate candidate(Connection c, String executor, String criteria,
                                java.util.function.Predicate<Candidate> filter, Object... parameters) throws SQLException {
        String window = windowId == null ? "" : " AND EXISTS (SELECT 1 FROM maintenance_browser_admissions a "
                + "WHERE a.task_id=m.task_id AND a.window_id=?)";
        try (PreparedStatement s = c.prepareStatement(ELIGIBLE_TASKS + window + criteria)) {
            s.setString(1, executor);
            s.setString(2, Operation.RELATIONS_OVERVIEW.getFeature());
            s.setString(3, Operation.BACKUP_PLAN_READ.getFeature());
            s.setString(4, Operation.BACKUP_PLAN_UPDATE.getFeature());
            s.setString(5, Operation.BACKUP_HISTORY.getFeature());
            s.setString(6, Operation.BACKUP_ARTIFACT_DELETE.getFeature());
            s.setString(7, Operation.BACKUP_ARTIFACT_DOWNLOAD.getFeature());
            s.setString(8, Operation.MIDDLEWARE_START.getFeature());
            s.setString(9, Operation.MIDDLEWARE_STOP.getFeature());
            s.setString(10, Operation.MIDDLEWARE_RESTART.getFeature());
            s.setString(11, Operation.FRONTEND_PUBLISH.getFeature());
            s.setString(12, Operation.DATABASE_UPGRADE.getFeature());
            s.setString(13, Operation.WAR_PUBLISH.getFeature());
            s.setString(14, Operation.INTERFACE_PUBLISH.getFeature());
            s.setString(15, Operation.RELATIONS_ANALYSIS.getFeature());
            s.setString(16, Operation.RELATIONS_SOURCE.getFeature());
            s.setString(17, Operation.FRONTEND_PREVIOUS_DELETE.getFeature());
            s.setString(18, Operation.WAR_PREVIOUS_DELETE.getFeature());
            s.setString(19, Operation.INTERFACE_PREVIOUS_DELETE.getFeature());
            s.setString(20, Operation.FRONTEND_PREVIOUS_ROLLBACK.getFeature());
            s.setString(21, Operation.WAR_PREVIOUS_ROLLBACK.getFeature());
            s.setString(22, Operation.INTERFACE_PREVIOUS_ROLLBACK.getFeature());
            s.setString(23, Operation.BACKUP_EXPORT_START.getFeature());
            s.setString(24, Operation.BACKUP_EXPORT_STATUS.getFeature());
            int parameter = 25;
            if (windowId != null) s.setString(parameter++, windowId);
            for (Object value : parameters) s.setObject(parameter++, value);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    Candidate row = new Candidate(r);
                    if (filter.test(row)) return row;
                }
                return null;
            }
        }
    }

    private static void dispatch(Connection c, Candidate candidate, Claim claim) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_task_dispatches "
                + "(task_id,dispatch_id,center_epoch) VALUES (?,?,?)")) {
            s.setString(1, claim.taskId);
            s.setString(2, claim.dispatchId);
            s.setString(3, claim.centerEpoch);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("UPDATE tasks SET task_state='DISPATCHED', "
                + "updated_at=CURRENT_TIMESTAMP WHERE id=? AND task_state='QUEUED'")) {
            s.setString(1, claim.taskId);
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance task state changed during dispatch");
        }
        try (PreparedStatement s = c.prepareStatement("DELETE FROM maintenance_task_outbox WHERE task_id=?")) {
            s.setString(1, claim.taskId);
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance outbox changed during dispatch");
        }

        ObjectNode event = claim.envelopeMetadata();
        if (claim.getOperation().usesSourcePackage()) event.set("source", claim.update);
        String details = event.toString();
        try (PreparedStatement s = c.prepareStatement("INSERT INTO task_events "
                + "(task_id,event_sequence,event_type,details_json) VALUES (?,"
                + "(SELECT COALESCE(MAX(event_sequence),0)+1 FROM task_events WHERE task_id=?),'DISPATCHED',?)")) {
            s.setString(1, claim.taskId);
            s.setString(2, claim.taskId);
            s.setString(3, details);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO audit_events "
                + "(account_id,node_id,event_type,details_json) VALUES (?,?,'MAINTENANCE_TASK_DISPATCHED',?)")) {
            s.setString(1, candidate.accountId);
            s.setString(2, candidate.entryNodeId);
            s.setString(3, details);
            s.executeUpdate();
        }
    }

    private static final class LeaseExpired extends SQLException {
        private static final long serialVersionUID = 1L;

        private LeaseExpired() {
            super("Maintenance dispatch eligibility expired");
        }
    }

    private static final class Candidate {
        private final String taskId;
        private final String entryNodeId;
        private final String accountId;
        private final String resourceId;
        private final long executorRevision;
        private final String executorTargetId;
        private final String scopeFingerprint;
        private final Operation operation;
        private final ObjectNode update;
        private final String offeredDispatchId;
        private final OffsetDateTime offerExpiresAt;
        private final boolean dispatched;

        private Candidate(ResultSet row) throws SQLException {
            taskId = row.getString(1);
            entryNodeId = row.getString(2);
            accountId = row.getString(3);
            resourceId = row.getString(4);
            executorRevision = row.getLong(5);
            executorTargetId = row.getString(6);
            scopeFingerprint = row.getString(7);
            operation = Operation.valueOf(row.getString(8));
            String storedUpdate = row.getString(9);
            offeredDispatchId = row.getString(10);
            offerExpiresAt = row.getObject(11, OffsetDateTime.class);
            dispatched = "DISPATCHED".equals(row.getString(12));
            try {
                update = MaintenanceTaskRequest.canonicalUpdate(operation,
                        storedUpdate == null ? null : JSON.readTree(storedUpdate));
            } catch (JsonProcessingException | IllegalArgumentException invalid) {
                throw new SQLException("Invalid stored maintenance update");
            }
        }
    }

    public static final class Claim {
        private final String taskId;
        private final String dispatchId;
        private final String executorNodeId;
        private final long executorRevision;
        private final String executorTargetId;
        private final String resourceId;
        private final String centerEpoch;
        private final String scopeFingerprint;
        private final Operation operation;
        private final ObjectNode update;

        private Claim(Candidate task, String executorNodeId, String centerEpoch, String dispatchId) {
            taskId = task.taskId;
            this.dispatchId = dispatchId;
            this.executorNodeId = executorNodeId;
            executorRevision = task.executorRevision;
            executorTargetId = task.executorTargetId;
            resourceId = task.resourceId;
            this.centerEpoch = centerEpoch;
            scopeFingerprint = task.scopeFingerprint;
            operation = task.operation;
            update = task.update;
        }

        public String getTaskId() { return taskId; }
        public String getDispatchId() { return dispatchId; }
        public String getExecutorNodeId() { return executorNodeId; }
        public long getExecutorRevision() { return executorRevision; }
        public String getExecutorTargetId() { return executorTargetId; }
        public String getResourceId() { return resourceId; }
        public Operation getOperation() { return operation; }
        public String getCenterEpoch() { return centerEpoch; }
        public String getScopeFingerprint() { return scopeFingerprint; }

        MaintenanceDispatch streamDispatch() {
            return new MaintenanceDispatch(taskId, dispatchId, executorNodeId, executorRevision, executorTargetId,
                    resourceId, operation, centerEpoch, 1, scopeFingerprint, update);
        }

        ObjectNode dispatchEnvelope() {
            ObjectNode envelope = envelopeMetadata();
            if (update != null) envelope.set("update", update.deepCopy());
            return envelope;
        }

        private ObjectNode envelopeMetadata() {
            ObjectNode envelope = JsonNodeFactory.instance.objectNode()
                    .put("taskId", taskId)
                    .put("dispatchId", dispatchId)
                    .put("executorNodeId", executorNodeId)
                    .put("executorRevision", executorRevision)
                    .put("executorTargetId", executorTargetId)
                    .put("resourceId", resourceId)
                    .put("operation", getOperation().name())
                    .put("centerEpoch", centerEpoch);
            if (scopeFingerprint != null) envelope.put("scopeFingerprint", scopeFingerprint);
            return envelope;
        }
    }
}
