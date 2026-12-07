package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.middleware.LinuxMiddlewareRuntime;
import com.hrtoolkit.console.features.packages.LinuxInterfacePackageRuntime;
import com.hrtoolkit.console.features.packages.PackageUpgradeService;
import com.hrtoolkit.console.features.packages.PackageUpgradeView;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.platform.transport.NodeRoutePolicy;
import io.netty.handler.codec.http.QueryStringDecoder;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class MaintenancePackageUpgrade implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ROOT = NodeRoutePolicy.PACKAGES;
    private static final String UPLOAD = ROOT + "/upload/";
    private static final String RECORDS = ROOT + "/records/";
    private static final long UPLOAD_IDLE = TimeUnit.SECONDS.toNanos(40);
    private static final long REVOCATION_AGE = TimeUnit.MINUTES.toNanos(3);
    private final YamlConfigStore store;
    private final Path work;
    private final ExecutionRecordService records;
    private final Executor operations;
    private final Map<String, Long> revoked = new ConcurrentHashMap<>();
    private final Map<String, Upload> confirmed = new HashMap<>();
    private final ScheduledExecutorService cleanup = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "hr-toolkit-node-package-upload-cleanup");
        thread.setDaemon(true);
        return thread;
    });
    private PackageUpgradeService service;
    private Upload transfer;

    MaintenancePackageUpgrade(YamlConfigStore store, Path work, ExecutionRecordService records, Executor operations) {
        this.store = store;
        this.work = work;
        this.records = records;
        this.operations = operations;
        cleanup.scheduleWithFixedDelay(this::collectUpload, 1, 1, TimeUnit.SECONDS);
    }

    synchronized Object serve(String method, QueryStringDecoder uri, String operator, String owner, byte[] bytes)
            throws IOException {
        reapUpload();
        requireOwner(owner);
        if (service == null) service = new PackageUpgradeService(store.load(), store, work, new LinuxMiddlewareRuntime(work),
                LinuxInterfacePackageRuntime.forNode(work), records, operations, Instant::now, true);
        String path = uri.rawPath();
        if (ROOT.equals(path)) return service.view();
        if (NodeRoutePolicy.INJECTED_WAR.equals(path)) return service.injectedArtifact();
        if (NodeRoutePolicy.isPackageVersion(path)) return service.versionArtifact(recordId(path), query(uri, "kind"));
        if ("GET".equals(method)) return artifact(service.log(recordId(path)));
        if ((UPLOAD + "init").equals(path)) {
            JsonNode body = object(bytes);
            String kind = kind(body.path("kind").asText());
            String id = id(body, "uploadId");
            JsonNode size = body.path("size");
            if (!size.isIntegralNumber() || !size.canConvertToLong()) throw new IllegalArgumentException("程序包大小无效");
            Object result = service.beginUpload(kind, body.path("name").asText(), size.longValue(), id);
            transfer = new Upload(id, kind, owner);
            return result;
        }
        if (path.startsWith(UPLOAD)) return upload(method, uri, owner, bytes);

        JsonNode body = object(bytes);
        String id = id(body, "requestId");
        String batchId=body.hasNonNull("batchId") ? id(body,"batchId") : null;
        if (path.startsWith(RECORDS) && path.endsWith("/recover")) {
            return service.recoverInstalled(kind(body.path("kind").asText()),recordId(path), body.path("action").asText(), operator, id, () -> requireOwner(owner), batchId);
        }
        if (path.startsWith(RECORDS)) {
            return service.rollback(recordId(path), kind(body.path("kind").asText()), operator, id, () -> requireOwner(owner));
        }
        String kind = path.substring(ROOT.length() + 1, path.length() - "/start".length());
        String revision = body.path("uploadRevision").asText();
        if (!revision.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("请刷新并确认待升级程序包");
        Upload selected = confirmed.get(kind);
        boolean[] newOperation = {false};
        PackageUpgradeView view = service.start(kind, "WAR".equals(kind) && body.path("clearRedis").asBoolean(false),
                operator, id, revision, () -> {
                    requireOwner(owner);
                    if (selected != null && !owner.equals(selected.owner)) {
                        throw new IllegalArgumentException("请在上传这个程序包的浏览器窗口执行升级");
                    }
                    newOperation[0] = true;
                }, batchId);
        if (newOperation[0]) confirmed.remove(kind);
        return view;
    }

    private Object upload(String method, QueryStringDecoder uri, String owner, byte[] bytes) {
        String[] segments = uri.rawPath().substring(UPLOAD.length()).split("/");
        String id = segments[0];
        String action = segments[1];
        String kind = kind(query(uri, "kind"));
        Upload relevant = transfer != null && transfer.id.equals(id) ? transfer : confirmed.get(kind);
        if (relevant != null && relevant.id.equals(id) && (!owner.equals(relevant.owner) || !kind.equals(relevant.kind))) {
            throw new IllegalArgumentException("程序包上传属于另一个浏览器窗口");
        }
        if ("cancel".equals(action)) {
            Object result = service.cancelUpload(id, kind);
            if (relevant != null && relevant.id.equals(id)) {
                if (transfer == relevant) transfer = null;
                else confirmed.remove(kind);
            }
            return result;
        }
        if (transfer == null || transfer != relevant || !id.equals(transfer.id)) {
            throw new IllegalArgumentException("上传已中断或结束，请重新上传");
        }
        if (NodeRoutePolicy.isUpgradeChunk(method, uri.rawPath())) {
            String offset = query(uri, "offset");
            if (!offset.matches("[0-9]{1,10}")) throw new IllegalArgumentException("上传分片偏移无效");
            Object result = service.appendUpload(id, Long.parseLong(offset), bytes);
            transfer.touch();
            return result;
        }
        if ("complete".equals(action)) {
            PackageUpgradeView view = service.completeUpload(id, true);
            confirmed.remove(kind); // Completion has replaced the previous staging file of this type.
            if (revoked.containsKey(owner)) {
                service.cancelUpload(id, kind);
                transfer = null;
                requireOwner(owner);
            }
            transfer.touch();
            return view;
        }
        PackageUpgradeView view = service.acknowledgeUpload(id, () -> !revoked.containsKey(owner));
        confirmed.put(kind, transfer);
        transfer = null;
        return view;
    }

    void revoke(String owner) {
        revoked.put(owner, System.nanoTime());
    }

    private synchronized void collectUpload() {
        try {
            reapUpload();
        } catch (IllegalStateException failure) {
            LoggerFactory.getLogger(MaintenancePackageUpgrade.class).warn("程序包上传清理失败，将再次尝试", failure);
        }
    }

    private void reapUpload() {
        long now = System.nanoTime();
        if (transfer != null && (revoked.containsKey(transfer.owner) || now - transfer.activity >= UPLOAD_IDLE)) {
            service.cancelUpload(transfer.id, transfer.kind);
            transfer = null;
        }
        confirmed.entrySet().removeIf(entry -> {
            Upload ready = entry.getValue();
            if (!revoked.containsKey(ready.owner)) return false;
            service.cancelUpload(ready.id, ready.kind);
            return true;
        });
        revoked.values().removeIf(time -> now - time >= REVOCATION_AGE);
    }

    private void requireOwner(String owner) {
        if (revoked.containsKey(owner)) throw new IllegalArgumentException("程序包上传授权已收回");
    }

    private static Map<String, String> artifact(Path path) {
        return Collections.singletonMap("path", path.toString());
    }

    private static String recordId(String path) {
        return path.substring(RECORDS.length(), path.lastIndexOf('/'));
    }

    private static String kind(String value) {
        if (!value.matches("FRONTEND|WAR|INTERFACE|INJECT")) throw new IllegalArgumentException("程序包类型无效");
        return value;
    }

    private static String query(QueryStringDecoder uri, String key) {
        List<String> values = uri.parameters().get(key);
        if (values == null || values.size() != 1) throw new IllegalArgumentException("程序包上传参数无效");
        return values.get(0);
    }

    private static String id(JsonNode body, String field) {
        String value = body.path(field).asText();
        if (!value.matches(NodeRoutePolicy.SCHEDULED_BACKUP_ID)) throw new IllegalArgumentException("程序包请求编号无效");
        return value;
    }

    private static JsonNode object(byte[] bytes) {
        try {
            JsonNode body = JSON.readTree(bytes);
            if (body != null && body.isObject()) return body;
        } catch (IOException malformed) {
            // Don't return the supplied JSON in an error.
        }
        throw new IllegalArgumentException("程序包请求格式无效");
    }

    @Override public synchronized void close() {
        cleanup.shutdownNow();
        if (service != null) {
            try {
                if (transfer != null) service.cancelUpload(transfer.id, transfer.kind);
            } finally {
                service.close();
            }
        }
    }

    private static final class Upload {
        final String id, kind, owner;
        long activity = System.nanoTime();

        Upload(String id, String kind, String owner) {
            this.id = id;
            this.kind = kind;
            this.owner = owner;
        }

        void touch() { activity = System.nanoTime(); }
    }
}
