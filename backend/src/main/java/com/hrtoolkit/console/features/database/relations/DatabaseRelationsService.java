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
        RelationAnalysis.validateDepth(analysis, depth);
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
        String mode = RelationAnalysis.direction(direction);
        ToolkitConfig.Database db = config.getInitialization().getDatabase();
        String type = text(db.getType()); if (type.isEmpty()) type = text(config.getInitialization().getDatabaseType());
        type = "DM".equalsIgnoreCase(type) || "DAMENG".equalsIgnoreCase(type) || type.contains("达梦")
                ? "DM" : type.toUpperCase(Locale.ROOT);
        String schema = text(db.getUsername()).trim();
        if (schema.startsWith("\"") && schema.endsWith("\"") && schema.length() > 1)
            schema = schema.substring(1, schema.length() - 1).replace("\"\"", "\"");
        else schema = schema.toUpperCase(Locale.ROOT);
        return RelationAnalysis.inspect(type, schema, query, mode, depth, candidates, analysis,
                () -> {
                    require(authorized);
                    return metadata(db, refresh, authorized);
                }, () -> cacheHit);
    }

    private List<Object> bindingKey(ToolkitConfig.Database db) {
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
            data = RelationMetadata.load(connection, schema, authorized);
        } catch (RelationMetadata.AuthorizationExpired e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("数据库元数据连接失败，请检查连接配置和权限");
        }
        require(authorized);
        if (closed || !key.equals(bindingKey(config.getInitialization().getDatabase())))
            throw new IllegalArgumentException("数据库绑定已变化或关系服务已关闭，请重新查询");
        pending = data; return data;
    }

    private static String text(String value) { return value == null ? "" : value; }
}
