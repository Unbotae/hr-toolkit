package com.hrtoolkit.console.features.database.relations;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Bounded dictionary analysis shared by the single-host and maintenance-node views. */
public final class RelationAnalysis {
    private RelationAnalysis() { }

    /** Uses the already scoped connection supplied by the node. */
    public static Map<String, Object> inspectDameng(Connection connection, String schema, String query,
            String direction, int depth, boolean candidates, String analysis, BooleanSupplier eligible) {
        validateDepth(analysis, depth);
        return inspect("DM", schema, query, direction(direction), depth, candidates, analysis,
                () -> RelationMetadata.load(connection, schema, eligible), () -> false);
    }

    public static Map<String, Object> inspectMysql(Connection connection, String schema, String query,
            String direction, int depth, boolean candidates, String analysis, BooleanSupplier eligible,
            MysqlRelationSource source) throws SQLException {
        validateDepth(analysis, depth);
        try {
            return inspect("MYSQL", schema, query, direction(direction), depth, candidates, analysis,
                    () -> MysqlRelationMetadata.read(connection, schema, "update".equals(analysis), eligible, source), () -> false, true);
        } catch (MysqlRelationMetadata.MetadataReadInterrupted interrupted) {
            throw (SQLException) interrupted.getCause();
        }
    }

    static Map<String, Object> inspect(String type, String schema, String query, String mode, int depth,
            boolean candidates, String analysis, Supplier<RelationMetadata> metadata, BooleanSupplier cacheHit) {
        return inspect(type, schema, query, mode, depth, candidates, analysis, metadata, cacheHit, false);
    }

    private static Map<String, Object> inspect(String type, String schema, String query, String mode, int depth,
            boolean candidates, String analysis, Supplier<RelationMetadata> metadata, BooleanSupplier cacheHit,
            boolean mysql) {
        String term = query == null ? "" : query.trim();
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> nodes = new ArrayList<Map<String, Object>>(), edges = new ArrayList<Map<String, Object>>();
        List<String> warnings = new ArrayList<String>();
        result.put("schema", schema); result.put("query", term); result.put("nodes", nodes); result.put("edges", edges);
        result.put("databaseType", type);
        result.put("analysis", analysis);
        result.put("warnings", warnings); result.put("truncated", false);
        result.put("rootId", null); result.put("snapshotAt", null); result.put("cached", false);
        Map<String, Object> emptyCoverage = new LinkedHashMap<String, Object>();
        emptyCoverage.put("objects", 0); emptyCoverage.put("columns", 0); emptyCoverage.put("sources", 0);
        emptyCoverage.put("sourceCharacters", 0L); emptyCoverage.put("sourceComplete", false); emptyCoverage.put("nativeComplete", false);
        emptyCoverage.put("unmappedSources", 0);
        result.put("coverage", emptyCoverage);
        if (term.isEmpty()) return result;
        if (!"DM".equals(type) && !mysql) {
            warnings.add("关系图体验版仅支持达梦数据库。"); return result;
        }
        if (schema.isEmpty()) { warnings.add("当前绑定模式不可用，请检查数据库连接配置。"); return result; }
        List<String> parts = mysql ? mysqlQueryParts(term) : queryParts(term);
        if (parts.isEmpty()) { warnings.add("请输入完整的对象名、字段名、表名.字段名或模式名.表名.字段名，不接受 SQL。"); return result; }
        if (parts.size() == 3 && !parts.get(0).equals(schema)) { warnings.add("仅允许查询当前绑定模式。"); return result; }
        RelationMetadata data = metadata.get();
        result.put("snapshotAt", data.snapshotAt); result.put("cached", cacheHit.getAsBoolean()); result.put("coverage", data.coverage());
        for(String warning:data.warnings) if(!"update".equals(analysis)||(!warning.startsWith("源码标识符命中")&&!warning.startsWith("关系层数表示"))) warnings.add(warning);
        result.put("truncated", data.truncated);
        Map<String, RelationMetadata.Node> all = new LinkedHashMap<String, RelationMetadata.Node>(data.objects);
        for (RelationMetadata.Node field : data.fields) all.put(field.id, field);
        List<RelationMetadata.Node> selected = select(data, parts, schema, mysql);
        if (selected.isEmpty()) { warnings.add("当前有界元数据快照中未找到匹配项；如有截断或权限提示，不能据此认定对象不存在。"); return result; }
        if (selected.size() > 1) {
            warnings.add("名称存在多个候选，暂不展开关系；请使用表名.字段名区分字段。");
            for (RelationMetadata.Node node : selected) {
                if (nodes.size() >= RelationMetadata.OBJECT_LIMIT) { result.put("truncated", true); warnings.add("候选节点达到 5000 个上限。"); break; }
                nodes.add(node.view());
            }
            return result;
        }
        RelationMetadata.Node seed = selected.get(0);
        result.put("rootId", seed.id);
        if (mysql) RelationGraph.expand(data, all, seed, schema,
                "update".equals(analysis) ? "downstream" : mode, "update".equals(analysis) ? 1 : depth,
                false, nodes, edges, warnings, result);
        else if("update".equals(analysis)) ChangeImpactGraph.expand(data,all,seed,schema,depth,nodes,edges,warnings,result);
        else RelationGraph.expand(data, all, seed, schema, mode, depth, candidates, nodes, edges, warnings, result);
        return result;
    }

    public static boolean isObjectQuery(String term) {
        return term != null && term.length() <= 512 && !term.chars().anyMatch(Character::isISOControl)
                && (!queryParts(term).isEmpty() || !mysqlQueryParts(term).isEmpty());
    }

    private static List<String> queryParts(String term) {
        return term.length() > 512 ? Collections.emptyList() : new SqlIdentifiers(term).queryParts(term);
    }

    private static final java.util.regex.Pattern MYSQL_IDENTIFIER =
            java.util.regex.Pattern.compile("(?:[\\p{L}_$][\\p{L}\\p{N}_$]*|`(?:[^`]|``)+`)");

    private static List<String> mysqlQueryParts(String term) {
        List<String> parts = new ArrayList<>();
        java.util.regex.Matcher token = MYSQL_IDENTIFIER.matcher(term);
        int position = 0;
        while (position < term.length() && parts.size() < 3) {
            token.region(position, term.length());
            if (!token.lookingAt()) return Collections.emptyList();
            String name = token.group();
            parts.add(name.startsWith("`") ? name.substring(1, name.length() - 1).replace("``", "`") : name);
            position = token.end();
            if (position == term.length()) return parts;
            if (term.charAt(position++) != '.') break;
        }
        return Collections.emptyList();
    }

    static String direction(String direction) {
        String mode = direction == null || direction.trim().isEmpty() ? "both" : direction.trim().toLowerCase(Locale.ROOT);
        if (!Arrays.asList("both", "upstream", "downstream").contains(mode)) throw new IllegalArgumentException("依赖方向无效");
        return mode;
    }

    static void validateDepth(String analysis, int depth) {
        if (!Arrays.asList("references", "update").contains(analysis)) throw new IllegalArgumentException("关系分析方式无效");
        if (depth < 1 || depth > ("update".equals(analysis) ? 6 : 3)) throw new IllegalArgumentException("关系深度超出范围");
    }

    private static boolean sameField(String field, String query, boolean mysql) {
        return mysql ? field.equalsIgnoreCase(query) : field.equals(query);
    }

    private static List<RelationMetadata.Node> select(RelationMetadata data, List<String> parts, String schema, boolean mysql) {
        List<RelationMetadata.Node> matches = new ArrayList<RelationMetadata.Node>();
        for (RelationMetadata.Node node : data.objects.values()) {
            if ((parts.size() == 1 && node.name.equals(parts.get(0)))
                    || (parts.size() == 2 && parts.get(0).equals(schema) && node.name.equals(parts.get(1)))) matches.add(node);
        }
        for (RelationMetadata.Node node : data.fields) {
            String field = node.name.substring(node.table.name.length() + 1);
            if ((parts.size() == 1 && sameField(field, parts.get(0), mysql))
                    || (parts.size() == 2 && node.table.name.equals(parts.get(0)) && sameField(field, parts.get(1), mysql))
                    || (parts.size() == 3 && node.table.name.equals(parts.get(1)) && sameField(field, parts.get(2), mysql))) matches.add(node);
        }
        return matches;
    }

}
