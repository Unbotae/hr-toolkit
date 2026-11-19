package com.hrtoolkit.console.platform.maintenance;

import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.identifier;

import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Publishes complete target inventories for the trusted internal provisioner.
 * The provisioner validates execution targets locally and assigns one canonical opaque ID to each
 * actual resource across all nodes and operations.
 */
public final class MaintenanceTargets {
    private static final int MAX_TARGETS = 256;
    private static final Pattern SCOPE_FINGERPRINT = Pattern.compile("[0-9a-f]{64}");

    private final ToolkitDatabase database;

    public MaintenanceTargets(ToolkitDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    public long publishExecution(String nodeId, long expectedRevision, List<ExecutionTarget> targets)
            throws SQLException {
        identifier(nodeId);
        requireExpectedRevision(expectedRevision);
        List<ExecutionTarget> declared = copyInventory(targets);
        List<ExecutionTarget> inventory = new ArrayList<>(declared);
        for (ExecutionTarget target : declared) {
            if (target.operation.isPreviousPackageMutation()) throw new IllegalArgumentException("History target is derived");
            if (target.operation.isPackagePublication()) {
                inventory.add(new ExecutionTarget(target.targetId, target.operation.deletionForPublication(),
                        target.resourceId, target.scopeFingerprint));
                inventory.add(new ExecutionTarget(target.targetId, target.operation.rollbackForPublication(),
                        target.resourceId, target.scopeFingerprint));
            }
        }
        Set<String> keys = new HashSet<>();
        Map<String, String> sharedResources = new HashMap<>();
        for (ExecutionTarget target : inventory) {
            requireUnique(keys, target.targetId, target.operation);
            String group = sharedTargetGroup(target.operation);
            if (group != null) {
                String existing = sharedResources.putIfAbsent(group + ":" + target.targetId, target.resourceId);
                if (existing != null && !existing.equals(target.resourceId)) {
                    throw new IllegalArgumentException(group + " operations must share the same resource");
                }
            }
        }
        return database.transaction(c -> {
            requirePaired(c, nodeId);
            long revision = nextRevision(c, "SELECT COALESCE(MAX(revision), 0) "
                    + "FROM maintenance_execution_revisions WHERE node_id=?", nodeId, expectedRevision);
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO maintenance_execution_revisions (node_id,revision) VALUES (?,?)")) {
                s.setString(1, nodeId);
                s.setLong(2, revision);
                s.executeUpdate();
            }
            try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_execution_targets "
                    + "(node_id,revision,target_id,operation_id,resource_id,scope_fingerprint,relation_engine) VALUES (?,?,?,?,?,?,?)")) {
                for (ExecutionTarget target : inventory) {
                    bindTarget(s, nodeId, revision, target.targetId, target.operation, target.resourceId);
                    s.setString(6, target.scopeFingerprint);
                    s.setString(7, target.relationEngine);
                    s.addBatch();
                }
                s.executeBatch();
            }
            auditPublication(c, nodeId, "MAINTENANCE_EXECUTION_INVENTORY_PUBLISHED", revision, inventory.size());
            return revision;
        });
    }

    private static String sharedTargetGroup(Operation operation) {
        if (operation.isBackup()) return "Backup";
        if (operation.isRelationDetail()) return "Relation";
        return null;
    }

    public long publishEntry(String entryNodeId, long expectedRevision, List<EntryTarget> targets)
            throws SQLException {
        identifier(entryNodeId);
        requireExpectedRevision(expectedRevision);
        List<EntryTarget> declared = copyInventory(targets);
        List<EntryTarget> inventory = new ArrayList<>(declared);
        for (EntryTarget target : declared) {
            if (target.operation.isPreviousPackageMutation()) throw new IllegalArgumentException("History target is derived");
            if (target.operation.isPackagePublication()) {
                inventory.add(new EntryTarget(target.targetId, target.operation.deletionForPublication(),
                        target.executorNodeId, target.executorRevision, target.executorTargetId));
                inventory.add(new EntryTarget(target.targetId, target.operation.rollbackForPublication(),
                        target.executorNodeId, target.executorRevision, target.executorTargetId));
            }
        }
        Set<String> keys = new HashSet<>();
        Map<String, EntryTarget> sharedScopes = new HashMap<>();
        Set<String> nodes = new TreeSet<>();
        nodes.add(entryNodeId);
        for (EntryTarget target : inventory) {
            requireUnique(keys, target.targetId, target.operation);
            String group = sharedTargetGroup(target.operation);
            if (group != null) {
                EntryTarget existing = sharedScopes.putIfAbsent(group + ":" + target.targetId, target);
                if (existing != null && (!existing.executorNodeId.equals(target.executorNodeId)
                        || existing.executorRevision != target.executorRevision
                        || !existing.executorTargetId.equals(target.executorTargetId))) {
                    throw new IllegalArgumentException(group + " operations must share the same execution target");
                }
            }
            nodes.add(target.executorNodeId);
        }
        return database.transaction(c -> {
            // Admission acquires the same enrollment rows in the same order.
            for (String nodeId : nodes) requirePaired(c, nodeId);
            long revision = nextRevision(c, "SELECT COALESCE(MAX(revision), 0) "
                    + "FROM node_settings WHERE node_id=?", entryNodeId, expectedRevision);
            try (PreparedStatement s = c.prepareStatement("INSERT INTO node_settings "
                    + "(node_id,revision,settings_json,validated_at) VALUES (?,?,'{}',CURRENT_TIMESTAMP)")) {
                s.setString(1, entryNodeId);
                s.setLong(2, revision);
                s.executeUpdate();
            }
            writeEntryTargets(c, entryNodeId, revision, inventory);
            auditPublication(c, entryNodeId, "MAINTENANCE_ENTRY_INVENTORY_PUBLISHED", revision, inventory.size());
            return revision;
        });
    }

    private static void auditPublication(Connection c, String nodeId, String event, long revision, int count) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("INSERT INTO audit_events "
                + "(node_id,event_type,details_json) VALUES (?,?,?)")) {
            s.setString(1, nodeId);
            s.setString(2, event);
            s.setString(3, "{\"revision\":" + revision + ",\"targetCount\":" + count + "}");
            s.executeUpdate();
        }
    }

    private static void writeEntryTargets(Connection c, String nodeId, long revision, List<EntryTarget> inventory)
            throws SQLException {
        try (PreparedStatement findTarget = c.prepareStatement("SELECT resource_id FROM maintenance_execution_targets "
                     + "WHERE node_id=? AND revision=? AND target_id=? AND operation_id=? "
                     + "AND revision=(SELECT MAX(revision) FROM maintenance_execution_revisions WHERE node_id=?)");
             PreparedStatement insertTarget = c.prepareStatement("INSERT INTO maintenance_targets "
                     + "(node_id,settings_revision,target_id,operation_id,resource_id) VALUES (?,?,?,?,?)");
             PreparedStatement insertBinding = c.prepareStatement("INSERT INTO maintenance_target_bindings "
                     + "(node_id,settings_revision,target_id,operation_id,resource_id,executor_node_id,"
                     + "executor_revision,executor_target_id) VALUES (?,?,?,?,?,?,?,?)")) {
            for (EntryTarget target : inventory) {
                String resourceId = currentExecutionResource(findTarget, target);
                bindTarget(insertTarget, nodeId, revision, target.targetId, target.operation, resourceId);
                insertTarget.addBatch();
                bindTarget(insertBinding, nodeId, revision, target.targetId, target.operation, resourceId);
                insertBinding.setString(6, target.executorNodeId);
                insertBinding.setLong(7, target.executorRevision);
                insertBinding.setString(8, target.executorTargetId);
                insertBinding.addBatch();
            }
            insertTarget.executeBatch();
            insertBinding.executeBatch();
        }
    }

    private static String currentExecutionResource(PreparedStatement s, EntryTarget target) throws SQLException {
        s.setString(1, target.executorNodeId);
        s.setLong(2, target.executorRevision);
        s.setString(3, target.executorTargetId);
        s.setString(4, target.operation.name());
        s.setString(5, target.executorNodeId);
        try (ResultSet r = s.executeQuery()) {
            if (!r.next()) throw new IllegalStateException("TARGET_UNAVAILABLE");
            return r.getString(1);
        }
    }

    private static void bindTarget(PreparedStatement s, String nodeId, long revision, String targetId,
                                   Operation operation, String resourceId) throws SQLException {
        s.setString(1, nodeId);
        s.setLong(2, revision);
        s.setString(3, targetId);
        s.setString(4, operation.name());
        s.setString(5, resourceId);
    }

    static void requirePaired(Connection c, String nodeId) throws SQLException {
        // Keep the enrollment row locked through commit, serializing with revocation.
        try (PreparedStatement s = c.prepareStatement(
                "SELECT enrollment_state FROM node_enrollments WHERE node_id=? FOR UPDATE")) {
            s.setString(1, nodeId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next() || !"PAIRED".equals(r.getString(1))) throw new IllegalStateException("NODE_UNAVAILABLE");
            }
        }
    }

    private static long nextRevision(Connection c, String sql, String nodeId, long expectedRevision)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, nodeId);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                long revision = r.getLong(1);
                if (revision != expectedRevision || revision == Long.MAX_VALUE) {
                    throw new IllegalStateException("REVISION_CONFLICT");
                }
                return revision + 1;
            }
        }
    }

    private static void requireExpectedRevision(long expectedRevision) {
        if (expectedRevision < 0) throw new IllegalArgumentException("Invalid expected revision");
    }

    private static <T> List<T> copyInventory(List<T> targets) {
        if (targets == null || targets.size() > MAX_TARGETS) {
            throw new IllegalArgumentException("Invalid maintenance target inventory");
        }
        List<T> inventory = new ArrayList<>(targets);
        if (inventory.size() > MAX_TARGETS || inventory.contains(null)) {
            throw new IllegalArgumentException("Invalid maintenance target inventory");
        }
        return inventory;
    }

    private static void requireUnique(Set<String> keys, String targetId, Operation operation) {
        if (!keys.add(targetId + ":" + operation.name())) {
            throw new IllegalArgumentException("Duplicate maintenance target");
        }
    }

    private static Operation requireOperation(Operation operation) {
        if (operation == null) throw new IllegalArgumentException("Missing maintenance operation");
        return operation;
    }

    public static boolean isScopeFingerprint(String value) {
        return value != null && SCOPE_FINGERPRINT.matcher(value).matches();
    }

    public static final class ExecutionTarget {
        final String targetId;
        final Operation operation;
        final String resourceId;
        private final String scopeFingerprint;
        private final String relationEngine;

        public ExecutionTarget(String targetId, Operation operation, String resourceId) {
            this(targetId, operation, resourceId, null);
        }

        public ExecutionTarget(String targetId, Operation operation, String resourceId, String scopeFingerprint) {
            this(targetId, operation, resourceId, scopeFingerprint, null);
        }

        public ExecutionTarget(String targetId, Operation operation, String resourceId, String scopeFingerprint,
                               String relationEngine) {
            this.targetId = identifier(targetId);
            this.operation = requireOperation(operation);
            this.resourceId = identifier(resourceId);
            if ((scopeFingerprint != null || operation.requiresScopeFingerprint()) && !isScopeFingerprint(scopeFingerprint)) {
                throw new IllegalArgumentException("Invalid maintenance scope fingerprint");
            }
            this.scopeFingerprint = scopeFingerprint;
            if (relationEngine != null && (operation != Operation.RELATIONS_ANALYSIS || !"MYSQL".equals(relationEngine))) {
                throw new IllegalArgumentException("Invalid relation analysis engine");
            }
            this.relationEngine = relationEngine;
        }

        public String getTargetId() { return targetId; }
        public Operation getOperation() { return operation; }
        public String getResourceId() { return resourceId; }
        public String getScopeFingerprint() { return scopeFingerprint; }
        public String getRelationEngine() { return relationEngine; }
    }

    public static final class EntryTarget {
        private final String targetId;
        private final Operation operation;
        private final String executorNodeId;
        private final long executorRevision;
        private final String executorTargetId;

        public EntryTarget(String targetId, Operation operation, String executorNodeId, long executorRevision,
                           String executorTargetId) {
            this.targetId = identifier(targetId);
            this.operation = requireOperation(operation);
            this.executorNodeId = identifier(executorNodeId);
            if (executorRevision < 1) throw new IllegalArgumentException("Invalid executor revision");
            this.executorRevision = executorRevision;
            this.executorTargetId = identifier(executorTargetId);
        }
    }
}
