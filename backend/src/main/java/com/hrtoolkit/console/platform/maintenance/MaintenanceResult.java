package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Bounded terminal evidence for a typed maintenance operation. */
public final class MaintenanceResult {
    public static final int MAX_TABLES = 50000;
    // Leave space for the authenticated message envelope under the 64 KiB machine limit.
    private static final int MAX_RELATION_BYTES = 48 * 1024;

    public enum Outcome { SUCCEEDED, FAILED_SAFE, UNKNOWN }
    public enum Reason { SCOPE_MISMATCH, REVISION_CONFLICT, INVALID_ZONE, ARTIFACT_UNAVAILABLE, ARTIFACT_BUSY }

    private final String taskId;
    private final String dispatchId;
    private final Outcome outcome;
    private final Integer tableCount;
    private final Reason reason;
    private final Operation operation;
    private final ObjectNode data;

    public MaintenanceResult(String taskId, String dispatchId, Outcome outcome, Integer tableCount) {
        this(taskId, dispatchId, outcome, tableCount, null);
    }

    public MaintenanceResult(String taskId, String dispatchId, Outcome outcome, Integer tableCount, Reason reason) {
        this(taskId, dispatchId, Operation.RELATIONS_OVERVIEW, outcome, tableCount, null, reason);
    }

    public static MaintenanceResult backup(String taskId, String dispatchId, Operation operation, Outcome outcome,
                                           JsonNode data, Reason reason) {
        if (operation == null || !operation.isBackup()) throw new IllegalArgumentException("Expected a backup operation");
        return new MaintenanceResult(taskId, dispatchId, operation, outcome, null, data, reason);
    }

    public static MaintenanceResult relationAnalysis(String taskId, String dispatchId, Outcome outcome,
                                                     JsonNode data, Reason reason) {
        return new MaintenanceResult(taskId, dispatchId, Operation.RELATIONS_ANALYSIS, outcome, null, data, reason);
    }

    public static MaintenanceResult middleware(String taskId, String dispatchId, Operation operation, Outcome outcome,
                                                Reason reason) {
        if (operation == null || !operation.isMiddleware()) {
            throw new IllegalArgumentException("Expected a middleware operation");
        }
        return new MaintenanceResult(taskId, dispatchId, operation, outcome, null, null, reason);
    }

    public static MaintenanceResult frontend(String taskId, String dispatchId, Outcome outcome, Reason reason) {
        return new MaintenanceResult(taskId, dispatchId, Operation.FRONTEND_PUBLISH, outcome, null, null, reason);
    }

    public static MaintenanceResult databaseUpgrade(String taskId, String dispatchId, Outcome outcome, Reason reason) {
        return new MaintenanceResult(taskId, dispatchId, Operation.DATABASE_UPGRADE, outcome, null, null, reason);
    }

    public static MaintenanceResult backendPublication(String taskId, String dispatchId, Operation operation,
                                                       Outcome outcome, Reason reason) {
        if (operation == null || !operation.isBackendPublication()) {
            throw new IllegalArgumentException("Expected a backend publication operation");
        }
        return new MaintenanceResult(taskId, dispatchId, operation, outcome, null, null, reason);
    }

    private MaintenanceResult(String taskId, String dispatchId, Operation operation, Outcome outcome, Integer tableCount,
                              JsonNode data, Reason reason) {
        this.taskId = MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        this.dispatchId = MaintenanceDispatch.canonicalUuid(dispatchId, "dispatch ID");
        this.outcome = Objects.requireNonNull(outcome, "outcome");
        boolean needsCount = outcome == Outcome.SUCCEEDED && operation == Operation.RELATIONS_OVERVIEW;
        boolean needsData = outcome == Outcome.SUCCEEDED && (operation.isBackup() || operation == Operation.RELATIONS_ANALYSIS);
        if ((needsCount ? tableCount == null || tableCount < 0 || tableCount > MAX_TABLES : tableCount != null)
                || (!needsData && data != null)) {
            throw new IllegalArgumentException("Invalid maintenance result payload");
        }
        boolean planReason = reason == Reason.REVISION_CONFLICT || reason == Reason.INVALID_ZONE;
        boolean artifactReason = reason == Reason.ARTIFACT_UNAVAILABLE || reason == Reason.ARTIFACT_BUSY;
        if ((reason != null && outcome != Outcome.FAILED_SAFE)
                || (planReason && operation != Operation.BACKUP_PLAN_UPDATE)
                || (artifactReason && operation != Operation.BACKUP_ARTIFACT_DELETE)) {
            throw new IllegalArgumentException("Invalid maintenance result reason");
        }
        this.tableCount = tableCount;
        this.reason = reason;
        this.operation = operation;
        this.data = !needsData ? null : operation == Operation.RELATIONS_ANALYSIS
                ? relationGraph(data) : BackupTaskPayload.success(operation, data);
    }

    static boolean matchesRelationQuery(JsonNode request, JsonNode graph) {
        return request != null && graph != null && request.path("query").equals(graph.path("query"))
                && request.path("analysis").equals(graph.path("analysis"));
    }

    private static ObjectNode relationGraph(JsonNode data) {
        if (data == null || !data.isObject() || data.size() != (data.has("startOperation") ? 13 : 12)
                || !data.path("schema").isTextual() || data.path("schema").textValue().isEmpty()
                || data.path("schema").textValue().length() > 128 || !"DM".equals(data.path("databaseType").textValue())
                || !com.hrtoolkit.console.features.database.relations.RelationAnalysis.isObjectQuery(data.path("query").textValue())
                || !("update".equals(data.path("analysis").textValue()) || "references".equals(data.path("analysis").textValue()))
                || !data.path("truncated").isBoolean() || !data.path("cached").isBoolean()
                || !(data.path("snapshotAt").isTextual() || data.path("snapshotAt").isNull())
                || !(data.path("rootId").isTextual() || data.path("rootId").isNull())
                || !data.path("coverage").isObject() || !data.path("nodes").isArray()
                || !data.path("edges").isArray() || !data.path("warnings").isArray()
                || (data.has("startOperation") && !("UPDATE".equals(data.path("startOperation").textValue())
                    || "CALL".equals(data.path("startOperation").textValue())))) {
            throw new IllegalArgumentException("Invalid relation analysis result");
        }
        if (data.toString().getBytes(StandardCharsets.UTF_8).length > MAX_RELATION_BYTES) {
            throw new IllegalArgumentException("Relation analysis result exceeds the machine message budget");
        }
        return ((ObjectNode) data).deepCopy();
    }

    public String getTaskId() { return taskId; }
    public String getDispatchId() { return dispatchId; }
    public Outcome getOutcome() { return outcome; }
    public Integer getTableCount() { return tableCount; }
    public Reason getReason() { return reason; }
    public Operation getOperation() { return operation; }
    public ObjectNode getData() { return data == null ? null : data.deepCopy(); }

    @Override public boolean equals(Object other) {
        if (!(other instanceof MaintenanceResult)) return false;
        MaintenanceResult result = (MaintenanceResult) other;
        return taskId.equals(result.taskId) && dispatchId.equals(result.dispatchId) && outcome == result.outcome
                && operation == result.operation && Objects.equals(tableCount, result.tableCount)
                && reason == result.reason && Objects.equals(data, result.data);
    }

    @Override public int hashCode() {
        return Objects.hash(taskId, dispatchId, operation, outcome, tableCount, reason, data);
    }
}
