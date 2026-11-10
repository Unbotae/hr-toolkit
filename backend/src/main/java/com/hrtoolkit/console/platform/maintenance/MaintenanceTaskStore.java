package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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
        Objects.requireNonNull(request, "request");
        byte[] digest = request.digest();
        return accounts.withTaskAdmission(login, request.nodeId, request.operation.feature,
                (session, register) -> repository.withConnection(session,
                        c -> admit(c, login, request, digest, register)));
    }

    private static Admission admit(Connection c, SessionAuthorization login, MaintenanceTaskRequest request,
                                   byte[] digest, Consumer<String> register) throws SQLException {
        String accountId = login.getAccountId();
        requirePaired(c, request.nodeId);
        String existing = findRetry(c, accountId, request, digest);
        if (existing != null) return new Admission(existing, false);

        String resourceId = currentTarget(c, request);
        requireAvailable(c, resourceId);
        String taskId = UUID.randomUUID().toString();
        register.accept(taskId);
        try (PreparedStatement s = c.prepareStatement("INSERT INTO tasks "
                + "(id,node_id,account_id,feature_id,task_state) VALUES (?,?,?,?,'QUEUED')")) {
            s.setString(1, taskId);
            s.setString(2, request.nodeId);
            s.setString(3, accountId);
            s.setString(4, request.operation.feature);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_tasks "
                + "(task_id,account_id,node_id,settings_revision,target_id,operation_id,resource_id,"
                + "request_key,request_hash,login_revision) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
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
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_resource_locks "
                + "(node_id,resource_id,task_id) VALUES (?,?,?)")) {
            s.setString(1, request.nodeId);
            s.setString(2, resourceId);
            s.setString(3, taskId);
            s.executeUpdate();
        }
        recordAdmission(c, accountId, request, taskId);
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_task_outbox(task_id) VALUES (?)")) {
            s.setString(1, taskId);
            s.executeUpdate();
        }
        return new Admission(taskId, true);
    }

    private static void requirePaired(Connection c, String nodeId) throws SQLException {
        // Same row lock as enrollment revocation. Hold it through admission commit.
        try (PreparedStatement s = c.prepareStatement(
                "SELECT enrollment_state FROM node_enrollments WHERE node_id=? FOR UPDATE")) {
            s.setString(1, nodeId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next() || !"PAIRED".equals(r.getString(1))) throw new IllegalStateException("NODE_UNAVAILABLE");
            }
        }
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
                if (!MessageDigest.isEqual(digest, r.getBytes(2))) throw new IllegalStateException("IDEMPOTENCY_CONFLICT");
                return r.getString(1);
            }
        }
    }

    private static String currentTarget(Connection c, MaintenanceTaskRequest request) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT resource_id FROM maintenance_targets "
                + "WHERE node_id=? AND settings_revision=? AND target_id=? AND operation_id=? "
                + "AND settings_revision=(SELECT MAX(revision) FROM node_settings WHERE node_id=?)")) {
            s.setString(1, request.nodeId);
            s.setLong(2, request.settingsRevision);
            s.setString(3, request.targetId);
            s.setString(4, request.operation.name());
            s.setString(5, request.nodeId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) throw new IllegalStateException("TARGET_UNAVAILABLE");
                return r.getString(1);
            }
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
                                        String taskId) throws SQLException {
        String details = JsonNodeFactory.instance.objectNode()
                .put("taskId", taskId)
                .put("operation", request.operation.name())
                .put("targetId", request.targetId)
                .put("settingsRevision", request.settingsRevision)
                .toString();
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

        private Admission(String taskId, boolean newlyQueued) {
            this.taskId = taskId;
            this.newlyQueued = newlyQueued;
        }

        public String getTaskId() { return taskId; }
        public boolean isNewlyQueued() { return newlyQueued; }
    }
}
