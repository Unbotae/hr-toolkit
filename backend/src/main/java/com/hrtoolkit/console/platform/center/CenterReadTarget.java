package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.transport.NodeReadOperation;
import io.netty.handler.codec.http.QueryStringDecoder;
import java.net.URI;
import java.util.*;
import java.util.regex.*;

/** Browser read routes select an operation, never a remote command or a filesystem path. */
final class CenterReadTarget {
    private static final Pattern PATH = Pattern.compile("/api/nodes/([A-Za-z0-9_-]{1,128})/(host-environment|metrics|metrics/current|logs/sources|logs/catalog|logs/[A-Za-z0-9_-]{1,128}/(?:chunk|history|reopen))");
    final String nodeId;
    final NodeReadOperation operation;
    final JsonNode arguments;
    private CenterReadTarget(String node, NodeReadOperation operation, JsonNode arguments) {
        this.nodeId = node; this.operation = operation; this.arguments = arguments;
    }
    static boolean matches(String path) { return PATH.matcher(path).matches(); }
    static CenterReadTarget parse(String path, String uri) {
        try {
            Matcher match = PATH.matcher(path);
            if (!match.matches()) throw new IllegalArgumentException();
            String suffix = match.group(2);
            NodeReadOperation operation = suffix.equals("host-environment") ? NodeReadOperation.HOST_ENVIRONMENT
                    : suffix.equals("metrics") ? NodeReadOperation.METRICS_VIEW
                    : suffix.equals("metrics/current") ? NodeReadOperation.METRICS_CURRENT
                    : suffix.equals("logs/sources") ? NodeReadOperation.LOG_SOURCES
                    : suffix.equals("logs/catalog") ? NodeReadOperation.LOG_CATALOG
                    : suffix.endsWith("/history") ? NodeReadOperation.LOG_HISTORY
                    : suffix.endsWith("/reopen") ? NodeReadOperation.LOG_REOPEN : NodeReadOperation.LOG_CHUNK;
            boolean history = operation == NodeReadOperation.LOG_HISTORY;
            String rawQuery = new URI(uri).getRawQuery();
            if (rawQuery != null && ((operation != NodeReadOperation.LOG_CHUNK && operation != NodeReadOperation.METRICS_VIEW
                    && operation != NodeReadOperation.LOG_CATALOG && !history) || rawQuery.length() > 512))
                throw new IllegalArgumentException();
            ObjectNode args = JsonNodeFactory.instance.objectNode();
            if (operation == NodeReadOperation.METRICS_VIEW) {
                Map<String, List<String>> query = new QueryStringDecoder(uri).parameters();
                for (Map.Entry<String,List<String>> entry : query.entrySet())
                    if (!entry.getKey().equals("range") || entry.getValue().size() != 1) throw new IllegalArgumentException();
                args.put("range", query.containsKey("range") ? query.get("range").get(0) : "60s");
            }
            if (operation == NodeReadOperation.LOG_CHUNK || history) {
                Map<String, List<String>> query = new QueryStringDecoder(uri).parameters();
                for (Map.Entry<String,List<String>> entry : query.entrySet())
                    if (!(entry.getKey().equals("offset") || entry.getKey().equals("limit")
                            || history && entry.getKey().equals("version")) || entry.getValue().size() != 1)
                        throw new IllegalArgumentException();
                long offset = number(query, "offset", history ? 0 : -1);
                long limit = number(query, "limit", history ? NodeReadOperation.MAX_LOG_HISTORY_BYTES : NodeReadOperation.MAX_LOG_BYTES);
                args.put("sourceId", suffix.split("/")[1]).put("offset", offset).put("limit", limit);
                if (history && query.containsKey("version")) args.put("version", query.get("version").get(0));
            }
            if (operation == NodeReadOperation.LOG_REOPEN) args.put("sourceId", suffix.split("/")[1]);
            if (operation == NodeReadOperation.LOG_CATALOG) {
                Map<String, List<String>> query = new QueryStringDecoder(uri).parameters();
                for (Map.Entry<String, List<String>> entry : query.entrySet()) {
                    if (!entry.getKey().equals("cursor") || entry.getValue().size() != 1) throw new IllegalArgumentException();
                    args.put("cursor", entry.getValue().get(0));
                }
            }
            return new CenterReadTarget(match.group(1), operation, operation.arguments(args));
        } catch (Exception invalid) {
            throw CenterRoutes.failure(400, "INVALID_PROBE_INPUT", "读取参数无效，不接受路径或服务器覆盖参数");
        }
    }
    private static long number(Map<String,List<String>> query, String key, long fallback) {
        if (!query.containsKey(key)) return fallback;
        String value = query.get(key).get(0);
        if (!value.matches("-?[0-9]{1,19}")) throw new IllegalArgumentException();
        return Long.parseLong(value);
    }
}
