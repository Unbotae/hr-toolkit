package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountService.SessionAuthorization;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Trusted center admission. Callers own the browser session, unlock and maintenance window checks.
 * Node manifests must be locally validated before their target rows can be registered.
 */
public final class MaintenanceTaskStore {
    private final AccountService accounts;
    private final JdbcAccountRepository repository;

    public MaintenanceTaskStore(AccountService accounts, JdbcAccountRepository repository) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    public Admission admit(SessionAuthorization login, MaintenanceTaskRequest request) {
        return admit(login, request, () -> true);
    }

    /** Window predicate is local and safe to call while holding the admission locks. */
    public Admission admit(SessionAuthorization login, MaintenanceTaskRequest request, BooleanSupplier windowOpen) {
        return admit(login, request, windowOpen, null, () -> true, null);
    }

    public Admission admit(SessionAuthorization login, MaintenanceTaskRequest request, BooleanSupplier windowOpen,
                           long securityRevision, BooleanSupplier unlockCurrent, String generation) {
        return admit(login, request, windowOpen, Long.valueOf(securityRevision), unlockCurrent, generation);
    }

    private Admission admit(SessionAuthorization login, MaintenanceTaskRequest request, BooleanSupplier windowOpen,
                            Long securityRevision, BooleanSupplier unlockCurrent, String generation) {
        Objects.requireNonNull(windowOpen, "windowOpen");
        Objects.requireNonNull(unlockCurrent, "unlockCurrent");
        Objects.requireNonNull(request, "request");
        if (request.operation == MaintenanceTaskRequest.Operation.SQL_OBSERVATION
                || ((request.operation == MaintenanceTaskRequest.Operation.DATABASE_UPGRADE
                    || request.operation.isBackendPublication() || request.operation.isPreviousPackageMutation())
                    && (generation == null || securityRevision == null))) {
            throw new IllegalStateException("TARGET_UNAVAILABLE");
        }
        if (generation != null) MaintenanceDispatch.canonicalUuid(generation, "window generation");
        byte[] digest = request.digest();
        return accounts.withTaskAdmission(login, request.nodeId, request.operation.getFeature(),
                request.clearsRedis() ? "redis.flushdb" : null, securityRevision,
                (session, register) -> repository.withConnection(session,
                        c -> admit(c, login, request, digest, register, windowOpen, unlockCurrent, generation)));
    }

    static Admission admit(Connection c, SessionAuthorization login, MaintenanceTaskRequest request,
                                   byte[] digest, Consumer<String> register, BooleanSupplier windowOpen,
                                   BooleanSupplier unlockCurrent, String generation) throws SQLException {
        requireOpen(windowOpen, unlockCurrent);
        String accountId = login.getAccountId();
        String existing = findRetry(c, accountId, request, digest);
        if (existing != null) {
            requireOpen(windowOpen, unlockCurrent);
            return new Admission(existing, false);
        }

        TargetBinding binding = currentTarget(c, request);
        if (request.operation.isPreviousPackageMutation()) requireOwnedPublication(c, accountId, request, binding);
        String resourceId = binding.resourceId;
        requireAvailable(c, resourceId);
        if (request.operation.isPreviousPackageRollback()) requireRetainedNotDeleted(c, accountId, request);
        String taskId = UUID.randomUUID().toString();
        register.accept(taskId);
        try (PreparedStatement s = c.prepareStatement("INSERT INTO tasks "
                + "(id,node_id,account_id,feature_id,task_state) VALUES (?,?,?,?,'QUEUED')")) {
            s.setString(1, taskId);
            s.setString(2, request.nodeId);
            s.setString(3, accountId);
            s.setString(4, request.operation.getFeature());
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_tasks "
                + "(task_id,account_id,node_id,settings_revision,target_id,operation_id,resource_id,"
                + "request_key,request_hash,login_revision,update_json) VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            s.setString(1, taskId);
            s.setString(2, accountId);
            s.setString(3, request.nodeId);
            s.setLong(4, request.settingsRevision);
            s.setString(5, request.targetId);
            s.setString(6, request.operation.name());
            s.setString(7, resourceId);
            s.setString(8, request.requestKey);
            s.setBytes(9, digest);
            s.setLong(10, login.getLoginRevision());
            ObjectNode update = request.getUpdate();
            s.setString(11, update == null ? null : update.toString());
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_resource_locks "
                + "(node_id,resource_id,task_id) VALUES (?,?,?)")) {
            s.setString(1, request.nodeId);
            s.setString(2, resourceId);
            s.setString(3, taskId);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_task_bindings "
                + "(task_id,node_id,resource_id,operation_id,executor_node_id,executor_revision,executor_target_id) "
                + "VALUES (?,?,?,?,?,?,?)")) {
            s.setString(1, taskId);
            s.setString(2, request.nodeId);
            s.setString(3, resourceId);
            s.setString(4, request.operation.name());
            s.setString(5, binding.executorNodeId);
            s.setLong(6, binding.executorRevision);
            s.setString(7, binding.executorTargetId);
            s.executeUpdate();
        }
        recordAdmission(c, accountId, request, binding, taskId);
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_task_outbox(task_id) VALUES (?)")) {
            s.setString(1, taskId);
            s.executeUpdate();
        }
        if (generation != null) {
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO maintenance_browser_admissions(task_id,window_id) VALUES (?,?)")) {
                s.setString(1, taskId);
                s.setString(2, generation);
                s.executeUpdate();
            }
        }
        requireOpen(windowOpen, unlockCurrent);
        return new Admission(taskId, true);
    }

    private static void requireOwnedPublication(Connection c, String accountId, MaintenanceTaskRequest request,
                                                TargetBinding binding) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT 1 FROM maintenance_tasks m JOIN tasks t ON t.id=m.task_id "
                + "AND t.account_id=m.account_id AND t.node_id=m.node_id "
                + "JOIN maintenance_task_bindings b ON b.task_id=m.task_id "
                + "WHERE m.task_id=? AND m.account_id=? AND m.node_id=? AND m.target_id=? AND m.operation_id IN (?,?) "
                + "AND t.task_state='SUCCEEDED' AND b.executor_node_id=? AND b.executor_target_id=? "
                + "AND b.resource_id=?")) {
            s.setString(1, request.getUpdate().path("publicationTaskId").textValue());
            s.setString(2, accountId);
            s.setString(3, request.nodeId);
            s.setString(4, request.targetId);
            MaintenanceTaskRequest.Operation publication = request.operation.publicationForHistoryMutation();
            s.setString(5, publication.name());
            s.setString(6, publication.rollbackForPublication().name());
            s.setString(7, binding.executorNodeId);
            s.setString(8, binding.executorTargetId);
            s.setString(9, binding.resourceId);
            try (ResultSet rows = s.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("TARGET_UNAVAILABLE");
            }
        }
    }

    private static void requireRetainedNotDeleted(Connection c, String accountId, MaintenanceTaskRequest request)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT 1 FROM maintenance_tasks m JOIN tasks t ON t.id=m.task_id "
                + "LEFT JOIN maintenance_previous_delete_reconciliations r ON r.task_id=m.task_id "
                + "WHERE m.account_id=? AND m.node_id=? AND m.target_id=? AND m.operation_id=? "
                + "AND CAST(m.update_json AS VARCHAR)=? AND COALESCE(r.verified_outcome,t.task_state)='SUCCEEDED'")) {
            s.setString(1, accountId);
            s.setString(2, request.nodeId);
            s.setString(3, request.targetId);
            s.setString(4, request.operation.publicationForHistoryMutation().deletionForPublication().name());
            s.setString(5, request.getUpdate().toString());
            try (ResultSet rows = s.executeQuery()) {
                if (rows.next()) throw new IllegalStateException("TARGET_UNAVAILABLE");
            }
        }
    }

    static void requireOpen(BooleanSupplier windowOpen, BooleanSupplier unlockCurrent) {
        if (!windowOpen.getAsBoolean()) throw new IllegalStateException("MAINTENANCE_WINDOW_CLOSED");
        if (!unlockCurrent.getAsBoolean()) throw new IllegalStateException("UNLOCK_DENIED");
    }

    private static String findRetry(Connection c, String accountId, MaintenanceTaskRequest request,
                                    byte[] digest) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT task_id,request_hash FROM maintenance_tasks "
                + "WHERE account_id=? AND node_id=? AND request_key=?")) {
            s.setString(1, accountId);
            s.setString(2, request.nodeId);
            s.setString(3, request.requestKey);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                MaintenanceTargets.requirePaired(c, request.nodeId);
                if (!MessageDigest.isEqual(digest, r.getBytes(2))) throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                return r.getString(1);
            }
        }
    }

    private static TargetBinding currentTarget(Connection c, MaintenanceTaskRequest request) throws SQLException {
        TargetBinding binding = findBinding(c, request);
        // Published bindings are append-only. Discover the executor first, then lock both
        // enrollment rows in the same order as publication before checking current revisions.
        if (binding == null) {
            MaintenanceTargets.requirePaired(c, request.nodeId);
            throw new IllegalStateException("TARGET_UNAVAILABLE");
        }
        if (request.nodeId.compareTo(binding.executorNodeId) <= 0) {
            MaintenanceTargets.requirePaired(c, request.nodeId);
            if (!request.nodeId.equals(binding.executorNodeId)) {
                MaintenanceTargets.requirePaired(c, binding.executorNodeId);
            }
        } else {
            MaintenanceTargets.requirePaired(c, binding.executorNodeId);
            MaintenanceTargets.requirePaired(c, request.nodeId);
        }
        try (PreparedStatement s = c.prepareStatement("SELECT "
                + "(SELECT MAX(revision) FROM node_settings WHERE node_id=?),"
                + "(SELECT MAX(revision) FROM maintenance_execution_revisions WHERE node_id=?)")) {
            s.setString(1, request.nodeId);
            s.setString(2, binding.executorNodeId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next() || r.getLong(1) != request.settingsRevision
                        || r.getLong(2) != binding.executorRevision) {
                    throw new IllegalStateException("TARGET_UNAVAILABLE");
                }
            }
        }
        return binding;
    }

    static String currentResource(Connection c, MaintenanceTaskRequest request) throws SQLException {
        return currentTarget(c, request).resourceId;
    }

    private static TargetBinding findBinding(Connection c, MaintenanceTaskRequest request) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT b.resource_id,b.executor_node_id,b.executor_revision,b.executor_target_id "
                + "FROM maintenance_target_bindings b JOIN maintenance_execution_targets e "
                + "ON e.node_id=b.executor_node_id AND e.revision=b.executor_revision "
                + "AND e.target_id=b.executor_target_id AND e.operation_id=b.operation_id AND e.resource_id=b.resource_id "
                + "WHERE b.node_id=? AND b.settings_revision=? AND b.target_id=? AND b.operation_id=? "
                + "AND (? OR e.scope_fingerprint IS NOT NULL)")) {
            s.setString(1, request.nodeId);
            s.setLong(2, request.settingsRevision);
            s.setString(3, request.targetId);
            s.setString(4, request.operation.name());
            s.setBoolean(5, !request.operation.requiresScopeFingerprint());
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new TargetBinding(r.getString(1), r.getString(2), r.getLong(3), r.getString(4)) : null;
            }
        }
    }

    private static final class TargetBinding {
        final String resourceId;
        final String executorNodeId;
        final long executorRevision;
        final String executorTargetId;

        TargetBinding(String resourceId, String executorNodeId, long executorRevision, String executorTargetId) {
            this.resourceId = resourceId;
            this.executorNodeId = executorNodeId;
            this.executorRevision = executorRevision;
            this.executorTargetId = executorTargetId;
        }
    }

    private static void requireAvailable(Connection c, String resourceId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT task_id FROM maintenance_resource_locks WHERE resource_id=?")) {
            s.setString(1, resourceId);
            try (ResultSet r = s.executeQuery()) {
                if (r.next()) throw new IllegalStateException("TARGET_BUSY");
            }
        }
    }

    private static void recordAdmission(Connection c, String accountId, MaintenanceTaskRequest request,
                                        TargetBinding binding, String taskId) throws SQLException {
        ObjectNode event = JsonNodeFactory.instance.objectNode()
                .put("taskId", taskId)
                .put("operation", request.operation.name())
                .put("targetId", request.targetId)
                .put("settingsRevision", request.settingsRevision)
                .put("executorNodeId", binding.executorNodeId)
                .put("executorRevision", binding.executorRevision)
                .put("executorTargetId", binding.executorTargetId);
        if (request.operation.usesSourcePackage()) event.set("source", request.getUpdate());
        if (request.operation.isPreviousPackageMutation()) {
            event.put("publicationTaskId", request.getUpdate().path("publicationTaskId").textValue());
        }
        String details = event.toString();
        try (PreparedStatement s = c.prepareStatement("INSERT INTO task_events "
                + "(task_id,event_sequence,event_type,details_json) VALUES (?,1,'QUEUED',?)")) {
            s.setString(1, taskId);
            s.setString(2, details);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO audit_events "
                + "(account_id,node_id,event_type,details_json) VALUES (?,?,'MAINTENANCE_TASK_QUEUED',?)")) {
            s.setString(1, accountId);
            s.setString(2, request.nodeId);
            s.setString(3, details);
            s.executeUpdate();
        }
    }

    public static final class Admission {
        private final String taskId;
        private final boolean newlyQueued;

        Admission(String taskId, boolean newlyQueued) {
            this.taskId = taskId;
            this.newlyQueued = newlyQueued;
        }

        public String getTaskId() { return taskId; }
        public boolean isNewlyQueued() { return newlyQueued; }
    }
}
