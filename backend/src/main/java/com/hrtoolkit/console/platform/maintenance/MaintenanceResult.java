package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
        return relationDetail(taskId, dispatchId, Operation.RELATIONS_ANALYSIS, outcome, data, reason);
    }

    /** Applies the wire budget to a graph generated locally, before its terminal result is persisted. */
    public static MaintenanceResult relationAnalysisForTransfer(String taskId, String dispatchId, ObjectNode graph) {
        ObjectNode result = bytes(graph) <= MAX_RELATION_BYTES ? graph : fitRelationGraph(graph);
        return relationAnalysis(taskId, dispatchId, Outcome.SUCCEEDED, result, null);
    }

    public static MaintenanceResult relationDetail(String taskId, String dispatchId, Operation operation, Outcome outcome,
                                                    JsonNode data, Reason reason) {
        if (!operation.isRelationDetail()) throw new IllegalArgumentException("Expected a detailed relation operation");
        return new MaintenanceResult(taskId, dispatchId, operation, outcome, null, data, reason);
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

    public static MaintenanceResult publication(String taskId, String dispatchId, Operation operation,
                                               Outcome outcome, JsonNode previousPackage, Reason reason) {
        if (!operation.isPackagePublication()) throw new IllegalArgumentException("Expected a package publication");
        return new MaintenanceResult(taskId, dispatchId, operation, outcome, null, previousPackage, reason);
    }

    public static MaintenanceResult previousPackageDeletion(String taskId, String dispatchId, Operation operation,
                                                           Outcome outcome, Reason reason) {
        if (!operation.isPreviousPackageDeletion()) throw new IllegalArgumentException("Expected retained package deletion");
        return new MaintenanceResult(taskId, dispatchId, operation, outcome, null, null, reason);
    }

    public static MaintenanceResult previousPackageRollback(String taskId, String dispatchId, Operation operation,
                                                           Outcome outcome, JsonNode previousPackage, Reason reason) {
        if (!operation.isPreviousPackageRollback()) throw new IllegalArgumentException("Expected retained package rollback");
        return new MaintenanceResult(taskId, dispatchId, operation, outcome, null, previousPackage, reason);
    }

    static ObjectNode previousPackageData(Operation operation, JsonNode data) {
        JsonNode size = data.path("sizeBytes");
        boolean retained = data.path("retained").asBoolean();
        Operation publication = operation.isPreviousPackageRollback() ? operation.publicationForHistoryMutation() : operation;
        boolean needsSize = retained && publication.isBackendPublication();
        if (!data.isObject() || !data.path("retained").isBoolean() || data.size() != (needsSize ? 2 : 1)
                || (needsSize && (!size.isIntegralNumber() || !size.canConvertToLong()
                        || size.longValue() < 0 || size.longValue() > 9007199254740991L))) {
            throw new IllegalArgumentException("Invalid previous package evidence");
        }
        ObjectNode evidence = JsonNodeFactory.instance.objectNode().put("retained", retained);
        if (needsSize) evidence.put("sizeBytes", size.longValue());
        return evidence;
    }

    private MaintenanceResult(String taskId, String dispatchId, Operation operation, Outcome outcome, Integer tableCount,
                              JsonNode data, Reason reason) {
        this.taskId = MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        this.dispatchId = MaintenanceDispatch.canonicalUuid(dispatchId, "dispatch ID");
        this.outcome = Objects.requireNonNull(outcome, "outcome");
        boolean needsCount = outcome == Outcome.SUCCEEDED && operation == Operation.RELATIONS_OVERVIEW;
        boolean needsData = outcome == Outcome.SUCCEEDED && (operation.isBackup() || operation.isRelationDetail());
        boolean hasRetentionEvidence = operation.isPackagePublication() || operation.isPreviousPackageRollback();
        if ((needsCount ? tableCount == null || tableCount < 0 || tableCount > MAX_TABLES : tableCount != null)
                || (!needsData && data != null && !(outcome == Outcome.SUCCEEDED && hasRetentionEvidence))) {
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
        this.data = hasRetentionEvidence && data != null ? previousPackageData(operation, data)
                : !needsData ? null : operation.isRelationDetail()
                    ? relationData(operation, data) : BackupTaskPayload.success(operation, data);
    }

    static boolean matchesRelationRequest(Operation operation, JsonNode request, JsonNode data) {
        if (request == null || data == null) return false;
        if (operation == Operation.RELATIONS_SOURCE) {
            if (!request.path("name").equals(data.path("name")) || !request.path("type").equals(data.path("type"))
                    || !request.path("line").equals(data.path("line")) || !request.path("offset").equals(data.path("offset"))) {
                return false;
            }
            if (request.has("sourceVersion")) {
                return data.has("sourceVersion") && (data.path("changed").asBoolean()
                        != request.path("sourceVersion").equals(data.path("sourceVersion")));
            }
            return !data.path("changed").asBoolean() || request.path("line").asInt() != 0 || request.path("offset").asInt() != 0;
        }
        return request.path("query").equals(data.path("query")) && request.path("analysis").equals(data.path("analysis"));
    }

    static ObjectNode relationData(Operation operation, JsonNode data) {
        return operation == Operation.RELATIONS_SOURCE ? objectSourcePage(data) : relationGraph(data);
    }

    private static ObjectNode objectSourcePage(JsonNode data) {
        boolean versioned = data != null && data.has("sourceVersion");
        if (data == null || !data.isObject() || data.size() != (versioned ? 11 : 9)
                || (versioned && (!MaintenanceTargets.isScopeFingerprint(data.path("sourceVersion").textValue())
                    || !data.path("changed").isBoolean()))
                || !JdbcRelationOverview.isSourceObject(data.path("name").textValue(), data.path("type").textValue())
                || !data.path("schema").isTextual() || data.path("schema").textValue().isEmpty()
                || data.path("schema").textValue().length() > 128 || !data.path("limited").isBoolean()
                || !data.path("text").isTextual() || data.path("text").textValue().length() > JdbcRelationOverview.SOURCE_PAGE_CHARS
                || !MaintenanceTaskRequest.sourcePosition(data.path("line"), data.path("offset"))) {
            throw new IllegalArgumentException("Invalid relation source page");
        }
        JsonNode nextLine = data.path("nextLine");
        JsonNode nextOffset = data.path("nextOffset");
        if (data.path("changed").asBoolean()
                && (!data.path("text").textValue().isEmpty() || !nextLine.isNull() || !nextOffset.isNull()
                    || data.path("limited").asBoolean())) {
            throw new IllegalArgumentException("Changed source page must not contain source text or a continuation");
        }
        if (!(nextLine.isNull() && nextOffset.isNull())
                && (data.path("limited").booleanValue() || !MaintenanceTaskRequest.sourcePosition(nextLine, nextOffset)
                    || nextLine.intValue() < data.path("line").intValue()
                    || (nextLine.intValue() == data.path("line").intValue()
                        && nextOffset.intValue() <= data.path("offset").intValue()))) {
            throw new IllegalArgumentException("Invalid relation source continuation");
        }
        return boundedRelationData(data);
    }

    static ObjectNode relationGraph(JsonNode data) {
        if (data == null || !data.isObject() || data.size() != (data.has("startOperation") ? 13 : 12)
                || !data.path("schema").isTextual() || data.path("schema").textValue().isEmpty()
                || data.path("schema").textValue().length() > 128 || !("DM".equals(data.path("databaseType").textValue())
                    || "MYSQL".equals(data.path("databaseType").textValue()))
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
        return boundedRelationData(data);
    }

    private static ObjectNode fitRelationGraph(ObjectNode graph) {
        ObjectNode result = graph.objectNode();
        result.setAll(graph);
        result.put("truncated", true);
        ArrayNode nodes = result.putArray("nodes");
        ArrayNode edges = result.putArray("edges");
        ArrayNode warnings = result.putArray("warnings");
        warnings.add("关系结果达到传输上限，仅显示部分对象和关系。可缩小深度，或选择具体对象重新分析。");
        int remaining = MAX_RELATION_BYTES - bytes(result);
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        graph.path("nodes").forEach(node -> byId.put(node.path("id").asText(), node));
        String root = graph.path("rootId").textValue();
        Set<String> included = new HashSet<>();
        if (root != null) {
            JsonNode rootNode = byId.get(root);
            if (rootNode == null || itemBytes(rootNode) > remaining) {
                throw new IllegalArgumentException("Relation graph root exceeds the machine message budget or is missing");
            }
            nodes.add(rootNode);
            included.add(root);
            remaining -= itemBytes(rootNode);
        }

        // Keep the transfer warning and bounded collection context while leaving room for graph rows.
        int warningRoom = Math.min(4096, remaining / 4);
        for (JsonNode warning : graph.path("warnings")) {
            int cost = itemBytes(warning);
            if (cost > warningRoom) continue;
            warnings.add(warning);
            warningRoom -= cost;
            remaining -= cost;
        }

        List<JsonNode> byDistance = new ArrayList<>();
        graph.path("edges").forEach(byDistance::add);
        byDistance.sort(Comparator.comparingInt(edge -> edge.path("distance").asInt(Integer.MAX_VALUE)));
        for (JsonNode edge : byDistance) {
            String source = edge.path("source").asText(), target = edge.path("target").asText();
            JsonNode sourceNode = byId.get(source), targetNode = byId.get(target);
            if (sourceNode == null || targetNode == null
                    || (root != null && !included.contains(source) && !included.contains(target))) continue;
            int cost = itemBytes(edge);
            if (!included.contains(source)) cost += itemBytes(sourceNode);
            if (!source.equals(target) && !included.contains(target)) cost += itemBytes(targetNode);
            if (cost > remaining) continue;
            if (included.add(source)) nodes.add(sourceNode);
            if (included.add(target)) nodes.add(targetNode);
            edges.add(edge);
            remaining -= cost;
        }
        if (root == null || byDistance.isEmpty()) {
            for (Map.Entry<String, JsonNode> entry : byId.entrySet()) {
                if (included.contains(entry.getKey())) continue;
                int cost = itemBytes(entry.getValue());
                if (cost > remaining) continue;
                nodes.add(entry.getValue());
                remaining -= cost;
            }
        }
        return result;
    }

    private static int itemBytes(JsonNode value) {
        return bytes(value) + 1; // Reserve a comma even for the first array entry.
    }

    private static int bytes(JsonNode value) {
        return value.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private static ObjectNode boundedRelationData(JsonNode data) {
        if (bytes(data) > MAX_RELATION_BYTES) {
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
