package com.hrtoolkit.console.features.database.relations;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

public final class DatabaseRelationsQuery {
    private final String query;
    private final String direction;
    private final int depth;
    private final boolean refresh;
    private final boolean candidates;
    private final String analysis;

    private DatabaseRelationsQuery(String query, String direction, int depth, boolean refresh,
                                   boolean candidates, String analysis) {
        this.query = query;
        this.direction = direction;
        this.depth = depth;
        this.refresh = refresh;
        this.candidates = candidates;
        this.analysis = analysis;
    }

    public static DatabaseRelationsQuery parse(Map<String, List<String>> parameters) {
        String analysis = first(parameters, "analysis");
        if (analysis == null) analysis = "references";
        boolean update = "update".equals(analysis);
        if (!update && !"references".equals(analysis) && !"source".equals(analysis)) throw new IllegalArgumentException("关系分析方式无效");
        String levels = first(parameters, "depth");
        int depth;
        try {
            depth = levels == null ? (update ? 4 : 1) : Integer.parseInt(levels);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("关系层数必须为有效整数");
        }
        if (depth < 1 || depth > (update ? 6 : 3)) throw new IllegalArgumentException("关系层数超出允许范围");
        return new DatabaseRelationsQuery(first(parameters, "query"), first(parameters, "direction"), depth,
                enabled(first(parameters, "refresh"), false), enabled(first(parameters, "candidates"), true), analysis);
    }

    public Map<String, Object> inspect(DatabaseRelationsService service, BooleanSupplier authorized) {
        return service.inspect(query, direction, depth, refresh, candidates, analysis, authorized);
    }

    private static String first(Map<String, List<String>> parameters, String name) {
        List<String> values = parameters.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static boolean enabled(String value, boolean fallback) {
        if (value == null) return fallback;
        if ("true".equals(value)) return true;
        if ("false".equals(value)) return false;
        throw new IllegalArgumentException("关系查询开关参数必须是true或false");
    }
}
