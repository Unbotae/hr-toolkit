package com.hrtoolkit.console.platform.transport;

import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeConnectorTest {
    @TempDir static Path directory;
    private static TlsIdentity identity;
    private static final String NODE = "node-fixture";
    private static final String TOKEN = "fixture-machine-token";
    private static final String SESSION = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

    @BeforeAll
    static void createIdentity() throws Exception {
        identity = TlsIdentity.loadOrCreate(directory);
    }

    @Test
    void startsDormantAndAuthenticatesOverRealPinnedMachineChannel() throws Exception {
        AtomicReference<String> seenNode = new AtomicReference<>();
        AtomicReference<String> seenToken = new AtomicReference<>();
        try (MachineControlServer server = new MachineControlServer(identity, (node, token) -> {
            seenNode.set(node);
            seenToken.set(token);
            return NODE.equals(node) && TOKEN.equals(token);
        })) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            try (NodeConnector connector = connector(server, new AtomicLong())) {
                assertThat(connector.currentLease()).isEmpty();
                assertThatThrownBy(() -> connector.gate().register(null, "premature", () -> true))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(connector.heartbeatOnce()).isTrue();
                assertThat(connector.currentLease()).isPresent();
                assertThat(seenNode).hasValue(NODE);
                assertThat(seenToken).hasValue(TOKEN);
            }
        }
    }

    @Test
    void sameCenterRenewsWithoutConnectingAgainOrCancellingRunningJob() throws Exception {
        AtomicLong now = new AtomicLong();
        try (MachineControlServer server = server()) {
            try (NodeConnector connector = connector(server, now)) {
                assertThat(connector.heartbeatOnce()).isTrue();
                NodeLeaseCoordinator.Lease first = connector.currentLease().get();
                AtomicInteger cancellations = new AtomicInteger();
                connector.gate().register(first, "active", () -> { cancellations.incrementAndGet(); return true; });
                now.set(TimeUnit.SECONDS.toNanos(20));
                assertThat(connector.heartbeatOnce()).isTrue();
                assertThat(connector.currentLease().get()).isSameAs(first);
                now.set(TimeUnit.SECONDS.toNanos(49));
                connector.pollLease();
                assertThat(connector.currentLease()).isPresent();
                assertThat(cancellations).hasValue(0);
            }
        }
    }

    @Test
    void transientFailureDoesNotRenewOrImmediatelyRevokeAndExpiresAtThirtySeconds() throws Exception {
        AtomicBoolean unavailable = new AtomicBoolean();
        AtomicLong now = new AtomicLong();
        try (MachineControlServer server = new MachineControlServer(identity, (node, token) -> {
            if (unavailable.get()) { throw new IllegalStateException("temporary auth store failure"); }
            return true;
        })) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            try (NodeConnector connector = connector(server, now)) {
                assertThat(connector.heartbeatOnce()).isTrue();
                CountDownLatch cancelled = new CountDownLatch(1);
                connector.gate().register(connector.currentLease().get(), "read", () -> {
                    cancelled.countDown(); return true;
                });
                unavailable.set(true);
                now.set(TimeUnit.SECONDS.toNanos(29));
                assertThat(connector.heartbeatOnce()).isFalse();
                assertThat(connector.currentLease()).isPresent();
                now.set(TimeUnit.SECONDS.toNanos(30));
                connector.pollLease();
                assertThat(connector.currentLease()).isEmpty();
                assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(connector.gate().findJob("read").get().getState())
                        .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
            }
        }
    }

    @Test
    void revokedTokenImmediatelySleepsAndReauthenticationNeverResumesOldJobs() throws Exception {
        AtomicBoolean authorized = new AtomicBoolean(true);
        AtomicLong now = new AtomicLong();
        try (MachineControlServer server = new MachineControlServer(identity, (node, token) -> authorized.get())) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            try (NodeConnector connector = connector(server, now)) {
                assertThat(connector.heartbeatOnce()).isTrue();
                NodeLeaseCoordinator.Lease first = connector.currentLease().get();
                CountDownLatch cancelled = new CountDownLatch(1);
                connector.gate().register(first, "old", () -> { cancelled.countDown(); return true; });
                authorized.set(false);
                assertThat(connector.heartbeatOnce()).isFalse();
                assertThat(connector.currentLease()).isEmpty();
                assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
                authorized.set(true);
                assertThat(connector.heartbeatOnce()).isTrue();
                assertThat(connector.currentLease().get().getGeneration()).isGreaterThan(first.getGeneration());
                assertThat(connector.gate().complete(first, "old")).isFalse();
                assertThat(connector.gate().findJob("old").get().getState())
                        .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
            }
        }
    }

    @Test
    void newCenterRuntimeReplacesEpochAndFailsOldJobs() throws Exception {
        AtomicLong now = new AtomicLong();
        MachineControlServer firstServer = server();
        int port = firstServer.port();
        try (NodeConnector connector = connector(firstServer, now)) {
            assertThat(connector.heartbeatOnce()).isTrue();
            NodeLeaseCoordinator.Lease first = connector.currentLease().get();
            connector.gate().register(first, "old", () -> true);
            firstServer.close();
            try (MachineControlServer next = new MachineControlServer(identity, (node, token) -> true)) {
                next.start(new InetSocketAddress("127.0.0.1", port));
                assertThat(connector.heartbeatOnce()).isTrue();
                NodeLeaseCoordinator.Lease second = connector.currentLease().get();
                assertThat(second.getCenterSessionId()).isNotEqualTo(first.getCenterSessionId());
                assertThat(second.getGeneration()).isGreaterThan(first.getGeneration());
                assertThat(connector.gate().findJob("old").get().getState())
                        .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
            }
        } finally { firstServer.close(); }
    }

    @Test
    void failedPinNeverAuthenticatesOrGrantsLease() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        try (MachineControlServer server = new MachineControlServer(identity, (node, token) -> {
            requests.incrementAndGet(); return true;
        })) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            String wrong = identity.fingerprint().charAt(0) == '0'
                    ? "1" + identity.fingerprint().substring(1) : "0" + identity.fingerprint().substring(1);
            try (NodeConnector connector = new NodeConnector(base(server.port()), NODE, TOKEN, wrong)) {
                assertThat(connector.heartbeatOnce()).isFalse();
                assertThat(connector.currentLease()).isEmpty();
                assertThat(requests).hasValue(0);
            }
        }
    }

    @Test
    void repeatedResponseCannotRenewOrReviveExpiredLeaseButFreshAuthenticationCreatesNewEpoch() throws Exception {
        AtomicLong now = new AtomicLong();
        AtomicReference<String> body = new AtomicReference<>(heartbeat(1));
        try (TlsPeer peer = new TlsPeer(exchange -> reply(exchange, 200, body.get()))) {
            try (NodeConnector connector = new NodeConnector(base(peer.port()), NODE, TOKEN, identity.fingerprint(), now::get)) {
                assertThat(connector.heartbeatOnce()).isTrue();
                NodeLeaseCoordinator.Lease first = connector.currentLease().get();
                connector.gate().register(first, "old", () -> true);
                now.set(TimeUnit.SECONDS.toNanos(20));
                assertThat(connector.heartbeatOnce()).isFalse();
                now.set(TimeUnit.SECONDS.toNanos(30));
                connector.pollLease();
                assertThat(connector.heartbeatOnce()).isFalse();
                assertThat(connector.currentLease()).isEmpty();
                body.set(heartbeat(2));
                assertThat(connector.heartbeatOnce()).isTrue();
                assertThat(connector.currentLease().get().getGeneration()).isGreaterThan(first.getGeneration());
                assertThat(connector.gate().findJob("old").get().getState())
                        .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
            }
        }
    }

    @Test
    void rejectsMalformedAndOversizedResponsesWithoutGrantingInitialLease() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        try (TlsPeer peer = new TlsPeer(exchange -> reply(exchange, 200, body.get()))) {
            String[] invalid = {
                    "{}", "[]", heartbeat(0), heartbeat(1).replace(SESSION, "not-a-uuid"),
                    heartbeat(1).replace("30", "300"), heartbeat(1) + " {}",
                    heartbeat(1).replace("\"sequence\":1", "\"sequence\":1,\"sequence\":2"),
                    heartbeat(1) + new String(new char[65536]).replace('\0', ' ')
            };
            for (String response : invalid) {
                body.set(response);
                try (NodeConnector connector = new NodeConnector(base(peer.port()), NODE, TOKEN, identity.fingerprint())) {
                    assertThat(connector.heartbeatOnce()).isFalse();
                    assertThat(connector.currentLease()).isEmpty();
                }
            }
        }
    }

    @Test
    void refusesRedirectWithoutSendingTokenToAnotherPath() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        try (TlsPeer peer = new TlsPeer(exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().add("Location", "/redirected");
            reply(exchange, 302, heartbeat(1));
        })) {
            try (NodeConnector connector = new NodeConnector(base(peer.port()), NODE, TOKEN, identity.fingerprint())) {
                assertThat(connector.heartbeatOnce()).isFalse();
                assertThat(connector.currentLease()).isEmpty();
                assertThat(requests).hasValue(1);
            }
        }
    }

    @Test
    void independentLeaseTickExpiresWhileActualHeartbeatRequestIsBlocked() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        try (MachineControlServer server = new MachineControlServer(identity, (node, token) -> {
            if (requests.incrementAndGet() > 1) {
                blocked.countDown();
                awaitRelease(release);
            }
            return true;
        })) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            try (NodeConnector connector = new NodeConnector(base(server.port()), NODE, TOKEN, identity.fingerprint(),
                    Duration.ofMillis(250), Duration.ofSeconds(5), Duration.ofMillis(10), 2000, System::nanoTime)) {
                assertThat(connector.heartbeatOnce()).isTrue();
                connector.gate().register(connector.currentLease().get(), "read", () -> {
                    cancelled.countDown(); return true;
                });
                connector.start();
                connector.start();
                assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(connector.currentLease()).isEmpty();
                assertThat(release.getCount()).isEqualTo(1);
            } finally { release.countDown(); }
        }
    }

    @Test
    void closingDuringRequestDiscardsLateSuccessAndCancelsJobs() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try (MachineControlServer server = new MachineControlServer(identity, (node, token) -> {
            if (requests.incrementAndGet() > 1) { blocked.countDown(); awaitRelease(release); }
            return true;
        })) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            try (NodeConnector connector = connector(server, new AtomicLong())) {
                assertThat(connector.heartbeatOnce()).isTrue();
                CountDownLatch cancelled = new CountDownLatch(1);
                connector.gate().register(connector.currentLease().get(), "old", () -> {
                    cancelled.countDown(); return true;
                });
                Future<Boolean> response = caller.submit(connector::heartbeatOnce);
                assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
                connector.close();
                assertThat(connector.currentLease()).isEmpty();
                assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                assertThat(response.get(5, TimeUnit.SECONDS)).isFalse();
                assertThatThrownBy(connector::start).isInstanceOf(IllegalStateException.class);
            } finally { release.countDown(); }
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void successFromRequestStartedBeforeExpiryCannotReopenExpiredEpoch() throws Exception {
        AtomicLong now = new AtomicLong();
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try (MachineControlServer server = new MachineControlServer(identity, (node, token) -> {
            if (requests.incrementAndGet() == 2) { blocked.countDown(); awaitRelease(release); }
            return true;
        })) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            try (NodeConnector connector = connector(server, now)) {
                assertThat(connector.heartbeatOnce()).isTrue();
                NodeLeaseCoordinator.Lease first = connector.currentLease().get();
                connector.gate().register(first, "old", () -> true);
                Future<Boolean> response = caller.submit(connector::heartbeatOnce);
                assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
                now.set(TimeUnit.SECONDS.toNanos(30));
                connector.pollLease();
                release.countDown();
                assertThat(response.get(5, TimeUnit.SECONDS)).isFalse();
                assertThat(connector.currentLease()).isEmpty();
                assertThat(connector.heartbeatOnce()).isTrue();
                assertThat(connector.currentLease().get().getGeneration()).isGreaterThan(first.getGeneration());
                assertThat(connector.gate().findJob("old").get().getState())
                        .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
            } finally { release.countDown(); }
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void responseBodyReadHasBoundedTimeoutAndNeverGrantsLease() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try (TlsPeer peer = new TlsPeer(exchange -> {
            exchange.sendResponseHeaders(200, 1024);
            try { awaitRelease(release); }
            finally { exchange.close(); }
        })) {
            try (NodeConnector connector = new NodeConnector(base(peer.port()), NODE, TOKEN, identity.fingerprint())) {
                Future<Boolean> response = caller.submit(connector::heartbeatOnce);
                assertThat(response.get(5, TimeUnit.SECONDS)).isFalse();
                assertThat(connector.currentLease()).isEmpty();
                assertThat(release.getCount()).isEqualTo(1);
            } finally { release.countDown(); }
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void discardedResponseSequenceCannotBeReplayedToStartAnotherEpoch() throws Exception {
        AtomicLong now = new AtomicLong();
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> body = new AtomicReference<>(heartbeat(1));
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try (TlsPeer peer = new TlsPeer(exchange -> {
            if (requests.incrementAndGet() == 2) { blocked.countDown(); awaitRelease(release); }
            reply(exchange, 200, body.get());
        })) {
            try (NodeConnector connector = new NodeConnector(base(peer.port()), NODE, TOKEN, identity.fingerprint(), now::get)) {
                assertThat(connector.heartbeatOnce()).isTrue();
                body.set(heartbeat(2));
                Future<Boolean> response = caller.submit(connector::heartbeatOnce);
                assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
                now.set(TimeUnit.SECONDS.toNanos(30));
                connector.pollLease();
                release.countDown();
                assertThat(response.get(5, TimeUnit.SECONDS)).isFalse();
                assertThat(connector.heartbeatOnce()).isFalse();
                assertThat(connector.currentLease()).isEmpty();
                body.set(heartbeat(3));
                assertThat(connector.heartbeatOnce()).isTrue();
            } finally { release.countDown(); }
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void chunkedResponseBodyIsCappedAtSixtyFourKiB() throws Exception {
        AtomicReference<byte[]> body = new AtomicReference<>();
        try (TlsPeer peer = new TlsPeer(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) { output.write(body.get()); }
            finally { exchange.close(); }
        })) {
            for (int size : new int[] {65536, 65537}) {
                String prefix = heartbeat(1);
                body.set((prefix + new String(new char[size - prefix.length()]).replace('\0', ' '))
                        .getBytes(StandardCharsets.UTF_8));
                try (NodeConnector connector = new NodeConnector(base(peer.port()), NODE, TOKEN, identity.fingerprint())) {
                    assertThat(connector.heartbeatOnce()).isEqualTo(size == 65536);
                    assertThat(connector.currentLease().isPresent()).isEqualTo(size == 65536);
                }
            }
        }
    }

    @Test
    void rejectsPlainHttpAndCredentialsInUrlOrInvalidHeaderToken() {
        for (String address : new String[] {"http://127.0.0.1:1", "https://user:password@127.0.0.1:1",
                "https://127.0.0.1:1/?token=secret", "https://127.0.0.1:1/#secret"}) {
            assertThatThrownBy(() -> new NodeConnector(URI.create(address), NODE, TOKEN, identity.fingerprint()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new NodeConnector(base(1), NODE, "token\r\nOther: header", identity.fingerprint()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static NodeConnector connector(MachineControlServer server, AtomicLong now) throws Exception {
        return new NodeConnector(base(server.port()), NODE, TOKEN, identity.fingerprint(), now::get);
    }

    private static MachineControlServer server() throws Exception {
        MachineControlServer server = new MachineControlServer(identity,
                (node, token) -> NODE.equals(node) && TOKEN.equals(token));
        server.start(new InetSocketAddress("127.0.0.1", 0));
        return server;
    }

    private static URI base(int port) { return URI.create("https://127.0.0.1:" + port); }

    private static String heartbeat(long sequence) {
        return "{\"centerSessionId\":\"" + SESSION + "\",\"sequence\":" + sequence + ",\"leaseTimeoutSeconds\":30}";
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
        finally { exchange.close(); }
    }

    private static void awaitRelease(CountDownLatch release) {
        boolean interrupted = false;
        for (;;) {
            try { release.await(); break; }
            catch (InterruptedException ignored) { interrupted = true; }
        }
        if (interrupted) { Thread.currentThread().interrupt(); }
    }

    private static final class TlsPeer implements AutoCloseable {
        private final HttpsServer server;
        private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(8), new ThreadPoolExecutor.AbortPolicy());

        private TlsPeer(HttpHandler handler) throws Exception {
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            server.setHttpsConfigurator(new HttpsConfigurator(identity.serverContext()));
            server.setExecutor(executor);
            server.createContext("/", handler);
            server.start();
        }

        private int port() { return server.getAddress().getPort(); }

        @Override public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
