package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.hrtoolkit.console.platform.transport.NodeReadOperation;
import java.util.*;
import static com.hrtoolkit.console.platform.center.NodeReadProjection.*;

/** Full metric view, projected independently of the node's serialization implementation. */
final class NodeMetricsProjection {
    static final class TooLarge extends RuntimeException { TooLarge() { super("Resource view exceeds channel limit"); } }
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;
    private NodeMetricsProjection() { }

    static JsonNode project(String nodeId, JsonNode args, JsonNode sample) {
        if (sample == null || !sample.isObject()) throw unavailable();
        if (sample.path("failed").asBoolean()) {
            if (sample.path("code").isTextual() && sample.path("code").textValue().equals("METRICS_VIEW_TOO_LARGE")) throw new TooLarge();
            throw unavailable();
        }
        try {
            String range = text(sample, "range", 3);
            if (!range.equals(args.path("range").textValue())) throw unavailable();
            long start = integer(sample, "startAt", false), end = integer(sample, "endAt", false);
            if (end < start) throw unavailable();
            ObjectNode result = JsonNodeFactory.instance.objectNode().put("nodeId", nodeId).put("range", range)
                    .put("startAt", start).put("endAt", end).put("gapThresholdMillis", integer(sample, "gapThresholdMillis", true))
                    .put("cpuCores", integer(sample, "cpuCores", true));
            ObjectNode current = (ObjectNode)NodeReadProjection.project(nodeId, NodeReadOperation.METRICS_CURRENT,
                    JsonNodeFactory.instance.objectNode(), sample.path("current"));
            current.remove("nodeId"); result.set("current", current);
            result.set("cpuSeries", points(sample, "cpuSeries", true));
            result.set("memorySeries", points(sample, "memorySeries", true));
            result.set("logSeries", points(sample, "logSeries", false));
            ArrayNode disks = result.putArray("disks"); Set<String> diskIds = new HashSet<>();
            for (JsonNode disk : array(sample, "disks")) {
                String id = text(disk, "id", 8193);
                if (!diskIds.add(id)) throw unavailable();
                long total = integer(disk, "totalBytes", true), used = integer(disk, "usedBytes", false), usable = integer(disk, "usableBytes", false);
                if (used + usable != total) throw unavailable();
                ObjectNode target = disks.addObject().put("id", id).put("device", text(disk, "device", 4096))
                        .put("mountPoint", text(disk, "mountPoint", 4096)).put("totalBytes", total).put("usedBytes", used).put("usableBytes", usable);
                percent(disk, target, "usedPercent");
                if (target.path("usedPercent").isNull()) throw unavailable();
            }
            if (sample.hasNonNull("selectedDiskId")) {
                String selected = text(sample, "selectedDiskId", 8193);
                if (!diskIds.contains(selected)) throw unavailable(); result.put("selectedDiskId", selected);
            } else result.putNull("selectedDiskId");
            safeError(sample, result, "diskError"); safeError(sample, result, "historyError");
            if (!sample.path("logUsage").isObject()) throw unavailable();
            JsonNode usage = sample.get("logUsage"); ObjectNode logUsage = result.putObject("logUsage");
            for (String field : new String[]{"bytes", "sampledAt"}) {
                Long value = nullableInteger(usage, field);
                logUsage.set(field, value == null ? NullNode.instance : LongNode.valueOf(value));
            }
            safeError(usage, logUsage, "error");
            return result;
        } catch (IllegalArgumentException malformed) { throw unavailable(); }
    }
    private static JsonNode array(JsonNode source, String field) {
        JsonNode value = source.path(field);
        if (!value.isArray() || value.size() > 512) throw unavailable();
        return value;
    }
    private static ArrayNode points(JsonNode source, String field, boolean percentage) {
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        for (JsonNode point : array(source, field)) {
            JsonNode value = point.path("value");
            if (!value.isNumber() || !Double.isFinite(value.doubleValue()) || value.doubleValue() < 0
                    || value.doubleValue() > (percentage ? 100 : MAX_SAFE_INTEGER)
                    || !percentage && value.doubleValue() != Math.rint(value.doubleValue())) throw unavailable();
            ObjectNode target = result.addObject().put("timestamp", integer(point, "timestamp", false));
            target.set("value", value.deepCopy());
        }
        return result;
    }
}
