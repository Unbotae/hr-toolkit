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
        return inspect(query, direction, 1, false, true, authorized);
    }

    public Map<String, Object> inspect(String query, String direction, int depth, boolean refresh,
                                       boolean candidates, BooleanSupplier authorized) {
        return inspect(query,direction,depth,refresh,candidates,"references",authorized);
    }

    public Map<String, Object> inspect(String query, String direction, int depth, boolean refresh,
                                       boolean candidates, String analysis, BooleanSupplier authorized) {
        if (!Arrays.asList("references","update","source").contains(analysis)) throw new IllegalArgumentException("关系分析方式无效");
        if (depth < 1 || depth > ("update".equals(analysis)?6:3)) throw new IllegalArgumentException("关系深度超出范围");
        boolean acquired = false;
        try {
            acquired = lock.tryLock(250, TimeUnit.MILLISECONDS);
            if (!acquired) throw new IllegalArgumentException("关系查询正在读取元数据，请稍后重试");
            require(authorized);
            if (closed) throw new IllegalArgumentException("数据库关系服务已关闭");
            List<Object> startedBinding = bindingKey(config.getInitialization().getDatabase());
            identifyBinding(startedBinding);
            Map<String, Object> result = inspectLocked(query, direction, depth, refresh, candidates, analysis, authorized);
            require(authorized);
            if (closed || !startedBinding.equals(bindingKey(config.getInitialization().getDatabase())))
                throw new IllegalArgumentException("数据库绑定已变化或关系服务已关闭，请重新查询");
            if (pending != null) { binding = startedBinding; cached = pending; loadedAt = System.nanoTime(); }
            result.put("bindingId", bindingId);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new IllegalArgumentException("关系查询已取消");
        } finally {
            if (acquired) {
                pending = null;
                try { identifyBinding(bindingKey(config.getInitialization().getDatabase())); }
                finally { lock.unlock(); }
            }
        }
    }
    @Override public void close() { closed = true; connector.close(); }

    public boolean matchesBinding(ToolkitConfig current) {
        return bindingKey(config.getInitialization().getDatabase())
                .equals(bindingKey(current, current.getInitialization().getDatabase()));
    }
    private static void require(BooleanSupplier authorized) {
        if (authorized == null || !authorized.getAsBoolean()) throw new IllegalArgumentException("关系查询授权已失效，请重新验证");
    }
    private final ToolkitConfig config;
    private final DatabaseTerminalRuntime runtime;
    private List<Object> binding;
    private RelationMetadata cached;
    private RelationMetadata pending;
    private long loadedAt;
    private boolean cacheHit;
    private List<Object> identifiedBinding;
    private String bindingId;

    public DatabaseRelationsService(ToolkitConfig config, DatabaseTerminalRuntime runtime) {
        this.config = Objects.requireNonNull(config); this.runtime = Objects.requireNonNull(runtime);
    }

    /** source -> target means source depends on target; upstream finds dependents. */
    public Map<String, Object> inspect(String query, String direction) { return inspect(query, direction, () -> true); }

    private Map<String, Object> inspectLocked(String query, String direction, int depth, boolean refresh,
                                               boolean candidates, String analysis, BooleanSupplier authorized) {
        String term = query == null ? "" : query.trim();
        String mode = direction == null || direction.trim().isEmpty() ? "both" : direction.trim().toLowerCase(Locale.ROOT);
        if (!Arrays.asList("both", "upstream", "downstream").contains(mode)) throw new IllegalArgumentException("依赖方向无效");
        ToolkitConfig.Database db = config.getInitialization().getDatabase();
        String type = text(db.getType()); if (type.isEmpty()) type = text(config.getInitialization().getDatabaseType());
        type = "DM".equalsIgnoreCase(type) || "DAMENG".equalsIgnoreCase(type) || type.contains("达梦")
                ? "DM" : type.toUpperCase(Locale.ROOT);
        String schema = text(db.getUsername()).trim();
        if (schema.startsWith("\"") && schema.endsWith("\"") && schema.length() > 1)
            schema = schema.substring(1, schema.length() - 1).replace("\"\"", "\"");
        else schema = schema.toUpperCase(Locale.ROOT);
        if ("source".equals(analysis)) {
            if (!"DM".equals(type) || schema.isEmpty()) throw new IllegalArgumentException("当前绑定不支持读取达梦对象源码");
            if (!term.matches("object:[0-9]{1,18}")) throw new IllegalArgumentException("源码对象编号无效");
            try (Connection connection = connector.connect(() -> runtime.connect(db, db.getUsername(), db.getPassword()))) {
                require(authorized);
                return RelationMetadata.objectSource(connection, schema, Long.parseLong(term.substring(7)));
            } catch (java.sql.SQLException e) {
                throw new IllegalArgumentException("读取对象源码失败，请检查字典权限或查询超时");
            } catch (RuntimeException e) { throw e; }
            catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IllegalArgumentException("无法连接当前绑定数据库");
            }
        }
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
        if (!"DM".equals(type)) {
            warnings.add("关系图体验版仅支持达梦数据库。"); return result;
        }
        if (schema.isEmpty()) { warnings.add("当前绑定模式不可用，请检查数据库连接配置。"); return result; }
        List<String> parts = term.length() > 512 ? Collections.<String>emptyList() : new SqlIdentifiers(term).queryParts(term);
        if (parts.isEmpty()) { warnings.add("请输入完整的对象名、字段名、表名.字段名或模式名.表名.字段名，不接受 SQL。"); return result; }
        if (parts.size() == 3 && !parts.get(0).equals(schema)) { warnings.add("仅允许查询当前绑定模式。"); return result; }
        require(authorized);
        RelationMetadata data = metadata(db, refresh, authorized);
        result.put("snapshotAt", data.snapshotAt); result.put("cached", cacheHit); result.put("coverage", data.coverage());
        for(String warning:data.warnings) if(!"update".equals(analysis)||(!warning.startsWith("源码标识符命中")&&!warning.startsWith("关系层数表示"))) warnings.add(warning);
        result.put("truncated", data.truncated);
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
        result.put("rootId", seed.id);
        if("update".equals(analysis)) ChangeImpactGraph.expand(data,all,seed,schema,depth,nodes,edges,warnings,result);
        else RelationGraph.expand(data, all, seed, schema, mode, depth, candidates, nodes, edges, warnings, result);
        return result;
    }

    private List<Object> bindingKey(ToolkitConfig.Database db) {
        return bindingKey(config, db);
    }

    private static List<Object> bindingKey(ToolkitConfig config, ToolkitConfig.Database db) {
        return Arrays.<Object>asList(db.getType(), db.getUrl(), db.getHost(), db.getPort(), db.getDatabase(),
                db.getUsername(), db.getPassword(), config.getInitialization().getDatabaseType(),
                config.getInitialization().getApplicationConfigFingerprint());
    }

    private void identifyBinding(List<Object> key) {
        if (key.equals(identifiedBinding)) return;
        identifiedBinding = key; bindingId = UUID.randomUUID().toString();
        binding = null; cached = null; pending = null; loadedAt = 0;
    }

    private RelationMetadata metadata(ToolkitConfig.Database db, boolean refresh, BooleanSupplier authorized) {
        List<Object> key = bindingKey(db);
        cacheHit = !refresh && cached != null && key.equals(binding) && System.nanoTime() - loadedAt < 60000000000L;
        if (cacheHit) return cached;
        RelationMetadata data;
        String schema = text(db.getUsername()).trim();
        if (schema.startsWith("\"") && schema.endsWith("\"") && schema.length() > 1)
            schema = schema.substring(1, schema.length() - 1).replace("\"\"", "\"");
        else schema = schema.toUpperCase(Locale.ROOT);
        try (Connection connection = connector.connect(() -> runtime.connect(db, db.getUsername(), db.getPassword()))) {
            require(authorized);
            if (closed || !key.equals(bindingKey(config.getInitialization().getDatabase())))
                throw new IllegalArgumentException("数据库绑定已变化或关系服务已关闭，请重新查询");
            data = RelationMetadata.load(connection, schema);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("数据库元数据连接失败，请检查连接配置和权限");
        }
        require(authorized);
        if (closed || !key.equals(bindingKey(config.getInitialization().getDatabase())))
            throw new IllegalArgumentException("数据库绑定已变化或关系服务已关闭，请重新查询");
        pending = data; return data;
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

    private static String text(String value) { return value == null ? "" : value; }
}
