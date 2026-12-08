package com.hrtoolkit.console.features.middleware;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.initialization.RedisBinding;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.time.Instant;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

public final class MiddlewareControlService implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ToolkitConfig config;
    private final YamlConfigStore configStore;
    private final MiddlewareRuntime runtime;
    private final ExecutionRecordService records;
    private final Path activeMarker;
    private final Executor executor;
    private final Supplier<Instant> clock;
    private volatile MutableOperation operation;
    private volatile String redisMessage;

    public MiddlewareControlService(ToolkitConfig config, MiddlewareRuntime runtime,
                                    ExecutionRecordService records, Path workDirectory,
                                    Executor executor, Supplier<Instant> clock) {
        this(config, runtime, records, workDirectory, executor, clock, null);
    }

    public MiddlewareControlService(ToolkitConfig config, MiddlewareRuntime runtime,
                                    ExecutionRecordService records, Path workDirectory,
                                    Executor executor, Supplier<Instant> clock, YamlConfigStore configStore) {
        this.configStore = configStore;
        this.config = config; this.runtime = runtime; this.records = records; this.executor = executor; this.clock = clock;
        this.activeMarker = workDirectory.resolve("active-job.json");
        try { Files.createDirectories(workDirectory); }
        catch (IOException exception) { throw new IllegalStateException("中间件任务目录创建失败", exception); }
        recoverInterruptedOperation();
    }

    public MiddlewareControlView view() {
        ToolkitConfig.Initialization initialization = config.getInitialization();
        boolean tomcatAvailable = "TOMCAT".equalsIgnoreCase(initialization.getMiddlewareType())
                && initialization.getPaths().isTomcatVerified();
        MiddlewareRuntime.TomcatStatus tomcat = tomcatAvailable
                ? safeTomcat() : new MiddlewareRuntime.TomcatStatus("UNAVAILABLE", null, null,
                "当前项目未配置可控制的 Tomcat");
        boolean redisAvailable = false;
        String reason = null;
        try {
            verifiedRedisFlushTarget(initialization);
            redisAvailable = true;
        } catch (IllegalArgumentException failure) {
            reason = message(failure);
        }
        MiddlewareRuntime.RedisStatus redis = redisAvailable
                ? safeRedis() : new MiddlewareRuntime.RedisStatus("UNAVAILABLE", reason);
        return new MiddlewareControlView(
                new MiddlewareControlView.Tomcat(tomcatAvailable, initialization.getPaths().getTomcatHome(),
                        tomcat.getStatus(), tomcat.getPort(), tomcat.getUser(), tomcat.getError()),
                new MiddlewareControlView.Redis(redisAvailable, initialization.getRedis().getHost(),
                        initialization.getRedis().getPort(), initialization.getRedis().getDatabase(),
                        redis.getStatus(), redis.getError(), redisMessage), snapshot(operation), clock.get().toString(),
                tomcatAvailable ? runtime.lastCatalina(config) : null);
    }

    public synchronized MiddlewareControlView startTomcat(String rawAction, String executorName) {
        String action = normalizeAction(rawAction);
        if (!"TOMCAT".equalsIgnoreCase(config.getInitialization().getMiddlewareType())
                || !config.getInitialization().getPaths().isTomcatVerified()) {
            throw new IllegalArgumentException("当前项目没有可控制的 Tomcat");
        }
        if (operation != null && "RUNNING".equals(operation.status)) {
            throw new IllegalArgumentException("已有 Tomcat 操作正在执行");
        }
        final MutableOperation next = new MutableOperation(UUID.randomUUID().toString(), action, clock.get());
        writeActiveMarker(next, executorName);
        operation = next;
        executor.execute(() -> executeTomcat(next, executorName));
        return view();
    }

    private ToolkitConfig.Redis verifiedRedisFlushTarget(ToolkitConfig.Initialization original) {
        if (configStore == null) return RedisBinding.requireRedisFlushTarget(original);
        try {
            return RedisBinding.requireRedisFlushTarget(original, configStore.load().getInitialization());
        } catch (IOException failure) {
            throw new IllegalArgumentException("无法读取节点当前的 Redis 绑定", failure);
        }
    }

    public synchronized MiddlewareControlView flushRedis(String executorName) {
        ToolkitConfig.Initialization initialization = config.getInitialization();
        ToolkitConfig.Redis target = verifiedRedisFlushTarget(initialization);
        Instant started = clock.get();
        String result = "SUCCEEDED";
        String summary = "缓存清理成功";
        String log = "SELECT " + target.getDatabase() + "\nFLUSHDB\n";
        try {
            runtime.flushRedis(target);
            redisMessage = summary;
        } catch (Exception exception) {
            result = "FAILED";
            summary = message(exception);
            redisMessage = "缓存清理失败：" + summary;
            log += summary + "\n";
        }
        Instant finished = clock.get();
        Map<String, String> parameters = new LinkedHashMap<String, String>();
        parameters.put("host", target.getHost());
        parameters.put("port", String.valueOf(target.getPort()));
        parameters.put("database", String.valueOf(target.getDatabase()));
        records.record(new ExecutionRecordInput("MIDDLEWARE", "中间件控制", "清理 Redis 缓存",
                target.getHost() + ":" + target.getPort(), executorName,
                result, summary, "FAILED".equals(result) ? "REDIS" : null, parameters,
                Collections.<String, String>emptyMap(), Collections.singletonList(new ExecutionStep(
                "清理当前逻辑库", result, finished.toString(), summary)), log,
                Collections.<String>emptyList(), Collections.emptyList(), started, finished));
        if ("FAILED".equals(result)) throw new IllegalArgumentException(redisMessage);
        return view();
    }

    private void executeTomcat(MutableOperation target, String executorName) {
        try {
            runtime.operateTomcat(config, target.action, new MiddlewareRuntime.OperationListener() {
                @Override public void onStage(String key, String status, String message) {
                    target.updateStage(key, status, message, clock.get());
                }
                @Override public void onLog(String line) { target.appendLog(line); }
            });
            target.finish("SUCCEEDED", actionName(target.action) + " 完成", clock.get());
        } catch (Exception exception) {
            target.finish("FAILED", message(exception), clock.get());
        }
        recordTomcat(target, executorName);
        clearActiveMarker();
    }

    private void recoverInterruptedOperation() {
        if (!Files.isRegularFile(activeMarker)) return;
        try {
            Map<String, String> marker = JSON.readValue(activeMarker.toFile(),
                    new TypeReference<Map<String, String>>() { });
            String action = normalizeAction(marker.get("action"));
            String executorName = blank(marker.get("executor")) ? "system" : marker.get("executor");
            Instant startedAt = parseInstant(marker.get("startedAt"), clock.get());
            Instant finishedAt = clock.get();
            String summary = "工作台进程退出，Tomcat 操作未正常结束；系统未自动继续或回滚";
            Map<String, String> parameters = new LinkedHashMap<String, String>();
            parameters.put("action", action);
            parameters.put("tomcatHome", config.getInitialization().getPaths().getTomcatHome());
            records.record(new ExecutionRecordInput("MIDDLEWARE", "中间件控制", actionName(action),
                    config.getInitialization().getPaths().getTomcatHome(), executorName, "INTERRUPTED", summary,
                    "INTERRUPTED", parameters, Collections.<String, String>emptyMap(),
                    Collections.singletonList(new ExecutionStep("任务恢复检查", "INTERRUPTED",
                            finishedAt.toString(), summary)), summary, Collections.<String>emptyList(),
                    Collections.emptyList(), startedAt, finishedAt));
            Files.deleteIfExists(activeMarker);
        } catch (Exception exception) {
            throw new IllegalStateException("Tomcat 中断任务恢复失败", exception);
        }
    }

    private void writeActiveMarker(MutableOperation target, String executorName) {
        Map<String, String> marker = new LinkedHashMap<String, String>();
        marker.put("id", target.id);
        marker.put("action", target.action);
        marker.put("executor", executorName);
        marker.put("startedAt", target.startedAt.toString());
        Path temporary = activeMarker.resolveSibling(activeMarker.getFileName() + ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), marker);
            try { Files.move(temporary, activeMarker, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING); }
            catch (IOException exception) { Files.move(temporary, activeMarker, StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException exception) {
            try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            throw new IllegalArgumentException("Tomcat 任务状态保存失败", exception);
        }
    }

    private void clearActiveMarker() {
        try { Files.deleteIfExists(activeMarker); }
        catch (IOException exception) { throw new IllegalStateException("Tomcat 任务状态清理失败", exception); }
    }

    private void recordTomcat(MutableOperation target, String executorName) {
        List<ExecutionStep> timeline = new ArrayList<ExecutionStep>();
        for (MiddlewareControlView.Stage stage : target.stageSnapshot()) {
            timeline.add(new ExecutionStep(stage.getKey(), stage.getStatus(), stage.getUpdatedAt(), stage.getMessage()));
        }
        Map<String, String> parameters = new LinkedHashMap<String, String>();
        parameters.put("action", target.action);
        parameters.put("tomcatHome", config.getInitialization().getPaths().getTomcatHome());
        records.record(new ExecutionRecordInput("MIDDLEWARE", "中间件控制", actionName(target.action),
                config.getInitialization().getPaths().getTomcatHome(), executorName, target.status,
                target.message, "FAILED".equals(target.status) ? "TOMCAT" : null, parameters,
                Collections.<String, String>emptyMap(), timeline, target.log.toString(),
                Collections.<String>emptyList(), Collections.emptyList(), target.startedAt, target.finishedAt));
    }

    private MiddlewareRuntime.TomcatStatus safeTomcat() {
        try { return runtime.tomcatStatus(config); }
        catch (Exception exception) { return new MiddlewareRuntime.TomcatStatus("UNAVAILABLE", null, null, message(exception)); }
    }
    private MiddlewareRuntime.RedisStatus safeRedis() {
        try { return runtime.redisStatus(config.getInitialization().getRedis()); }
        catch (Exception exception) { return new MiddlewareRuntime.RedisStatus("UNREACHABLE", message(exception)); }
    }
    private static String normalizeAction(String action) {
        String value = action == null ? "" : action.trim().toUpperCase();
        if (!"START".equals(value) && !"STOP".equals(value) && !"RESTART".equals(value))
            throw new IllegalArgumentException("不支持的 Tomcat 操作");
        return value;
    }
    private static String actionName(String action) {
        return ("START".equals(action) ? "启动" : "STOP".equals(action) ? "停止" : "重启") + " Tomcat";
    }
    private static String message(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static Instant parseInstant(String value, Instant fallback) {
        try { return Instant.parse(value); }
        catch (Exception ignored) { return fallback; }
    }
    private static MiddlewareControlView.Operation snapshot(MutableOperation value) {
        return value == null ? null : value.snapshot();
    }
    @Override public void close() {
        if (executor instanceof java.util.concurrent.ExecutorService) {
            ((java.util.concurrent.ExecutorService) executor).shutdownNow();
        }
    }

    private static final class MutableOperation {
        private final String id, action;
        private final Instant startedAt;
        private final List<MiddlewareControlView.Stage> stages = new ArrayList<MiddlewareControlView.Stage>();
        private final StringBuilder log = new StringBuilder();
        private volatile String status = "RUNNING", message = "操作进行中";
        private volatile Instant finishedAt;
        private MutableOperation(String id, String action, Instant startedAt) {
            this.id = id; this.action = action; this.startedAt = startedAt;
        }
        private synchronized void updateStage(String key, String state, String text, Instant at) {
            for (int i = 0; i < stages.size(); i++) {
                if (stages.get(i).getKey().equals(key)) {
                    stages.set(i, new MiddlewareControlView.Stage(key, state, text, at.toString())); return;
                }
            }
            stages.add(new MiddlewareControlView.Stage(key, state, text, at.toString()));
        }
        private synchronized void appendLog(String line) {
            if (line == null || line.isEmpty()) return;
            if (log.length() > 0) log.append('\n');
            log.append(line);
            if (log.length() > 512 * 1024) log.delete(0, log.length() - 512 * 1024);
        }
        private void finish(String state, String text, Instant at) { status = state; message = text; finishedAt = at; }
        private synchronized List<MiddlewareControlView.Stage> stageSnapshot() {
            return new ArrayList<MiddlewareControlView.Stage>(stages);
        }
        private synchronized MiddlewareControlView.Operation snapshot() {
            return new MiddlewareControlView.Operation(id, action, status, message, startedAt.toString(),
                    finishedAt == null ? null : finishedAt.toString(), stageSnapshot(), log.toString());
        }
    }
}
