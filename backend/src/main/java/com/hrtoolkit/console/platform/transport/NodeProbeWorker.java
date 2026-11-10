package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Ephemeral, read-only host sampling. Never renews a lease or runs arbitrary commands. */
public final class NodeProbeWorker implements AutoCloseable {
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(1);
    public static final Duration PROBE_TIMEOUT = Duration.ofSeconds(10);

    @FunctionalInterface
    public interface Probe {
        JsonNode collect() throws Exception;
    }

    private final NodeConnector connector;
    private final URI center;
    private final String nodeId;
    private final String credential;
    private final SSLSocketFactory sockets;
    private final NodeReadOperations reads;
    private final LongSupplier nanoTime;
    private final long pollNanos;
    private final Object lifecycle = new Object();
    private final AtomicReference<Work> active = new AtomicReference<>();
    private final AtomicReference<NodeLeaseCoordinator.Lease> rejectedLease = new AtomicReference<>();
    private final ObjectMapper json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final ScheduledThreadPoolExecutor poller;
    private final ThreadPoolExecutor data;
    private volatile boolean closed;
    private volatile boolean started;

    public NodeProbeWorker(URI center, String nodeId, String credential, String fingerprint, NodeConnector connector)
            throws GeneralSecurityException {
        this(connector, center, nodeId, credential, fingerprint);
    }

    public NodeProbeWorker(URI center, String nodeId, String credential, String fingerprint, NodeConnector connector,
                           Supplier<JsonNode> probe) throws GeneralSecurityException {
        this(connector, center, nodeId, credential, fingerprint, Objects.requireNonNull(probe, "probe")::get);
    }

    public NodeProbeWorker(NodeConnector connector, URI center, String nodeId, String credential, String fingerprint)
            throws GeneralSecurityException {
        this(connector, center, nodeId, credential, fingerprint, productionReads(), DEFAULT_POLL_INTERVAL, System::nanoTime);
    }

    public NodeProbeWorker(NodeConnector connector, URI center, String nodeId, String credential, String fingerprint,
                           Probe probe) throws GeneralSecurityException {
        this(connector, center, nodeId, credential, fingerprint, probe, DEFAULT_POLL_INTERVAL, System::nanoTime);
    }

    NodeProbeWorker(NodeConnector connector, URI center, String nodeId, String credential, String fingerprint,
                    Probe probe, Duration pollInterval, LongSupplier nanoTime) throws GeneralSecurityException {
        this(connector, center, nodeId, credential, fingerprint, hostOnly(probe), pollInterval, nanoTime);
    }

    public NodeProbeWorker(NodeConnector connector, URI center, String nodeId, String credential, String fingerprint,
                           NodeReadOperations reads) throws GeneralSecurityException {
        this(connector, center, nodeId, credential, fingerprint, reads, DEFAULT_POLL_INTERVAL, System::nanoTime);
    }

    private NodeProbeWorker(NodeConnector connector, URI center, String nodeId, String credential, String fingerprint,
                           NodeReadOperations reads, Duration pollInterval, LongSupplier nanoTime) throws GeneralSecurityException {
        this.connector = Objects.requireNonNull(connector, "connector");
        if (center == null || !"https".equalsIgnoreCase(center.getScheme()) || center.getHost() == null
                || center.getUserInfo() != null || center.getRawQuery() != null || center.getRawFragment() != null
                || center.getPort() == 0 || center.getPort() > 65535
                || !(center.getPath().isEmpty() || "/".equals(center.getPath()))) {
            throw new IllegalArgumentException("A credential-free HTTPS machine origin is required");
        }
        if (nodeId == null || !nodeId.matches("[A-Za-z0-9_-]{1,128}") || credential == null
                || credential.length() > 1017 || !credential.matches("[A-Za-z0-9._~+/-]+=*")) {
            throw new IllegalArgumentException("Valid machine identity and credential required");
        }
        if (pollInterval == null || pollInterval.isZero() || pollInterval.isNegative()
                || pollInterval.compareTo(DEFAULT_POLL_INTERVAL) > 0) {
            throw new IllegalArgumentException("Poll interval must be positive and at most one second");
        }
        this.center = center;
        this.nodeId = nodeId;
        this.credential = credential;
        this.reads = Objects.requireNonNull(reads, "reads");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        sockets = TlsIdentity.pinnedClient(fingerprint).getSocketFactory();
        pollNanos = pollInterval.toNanos();
        poller = new ScheduledThreadPoolExecutor(1, task -> daemon(task, "hr-node-probe-tick"));
        poller.setRemoveOnCancelPolicy(true);
        poller.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        poller.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        data = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(1),
                task -> daemon(task, "hr-node-probe-data"), new ThreadPoolExecutor.AbortPolicy());
    }

    private static NodeReadOperations productionReads() {
        try { return new NodeReadService(RuntimeEdition.REGULAR, java.util.Collections.emptyMap()); }
        catch (IOException unavailable) { throw new IllegalStateException("Cannot initialize local read policy"); }
    }

    private static NodeReadOperations hostOnly(Probe probe) {
        Objects.requireNonNull(probe, "probe");
        return (operation, arguments) -> {
            if (operation != NodeReadOperation.HOST_ENVIRONMENT) throw new SecurityException("Read operation unavailable");
            return probe.collect();
        };
    }

    public void start() {
        synchronized (lifecycle) {
            if (closed) { throw new IllegalStateException("Node probe worker is closed"); }
            if (started) { return; }
            started = true;
            poller.scheduleWithFixedDelay(this::pollOnce, 0, pollNanos, TimeUnit.NANOSECONDS);
        }
    }

    CompletableFuture<Boolean> pollOnce() {
        if (closed) { return CompletableFuture.completedFuture(false); }
        Work running = active.get();
        if (running != null) {
            if (running.expired()) { running.requestCancellation(); }
            return CompletableFuture.completedFuture(false);
        }
        Optional<NodeLeaseCoordinator.Lease> lease = connector.currentLease();
        if (!lease.isPresent() || lease.get() == rejectedLease.get()) {
            return CompletableFuture.completedFuture(false);
        }
        Work work = new Work(lease.get());
        if (!active.compareAndSet(null, work)) { return CompletableFuture.completedFuture(false); }
        try { data.execute(work.task); }
        catch (RejectedExecutionException shuttingDownOrBusy) { work.finish(false); }
        return work.result;
    }

    private boolean current(Work work) {
        return !closed && !work.cancelled.get() && !work.expired()
                && connector.currentLease().filter(lease -> lease == work.lease).isPresent()
                && connector.gate().isActive(work.lease);
    }

    private void execute(Work work) {
        work.started.set(true);
        boolean accepted = false;
        try {
            if (!current(work)) { return; }
            JsonNode response = post(work, "/v1/probe/poll", envelope(work));
            if (response == null || !response.path("request").isObject() || !current(work)) { return; }
            JsonNode request = response.path("request");
            String id = request.path("id").asText();
            if (!UUID.fromString(id).toString().equals(id)
                    || !work.lease.getCenterSessionId().equals(request.path("centerSessionId").asText())) { return; }
            NodeReadOperation operation = NodeReadOperation.parse(request.path("operation").asText());
            JsonNode arguments = operation.arguments(request.has("arguments") ? request.get("arguments") : json.createObjectNode());
            work.jobId = "probe-" + work.lease.getGeneration() + "-" + id;
            connector.gate().register(work.lease, work.jobId, work::cancelAndCheckTermination);
            if (!current(work)) { return; }
            JsonNode sample;
            try {
                sample = reads.execute(operation, arguments);
                if (sample == null || !sample.isObject()) { sample = failure(); }
            } catch (Exception collectionFailure) { sample = failure(); }
            if (!current(work)) { return; }
            ObjectNode packet = envelope(work).put("requestId", id);
            packet.set("result", sample.deepCopy());
            if (json.writeValueAsBytes(packet).length > NodeConnector.MAX_RESPONSE_BYTES) {
                packet.set("result", failure());
            }
            // Completion acknowledges local sampling, not broker delivery or business rollback.
            if (!current(work) || !connector.gate().complete(work.lease, work.jobId)) { return; }
            JsonNode reply = post(work, "/v1/probe/result", packet);
            accepted = current(work) && reply != null && reply.path("accepted").isBoolean()
                    && reply.path("accepted").booleanValue();
        } catch (IOException | RuntimeException invalidOrUnavailable) {
            // No raw transport/probe exception, credential or target URL is logged or returned.
        } finally {
            if (work.jobId != null) { connector.gate().complete(work.lease, work.jobId); }
            work.finish(accepted);
        }
    }

    private ObjectNode envelope(Work work) {
        return json.createObjectNode().put("nodeId", nodeId).put("centerSessionId", work.lease.getCenterSessionId());
    }

    private ObjectNode failure() {
        return json.createObjectNode().put("failed", true).put("message", "\u91c7\u96c6\u5931\u8d25");
    }

    private JsonNode post(Work work, String path, JsonNode body) throws IOException {
        if (!current(work)) { return null; }
        byte[] bytes = json.writeValueAsBytes(body);
        if (bytes.length > NodeConnector.MAX_RESPONSE_BYTES) { throw new IOException("Probe request exceeds limit"); }
        HttpsURLConnection connection = (HttpsURLConnection) center.resolve(path).toURL().openConnection();
        work.connection.set(connection);
        try {
            connection.setSSLSocketFactory(sockets);
            // The exact pinned certificate is the machine identity, independently of public DNS.
            connection.setHostnameVerifier((host, session) -> true);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(NodeConnector.IO_TIMEOUT_MILLIS);
            connection.setReadTimeout(NodeConnector.IO_TIMEOUT_MILLIS);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Authorization", "Bearer " + credential);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.setRequestProperty("Connection", "close");
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream output = connection.getOutputStream()) {
                if (!current(work)) { return null; }
                output.write(bytes);
            }
            int status = connection.getResponseCode();
            if (status == 401) {
                // Quarantine this data lease. Only authenticated heartbeat can establish a new one.
                rejectedLease.set(work.lease);
                return null;
            }
            if (status != 200 || !current(work) || connection.getContentLengthLong() > NodeConnector.MAX_RESPONSE_BYTES) {
                return null;
            }
            String encoding = connection.getContentEncoding();
            if (encoding != null && !"identity".equalsIgnoreCase(encoding)) { return null; }
            try (InputStream input = connection.getInputStream()) {
                JsonNode result = json.readTree(readBounded(input));
                return result != null && result.isObject() && current(work) ? result : null;
            }
        } finally {
            work.connection.compareAndSet(connection, null);
            connection.disconnect();
        }
    }

    private byte[] readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        long began = System.nanoTime();
        for (;;) {
            if (System.nanoTime() - began >= TimeUnit.MILLISECONDS.toNanos(NodeConnector.IO_TIMEOUT_MILLIS)) {
                throw new IOException("Probe response deadline exceeded");
            }
            int read = input.read(buffer, 0, Math.min(buffer.length, NodeConnector.MAX_RESPONSE_BYTES + 1 - bytes.size()));
            if (read < 0) { return bytes.toByteArray(); }
            if (bytes.size() + read > NodeConnector.MAX_RESPONSE_BYTES) { throw new IOException("Probe response exceeds limit"); }
            bytes.write(buffer, 0, read);
        }
    }

    private final class Work {
        private final NodeLeaseCoordinator.Lease lease;
        private final long began = nanoTime.getAsLong();
        private final CompletableFuture<Boolean> result = new CompletableFuture<>();
        private final AtomicBoolean started = new AtomicBoolean();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean finished = new AtomicBoolean();
        private final AtomicReference<HttpsURLConnection> connection = new AtomicReference<>();
        private final FutureTask<Void> task;
        private String jobId;

        private Work(NodeLeaseCoordinator.Lease lease) {
            this.lease = lease;
            task = new FutureTask<>(() -> { execute(this); return null; });
        }

        private boolean expired() { return nanoTime.getAsLong() - began >= PROBE_TIMEOUT.toNanos(); }

        private void requestCancellation() {
            cancelled.set(true);
            task.cancel(true);
            if (!started.get()) { finish(false); }
        }

        private boolean cancelAndCheckTermination() {
            requestCancellation();
            HttpsURLConnection request = connection.get();
            if (request != null) { request.disconnect(); }
            return finished.get();
        }

        private void finish(boolean accepted) {
            if (!finished.compareAndSet(false, true)) return;
            active.compareAndSet(this, null);
            result.complete(accepted);
            // Drain already-admitted reads promptly. An empty poll keeps the ordinary idle interval.
            if (accepted && NodeProbeWorker.this.started && !closed) {
                try { poller.execute(NodeProbeWorker.this::pollOnce); }
                catch (RejectedExecutionException shuttingDown) { /* The runtime owns shutdown. */ }
            }
        }
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    /** The connector belongs to NodeRuntime and is deliberately not closed here. */
    @Override public void close() {
        synchronized (lifecycle) {
            if (closed) { return; }
            closed = true;
        }
        poller.shutdownNow();
        Work work = active.get();
        if (work != null) { work.requestCancellation(); }
        data.shutdownNow();
    }
}
