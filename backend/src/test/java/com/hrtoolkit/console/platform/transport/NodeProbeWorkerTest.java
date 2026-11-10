package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeCredential;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeProbeWorkerTest {
    @TempDir static Path identityDirectory;
    @TempDir Path directory;
    private static TlsIdentity identity;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NODE = "node-b";
    private static final String TOKEN = "fixture-node-token";

    @BeforeAll static void identity() throws Exception { identity = TlsIdentity.loadOrCreate(identityDirectory); }

    @Test
    void runtimeCanUseCenterFirstSupplierApi() throws Exception {
        try (Fixture fixture = new Fixture()) {
            java.util.function.Supplier<JsonNode> supplier = () -> sample("runtime-supplier");
            try (NodeProbeWorker worker = new NodeProbeWorker(fixture.origin, NODE, TOKEN, identity.fingerprint(),
                    fixture.connector, supplier)) {
                fixture.connector.heartbeatOnce();
                NodeProbeBroker.Request request = fixture.broker.request(NODE);
                assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(request.getResult().get().path("system").path("hostname").asText()).isEqualTo("runtime-supplier");
            }
        }
    }

    @Test void startedWorkerDrainsQueuedReadsWithoutOneSecondPerReadOrIdlePollStorm() throws Exception {
        try (Fixture fixture = new Fixture(); NodeProbeWorker worker = new NodeProbeWorker(fixture.connector,
                fixture.origin, NODE, TOKEN, identity.fingerprint(), (operation, arguments) -> JSON.createObjectNode().put("ok", true))) {
            assertThat(fixture.connector.heartbeatOnce()).isTrue();
            java.util.List<CompletableFuture<JsonNode>> reads = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) reads.add(fixture.broker.request(NODE, NodeReadOperation.LOG_CHUNK,
                    JSON.createObjectNode().put("sourceId", java.util.UUID.randomUUID().toString()).put("offset", 0).put("limit", 1)).getResult());
            worker.start();
            CompletableFuture.allOf(reads.toArray(new CompletableFuture<?>[0])).get(2500, TimeUnit.MILLISECONDS);
            for (CompletableFuture<JsonNode> read : reads) assertThat(read.get().path("ok").asBoolean()).isTrue();
            int requests = fixture.requests.get();
            Thread.sleep(150);
            assertThat(fixture.requests.get()).isLessThanOrEqualTo(requests + 2);
        }
    }

    @Test
    void realTlsRegisteredNodeReturnsTargetSampleNotCenterAndRecordsHeartbeat() throws Exception {
        AtomicLong now = new AtomicLong();
        try (ToolkitDatabase db = new ToolkitDatabase(directory.resolve("data"));
             NodeProbeBroker broker = new NodeProbeBroker(now::get)) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            Invitation invitation = registration.createInvitation("node-b", Duration.ofMinutes(5));
            NodeCredential credential = registration.pair(invitation.getNodeId(), invitation.getCode());
            try (MachineControlServer server = new MachineControlServer(identity, registration, broker)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                URI center = origin(server.port());
                try (NodeConnector connector = new NodeConnector(center, credential.getNodeId(), credential.getCredential(),
                        identity.fingerprint(), now::get);
                     NodeProbeWorker worker = new NodeProbeWorker(connector, center, credential.getNodeId(),
                             credential.getCredential(), identity.fingerprint(), () -> sample("target-node-b"))) {
                    assertThat(registration.listInventory().get(0).getLastSeenAt()).isNull();
                    assertThat(connector.heartbeatOnce()).isTrue();
                    assertThat(registration.listInventory().get(0).getLastSeenAt()).isNotNull();
                    NodeProbeBroker.Request unrelated = broker.request("node-a");
                    NodeProbeBroker.Request request = broker.request(credential.getNodeId());
                    assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(request.getResult().get().path("system").path("hostname").asText()).isEqualTo("target-node-b");
                    assertThat(unrelated.getResult().isDone()).isFalse();
                    assertThat(request.getResult().get().toString()).doesNotContain(credential.getCredential());
                }
            }
        }
    }

    @Test
    void productionProbeUsesExistingHostEnvironmentShapeWithoutShellCommands() throws Exception {
        try (Fixture fixture = new Fixture();
             NodeProbeWorker worker = new NodeProbeWorker(fixture.connector, fixture.origin, NODE, TOKEN, identity.fingerprint())) {
            assertThat(fixture.connector.heartbeatOnce()).isTrue();
            NodeProbeBroker.Request request = fixture.broker.request(NODE);
            assertThat(worker.pollOnce().get(10, TimeUnit.SECONDS)).isTrue();
            JsonNode result = request.getResult().get();
            assertThat(result.path("system").isObject()).isTrue();
            assertThat(result.path("hardware").path("cpuCores").asInt()).isPositive();
            assertThat(result.path("javaRuntime").path("version").asText()).isEqualTo(System.getProperty("java.version"));
            assertThat(result.path("collectedAt").isTextual()).isTrue();
            assertThat(result.has("commands")).isFalse();
            assertThat(result.path("javaRuntime").has("inputArguments")).isFalse();
        }
    }

    @Test
    void doesNotClaimOrSampleBeforeAuthenticatedLeaseAndDoesNothingOnEmptyQueue() throws Exception {
        AtomicInteger samples = new AtomicInteger();
        try (Fixture fixture = new Fixture();
             NodeProbeWorker worker = fixture.worker(() -> { samples.incrementAndGet(); return sample("b"); })) {
            NodeProbeBroker.Request request = fixture.broker.request(NODE);
            assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(fixture.requests).hasValue(0);
            assertThat(fixture.broker.poll(NODE)).contains(request);
            fixture.broker.complete(NODE, request.getId(), sample("removed"));
            assertThat(fixture.connector.heartbeatOnce()).isTrue();
            assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(samples).hasValue(0);
        }
    }

    @Test
    void collectionFailureIsSanitizedAndDeliveredAsFailedObject() throws Exception {
        try (Fixture fixture = new Fixture();
             NodeProbeWorker worker = fixture.worker(() -> { throw new IOException("password=never-publish-this"); })) {
            fixture.connector.heartbeatOnce();
            NodeProbeBroker.Request request = fixture.broker.request(NODE);
            assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isTrue();
            JsonNode result = request.getResult().get();
            assertThat(result.path("failed").asBoolean()).isTrue();
            assertThat(result.path("message").asText()).isEqualTo("\u91c7\u96c6\u5931\u8d25");
            assertThat(result.toString()).doesNotContain("never-publish-this", "password", TOKEN);
        }
    }

    @Test
    void leaseExpiryCancelsUncooperativeSampleAndNoResultRequestIsSent() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Fixture fixture = new Fixture();
             NodeProbeWorker worker = fixture.worker(() -> {
                 entered.countDown(); awaitRelease(release); return sample("late-b");
             })) {
            fixture.connector.heartbeatOnce();
            fixture.broker.request(NODE);
            CompletableFuture<Boolean> work = worker.pollOnce();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            fixture.now.set(TimeUnit.SECONDS.toNanos(30));
            fixture.connector.pollLease();
            release.countDown();
            assertThat(work.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(fixture.requests).hasValue(2);
            assertThat(fixture.connector.currentLease()).isEmpty();
        } finally { release.countDown(); }
    }

    @Test
    void localTenSecondDeadlineDiscardsLateSampleEvenWhileLeaseIsActive() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Fixture fixture = new Fixture();
             NodeProbeWorker worker = fixture.worker(() -> {
                 entered.countDown(); awaitRelease(release); return sample("expired-probe");
             })) {
            fixture.connector.heartbeatOnce();
            NodeProbeBroker.Request request = fixture.broker.request(NODE);
            CompletableFuture<Boolean> work = worker.pollOnce();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            fixture.now.set(TimeUnit.SECONDS.toNanos(10));
            release.countDown();
            assertThat(work.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(fixture.requests).hasValue(2);
            assertThat(fixture.connector.currentLease()).isPresent();
            fixture.broker.expire();
            assertThat(request.getResult().isCompletedExceptionally()).isTrue();
        } finally { release.countDown(); }
    }

    @Test
    void blockedProbeCannotBlockHeartbeatTickOrAccumulateMoreClaims() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger samples = new AtomicInteger();
        try (Fixture fixture = new Fixture(Duration.ofMillis(50));
             NodeProbeWorker worker = fixture.worker(() -> {
                 samples.incrementAndGet(); entered.countDown(); awaitRelease(release); return sample("b");
             })) {
            fixture.connector.heartbeatOnce();
            NodeLeaseCoordinator.Lease lease = fixture.connector.currentLease().get();
            NodeProbeBroker.Request request = fixture.broker.request(NODE);
            worker.start();
            worker.start();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 100; i++) { assertThat(worker.pollOnce().get()).isFalse(); }
            fixture.connector.start();
            assertThat(fixture.repeatedHeartbeats.await(2, TimeUnit.SECONDS)).isTrue();
            fixture.connector.pollLease();
            assertThat(fixture.connector.currentLease().get()).isSameAs(lease);
            assertThat(samples).hasValue(1);
            assertThat(fixture.requests.get()).isGreaterThanOrEqualTo(4);
            assertThat(release.getCount()).isEqualTo(1);
            release.countDown();
            assertThat(request.getResult().get(5, TimeUnit.SECONDS).path("system").path("hostname").asText()).isEqualTo("b");
        } finally { release.countDown(); }
    }

    @Test
    void closeDiscardsLateResultAndDoesNotCloseConnector() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Fixture fixture = new Fixture();
             NodeProbeWorker worker = fixture.worker(() -> {
                 entered.countDown(); awaitRelease(release); return sample("late");
             })) {
            fixture.connector.heartbeatOnce();
            fixture.broker.request(NODE);
            CompletableFuture<Boolean> work = worker.pollOnce();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            worker.close();
            release.countDown();
            assertThat(work.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(fixture.requests).hasValue(2);
            assertThat(fixture.connector.currentLease()).isPresent();
            assertThat(worker.pollOnce().get()).isFalse();
            assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
        } finally { release.countDown(); }
    }

    @Test
    void wrongPinOrWrongCredentialCannotClaimOrSample() throws Exception {
        AtomicInteger samples = new AtomicInteger();
        try (Fixture fixture = new Fixture()) {
            fixture.connector.heartbeatOnce();
            NodeProbeBroker.Request request = fixture.broker.request(NODE);
            String pin = identity.fingerprint();
            String wrong = (pin.charAt(0) == '0' ? "1" : "0") + pin.substring(1);
            try (NodeProbeWorker worker = new NodeProbeWorker(fixture.connector, fixture.origin, NODE, TOKEN, wrong,
                    () -> { samples.incrementAndGet(); return sample("forbidden"); })) {
                assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isFalse();
            }
            try (NodeProbeWorker worker = new NodeProbeWorker(fixture.connector, fixture.origin, NODE, "wrong-token", pin,
                    () -> { samples.incrementAndGet(); return sample("forbidden"); })) {
                assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isFalse();
            }
            assertThat(samples).hasValue(0);
            assertThat(fixture.broker.poll(NODE)).contains(request);
        }
    }

    @Test
    void sameCenterNewLocalEpochDoesNotAcceptOldSamples() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Fixture fixture = new Fixture(); NodeProbeWorker worker = fixture.worker(() -> {
            entered.countDown(); awaitRelease(release); return sample("old-epoch");
        })) {
            fixture.connector.heartbeatOnce();
            NodeLeaseCoordinator.Lease first = fixture.connector.currentLease().get();
            fixture.broker.request(NODE);
            CompletableFuture<Boolean> work = worker.pollOnce();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            fixture.now.set(TimeUnit.SECONDS.toNanos(30));
            fixture.connector.pollLease();
            assertThat(fixture.connector.heartbeatOnce()).isTrue();
            NodeLeaseCoordinator.Lease second = fixture.connector.currentLease().get();
            assertThat(second.getCenterSessionId()).isEqualTo(first.getCenterSessionId());
            assertThat(second).isNotSameAs(first);
            release.countDown();
            assertThat(work.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(fixture.requests).hasValue(3);
        } finally { release.countDown(); }
    }

    @Test
    void failedLocalCompletionPreventsPostingEvenWithAnActiveLease() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Fixture fixture = new Fixture(); NodeProbeWorker worker = fixture.worker(() -> {
            entered.countDown(); awaitRelease(release); return sample("discarded");
        })) {
            fixture.connector.heartbeatOnce();
            NodeLeaseCoordinator.Lease lease = fixture.connector.currentLease().get();
            NodeProbeBroker.Request request = fixture.broker.request(NODE);
            CompletableFuture<Boolean> work = worker.pollOnce();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.connector.gate().complete(lease, "probe-" + lease.getGeneration() + "-" + request.getId())).isTrue();
            release.countDown();
            assertThat(work.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(fixture.requests).hasValue(2);
        } finally { release.countDown(); }
    }

    @Test
    void serverConflictIsNotSuccessAndIsNeverRetried() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.connector.heartbeatOnce();
            NodeProbeBroker.Request request = fixture.broker.request(NODE);
            try (NodeProbeWorker worker = fixture.worker(() -> {
                assertThat(fixture.broker.complete(NODE, request.getId(), sample("already-accepted"))).isTrue();
                return sample("duplicate");
            })) {
                assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isFalse();
                assertThat(fixture.requests).hasValue(3);
                assertThat(request.getResult().get().path("system").path("hostname").asText()).isEqualTo("already-accepted");
            }
        }
    }

    @Test
    void wrongCenterEpochCannotClaimAndSamplerIsNeverCalled() throws Exception {
        AtomicInteger samples = new AtomicInteger();
        try (Fixture fixture = new Fixture();
             NodeProbeBroker otherBroker = new NodeProbeBroker(fixture.now::get);
             MachineControlServer other = new MachineControlServer(identity, (node, token) -> true, otherBroker)) {
            fixture.connector.heartbeatOnce();
            other.start(new InetSocketAddress("127.0.0.1", 0));
            NodeProbeBroker.Request request = otherBroker.request(NODE);
            try (NodeProbeWorker worker = new NodeProbeWorker(fixture.connector, origin(other.port()), NODE, TOKEN,
                    identity.fingerprint(), () -> { samples.incrementAndGet(); return sample("wrong-center"); })) {
                assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isFalse();
                assertThat(samples).hasValue(0);
                assertThat(otherBroker.poll(NODE)).contains(request);
            }
        }
    }

    @Test
    void oversizedOrNonObjectSampleReportsFailureWithoutTruncating() throws Exception {
        for (JsonNode result : new JsonNode[] {JSON.createArrayNode(), JSON.createObjectNode().put("large",
                new String(new char[65536]).replace('\0', 'x'))}) {
            try (Fixture fixture = new Fixture(); NodeProbeWorker worker = fixture.worker(() -> result)) {
                fixture.connector.heartbeatOnce();
                NodeProbeBroker.Request request = fixture.broker.request(NODE);
                assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(request.getResult().get().path("failed").asBoolean()).isTrue();
                assertThat(request.getResult().get().has("large")).isFalse();
            }
        }
    }

    @Test
    void rejectsRedirectOrOversizedResponseWithoutSampling() throws Exception {
        AtomicInteger samples = new AtomicInteger();
        try (Fixture fixture = new Fixture()) {
            fixture.connector.heartbeatOnce();
            for (int status : new int[] {302, 200}) {
                AtomicInteger requests = new AtomicInteger();
                HttpsServer peer = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
                ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<Runnable>(2), new ThreadPoolExecutor.AbortPolicy());
                peer.setExecutor(executor);
                peer.setHttpsConfigurator(new HttpsConfigurator(identity.serverContext()));
                peer.createContext("/", exchange -> {
                    requests.incrementAndGet();
                    exchange.getResponseHeaders().add("Location", "/other");
                    byte[] bytes = new String(new char[65537]).replace('\0', ' ').getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, bytes.length);
                    try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
                    finally { exchange.close(); }
                });
                peer.start();
                try (NodeProbeWorker worker = new NodeProbeWorker(fixture.connector, origin(peer.getAddress().getPort()),
                        NODE, TOKEN, identity.fingerprint(), () -> { samples.incrementAndGet(); return sample("wrong"); })) {
                    assertThat(worker.pollOnce().get(5, TimeUnit.SECONDS)).isFalse();
                    assertThat(requests).hasValue(1);
                    assertThat(samples).hasValue(0);
                } finally { peer.stop(0); executor.shutdownNow(); }
            }
        }
    }

    private static JsonNode sample(String hostname) {
        return JSON.createObjectNode().set("system", JSON.createObjectNode().put("hostname", hostname));
    }

    private static URI origin(int port) { return URI.create("https://127.0.0.1:" + port); }

    private static void awaitRelease(CountDownLatch release) {
        boolean interrupted = false;
        for (;;) {
            try { release.await(); break; }
            catch (InterruptedException ignored) { interrupted = true; }
        }
        if (interrupted) { Thread.currentThread().interrupt(); }
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicLong now = new AtomicLong();
        private final AtomicInteger requests = new AtomicInteger();
        private final CountDownLatch repeatedHeartbeats = new CountDownLatch(2);
        private final NodeProbeBroker broker = new NodeProbeBroker(now::get);
        private final MachineControlServer server;
        private final NodeConnector connector;
        private final URI origin;

        private Fixture() throws Exception { this(NodeConnector.DEFAULT_HEARTBEAT_INTERVAL); }

        private Fixture(Duration heartbeatInterval) throws Exception {
            server = new MachineControlServer(identity, (node, token) -> {
                if (requests.incrementAndGet() >= 3) { repeatedHeartbeats.countDown(); }
                return NODE.equals(node) && TOKEN.equals(token);
            }, broker);
            server.start(new InetSocketAddress("127.0.0.1", 0));
            origin = origin(server.port());
            connector = new NodeConnector(origin, NODE, TOKEN, identity.fingerprint(), Duration.ofSeconds(30),
                    heartbeatInterval, Duration.ofMillis(10), 2000, now::get);
        }

        private NodeProbeWorker worker(NodeProbeWorker.Probe probe) throws Exception {
            return new NodeProbeWorker(connector, origin, NODE, TOKEN, identity.fingerprint(), probe,
                    Duration.ofMillis(10), now::get);
        }

        @Override public void close() { connector.close(); server.close(); broker.close(); }
    }
}
