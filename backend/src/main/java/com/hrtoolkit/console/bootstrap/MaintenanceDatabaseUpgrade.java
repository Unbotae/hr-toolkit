package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.database.upgrade.DatabaseUpgradeService;
import com.hrtoolkit.console.features.database.upgrade.DatabaseUpgradeView;
import com.hrtoolkit.console.features.database.upgrade.EmbeddedUpdTabRuntime;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.platform.transport.NodeRoutePolicy;
import io.netty.handler.codec.http.QueryStringDecoder;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class MaintenanceDatabaseUpgrade implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ROOT = NodeRoutePolicy.DATABASE_UPGRADE;
    private static final long UPLOAD_IDLE_NANOS = TimeUnit.SECONDS.toNanos(40);
    private static final long REVOCATION_NANOS = TimeUnit.MINUTES.toNanos(2);
    private final YamlConfigStore store;
    private final Path work;
    private final ExecutionRecordService records;
    private final Executor operations;
    private final ToolkitConfig config = new ToolkitConfig();
    private final Map<String, Long> revoked = new ConcurrentHashMap<>();
    private final ScheduledExecutorService uploadCleanup;
    private DatabaseUpgradeService upgrade;
    private Upload upload;

    MaintenanceDatabaseUpgrade(YamlConfigStore store, Path work, ExecutionRecordService records, Executor operations) {
        this.store = store;
        this.work = work;
        this.records = records;
        this.operations = operations;
        uploadCleanup = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "hr-toolkit-database-upgrade-upload-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        uploadCleanup.scheduleWithFixedDelay(this::reapUpload, 1, 1, TimeUnit.SECONDS);
    }

    synchronized Object serve(String method, QueryStringDecoder uri, String actor, String owner, byte[] bytes) throws IOException {
        reapUpload();
        String path = uri.rawPath();
        if (revoked.containsKey(owner)) throw new IllegalArgumentException("升级文件上传授权已收回");
        ToolkitConfig saved = store.load();
        config.setInitialization(saved.getInitialization());
        if (upgrade == null) upgrade = new DatabaseUpgradeService(config, work, new EmbeddedUpdTabRuntime(work),
                records, operations, Instant::now, true);
        if (ROOT.equals(path)) return upgrade.view();
        if (NodeRoutePolicy.isDatabaseUpgradeLog(path)) {
            String suffix = path.substring((ROOT + "/jobs/").length());
            String id = suffix.substring(0, suffix.indexOf('/'));
            Path artifact = suffix.endsWith("/failures") ? upgrade.failureLog(id) : upgrade.fullLog(id);
            return Collections.singletonMap("path", artifact.toString());
        }
        if ((ROOT + "/file").equals(path)) return upgrade.removeFile();
        if ((ROOT + "/start").equals(path)) {
            ToolkitConfig.Initialization initialization = saved.getInitialization();
            if (!"READY".equals(saved.getInitializationState()) || !initialization.isDatabaseVerified()
                    || initialization.isRevalidationPending()) {
                throw new IllegalArgumentException("请先核对并验证当前数据库连接");
            }
            JsonNode input = readObject(bytes);
            String intent = input.path("intentId").asText("");
            if (intent.isEmpty()) throw new IllegalArgumentException("本次升级缺少请求编号，请刷新后重新确认");
            return upgrade.start(input.path("mode").asText(""), input.path("begin").asText(""),
                    input.path("end").asText(""), actor, intent, input.path("bindingRevision").asText(""));
        }
        if ((ROOT + "/upload/init").equals(path)) {
            JsonNode input = readObject(bytes);
            if (!input.path("size").isIntegralNumber() || !input.path("size").canConvertToLong()) {
                throw new IllegalArgumentException("升级文件大小无效");
            }
            DatabaseUpgradeView.Upload started = upgrade.beginUpload(input.path("name").asText(""),
                    input.path("size").longValue(), actor);
            upload = new Upload(started.getId(), owner, System.nanoTime());
            return started;
        }
        String suffix = path.substring((ROOT + "/upload/").length());
        int split = suffix.indexOf('/');
        String id = suffix.substring(0, split);
        if (upload == null || !upload.id.equals(id) || !upload.owner.equals(owner)) {
            throw new IllegalArgumentException("上传会话不存在或已过期，请重新选择文件");
        }
        if (NodeRoutePolicy.isDatabaseUpgradeChunk(method, path)) {
            DatabaseUpgradeView.Upload updated = upgrade.appendUpload(id, offset(uri), bytes);
            upload.lastChunk = System.nanoTime();
            return updated;
        }
        if (suffix.endsWith("/cancel")) {
            try { return upgrade.cancelUpload(id); }
            finally { upload = null; }
        }
        try {
            return upgrade.completeUpload(id, () -> !revoked.containsKey(owner));
        } catch (IllegalArgumentException failure) {
            cancelPartial(id);
            throw failure;
        } finally { upload = null; }
    }

    void revoke(String owner) {
        revoked.put(owner, System.nanoTime());
    }

    private synchronized void reapUpload() {
        long now = System.nanoTime();
        if (upload != null && (revoked.containsKey(upload.owner) || now - upload.lastChunk >= UPLOAD_IDLE_NANOS)) {
            cancelPartial(upload.id);
            upload = null;
        }
        revoked.values().removeIf(time -> now - time >= REVOCATION_NANOS);
    }

    private void cancelPartial(String id) {
        try { upgrade.cancelUpload(id); }
        catch (IllegalArgumentException alreadyClosed) { /* A failed transfer can have finished its own cleanup. */ }
    }

    private static JsonNode readObject(byte[] content) {
        try {
            JsonNode value = JSON.readTree(content);
            if (value != null && value.isObject()) return value;
        } catch (IOException malformed) {
            // Keep the client error independent of the supplied input.
        }
        throw new IllegalArgumentException("数据库升级请求格式无效");
    }

    private static long offset(QueryStringDecoder uri) {
        List<String> offsets = uri.parameters().get("offset");
        if (offsets == null || offsets.size() != 1 || !offsets.get(0).matches("[0-9]{1,10}")) {
            throw new IllegalArgumentException("上传偏移无效");
        }
        return Long.parseLong(offsets.get(0));
    }

    @Override public synchronized void close() {
        uploadCleanup.shutdownNow();
        if (upgrade != null) upgrade.close();
    }

    private static final class Upload {
        private final String id, owner;
        private long lastChunk;

        private Upload(String id, String owner, long lastChunk) {
            this.id = id;
            this.owner = owner;
            this.lastChunk = lastChunk;
        }
    }
}
