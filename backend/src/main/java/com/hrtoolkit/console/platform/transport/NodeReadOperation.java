package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;

/** The ephemeral channel cannot represent a command, mutation or caller-supplied filesystem path. */
public enum NodeReadOperation {
    HOST_ENVIRONMENT("host.environment", "host.read"),
    METRICS_CURRENT("metrics.current", "metrics.read"),
    METRICS_VIEW("metrics.view", "metrics.read"),
    LOG_SOURCES("logs.sources", "logs.read"),
    LOG_CATALOG("logs.catalog", "logs.read"),
    LOG_CHUNK("logs.chunk", "logs.read");

    public static final int MAX_LOG_BYTES = 4096;
    public static final int MAX_LOG_CATALOG_SOURCES = 64;
    private final String wireName;
    private final String feature;
    NodeReadOperation(String wireName, String feature) { this.wireName = wireName; this.feature = feature; }
    public String wireName() { return wireName; }
    public String feature() { return feature; }
    public static NodeReadOperation parse(String name) {
        for (NodeReadOperation operation : values()) if (operation.wireName.equals(name)) return operation;
        throw new IllegalArgumentException("Unsupported read operation");
    }

    public ObjectNode arguments(JsonNode value) {
        if (value == null || !value.isObject()) throw new IllegalArgumentException("Read arguments must be an object");
        if (this == METRICS_VIEW) {
            String range = value.path("range").isTextual() ? value.path("range").textValue() : null;
            if (value.size() != 1 || !("60s".equals(range) || "1h".equals(range) || "24h".equals(range)))
                throw new IllegalArgumentException("Invalid metrics range arguments");
            return JsonNodeFactory.instance.objectNode().put("range", range);
        }
        if (this == LOG_CATALOG) {
            if (value.size() == 0) return JsonNodeFactory.instance.objectNode();
            String cursor = value.path("cursor").textValue();
            if (value.size() != 1 || !canonicalUuid(cursor)) throw new IllegalArgumentException("Invalid catalog cursor");
            return JsonNodeFactory.instance.objectNode().put("cursor", cursor);
        }
        if (this != LOG_CHUNK) {
            if (value.size() != 0) throw new IllegalArgumentException("This read accepts no arguments");
            return JsonNodeFactory.instance.objectNode();
        }
        if (value.size() != 3 || !value.path("sourceId").isTextual()
                || !value.path("offset").isIntegralNumber() || !value.path("offset").canConvertToLong()
                || value.path("offset").longValue() < -1
                || !value.path("limit").isIntegralNumber() || !value.path("limit").canConvertToInt()
                || value.path("limit").intValue() < 1 || value.path("limit").intValue() > MAX_LOG_BYTES)
            throw new IllegalArgumentException("Invalid log fragment arguments");
        String id = value.path("sourceId").textValue();
        if (!canonicalUuid(id)) throw new IllegalArgumentException("Invalid log source identity");
        return JsonNodeFactory.instance.objectNode().put("sourceId", id)
                .put("offset", value.path("offset").longValue()).put("limit", value.path("limit").intValue());
    }

    private static boolean canonicalUuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }
}
