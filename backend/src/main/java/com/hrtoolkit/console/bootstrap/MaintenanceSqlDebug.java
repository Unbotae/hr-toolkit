package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.database.debug.SqlDebugService;
import com.hrtoolkit.console.features.database.debug.SqlDebugActionHistory;
import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalRuntime;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

final class MaintenanceSqlDebug implements AutoCloseable {
    private final YamlConfigStore store;
    private final DatabaseTerminalRuntime runtime;
    private final ExecutionRecordService records;
    private final Map<String, Long> revoked = new ConcurrentHashMap<>();
    private SqlDebugService observer;
    private List<Object> binding;
    private volatile boolean closed;

    MaintenanceSqlDebug(YamlConfigStore store, DatabaseTerminalRuntime runtime, ExecutionRecordService records) {
        this.store = store;
        this.runtime = runtime;
        this.records = records;
    }

    Map<String, Object> observe(String owner, String operator, String action, String query) throws IOException {
        ToolkitConfig config = verifiedConfiguration();
        String database = config.getInitialization().getDatabase().getDatabase();
        boolean mutation = !"view".equals(action);
        SqlDebugService service = observer(config);
        Map<String, Object> result;
        try {
            result = mutation ? service.view(owner, action, query) : service.latest(owner, query);
            if (!authorized(owner) || !matchesBinding(service, verifiedConfiguration())) {
                throw new IllegalArgumentException("数据库绑定或观察授权已变化，请重新开始观察");
            }
        } catch (IllegalArgumentException failure) {
            if (mutation) record(service, owner, database, operator, action, "FAILED", failure.getMessage());
            throw failure;
        }
        if (mutation) record(service, owner, database, operator, action,
                Boolean.TRUE.equals(result.get("failed")) ? "FAILED" : "SUCCEEDED", String.valueOf(result.get("message")));
        return result;
    }

    private void record(SqlDebugService service, String owner, String database, String operator,
                        String action, String outcome, String message) {
        try {
            SqlDebugActionHistory.record(records, database, operator, action, outcome, message);
        } catch (IllegalStateException unavailable) {
            if ("start".equals(action) && "SUCCEEDED".equals(outcome)) service.discard(owner);
            throw new IllegalArgumentException("SQL 调试执行记录保存失败");
        }
    }

    private synchronized SqlDebugService observer(ToolkitConfig config) {
        if (closed) throw new IllegalArgumentException("观察服务已关闭");
        List<Object> key = bindingOf(config);
        if (observer == null || !key.equals(binding)) {
            if (observer != null) observer.close();
            SqlDebugService next = new SqlDebugService(config, runtime);
            next.setAvailability(() -> {
                try { return matchesBinding(next, verifiedConfiguration()); }
                catch (IOException | IllegalArgumentException invalid) { return false; }
            });
            next.setCaptureAuthorization(this::authorized);
            next.enablePublishedSnapshots();
            observer = next;
            binding = key;
        }
        return observer;
    }

    private synchronized boolean matchesBinding(SqlDebugService service, ToolkitConfig current) {
        return !closed && service == observer && binding.equals(bindingOf(current));
    }

    private boolean authorized(String owner) {
        return !closed && !revoked.containsKey(owner);
    }

    synchronized void discard(String owner) {
        long now = System.nanoTime();
        // A revocation can arrive on the owner pipe ahead of an already admitted HTTP request.
        revoked.values().removeIf(at -> now - at > TimeUnit.MINUTES.toNanos(1));
        revoked.put(owner, now);
        if (observer != null) observer.discard(owner);
    }

    private ToolkitConfig verifiedConfiguration() throws IOException {
        ToolkitConfig current = store.load();
        if (!"READY".equals(current.getInitializationState()) || !current.getInitialization().isDatabaseVerified()
                || current.getInitialization().isRevalidationPending()) {
            throw new IllegalArgumentException("数据库绑定已变化或尚未验证，请重新验证数据库连接");
        }
        return current;
    }

    private static List<Object> bindingOf(ToolkitConfig config) {
        ToolkitConfig.Initialization init = config.getInitialization();
        ToolkitConfig.Database db = init.getDatabase();
        return Arrays.<Object>asList(db.getType(), db.getUrl(), db.getHost(), db.getPort(), db.getDatabase(),
                db.getUsername(), db.getPassword(), init.getDatabaseType(), init.getApplicationConfigFingerprint());
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (observer != null) observer.close();
    }
}
