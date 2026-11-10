package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.hrtoolkit.console.platform.transport.NodeReadOperation;
import com.hrtoolkit.console.platform.transport.ScopedLogCatalogSourceContract;
import java.util.*;

/** Public, bounded read results. Machine credentials and arbitrary error fields never reach the browser. */
final class NodeReadProjection {
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;
    private NodeReadProjection() { }
    static JsonNode project(String nodeId, NodeReadOperation operation, JsonNode args, JsonNode sample) {
        if (operation == NodeReadOperation.METRICS_VIEW) return NodeMetricsProjection.project(nodeId, args, sample);
        if (operation == NodeReadOperation.LOG_CATALOG && sample != null && sample.path("failed").isBoolean()
                && sample.path("failed").booleanValue() && "LOG_CATALOG_CURSOR_EXPIRED".equals(sample.path("code").textValue()))
            throw new CatalogCursorExpired();
        if (sample != null && sample.path("failed").isBoolean() && sample.path("failed").booleanValue()) {
            String code = sample.path("code").textValue();
            if (operation == NodeReadOperation.LOG_HISTORY && "LOG_HISTORY_CHANGED".equals(code))
                throw new HistoryChanged();
            if (operation == NodeReadOperation.LOG_CHUNK && "LOG_SOURCE_CHANGED".equals(code))
                throw new LogSourceChanged();
            if (operation == NodeReadOperation.LOG_REOPEN && "LOG_SOURCE_PENDING".equals(code))
                throw new LogSourcePending();
        }
        if (sample == null || !sample.isObject() || sample.path("failed").asBoolean()) throw unavailable();
        ObjectNode result = JsonNodeFactory.instance.objectNode().put("nodeId", nodeId);
        try {
            switch (operation) {
                case METRICS_CURRENT:
                    result.put("timestamp", integer(sample, "timestamp", false));
                    percent(sample, result, "cpuPercent"); percent(sample, result, "memoryPercent");
                    Long used = nullableInteger(sample, "memoryUsedBytes"), total = nullableInteger(sample, "memoryTotalBytes");
                    if (total != null && (total == 0 || used != null && used > total)) throw unavailable();
                    result.set("memoryUsedBytes", used == null ? NullNode.instance : LongNode.valueOf(used));
                    result.set("memoryTotalBytes", total == null ? NullNode.instance : LongNode.valueOf(total));
                    safeError(sample, result, "cpuError"); safeError(sample, result, "memoryError");
                    break;
                case LOG_SOURCES:
                case LOG_CATALOG:
                    boolean truncated = bool(sample, "truncated");
                    boolean paged = operation == NodeReadOperation.LOG_CATALOG;
                    int limitSources = paged ? NodeReadOperation.MAX_LOG_CATALOG_SOURCES : 256;
                    if (!sample.path("roots").isArray() || sample.path("roots").size() > 8
                            || !sample.path("sources").isArray() || sample.path("sources").size() > limitSources) throw unavailable();
                    ArrayNode roots = result.putArray("roots"), sources = result.putArray("sources");
                    Set<String> rootIds = new HashSet<>(), sourceIds = new HashSet<>();
                    for (JsonNode root : sample.path("roots")) {
                        String id = text(root, "id", 40);
                        if (!id.matches("[A-Za-z0-9_-]{1,40}") || !rootIds.add(id)) throw unavailable();
                        boolean available = bool(root, "available");
                        ObjectNode target = roots.addObject().put("id", id).put("available", available);
                        if (!available) target.put("message", "日志目录不可用，请检查节点本机配置及读取能力");
                    }
                    for (JsonNode source : sample.path("sources")) {
                        String id = uuid(source, "id"), root = text(source, "rootId", 40), name = text(source, "name", 4096);
                        if (!sourceIds.add(id) || !rootIds.contains(root) || name.startsWith("/")) throw unavailable();
                        if (paged && !ScopedLogCatalogSourceContract.validDisplayName(name)) throw unavailable();
                        for (String part : name.split("/", -1)) if (part.equals(".") || part.equals("..") || part.isEmpty()) throw unavailable();
                        sources.addObject().put("id", id).put("rootId", root).put("name", name)
                                .put("size", integer(source, "size", false)).put("modifiedAt", integer(source, "modifiedAt", false));
                    }
                    result.put("truncated", truncated);
                    if (paged) {
                        if (sample.path("nextCursor").isNull()) result.putNull("nextCursor");
                        else {
                            String cursor = uuid(sample, "nextCursor");
                            if (cursor.equals(args.path("cursor").textValue())) throw unavailable();
                            result.put("nextCursor", cursor);
                        }
                    }
                    break;
                case LOG_HISTORY:
                    return history(result, args, sample);
                case LOG_REOPEN:
                    String previous = uuid(sample, "previousSourceId");
                    JsonNode replacement = sample.path("source");
                    String replacementId = uuid(replacement, "id");
                    String rootId = text(replacement, "rootId", 40);
                    String name = text(replacement, "name", 4096);
                    if (!previous.equals(args.path("sourceId").textValue()) || previous.equals(replacementId)
                            || !rootId.matches("[A-Za-z0-9_-]{1,40}")
                            || !ScopedLogCatalogSourceContract.validDisplayName(name)) throw unavailable();
                    result.put("previousSourceId", previous).putObject("source").put("id", replacementId)
                            .put("rootId", rootId).put("name", name).put("size", integer(replacement, "size", false))
                            .put("modifiedAt", integer(replacement, "modifiedAt", false));
                    break;
                case LOG_CHUNK:
                    String sourceId = uuid(sample, "sourceId");
                    if (!sourceId.equals(args.path("sourceId").textValue())) throw unavailable();
                    long start = integer(sample, "startOffset", false), next = integer(sample, "nextOffset", false), size = integer(sample, "size", false);
                    boolean eof = bool(sample, "eof"), reset = bool(sample, "truncated");
                    JsonNode encoded = sample.get("dataBase64");
                    if (encoded == null || !encoded.isTextual() || encoded.textValue().length() > 5464) throw unavailable();
                    byte[] bytes = Base64.getDecoder().decode(encoded.textValue());
                    long requested = args.path("offset").longValue(); int limit = args.path("limit").intValue();
                    long expectedStart = requested == -1 ? Math.max(0, size - limit) : requested > size ? 0 : requested;
                    if (bytes.length > limit || bytes.length > NodeReadOperation.MAX_LOG_BYTES || start != expectedStart
                            || next < start || next - start != bytes.length || next > size || eof != (next >= size)
                            || reset != (requested > size) || !Base64.getEncoder().encodeToString(bytes).equals(encoded.textValue())) throw unavailable();
                    result.put("sourceId", sourceId).put("startOffset", start).put("nextOffset", next).put("size", size)
                            .put("eof", eof).put("truncated", reset).put("dataBase64", encoded.textValue()); break;
                default: throw unavailable();
            }
            return result;
        } catch (IllegalArgumentException malformed) { throw unavailable(); }
    }

    private static ObjectNode history(ObjectNode result, JsonNode args, JsonNode sample) {
        String sourceId = uuid(sample, "sourceId");
        String version = sample.path("version").textValue(), expectedVersion = args.path("version").textValue();
        if (!sourceId.equals(args.path("sourceId").textValue()) || !NodeReadOperation.validLogVersion(version)
                || expectedVersion != null && !expectedVersion.equals(version)) throw unavailable();
        long start = integer(sample, "startOffset", false);
        long next = integer(sample, "nextOffset", false);
        long size = integer(sample, "size", false);
        boolean eof = bool(sample, "eof");
        int limit = args.path("limit").intValue();
        String encoded = sample.path("dataBase64").textValue();
        if (start != args.path("offset").longValue() || start > size || next < start || next > size
                || next - start != Math.min(size - start, limit) || eof != (next == size)
                || encoded == null || encoded.length() > ((limit + 2) / 3) * 4) throw unavailable();
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length != next - start || !Base64.getEncoder().encodeToString(bytes).equals(encoded)) throw unavailable();
        return result.put("sourceId", sourceId).put("version", version).put("startOffset", start).put("nextOffset", next)
                .put("size", size).put("eof", eof).put("dataBase64", encoded);
    }

    static void percent(JsonNode source, ObjectNode target, String field) {
        JsonNode value = source.get(field);
        if (value == null || value.isNull()) { target.putNull(field); return; }
        if (!value.isNumber() || !Double.isFinite(value.doubleValue()) || value.doubleValue() < 0 || value.doubleValue() > 100) throw unavailable();
        target.set(field, value.deepCopy());
    }
    static void safeError(JsonNode source, ObjectNode target, String field) {
        JsonNode error = source.get(field);
        if (error == null || error.isNull()) target.putNull(field);
        else if (error.isTextual()) target.put(field, "节点未能读取此项信息");
        else throw unavailable();
    }
    static Long nullableInteger(JsonNode source, String field) {
        return !source.hasNonNull(field) ? null : integer(source, field, false);
    }
    static long integer(JsonNode source, String field, boolean positive) {
        JsonNode value = source.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < (positive ? 1 : 0)
                || value.longValue() > MAX_SAFE_INTEGER) throw unavailable();
        return value.longValue();
    }
    private static boolean bool(JsonNode source, String field) { if (!source.path(field).isBoolean()) throw unavailable(); return source.get(field).booleanValue(); }
    static String text(JsonNode source, String field, int limit) {
        JsonNode value = source.path(field);
        if (!value.isTextual() || value.textValue().isEmpty() || value.textValue().length() > limit) throw unavailable();
        return value.textValue();
    }
    private static String uuid(JsonNode source, String field) {
        String value = text(source, field, 36);
        if (!UUID.fromString(value).toString().equals(value)) throw unavailable(); return value;
    }
    static CenterHostProbes.Unavailable unavailable() { return new CenterHostProbes.Unavailable("节点采集结果格式无效或读取不可用"); }
    static final class CatalogCursorExpired extends RuntimeException { }
    static final class HistoryChanged extends RuntimeException { }
    static final class LogSourceChanged extends RuntimeException { }
    static final class LogSourcePending extends RuntimeException { }
}
