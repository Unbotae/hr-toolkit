package com.hrtoolkit.console.platform.transport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeEnrollmentTest {
    @TempDir
    static Path identities;

    @TempDir
    Path state;

    private static PeerIdentity center;
    private static PeerIdentity otherCenter;
    private static final InetSocketAddress LOOPBACK = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);

    @BeforeAll
    static void createCenters() throws Exception {
        center = PeerIdentity.loadOrCreate(identities.resolve("center"));
        otherCenter = PeerIdentity.loadOrCreate(identities.resolve("other-center"));
    }

    @Test
    void enrollsOnceAndRestartsWithTheSameTrustedCenter() throws Exception {
        byte[] nodeFingerprint;
        String code;
        try (NodeEnrollmentServer node = open(Clock.systemUTC())) {
            code = node.registrationCode().get();
            nodeFingerprint = node.fingerprint();
            assertEquals(403, new NodeEnrollmentClient(center).status(address(node), nodeFingerprint));
            NodeEnrollmentClient client = new NodeEnrollmentClient(center);
            assertEquals(204, client.enroll(address(node), code));
            assertFalse(node.registrationCode().isPresent());
            assertEquals(204, client.status(address(node), nodeFingerprint));
            assertEquals(409, client.enroll(address(node), code));
            assertThrows(SSLException.class,
                    () -> new NodeEnrollmentClient(otherCenter).status(address(node), nodeFingerprint));
        }
        try (NodeEnrollmentServer restarted = open(Clock.systemUTC())) {
            assertArrayEquals(nodeFingerprint, restarted.fingerprint());
            assertFalse(restarted.registrationCode().isPresent());
            assertEquals(204, new NodeEnrollmentClient(center).status(address(restarted), nodeFingerprint));
            assertThrows(SSLException.class,
                    () -> new NodeEnrollmentClient(otherCenter).enroll(address(restarted), code));
        }
    }

    @Test
    void wrongCodeAndWrongNodeCannotClaimTheEnrollment() throws Exception {
        try (NodeEnrollmentServer node = open(Clock.systemUTC());
             NodeEnrollmentServer otherNode = NodeEnrollmentServer.open(LOOPBACK, state.resolve("other"), Clock.systemUTC())) {
            NodeEnrollmentClient client = new NodeEnrollmentClient(center);
            String correct = node.registrationCode().get();
            int index = correct.length() - 5;
            String invalid = correct.substring(0, index) + (correct.charAt(index) == 'A' ? 'B' : 'A')
                    + correct.substring(index + 1);
            assertEquals(403, client.enroll(address(node), invalid));
            assertThrows(SSLException.class, () -> client.enroll(address(otherNode), correct));
            assertEquals(204, client.enroll(address(node), correct));
            assertTrue(otherNode.registrationCode().isPresent());
        }
    }

    @Test
    void concurrentEnrollmentCanBindOnlyOneCenter() throws Exception {
        ExecutorService contenders = Executors.newFixedThreadPool(2);
        try (NodeEnrollmentServer node = open(Clock.systemUTC())) {
            URI address = address(node);
            String code = node.registrationCode().get();
            CountDownLatch start = new CountDownLatch(1);
            Future<Integer> first = contenders.submit(() -> raceEnrollment(center, address, code, start));
            Future<Integer> second = contenders.submit(() -> raceEnrollment(otherCenter, address, code, start));
            start.countDown();
            int firstResult = first.get(20, TimeUnit.SECONDS);
            int secondResult = second.get(20, TimeUnit.SECONDS);
            assertTrue((firstResult == 204 && secondResult == 403) || (firstResult == 403 && secondResult == 204));
        } finally {
            contenders.shutdownNow();
        }
    }

    private static int raceEnrollment(PeerIdentity client, URI address, String code, CountDownLatch start) throws Exception {
        if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("Enrollment race did not start");
        try {
            return new NodeEnrollmentClient(client).enroll(address, code);
        } catch (SSLException rejectedAfterPeerWasBound) {
            return 403;
        }
    }

    @Test
    void expiredCodeRequiresAnewNodeStartBeforeEnrollment() throws Exception {
        MutableClock clock = new MutableClock();
        String old;
        try (NodeEnrollmentServer node = open(clock)) {
            old = node.registrationCode().get();
            clock.now = clock.now.plus(Duration.ofMinutes(21));
            assertFalse(node.registrationCode().isPresent());
            assertEquals(403, new NodeEnrollmentClient(center).enroll(address(node), old));
        }
        try (NodeEnrollmentServer restarted = open(clock)) {
            String current = restarted.registrationCode().get();
            assertNotEquals(old, current);
            assertEquals(204, new NodeEnrollmentClient(center).enroll(address(restarted), current));
        }
    }

    @Test
    void localResetPreservesIdentityAndApplicationConfiguration() throws Exception {
        Path application = state.resolve("application.yml");
        byte[] configuration = "project: existing\n".getBytes(StandardCharsets.UTF_8);
        Files.write(application, configuration);
        byte[] originalFingerprint;
        try (NodeEnrollmentServer node = open(Clock.systemUTC())) {
            originalFingerprint = node.fingerprint();
            assertEquals(204, new NodeEnrollmentClient(center).enroll(address(node), node.registrationCode().get()));
        }
        NodeEnrollmentServer.resetBinding(state.resolve("channel"));
        assertArrayEquals(configuration, Files.readAllBytes(application));
        try (NodeEnrollmentServer restarted = open(Clock.systemUTC())) {
            assertArrayEquals(originalFingerprint, restarted.fingerprint());
            assertEquals(204, new NodeEnrollmentClient(otherCenter).enroll(
                    address(restarted), restarted.registrationCode().get()));
            assertThrows(SSLException.class,
                    () -> new NodeEnrollmentClient(center).status(address(restarted), originalFingerprint));
        }
    }

    private NodeEnrollmentServer open(Clock clock) throws Exception {
        return NodeEnrollmentServer.open(LOOPBACK, state.resolve("channel"), clock);
    }

    private static URI address(NodeEnrollmentServer node) throws Exception {
        InetSocketAddress address = node.address();
        return new URI("https", null, address.getAddress().getHostAddress(), address.getPort(), null, null, null);
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.now();

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
