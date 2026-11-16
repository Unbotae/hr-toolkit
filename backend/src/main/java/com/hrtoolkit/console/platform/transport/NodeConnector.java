package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Reverse machine heartbeat only: no command broker or OS credentials. The caller
 * supplies a provisioned node token and a separately verified certificate pin.
 * Adapters must register with gate() using the current opaque lease before work.
 */
public final class NodeConnector implements AutoCloseable {
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(1);
    public static final int IO_TIMEOUT_MILLIS = 2000;
    private static final int MAINTENANCE_OFFER_IO_TIMEOUT_MILLIS = 5000;
    public static final int MAX_RESPONSE_BYTES = 65536;

    private final Object lifecycle = new Object();
    private final URL heartbeatUrl;
    private final String nodeId;
    private final String bearerToken;
    private final byte[] requestBody;
    private final SSLSocketFactory pinnedSockets;
    private final int ioTimeoutMillis;
    private final long heartbeatIntervalNanos;
    private final long pollIntervalNanos;
    private final AtomicBoolean inFlight = new AtomicBoolean();
    private final AtomicReference<String> authenticatedSession = new AtomicReference<>();
    private final NodeLeaseCoordinator gate;
    private final ScheduledThreadPoolExecutor heartbeats;
    private final ScheduledThreadPoolExecutor leaseTicks;
    private final ObjectMapper json = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private NodeLeaseCoordinator.Lease lease;
    private LeaseReceipt receipt;
    private String lastCenterSession;
    private long lastSequence;
    private long lifecycleVersion;
    private boolean started;
    private boolean closed;

    public NodeConnector(URI center, String nodeId, String bearerToken, String fingerprint)
            throws GeneralSecurityException {
        this(center, nodeId, bearerToken, fingerprint, System::nanoTime);
    }

    public NodeConnector(URI center, String nodeId, String bearerToken, String fingerprint, LongSupplier nanoTime)
            throws GeneralSecurityException {
        this(center, nodeId, bearerToken, fingerprint, NodeLeaseCoordinator.DEFAULT_TIMEOUT,
                DEFAULT_HEARTBEAT_INTERVAL, DEFAULT_POLL_INTERVAL, IO_TIMEOUT_MILLIS, nanoTime);
    }

    // Shorter local deadlines/cadences support deterministic and real-I/O lifecycle tests.
    NodeConnector(URI center, String nodeId, String bearerToken, String fingerprint,
                  Duration leaseTimeout, Duration heartbeatInterval, Duration pollInterval,
                  int ioTimeoutMillis, LongSupplier nanoTime) throws GeneralSecurityException {
        heartbeatUrl = heartbeatUrl(center);
        if (nodeId == null || nodeId.trim().isEmpty() || nodeId.length() > 128) {
            throw new IllegalArgumentException("A provisioned node ID is required");
        }
        if (bearerToken == null || bearerToken.length() > 1017
                || !bearerToken.matches("[A-Za-z0-9._~+/-]+=*")) {
            throw new IllegalArgumentException("A valid machine bearer token is required");
        }
        positive(leaseTimeout);
        positive(heartbeatInterval);
        positive(pollInterval);
        if (leaseTimeout.compareTo(NodeLeaseCoordinator.DEFAULT_TIMEOUT) > 0
                || heartbeatInterval.compareTo(DEFAULT_HEARTBEAT_INTERVAL) > 0
                || pollInterval.compareTo(DEFAULT_POLL_INTERVAL) > 0
                || pollInterval.compareTo(leaseTimeout) > 0
                || ioTimeoutMillis < 1 || ioTimeoutMillis > IO_TIMEOUT_MILLIS) {
            throw new IllegalArgumentException("Machine channel timing exceeds safe bounds");
        }
        pinnedSockets = TlsIdentity.pinnedClient(fingerprint).getSocketFactory();
        this.nodeId = nodeId;
        this.bearerToken = bearerToken;
        this.ioTimeoutMillis = ioTimeoutMillis;
        heartbeatIntervalNanos = heartbeatInterval.toNanos();
        pollIntervalNanos = pollInterval.toNanos();
        requestBody = json.createObjectNode().put("nodeId", nodeId).toString().getBytes(StandardCharsets.UTF_8);
        gate = new NodeLeaseCoordinator(leaseTimeout, Objects.requireNonNull(nanoTime, "nanoTime"),
                session -> session.equals(authenticatedSession.get()));
        heartbeats = scheduler("hr-node-heartbeat");
        leaseTicks = scheduler("hr-node-lease-tick");
    }

    /** Idempotent. Each scheduler contains just one periodic task, never a task per job. */
    public void start() {
        synchronized (lifecycle) {
            if (closed) { throw new IllegalStateException("Node connector is closed"); }
            if (started) { return; }
            started = true;
            heartbeats.scheduleAtFixedRate(this::heartbeatOnce, 0, heartbeatIntervalNanos, TimeUnit.NANOSECONDS);
            leaseTicks.scheduleAtFixedRate(this::pollLease, 0, pollIntervalNanos, TimeUnit.NANOSECONDS);
        }
    }

    public NodeLeaseCoordinator gate() { return gate; }

    /** Snapshot only: registration still checks the lease atomically against expiry. */
    public Optional<NodeLeaseCoordinator.Lease> currentLease() {
        synchronized (lifecycle) {
            pollLeaseLocked();
            return Optional.ofNullable(lease);
        }
    }

    String nodeId() { return nodeId; }
    URL machineOrigin() { return heartbeatUrl; }
    SSLSocketFactory machineSockets() { return pinnedSockets; }
    String machineAuthorization() { return "Bearer " + bearerToken; }

    /** The last successfully installed heartbeat. Superseded receipts cannot authorize polling. */
    Optional<LeaseReceipt> currentLeaseReceipt() {
        synchronized (lifecycle) {
            pollLeaseLocked();
            return Optional.ofNullable(receipt);
        }
    }

    boolean isCurrent(LeaseReceipt expected) {
        synchronized (lifecycle) {
            pollLeaseLocked();
            return expected != null && receipt == expected;
        }
    }

    Optional<JsonNode> postLeased(LeaseReceipt expected, String path) throws IOException {
        return postLeased(expected, path, null);
    }

    boolean isContinuous(LeaseReceipt expected) {
        synchronized (lifecycle) {
            pollLeaseLocked();
            return expected != null && receipt != null && receipt.lease == expected.lease;
        }
    }

    Optional<JsonNode> postLeased(LeaseReceipt expected, String path, JsonNode payload) throws IOException {
        return postLeased(expected, path, payload, () -> Long.MAX_VALUE);
    }

    Optional<JsonNode> postLeased(LeaseReceipt expected, String path, JsonNode payload, LongSupplier remainingNanos)
            throws IOException {
        return postLeased(expected, path, payload, remainingNanos, false, MAX_RESPONSE_BYTES);
    }

    Optional<JsonNode> postContinuouslyLeased(LeaseReceipt expected, String path, JsonNode payload,
                                             LongSupplier remainingNanos) throws IOException {
        return postLeased(expected, path, payload, remainingNanos, true, MAX_RESPONSE_BYTES);
    }

    Optional<JsonNode> postMaintenanceSource(LeaseReceipt expected, JsonNode payload,
                                            LongSupplier remainingNanos) throws IOException {
        // Only package source replies carry a 256 KiB binary block encoded as Base64.
        return postLeased(expected, "/v1/maintenance/offer", payload, remainingNanos, true, 384 * 1024);
    }

    private Optional<JsonNode> postLeased(LeaseReceipt expected, String path, JsonNode payload, LongSupplier remainingNanos,
                                          boolean permitRenewal, int responseLimit)
            throws IOException {
        if (path == null || !path.matches("/v1/[a-z]+(?:/[a-z]+)*")) {
            throw new IllegalArgumentException("Invalid machine path");
        }
        long remaining = remainingNanos.getAsLong();
        if (remaining < TimeUnit.MILLISECONDS.toNanos(4) || !leaseValidForResponse(expected, permitRenewal)) {
            return Optional.empty();
        }
        int operationTimeout = permitRenewal ? MAINTENANCE_OFFER_IO_TIMEOUT_MILLIS : ioTimeoutMillis;
        int timeout = (int) Math.min(operationTimeout, TimeUnit.NANOSECONDS.toMillis(remaining) / 4);
        ObjectNode request = json.createObjectNode().put("nodeId", nodeId)
                .put("centerSessionId", expected.centerEpoch).put("sequence", expected.sequence);
        if (payload != null) request.set("payload", payload);
        byte[] body = json.writeValueAsBytes(request);
        HttpsURLConnection connection = openPost(new URL(heartbeatUrl, path), body.length, timeout);
        try {
            try (OutputStream output = connection.getOutputStream()) { output.write(body); }
            int status = connection.getResponseCode();
            if (status == 401) {
                synchronized (lifecycle) {
                    if (lease == expected.lease) revokeLocked();
                }
                return Optional.empty();
            }
            if (status == 409 || !leaseValidForResponse(expected, permitRenewal)) return Optional.empty();
            if (status != 200) throw new IOException("Machine operation unavailable");
            if (remainingNanos.getAsLong() <= 0) return Optional.empty();
            JsonNode result = json.readTree(readResponse(connection, timeout, remainingNanos, responseLimit));
            if (result == null) throw new IOException("Missing machine response");
            return remainingNanos.getAsLong() > 0 && leaseValidForResponse(expected, permitRenewal)
                    ? Optional.of(result) : Optional.empty();
        } finally {
            connection.disconnect();
        }
    }

    private boolean leaseValidForResponse(LeaseReceipt expected, boolean permitRenewal) {
        return permitRenewal ? isContinuous(expected) : isCurrent(expected);
    }

    void pollLease() {
        synchronized (lifecycle) { pollLeaseLocked(); }
    }

    private void pollLeaseLocked() {
        gate.poll();
        if (lease != null && !gate.isActive(lease)) {
            authenticatedSession.set(null);
            lease = null;
            receipt = null;
            lifecycleVersion++;
        }
    }

    boolean heartbeatOnce() {
        if (!inFlight.compareAndSet(false, true)) { return false; }
        HttpsURLConnection connection = null;
        try {
            final long attemptVersion;
            synchronized (lifecycle) {
                if (closed) { return false; }
                pollLeaseLocked();
                attemptVersion = lifecycleVersion;
            }
            connection = openPost(heartbeatUrl, requestBody.length);
            try (OutputStream output = connection.getOutputStream()) { output.write(requestBody); }
            int status = connection.getResponseCode();
            if (status == 401) {
                synchronized (lifecycle) {
                    if (!closed && attemptVersion == lifecycleVersion) { revokeLocked(); }
                }
                return false;
            }
            if (status != 200) { return false; }
            Reply reply = parse(readResponse(connection));
            return accept(reply, attemptVersion);
        } catch (IOException | RuntimeException unavailableOrInvalid) {
            // Do not log credential-bearing transport exceptions. Failure never renews a lease.
            return false;
        } finally {
            try {
                if (connection != null) { connection.disconnect(); }
            } catch (RuntimeException cleanupFailure) {
                // A cleanup failure must not permanently disable subsequent heartbeats.
            } finally { inFlight.set(false); }
        }
    }

    private boolean accept(Reply reply, long attemptVersion) {
        synchronized (lifecycle) {
            if (closed) { return false; }
            if (reply.session.equals(lastCenterSession)) {
                if (reply.sequence <= lastSequence) { return false; }
                // Remember even a discarded late response so it cannot be replayed later.
                lastSequence = reply.sequence;
            }
            if (attemptVersion != lifecycleVersion) { return false; }
            pollLeaseLocked();
            // A request that crossed expiry cannot serve as a new authentication exchange.
            if (attemptVersion != lifecycleVersion) { return false; }
            boolean newEpoch = lease == null || !reply.session.equals(lease.getCenterSessionId())
                    || !Objects.equals(receipt.serverLeaseId, reply.serverLeaseId);
            if (newEpoch) {
                authenticatedSession.set(reply.session);
                lease = gate.connect(reply.session);
            }
            if (!gate.heartbeat(lease, reply.sequence)) {
                pollLeaseLocked();
                return false;
            }
            receipt = new LeaseReceipt(lease, reply.sequence, reply.serverLeaseId);
            lastCenterSession = reply.session;
            lastSequence = reply.sequence;
            if (newEpoch) { lifecycleVersion++; }
            return true;
        }
    }

    private void revokeLocked() {
        authenticatedSession.set(null);
        gate.poll();
        lease = null;
        receipt = null;
        lifecycleVersion++;
    }

    private HttpsURLConnection openPost(URL url, int length) throws IOException {
        return openPost(url, length, ioTimeoutMillis);
    }

    private HttpsURLConnection openPost(URL url, int length, int timeoutMillis) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        connection.setSSLSocketFactory(pinnedSockets);
        // The strict certificate fingerprint, not public DNS, is the machine identity.
        connection.setHostnameVerifier((host, session) -> true);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(timeoutMillis);
        connection.setReadTimeout(timeoutMillis);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(length);
        connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Connection", "close");
        return connection;
    }

    private byte[] readResponse(HttpsURLConnection connection) throws IOException {
        return readResponse(connection, ioTimeoutMillis, () -> Long.MAX_VALUE, MAX_RESPONSE_BYTES);
    }

    private byte[] readResponse(HttpsURLConnection connection, int timeoutMillis, LongSupplier remainingNanos,
                                int responseLimit)
            throws IOException {
        String encoding = connection.getContentEncoding();
        if (encoding != null && !"identity".equalsIgnoreCase(encoding)) {
            throw new IOException("Invalid machine response encoding");
        }
        if (connection.getContentLengthLong() > responseLimit) {
            throw new IOException("Machine response exceeds size limit");
        }
        try (InputStream input = connection.getInputStream()) {
            return readBounded(input, timeoutMillis, remainingNanos, responseLimit);
        }
    }

    private Reply parse(byte[] body) throws IOException {
        JsonNode root = json.readTree(body);
        if (root == null || !root.isObject() || !root.path("centerSessionId").isTextual()
                || !root.path("sequence").isIntegralNumber() || !root.path("sequence").canConvertToLong()
                || root.path("sequence").longValue() <= 0 || !root.path("leaseTimeoutSeconds").isIntegralNumber()
                || !root.path("leaseTimeoutSeconds").canConvertToInt()
                || root.path("leaseTimeoutSeconds").intValue() != 30) {
            throw new IOException("Invalid machine heartbeat response");
        }
        String session = root.path("centerSessionId").textValue();
        UUID uuid = UUID.fromString(session);
        if (!uuid.toString().equalsIgnoreCase(session)) {
            throw new IOException("Invalid center session identifier");
        }
        String serverLeaseId = null;
        if (root.has("leaseId")) {
            serverLeaseId = root.path("leaseId").textValue();
            if (serverLeaseId == null || serverLeaseId.length() != 36
                    || !UUID.fromString(serverLeaseId).toString().equals(serverLeaseId)) {
                throw new IOException("Invalid server lease identifier");
            }
        }
        return new Reply(uuid.toString(), root.path("sequence").longValue(), serverLeaseId);
    }

    private byte[] readBounded(InputStream input, int timeoutMillis, LongSupplier remainingNanos, int responseLimit)
            throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        long started = System.nanoTime();
        for (;;) {
            if (remainingNanos.getAsLong() <= 0
                    || System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) {
                throw new IOException("Machine response read deadline exceeded");
            }
            int count = input.read(buffer, 0, Math.min(buffer.length, responseLimit + 1 - output.size()));
            if (count < 0) { return output.toByteArray(); }
            if (output.size() + count > responseLimit) {
                throw new IOException("Machine response exceeds size limit");
            }
            output.write(buffer, 0, count);
        }
    }

    private static URL heartbeatUrl(URI center) {
        if (center == null || !"https".equalsIgnoreCase(center.getScheme()) || center.getHost() == null
                || center.getUserInfo() != null || center.getRawQuery() != null || center.getRawFragment() != null
                || center.getPort() == 0 || center.getPort() > 65535
                || !(center.getPath().isEmpty() || "/".equals(center.getPath()))) {
            throw new IllegalArgumentException("A credential-free HTTPS machine origin is required");
        }
        try { return center.resolve("/v1/heartbeat").toURL(); }
        catch (IOException invalid) { throw new IllegalArgumentException("Invalid machine origin"); }
    }

    private static void positive(Duration value) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("Machine channel durations must be positive");
        }
    }

    private static ScheduledThreadPoolExecutor scheduler(String name) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return executor;
    }

    static final class LeaseReceipt {
        final NodeLeaseCoordinator.Lease lease;
        final String centerEpoch;
        final long sequence;
        final String serverLeaseId;

        private LeaseReceipt(NodeLeaseCoordinator.Lease lease, long sequence, String serverLeaseId) {
            this.lease = lease;
            this.centerEpoch = lease.getCenterSessionId();
            this.sequence = sequence;
            this.serverLeaseId = serverLeaseId;
        }
    }

    private static final class Reply {
        private final String session;
        private final long sequence;
        private final String serverLeaseId;
        private Reply(String session, long sequence, String serverLeaseId) {
            this.session = session;
            this.sequence = sequence;
            this.serverLeaseId = serverLeaseId;
        }
    }

    /** Closes admission immediately; late I/O is bounded by timeouts and discarded. */
    @Override public void close() {
        synchronized (lifecycle) {
            if (closed) { return; }
            closed = true;
            revokeLocked();
        }
        heartbeats.shutdownNow();
        leaseTicks.shutdownNow();
    }
}
