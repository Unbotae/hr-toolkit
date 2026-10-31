package com.hrtoolkit.console.features.database.relations;

import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalRuntime;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

public final class DatabaseRelationsService implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();
    private final RelationConnector connector = new RelationConnector();
    private volatile boolean closed;

    public Map<String, Object> inspect(String query, String direction, BooleanSupplier authorized) {
        boolean acquired = false;
        try {
            acquired = lock.tryLock(250, TimeUnit.MILLISECONDS);
            if (!acquired) throw new IllegalArgumentException("关系查询正在读取元数据，请稍后重试");
            require(authorized);
            if (closed) throw new IllegalArgumentException("数据库关系服务已关闭");
            Map<String, Object> result = inspectLocked(query, direction, authorized);
            require(authorized);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new IllegalArgumentException("关系查询已取消");
        } finally { if (acquired) lock.unlock(); }
    }
    @Override public void close() { closed = true; connector.close(); }
    private static void require(BooleanSupplier authorized) {
        if (authorized == null || !authorized.getAsBoolean()) throw new IllegalArgumentException("关系查询授权已失效，请重新验证");
    }
    private final ToolkitConfig config;
    private final DatabaseTerminalRuntime runtime;
    private List<Object> binding;
    private RelationMetadata cached;
    private long loadedAt;

    public DatabaseRelationsService(ToolkitConfig config, DatabaseTerminalRuntime runtime) {
        this.config = Objects.requireNonNull(config); this.runtime = Objects.requireNonNull(runtime);
    }

    /** source -> target means source depends on target; upstream finds dependents. */
    public Map<String, Object> inspect(String query, String direction) { return inspect(query, direction, () -> true); }

    private Map<String, Object> inspectLocked(String query, String direction, BooleanSupplier authorized) {
        String term = query == null ? "" : query.trim();
        String mode = direction == null || direction.trim().isEmpty() ? "both" : direction.trim().toLowerCase(Locale.ROOT);
        if (!Arrays.asList("both", "upstream", "downstream").contains(mode)) throw new IllegalArgumentException("依赖方向无效");
        ToolkitConfig.Database db = config.getInitialization().getDatabase();
        String schema = text(db.getUsername()).trim();
        if (schema.startsWith("\"") && schema.endsWith("\"") && schema.length() > 1)
            schema = schema.substring(1, schema.length() - 1).replace("\"\"", "\"");
        else schema = schema.toUpperCase(Locale.ROOT);
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> nodes = new ArrayList<Map<String, Object>>(), edges = new ArrayList<Map<String, Object>>();
        List<String> warnings = new ArrayList<String>();
        result.put("schema", schema); result.put("query", term); result.put("nodes", nodes); result.put("edges", edges);
        result.put("warnings", warnings); result.put("truncated", false);
        if (term.isEmpty()) return result;
        String type = text(db.getType()); if (type.isEmpty()) type = text(config.getInitialization().getDatabaseType());
        if (!"DM".equalsIgnoreCase(type) && !"DAMENG".equalsIgnoreCase(type) && !type.contains("达梦")) {
            warnings.add("关系图体验版仅支持达梦数据库。"); return result;
        }
        if (schema.isEmpty()) { warnings.add("当前绑定模式不可用，请检查数据库连接配置。"); return result; }
        List<String> parts = term.length() > 512 ? Collections.<String>emptyList() : new SqlIdentifiers(term).queryParts(term);
        if (parts.isEmpty()) { warnings.add("请输入完整的对象名、字段名、表名.字段名或模式名.表名.字段名，不接受 SQL。"); return result; }
        if (parts.size() == 3 && !parts.get(0).equals(schema)) { warnings.add("仅允许查询当前绑定模式。"); return result; }
        require(authorized);
        RelationMetadata data = metadata(db);
        warnings.addAll(data.warnings); result.put("truncated", data.truncated);
        Map<String, RelationMetadata.Node> all = new LinkedHashMap<String, RelationMetadata.Node>(data.objects);
        for (RelationMetadata.Node field : data.fields) all.put(field.id, field);
        List<RelationMetadata.Node> selected = select(data, parts, schema);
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
        List<Map<String, Object>> available = new ArrayList<Map<String, Object>>(data.edges);
        Set<String> nativePairs = new HashSet<String>();
        for (Map<String, Object> edge : data.edges) nativePairs.add(edge.get("source") + "|" + edge.get("target"));
        boolean field = seed.table != null;
        String identifier = field ? seed.name.substring(seed.table.name.length() + 1) : seed.name;
        if (field) warnings.add("字段源码命中仅为潜在引用；未解析别名、局部变量及同名字段，不能精确确认字段归属。");
        for (RelationMetadata.Source source : data.sources.values()) {
            if (source.owner.id.equals(seed.id) || nativePairs.contains(source.owner.id + "|" + seed.id)) continue;
            SqlIdentifiers.Token token = source.scanned.match(identifier, schema, field);
            if (token != null) available.add(RelationMetadata.edge(source.owner.id, seed.id, "POTENTIAL_REFERENCE", "ALL_SOURCE",
                    source.scanned.code(token), source.nativeLines.get(token.offset), "potential"));
        }
        RelationMetadata.Source ownSource = data.sources.get(seed.id);
        if (!seed.table() && !field && ownSource != null) {
            for (RelationMetadata.Node target : data.objects.values()) {
                if (target.id.equals(seed.id) || nativePairs.contains(seed.id + "|" + target.id)) continue;
                SqlIdentifiers.Token token = ownSource.scanned.match(target.name, schema, false);
                if (token != null) available.add(RelationMetadata.edge(seed.id, target.id, "POTENTIAL_REFERENCE", "ALL_SOURCE",
                        ownSource.scanned.code(token), ownSource.nativeLines.get(token.offset), "potential"));
            }
            Set<String> referenced = new HashSet<String>();
            for (Map<String, Object> edge : data.edges) {
                if (seed.id.equals(edge.get("source")) && "DEPENDENCY".equals(edge.get("kind"))) referenced.add((String) edge.get("target"));
            }
            int candidates = 0;
            for (RelationMetadata.Node column : data.fields) {
                if (!referenced.contains(column.table.id)) continue;
                String name = column.name.substring(column.table.name.length() + 1);
                SqlIdentifiers.Token token = ownSource.scanned.match(name, schema, true);
                if (token == null) continue;
                if (candidates++ >= 500) {
                    result.put("truncated", true); warnings.add("过程字段候选达到 500 条上限，未完整展开。"); break;
                }
                available.add(RelationMetadata.edge(seed.id, column.id, "POTENTIAL_REFERENCE", "ALL_SOURCE",
                        ownSource.scanned.code(token), ownSource.nativeLines.get(token.offset), "potential"));
            }
            if (candidates > 0) warnings.add("过程字段候选仅来自其原生依赖表或视图；未解析别名、局部变量及同名字段，不能精确确认字段归属。");
        }
        Set<String> included = new LinkedHashSet<String>(); included.add(seed.id);
        Set<Map<String, Object>> picked = new LinkedHashSet<Map<String, Object>>();
        if (!"downstream".equals(mode)) traverse(seed.id, available, included, picked, true, warnings, result);
        if (!"upstream".equals(mode)) traverse(seed.id, available, included, picked, false, warnings, result);
        for (String id : included) if (all.containsKey(id)) nodes.add(all.get(id).view());
        for (Map<String, Object> edge : picked) edges.add(new LinkedHashMap<String, Object>(edge));
        return result;
    }

    private RelationMetadata metadata(ToolkitConfig.Database db) {
        List<Object> key = Arrays.<Object>asList(db.getType(), db.getUrl(), db.getHost(), db.getPort(), db.getDatabase(),
                db.getUsername(), db.getPassword(), config.getInitialization().getApplicationConfigFingerprint());
        if (cached != null && key.equals(binding) && System.nanoTime() - loadedAt < 60000000000L) return cached;
        RelationMetadata data;
        String schema = text(db.getUsername()).trim();
        if (schema.startsWith("\"") && schema.endsWith("\"") && schema.length() > 1)
            schema = schema.substring(1, schema.length() - 1).replace("\"\"", "\"");
        else schema = schema.toUpperCase(Locale.ROOT);
        try (Connection connection = connector.connect(() -> runtime.connect(db, db.getUsername(), db.getPassword()))) {
            data = RelationMetadata.load(connection, schema);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("数据库元数据连接失败，请检查连接配置和权限");
        }
        binding = key; cached = data; loadedAt = System.nanoTime(); return data;
    }

    private List<RelationMetadata.Node> select(RelationMetadata data, List<String> parts, String schema) {
        List<RelationMetadata.Node> matches = new ArrayList<RelationMetadata.Node>();
        for (RelationMetadata.Node node : data.objects.values()) {
            if ((parts.size() == 1 && node.name.equals(parts.get(0)))
                    || (parts.size() == 2 && parts.get(0).equals(schema) && node.name.equals(parts.get(1)))) matches.add(node);
        }
        for (RelationMetadata.Node node : data.fields) {
            String field = node.name.substring(node.table.name.length() + 1);
            if ((parts.size() == 1 && field.equals(parts.get(0)))
                    || (parts.size() == 2 && node.table.name.equals(parts.get(0)) && field.equals(parts.get(1)))
                    || (parts.size() == 3 && node.table.name.equals(parts.get(1)) && field.equals(parts.get(2)))) matches.add(node);
        }
        return matches;
    }

    private void traverse(String seed, List<Map<String, Object>> edges, Set<String> included,
                          Set<Map<String, Object>> picked, boolean upstream, List<String> warnings, Map<String, Object> result) {
        Map<String, List<Map<String, Object>>> index = new HashMap<String, List<Map<String, Object>>>();
        for (Map<String, Object> edge : edges) {
            String id = (String) edge.get(upstream ? "target" : "source");
            List<Map<String, Object>> adjacent = index.get(id);
            if (adjacent == null) { adjacent = new ArrayList<Map<String, Object>>(); index.put(id, adjacent); }
            adjacent.add(edge);
        }
        Set<String> visited = new HashSet<String>();
        Deque<String> queue = new ArrayDeque<String>(); queue.add(seed);
        while (!queue.isEmpty()) {
            String current = queue.removeFirst(); if (!visited.add(current)) continue;
            List<Map<String, Object>> adjacent = index.get(current); if (adjacent == null) continue;
            for (Map<String, Object> edge : adjacent) {
                String next = (String) edge.get(upstream ? "source" : "target");
                if ((!included.contains(next) && included.size() >= RelationMetadata.OBJECT_LIMIT) || picked.size() >= RelationMetadata.ROW_LIMIT) {
                    result.put("truncated", true); if (!warnings.contains("图结果达到节点或关系数量上限，未完整展开。")) warnings.add("图结果达到节点或关系数量上限，未完整展开。"); continue;
                }
                included.add(next); picked.add(edge); if (!visited.contains(next)) queue.addLast(next);
            }
        }
    }

    private static String text(String value) { return value == null ? "" : value; }
}
