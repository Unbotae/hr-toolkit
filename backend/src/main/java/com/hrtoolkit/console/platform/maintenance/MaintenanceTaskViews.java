package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;

/** Browser projections for one authorized entry and its requesting account. */
public final class MaintenanceTaskViews {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Operation RELATIONS = Operation.RELATIONS_OVERVIEW;
    private static final String CURRENT_TARGETS_FROM =
            " FROM maintenance_target_bindings b "
            + "JOIN nodes a ON a.id=b.node_id AND a.deleted_at IS NULL "
            + "JOIN nodes d ON d.id=b.executor_node_id AND d.deleted_at IS NULL "
            + "JOIN node_enrollments ae ON ae.node_id=a.id AND ae.enrollment_state='PAIRED' "
            + "JOIN node_enrollments de ON de.node_id=d.id AND de.enrollment_state='PAIRED' "
            + "JOIN maintenance_execution_targets e ON e.node_id=b.executor_node_id AND e.revision=b.executor_revision "
            + "AND e.target_id=b.executor_target_id AND e.operation_id=b.operation_id AND e.resource_id=b.resource_id "
            + "WHERE b.node_id=? AND b.operation_id=? AND (? OR e.scope_fingerprint IS NOT NULL) "
            + "AND b.settings_revision=(SELECT MAX(revision) FROM node_settings WHERE node_id=b.node_id) "
            + "AND b.executor_revision=(SELECT MAX(revision) FROM maintenance_execution_revisions "
            + "WHERE node_id=b.executor_node_id)";
    private static final String CURRENT_TARGETS = "SELECT b.target_id,b.settings_revision,e.relation_engine" + CURRENT_TARGETS_FROM;
    private static final String OWN_JOB =
            "SELECT t.task_state,COALESCE(r.outcome,b.outcome,s.outcome,f.outcome,u.outcome,p.outcome,d.outcome,os.outcome,pd.outcome,px.outcome),r.table_count,"
            + "COALESCE(r.reason,b.reason,s.reason,f.reason,u.reason,p.reason,d.reason,os.reason,pd.reason,px.reason),COALESCE(b.data_json,d.data_json,os.data_json),COALESCE(v.verified_outcome,xr.verified_outcome),"
            + "COALESCE(mr.task_id,fr.task_id,ur.task_id,pr.task_id,xr.task_id),px.previous_package "
            + "FROM maintenance_tasks m "
            + "JOIN tasks t ON t.id=m.task_id AND t.node_id=m.node_id AND t.account_id=m.account_id "
            + "LEFT JOIN maintenance_task_results r ON r.task_id=m.task_id AND m.operation_id='RELATIONS_OVERVIEW' "
            + "LEFT JOIN maintenance_backup_task_results b ON b.task_id=m.task_id AND b.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_middleware_results s ON s.task_id=m.task_id AND s.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_frontend_results f ON f.task_id=m.task_id AND f.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_database_upgrade_results u ON u.task_id=m.task_id AND u.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_backend_results p ON p.task_id=m.task_id AND p.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_relation_results d ON d.task_id=m.task_id AND d.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_object_source_results os ON os.task_id=m.task_id AND os.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_previous_rollback_results px ON px.task_id=m.task_id AND px.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_previous_delete_results pd ON pd.task_id=m.task_id AND pd.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_middleware_reconciliations mr ON mr.task_id=s.task_id "
            + "LEFT JOIN maintenance_frontend_reconciliations fr ON fr.task_id=f.task_id "
            + "LEFT JOIN maintenance_database_upgrade_reconciliations ur ON ur.task_id=u.task_id "
            + "LEFT JOIN maintenance_backend_reconciliations pr ON pr.task_id=p.task_id "
            + "LEFT JOIN maintenance_previous_rollback_reconciliations xr ON xr.task_id=px.task_id "
            + "LEFT JOIN maintenance_backup_reconciliations v ON v.task_id=b.task_id "
            + "WHERE m.task_id=? AND m.node_id=? AND m.account_id=? AND m.operation_id=? AND t.feature_id=?";

    private final ToolkitDatabase database;

    public MaintenanceTaskViews(ToolkitDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    public ObjectNode currentRelationsTargets(String entryNodeId) throws SQLException {
        return currentTargets(entryNodeId, RELATIONS);
    }

    public ObjectNode currentTargets(String entryNodeId, Operation operation) throws SQLException {
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        ArrayNode targets = response.putArray("targets");
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(CURRENT_TARGETS + " ORDER BY b.target_id")) {
            s.setString(1, entryNodeId);
            s.setString(2, operation.name());
            s.setBoolean(3, operation == RELATIONS);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    ObjectNode target = targets.addObject().put("targetId", r.getString(1)).put("settingsRevision", r.getLong(2));
                    if (operation == Operation.RELATIONS_ANALYSIS && "MYSQL".equals(r.getString(3))) {
                        target.put("databaseType", "MYSQL");
                    }
                }
            }
        }
        return response;
    }

    public boolean isCurrentTarget(String entryNodeId, Operation operation, String targetId, long revision)
            throws SQLException {
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(
                CURRENT_TARGETS + " AND b.target_id=? AND b.settings_revision=?")) {
            s.setString(1, entryNodeId);
            s.setString(2, operation.name());
            s.setBoolean(3, operation == RELATIONS);
            s.setString(4, targetId);
            s.setLong(5, revision);
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    /** Resolves a registered observation binding without exposing connection details. */
    public Optional<ObservationTarget> currentObservationTarget(String entryNodeId, String targetId, long revision)
            throws SQLException {
        String sql = "SELECT b.executor_node_id,b.executor_revision,b.executor_target_id,b.resource_id,e.scope_fingerprint"
                + CURRENT_TARGETS_FROM + " AND b.target_id=? AND b.settings_revision=?";
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, entryNodeId);
            s.setString(2, Operation.SQL_OBSERVATION.name());
            s.setBoolean(3, false);
            s.setString(4, targetId);
            s.setLong(5, revision);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? Optional.of(new ObservationTarget(r)) : Optional.empty();
            }
        }
    }

    Optional<ObservationTarget> currentPreviousPackageTarget(String entry, String account, Operation operation, String taskId)
            throws SQLException {
        MaintenanceDispatch.canonicalUuid(taskId, "publication task");
        if (!operation.isPackagePublication()) throw new IllegalArgumentException("Expected publication operation");
        String sql = "SELECT b.executor_node_id,b.executor_revision,b.executor_target_id,b.resource_id,e.scope_fingerprint"
                + CURRENT_TARGETS_FROM + " AND EXISTS (SELECT 1 FROM maintenance_tasks m "
                + "JOIN tasks t ON t.id=m.task_id AND t.node_id=m.node_id AND t.account_id=m.account_id "
                + "JOIN maintenance_task_bindings h ON h.task_id=m.task_id "
                + "WHERE m.task_id=? AND m.account_id=? AND m.node_id=b.node_id AND m.target_id=b.target_id "
                + "AND t.task_state='SUCCEEDED' AND m.operation_id IN (b.operation_id,?) "
                + "AND h.executor_node_id=b.executor_node_id AND h.executor_target_id=b.executor_target_id "
                + "AND h.resource_id=b.resource_id)";
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, entry);
            s.setString(2, operation.name());
            s.setBoolean(3, false);
            s.setString(4, taskId);
            s.setString(5, account);
            s.setString(6, operation.rollbackForPublication().name());
            try (ResultSet rows = s.executeQuery()) {
                return rows.next() ? Optional.of(new ObservationTarget(rows)) : Optional.empty();
            }
        }
    }

    public static final class ObservationTarget {
        private final String nodeId;
        private final long revision;
        private final String targetId;
        private final String resourceId;
        private final String scopeFingerprint;

        private ObservationTarget(ResultSet row) throws SQLException {
            nodeId = row.getString(1);
            revision = row.getLong(2);
            targetId = row.getString(3);
            resourceId = row.getString(4);
            scopeFingerprint = row.getString(5);
        }

        public String getNodeId() { return nodeId; }
        public long getRevision() { return revision; }
        public String getTargetId() { return targetId; }
        public String getResourceId() { return resourceId; }
        public String getScopeFingerprint() { return scopeFingerprint; }
    }

    public ObjectNode findRelationsJob(String entryNodeId, String accountId, String taskId) throws SQLException {
        return findJob(entryNodeId, accountId, taskId, RELATIONS);
    }

    public void recordPackageVersion(Operation operation, String digest, long size, String name) throws SQLException {
        String sql = "MERGE INTO maintenance_package_versions "
                + "(operation_id,sha256,display_name,size_bytes,uploaded_at,recorded_at) KEY(operation_id,sha256) "
                + "VALUES (?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)";
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, operation.name());
            s.setString(2, digest);
            s.setString(3, name);
            s.setLong(4, size);
            s.executeUpdate();
        }
    }

    public ObjectNode packageVersions(Operation operation, MaintenancePackageStore packages)
            throws SQLException, java.io.IOException {
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        ArrayNode versions = response.putArray("versions");
        String sql = "SELECT sha256,display_name,size_bytes,uploaded_at FROM maintenance_package_versions "
                + "WHERE operation_id=? ORDER BY uploaded_at DESC NULLS LAST,recorded_at DESC,sha256";
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, operation.name());
            try (ResultSet rows = s.executeQuery()) {
                while (versions.size() < 30 && rows.next()) {
                    String digest = rows.getString(1);
                    long size = rows.getLong(3);
                    if (!packages.contains(digest, size)) continue;
                    ObjectNode version = versions.addObject().put("sha256", digest).put("name", rows.getString(2))
                            .put("sizeBytes", size);
                    java.time.OffsetDateTime uploadedAt = rows.getObject(4, java.time.OffsetDateTime.class);
                    if (uploadedAt == null) version.putNull("uploadedAt");
                    else version.put("uploadedAt", uploadedAt.toInstant().toString());
                }
            }
        }
        return response;
    }

    /** Only used with the stopped center's exclusive work-directory lock held. */
    public ObjectNode prunePackageSources(MaintenancePackageStore packages, int keepCopies)
            throws SQLException, IOException {
        if (keepCopies < 1) throw new IllegalArgumentException("At least one package copy must be retained");
        Set<String> keep = new HashSet<>();
        Map<String, Long> present = new LinkedHashMap<>();
        Map<Operation, Integer> retainedByType = new EnumMap<>(Operation.class);
        try (Connection c = database.openConnection();
             PreparedStatement catalogue = c.prepareStatement(
                     "SELECT operation_id,sha256,size_bytes FROM maintenance_package_versions "
                     + "ORDER BY operation_id,uploaded_at DESC NULLS LAST,recorded_at DESC,sha256");
             ResultSet rows = catalogue.executeQuery()) {
            while (rows.next()) {
                Operation kind = Operation.valueOf(rows.getString(1));
                String digest = rows.getString(2);
                long size = rows.getLong(3);
                if (!packages.contains(digest, size)) continue;
                present.putIfAbsent(digest, size);
                int retained = retainedByType.getOrDefault(kind, 0);
                if (retained < keepCopies) {
                    keep.add(digest);
                    retainedByType.put(kind, retained + 1);
                }
            }
            collectProtectedPackageSources(c, keep);
        }
        ObjectNode receipt = JsonNodeFactory.instance.objectNode().put("keepCopies", keepCopies);
        ArrayNode removedObjects = receipt.putArray("removedObjects");
        long removedBytes = 0;
        for (Map.Entry<String, Long> source : present.entrySet()) {
            if (!keep.contains(source.getKey()) && packages.removeRegisteredObject(source.getKey(), source.getValue())) {
                removedObjects.addObject().put("sha256", source.getKey()).put("sizeBytes", source.getValue());
                removedBytes += source.getValue();
            }
        }
        if (removedObjects.size() > 0) packages.syncObjects();
        return receipt.put("removed", removedObjects.size()).put("removedBytes", removedBytes);
    }

    private static void collectProtectedPackageSources(Connection c, Set<String> keep) throws SQLException {
        String sql = "SELECT m.operation_id,m.update_json FROM maintenance_tasks m JOIN tasks t ON t.id=m.task_id "
                + "WHERE m.operation_id='DATABASE_UPGRADE' OR "
                + "(m.operation_id IN ('FRONTEND_PUBLISH','WAR_PUBLISH','INTERFACE_PUBLISH') "
                + "AND (t.task_state IN ('QUEUED','DISPATCHED') OR EXISTS "
                + "(SELECT 1 FROM maintenance_resource_locks l WHERE l.task_id=m.task_id)))";
        try (PreparedStatement s = c.prepareStatement(sql); ResultSet rows = s.executeQuery()) {
            while (rows.next()) {
                Operation operation = Operation.valueOf(rows.getString(1));
                keep.add(MaintenanceTaskRequest.canonicalUpdate(operation, JSON.readTree(rows.getString(2)))
                        .path("sha256").textValue());
            }
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored maintenance source identity", invalid);
        }
        // An unfinished batch needs the same blob even between two single-target publications.
        try (PreparedStatement s = c.prepareStatement(
                "SELECT source_sha256 FROM maintenance_package_batches b WHERE NOT b.closed AND EXISTS "
                + "(SELECT 1 FROM maintenance_batch_steps s LEFT JOIN tasks t ON t.id=s.task_id "
                + "WHERE s.batch_id=b.id AND (t.task_state IS NULL OR t.task_state<>'SUCCEEDED'))");
             ResultSet rows = s.executeQuery()) {
            while (rows.next()) keep.add(rows.getString(1));
        }
    }

    /** Read the ordered steps and their task state from one database statement. */
    public ObjectNode packageBatch(String batchId, String owner, Operation kind) throws SQLException {
        String sql = "SELECT b.source_sha256,b.size_bytes,b.closed,s.step_index,s.entry_node_id,s.target_id,"
                + "s.settings_revision,s.task_id,t.task_state,"
                + "EXISTS(SELECT 1 FROM maintenance_resource_locks r WHERE r.task_id=t.id),"
                + "EXISTS(SELECT 1 FROM account_active_tasks a WHERE a.task_id=t.id),"
                + "(EXISTS(SELECT 1 FROM maintenance_frontend_reconciliations f WHERE f.task_id=t.id) OR "
                + "EXISTS(SELECT 1 FROM maintenance_backend_reconciliations p WHERE p.task_id=t.id)) "
                + "FROM maintenance_package_batches b JOIN maintenance_batch_steps s ON s.batch_id=b.id "
                + "LEFT JOIN tasks t ON t.id=s.task_id WHERE b.id=? AND b.account_id=? AND b.operation_id=? "
                + "ORDER BY s.step_index";
        try (Connection c = database.openConnection(); PreparedStatement query = c.prepareStatement(sql)) {
            query.setString(1, batchId);
            query.setString(2, owner);
            query.setString(3, kind.name());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return null;
                ObjectNode batch = JsonNodeFactory.instance.objectNode().put("batchId", batchId);
                batch.putObject("source").put("sha256", row.getString(1)).put("sizeBytes", row.getLong(2));
                ArrayNode steps = batch.putArray("steps");
                boolean closed = row.getBoolean(3);
                String state = "SUCCEEDED";
                do {
                    String status = row.getString(9);
                    ObjectNode step = steps.addObject().put("position", row.getInt(4)).put("entryNodeId", row.getString(5))
                            .put("targetId", row.getString(6)).put("settingsRevision", row.getLong(7))
                            .put("status", status == null ? "WAITING" : status);
                    String task = row.getString(8);
                    if (task != null) step.put("taskId", task);
                    if ("UNKNOWN".equals(status) && row.getBoolean(12) && !row.getBoolean(10) && !row.getBoolean(11)) {
                        step.put("reviewed", true);
                    }
                    if (!"SUCCEEDED".equals(state)) continue;
                    if (status == null) state = "READY";
                    else if ("QUEUED".equals(status) || "DISPATCHED".equals(status)) state = "RUNNING";
                    else if (!"SUCCEEDED".equals(status)) state = "PAUSED";
                    else if (row.getBoolean(10) || row.getBoolean(11)) state = "RUNNING";
                } while (row.next());
                return batch.put("status", closed ? "CLOSED" : state);
            }
        }
    }

    public ObjectNode sourceHistory(String entryNodeId, String accountId, Operation operation) throws SQLException {
        if (!operation.usesSourcePackage()) throw new IllegalArgumentException("Expected a source operation");
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        ArrayNode jobs = response.putArray("jobs");
        String sql = "SELECT m.task_id,m.target_id,m.update_json,t.task_state,t.created_at "
                + ",COALESCE(r.task_id,u.task_id,p.task_id,xr.task_id),COALESCE(fp.previous_package,bp.previous_package,rb.previous_package),"
                + "(SELECT j.task_id || ':' || COALESCE(jr.verified_outcome,jt.task_state) "
                + "FROM maintenance_tasks j JOIN tasks jt ON jt.id=j.task_id "
                + "LEFT JOIN maintenance_previous_delete_reconciliations jr ON jr.task_id=j.task_id "
                + "WHERE j.node_id=m.node_id AND j.account_id=m.account_id AND j.target_id=m.target_id "
                + "AND j.operation_id=REPLACE(REPLACE(m.operation_id,'_PREVIOUS_ROLLBACK','_PUBLISH'),'_PUBLISH','_PREVIOUS_DELETE') AND j.task_id<>m.task_id "
                + "AND CAST(j.update_json AS VARCHAR) = '{\"publicationTaskId\":\"' || m.task_id || '\"}' "
                + "ORDER BY CASE COALESCE(jr.verified_outcome,jt.task_state) WHEN 'SUCCEEDED' THEN 0 WHEN 'UNKNOWN' THEN 1 ELSE 2 END,"
                + "jt.created_at DESC,j.task_id DESC FETCH FIRST 1 ROW ONLY),m.operation_id,xr.verified_outcome "
                + "FROM maintenance_tasks m JOIN tasks t ON t.id=m.task_id AND t.node_id=m.node_id "
                + "AND t.account_id=m.account_id LEFT JOIN maintenance_frontend_reconciliations r ON r.task_id=m.task_id "
                + "LEFT JOIN maintenance_database_upgrade_reconciliations u ON u.task_id=m.task_id "
                + "LEFT JOIN maintenance_backend_reconciliations p ON p.task_id=m.task_id "
                + "LEFT JOIN maintenance_frontend_results fp ON fp.task_id=m.task_id AND fp.operation_id=m.operation_id "
                + "LEFT JOIN maintenance_backend_results bp ON bp.task_id=m.task_id AND bp.operation_id=m.operation_id "
                + "LEFT JOIN maintenance_previous_rollback_results rb ON rb.task_id=m.task_id AND rb.operation_id=m.operation_id "
                + "LEFT JOIN maintenance_previous_rollback_reconciliations xr ON xr.task_id=rb.task_id "
                + "WHERE m.node_id=? AND m.account_id=? "
                + "AND m.operation_id IN (?,?) AND t.feature_id=? "
                + "ORDER BY t.created_at DESC,m.task_id DESC FETCH FIRST 30 ROWS ONLY";
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, entryNodeId);
            s.setString(2, accountId);
            s.setString(3, operation.name());
            s.setString(4, (operation.isPackagePublication() ? operation.rollbackForPublication() : operation).name());
            s.setString(5, operation.getFeature());
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    Operation recordedOperation = Operation.valueOf(r.getString(9));
                    ObjectNode source = MaintenanceTaskRequest.canonicalUpdate(recordedOperation, JSON.readTree(r.getString(3)));
                    ObjectNode row = jobs.addObject().put("taskId", r.getString(1)).put("targetId", r.getString(2))
                            .put("status", r.getString(4))
                            .put("createdAt", r.getObject(5, java.time.OffsetDateTime.class).toInstant().toString());
                    if (recordedOperation.isPreviousPackageRollback()) {
                        row.put("publicationTaskId", source.path("publicationTaskId").textValue());
                    } else {
                        row.put("sha256", source.path("sha256").textValue());
                    }
                    if (r.getString(6) != null) row.put("reviewed", true);
                    if (r.getString(10) != null) row.put("verifiedOutcome", r.getString(10));
                    String previous = r.getString(7);
                    if (previous != null) row.set("previousPackage",
                            MaintenanceResult.previousPackageData(operation, JSON.readTree(previous)));
                    String deletion = r.getString(8);
                    if (operation.isPackagePublication() && deletion != null) {
                        int separator = deletion.indexOf(':');
                        row.putObject("previousDeletion").put("taskId", deletion.substring(0, separator))
                                .put("status", deletion.substring(separator + 1));
                    }
                    if (operation == Operation.DATABASE_UPGRADE) {
                        row.set("upgrade", source.retain("begin", "end", "dryRun"));
                    }
                    if (operation == Operation.WAR_PUBLISH && source.path("clearRedis").asBoolean()) {
                        row.put("clearRedis", true);
                    }
                }
            }
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored maintenance package identity");
        }
        return response;
    }

    public ObjectNode findJob(String entryNodeId, String accountId, String taskId, Operation operation)
            throws SQLException {
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(OWN_JOB)) {
            s.setString(1, taskId);
            s.setString(2, entryNodeId);
            s.setString(3, accountId);
            s.setString(4, operation.name());
            s.setString(5, operation.getFeature());
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                ObjectNode response = JsonNodeFactory.instance.objectNode()
                        .put("taskId", taskId).put("status", r.getString(1)).put("outcome", r.getString(2));
                if (operation == RELATIONS) {
                    int tableCount = r.getInt(3);
                    if (r.wasNull()) response.putNull("tableCount");
                    else response.put("tableCount", tableCount);
                } else if (operation.isBackup()) {
                    response.set("data", backupData(operation, r.getString(5)));
                }
                if (operation.isRelationDetail()) {
                    response.set("data", relationData(operation, r.getString(5)));
                }
                String reason = r.getString(4);
                if (reason != null) response.put("reason", reason);
                if (operation.isPreviousPackageRollback() && r.getString(8) != null) {
                    try {
                        response.set("previousPackage", MaintenanceResult.previousPackageData(operation, JSON.readTree(r.getString(8))));
                    } catch (JsonProcessingException | IllegalArgumentException invalid) {
                        throw new SQLException("Invalid stored retained package rollback result", invalid);
                    }
                }
                if (r.getString(7) != null) response.put("reviewed", true);
                String verifiedOutcome = r.getString(6);
                if (verifiedOutcome != null) response.put("verifiedOutcome", verifiedOutcome);
                return response;
            }
        }
    }

    private static ObjectNode relationData(Operation operation, String json) throws SQLException {
        if (json == null) return null;
        try {
            return MaintenanceResult.relationData(operation, JSON.readTree(json));
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored relation result");
        }
    }

    private static ObjectNode backupData(Operation operation, String json) throws SQLException {
        if (json == null) return null;
        try {
            return BackupTaskPayload.success(operation, JSON.readTree(json));
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored backup result");
        }
    }
}
