package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.hrtoolkit.console.platform.auth.*;
import com.hrtoolkit.console.platform.transport.*;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

public final class CenterPackageRoutes implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final PackageBatchService batches;
    private final CenterNodeRegistry nodes;
    private final CenterAdministrator administrator;
    private final CenterPackageNodeClient client;
    private final Path snapshots;
    private final ExecutorService dispatchers = Executors.newFixedThreadPool(2);
    private final ExecutorService readers = Executors.newFixedThreadPool(3);
    private final Map<String, Long> leases = new HashMap<>();
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private final Set<String> refreshing = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> refreshed = new ConcurrentHashMap<>();
    private final Map<String, String> offline = new ConcurrentHashMap<>();
    private final LongSupplier clock;
    public CenterPackageRoutes(Path work, CenterNodeRegistry nodes, NodeEnrollmentClient transport,
            CenterAdministrator administrator) throws IOException {
        this(work, nodes, transport, administrator, System::nanoTime);
    }

    CenterPackageRoutes(Path work, CenterNodeRegistry nodes, NodeEnrollmentClient transport, CenterAdministrator administrator,
            LongSupplier clock) throws IOException {
        this.clock = clock;
        this.batches = new PackageBatchService(work);
        this.nodes = nodes;
        this.administrator = administrator;
        this.client = new CenterPackageNodeClient(nodes, transport);
        this.snapshots = work.resolve("package-node-history");
        Files.createDirectories(snapshots);
        for (PackageBatchService.Batch b : batches.list()) if ("RUNNING".equals(b.state)) {
            List<PackageBatchService.Attempt> attempts = b.targets.get(b.index).attempts;
            if (!attempts.isEmpty()) batches.unavailable(b.id, attempts.get(attempts.size()-1).id, "主控重新启动，请核对当前台");
        }
    }

    public Object serve(String method, String suffix, Session session, JsonNode body, InputStream upload) throws IOException {
        if ("GET".equals(method) && "history".equals(suffix)) return history(session);
        if ("GET".equals(method) && "batches".equals(suffix)) return batches.list();
        if ("POST".equals(method) && "batches".equals(suffix)) {
            List<PackageBatchService.Target> targets = new ArrayList<>();
            if (!body.path("nodes").isArray()) throw new IllegalArgumentException("请选择服务器");
            for (JsonNode id : body.path("nodes")) {
                CenterNodeRegistry.Endpoint endpoint = nodes.endpoint(id.asText());
                if (endpoint == null) throw new IllegalArgumentException("服务器未完成登记");
                targets.add(new PackageBatchService.Target(id.asText(), endpoint.name(), endpoint.address().getHost()));
            }
            return batches.create(body.path("id").asText(), body.path("kind").asText(), body.path("name").asText(),
                    body.path("size").asLong(), targets);
        }
        String[] components = suffix.split("/", -1);
        if (components.length<2 || !"batches".equals(components[0])) throw new IllegalArgumentException("批次地址无效");
        String id = components[1];
        if (components.length == 2 && "GET".equals(method)) return batches.get(id);
        if (components.length == 3 && "file".equals(components[2]) && "PUT".equals(method)) return batches.file(id, upload);
        if (components.length == 3 && "action".equals(components[2]) && "POST".equals(method)) return action(id, session, body);
        throw new IllegalArgumentException("批次操作地址无效");
    }

    private PackageBatchService.Batch action(String id, Session session, JsonNode input) throws IOException {
        String command = input.path("command").asText(), node = input.path("nodeId").asText(), window = input.path("windowId").asText();
        if (!window.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("浏览器窗口标识无效");
        batches.selected(id, command, node);
        authorize(id, window, session, input.path("password").asText(null));
        if ("CLEAN".equals(command)) return batches.cleanArtifact(id);
        if ("END".equals(command)) {
            if (active.contains(id)) throw new IllegalArgumentException("当前台仍在传输或执行");
            return batches.end(id);
        }
        if (!active.add(id)) throw new IllegalArgumentException("当前台仍在传输或执行");
        try {
            PackageBatchService.Dispatch job = batches.begin(id, node, command, input.path("requestId").asText());
            if (!("RUNNING".equals(job.batch.state) || "CHECK".equals(job.batch.state))) {
                active.remove(id);
                return job.batch;
            }
            dispatchers.execute(() -> execute(job, session, window));
            return job.batch;
        } catch (RuntimeException|IOException failure) {
            active.remove(id);
            throw failure;
        }
    }

    private void authorize(String batch, String window, Session session, String password) {
        long now = clock.getAsLong();
        String key = session.getToken() + "|" + batch + "|" + window;
        synchronized (leases) {
            leases.entrySet().removeIf(e -> now-e.getValue() >= TimeUnit.MINUTES.toNanos(30));
            if (leases.containsKey(key)) {
                leases.put(key, now);
                return;
            }
        }
        if (password == null || password.isEmpty()) throw new IllegalArgumentException("BATCH_UNLOCK_REQUIRED");
        administrator.verifySecondary(session, window, password);
        synchronized (leases) {
            leases.put(key, clock.getAsLong());
        }
    }

    private void execute(PackageBatchService.Dispatch job, Session session, String window) {
        String id = job.batch.id, node = job.target.nodeId, request = job.attempt.id;
        try {
            JsonNode current = client.history(node, session);
            JsonNode record = find(current, request);
            Map<String, String> grant = null;
            if (record != null && "RUNNING".equals(record.path("status").asText())) {
                requireSession(session);
                grant = client.grant(node, session, window);
                record = find(client.activeView(node, session, grant), request);
                if (record == null) throw new IOException("请核查节点任务记录");
            }
            if (record == null) {
                if (!current.path("WAR".equals(job.batch.kind) ? "war" : "frontend").asBoolean()) throw new IOException("当前节点的升级模块未验证或不适用");
                requireSession(session);
                grant = client.grant(node, session, window);
                current = client.dispatch(job, batches.artifact(id), session, grant, () -> {
                    requireSession(session);
                    try {
                        batches.submitting(id, request);
                    } catch (IOException fault) {
                        throw new UncheckedIOException(fault);
                    }
                }, bytes -> batches.transferred(id, request, bytes));
                record = find(current, request);
            }
            if (record == null) throw new IOException("待核对节点的任务受理结果");
            observe(job, record);
            int polls = 0;
            while ("RUNNING".equals(record.path("status").asText())) {
                TimeUnit.SECONDS.sleep(2);
                // Reuse the existing poll: alternate live deployment stages with the cold node journal.
                JsonNode view;
                if (grant != null && ++polls % 2 == 1) {
                    view = client.activeView(node, session, grant);
                } else {
                    view = client.history(node, session);
                    cache(job.target, view);
                }
                record = find(view, request);
                if (record == null) throw new IOException("节点任务记录暂不可读取");
                observe(job, record);
            }
            refreshed.remove(node);
        } catch (CenterPackageNodeClient.Rejected refusal) {
            try {
                JsonNode actual = find(client.history(node, session), request);
                if (actual == null) batches.rejected(id, request, refusal.getMessage());
                else observe(job, actual);
            } catch (IOException uncertain) {
                unavailable(id, request, uncertain);
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            unavailable(id, request, failure);
        } finally {
            batches.finishTransfer(id, request);
            active.remove(id);
        }
    }

    private void unavailable(String id, String request, Exception failure) {
        try {
            batches.unavailable(id, request, failure.getMessage() == null ? "节点暂不可用，请核对当前台" : failure.getMessage());
        } catch (IOException disk) {
            org.slf4j.LoggerFactory.getLogger(getClass()).error("无法保存批次节点状态", disk);
        }
    }

    private void requireSession(Session session) {
        if (administrator.sessions() == null
                || !administrator.sessions().find(session.getToken()).isPresent()) throw new IllegalArgumentException("请重新登录后继续当前台");
    }

    private void observe(PackageBatchService.Dispatch job, JsonNode r) throws IOException {
        batches.observe(job.batch.id, job.attempt.id, r.path("status").asText(), r.path("message").asText(),
                r.path("warning").asText(null), r.path("nodeStage").asText(null));
    }

    static JsonNode find(JsonNode view, String id) {
        JsonNode active = view.path("activeJob");
        for (JsonNode record : view.path("records")) {
            if (!id.equals(record.path("id").asText())) continue;
            if (record.isObject() && id.equals(active.path("id").asText()) && "RUNNING".equals(active.path("status").asText())) {
                for (JsonNode stage : active.path("stages")) {
                    if ("RUNNING".equals(stage.path("status").asText()))
                        return ((ObjectNode)record).deepCopy().put("nodeStage", stage.path("label").asText());
                }
            }
            return record;
        }
        return null;
    }

    private ObjectNode history(Session session) throws IOException {
        List<PackageBatchService.Batch> all = batches.list();
        Map<String, String> sources = new HashMap<>();
        Map<String, PackageBatchService.Target> batchNodes = new HashMap<>();
        for (PackageBatchService.Batch b : all) for (PackageBatchService.Target t : b.targets) for (PackageBatchService.Attempt a : t.attempts) {
            sources.put(t.nodeId + "/" + a.id, b.id);
            batchNodes.put(t.nodeId + "/" + a.id, t);
        }
        ObjectNode out = JSON.createObjectNode();
        ArrayNode servers = out.putArray("nodes"), rows = out.putArray("records");
        List<ObjectNode> merged = new ArrayList<>();
        for (CenterNodeRegistry.NodeView node : nodes.list()) {
            String id = node.getId();
            Path cache = snapshots.resolve(id + ".json");
            ObjectNode nodeState = servers.addObject();
            nodeState.put("nodeId", id).put("name", node.getName()).put("ip", URI.create(node.getAddress()).getHost());
            if (Files.isRegularFile(cache, LinkOption.NOFOLLOW_LINKS)) {
                JsonNode saved = JSON.readTree(cache.toFile());
                for (String field : Arrays.asList("ready", "frontend", "war", "middleware", "readAt")) nodeState.set(field,
                        saved.path(field));
                mergeRows(merged, saved, id, sources, batchNodes);
            }
            if (offline.containsKey(id)) nodeState.put("error", offline.get(id));
            if (node.isRegistered()) refresh(node, session);
        }
        merged.sort(Comparator.comparing((ObjectNode r) -> PackageHistory.timestamp(r.path("startedAt").asText())).reversed());
        for (ObjectNode row : merged) rows.add(row);
        return out;
    }

    static void mergeRows(List<ObjectNode> merged, JsonNode saved, String node, Map<String, String> sources, Map<String,
            PackageBatchService.Target> batchNodes) {
        List<ObjectNode> entries = new ArrayList<>();
        for (JsonNode r : saved.path("records")) if (r.isObject()
                && !"BASELINE".equals(r.path("operation").asText())) entries.add(((ObjectNode) r).deepCopy());
        entries.sort(Comparator.comparing(r -> PackageHistory.timestamp(r.path("startedAt").asText())));
        Map<String, String> current = new HashMap<>();
        Map<String, Boolean> verified = new HashMap<>();
        for (ObjectNode r : entries) {
            String kind = r.path("kind").asText(), sha = r.path("sha256").asText(), status = r.path("status").asText();
            if ("SUCCEEDED".equals(status)) {
                current.put(kind, sha);
                if (!sha.isEmpty()) verified.put(kind + sha, true);
            } else if ("FAILED".equals(status) || "INTERRUPTED".equals(status)) {
                if (!sha.isEmpty()) verified.put(kind + sha, false);
                if (r.path("warReplaced").asBoolean() || "RESTART".equals(r.path("operation").asText())) current.remove(kind);
            }
        }
        Set<String> marked = new HashSet<>();
        Collections.reverse(entries);
        for (ObjectNode r : entries) {
            String key = node + "/" + r.path("id").asText(), kind = r.path("kind").asText(), sha = r.path("sha256").asText();
            PackageBatchService.Target t = batchNodes.get(key);
            r.put("nodeId", node);
            if (t != null) {
                r.put("nodeName", t.name);
                r.put("ip", t.ip);
            }
            if (!r.hasNonNull("batchId")) r.put("batchId", sources.get(key));
            r.put("unverified", Boolean.FALSE.equals(verified.get(kind + sha)));
            r.put("current", !"INJECT".equals(kind) && !sha.isEmpty() && sha.equals(current.get(kind))
                    && "SUCCEEDED".equals(r.path("status").asText()) && marked.add(kind));
            merged.add(r);
        }
    }

    private void refresh(CenterNodeRegistry.NodeView node, Session session) {
        String id = node.getId();
        long now = clock.getAsLong();
        if (now-refreshed.getOrDefault(id, now-TimeUnit.MINUTES.toNanos(1))<TimeUnit.SECONDS.toNanos(5) || !refreshing.add(id)) return;
        try {
            readers.execute(() -> {
                try {
                    JsonNode view = client.history(id, session);
                    cache(new PackageBatchService.Target(id, node.getName(), URI.create(node.getAddress()).getHost()), view);
                    offline.remove(id);
                    reconcile(id, view);
                } catch (Exception e) {
                    offline.put(id, "节点暂不可用");
                } finally {
                    refreshed.put(id, clock.getAsLong());
                    refreshing.remove(id);
                }
            });
        } catch (RejectedExecutionException closed) {
            refreshing.remove(id);
        }
    }

    private void reconcile(String node, JsonNode view) throws IOException {
        for (PackageBatchService.Batch batch : batches.list()) {
            if (!("RUNNING".equals(batch.state) || "CHECK".equals(batch.state))) continue;
            PackageBatchService.Target t = batch.targets.get(batch.index);
            if (!node.equals(t.nodeId) || t.attempts.isEmpty()) continue;
            PackageBatchService.Attempt a = t.attempts.get(t.attempts.size()-1);
            JsonNode r = find(view, a.id);
            if (r != null && (active.contains(batch.id) || !"RUNNING".equals(r.path("status").asText()))) batches.observe(batch.id,
                    a.id, r.path("status").asText(), r.path("message").asText(), r.path("warning").asText(null));
            else if (!active.contains(batch.id)) batches.unavailable(batch.id, a.id, "请重新授权并核对当前台");
        }
    }

    private synchronized void cache(PackageBatchService.Target node, JsonNode view) throws IOException {
        if (!view.isObject() || !view.path("records").isArray()) throw new IOException("节点记录响应无效");
        Path file = snapshots.resolve(node.nodeId + ".json"), temp = Files.createTempFile(snapshots, "history-", ".tmp");
        try {
            Map<String, JsonNode> prior = new HashMap<>();
            if (Files.isRegularFile(file)) for (JsonNode r : JSON.readTree(file.toFile()).path("records")) prior.put(r.path("id").asText(), r);
            ObjectNode data = ((ObjectNode) view).deepCopy();
            for (JsonNode row : data.path("records")) {
                JsonNode old = prior.get(row.path("id").asText());
                ((ObjectNode) row).put("nodeName", old == null ? node.name : old.path("nodeName").asText(node.name));
                ((ObjectNode) row).put("ip", old == null ? node.ip : old.path("ip").asText(node.ip));
            }
            data.put("readAt", Instant.now().toString());
            JSON.writeValue(temp.toFile(), data);
            PackageBatchService.atomicReplace(temp, file);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override public void close() {
        dispatchers.shutdownNow();
        readers.shutdownNow();
        synchronized (leases) {
            leases.clear();
        }
    }

}
