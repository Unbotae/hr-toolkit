package com.hrtoolkit.console.platform.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CenterNodeRegistryTest {
    @TempDir
    Path state;

    @Test
    void recoversAfterNodeBindsButCenterLosesResponseAndRestarts() throws Exception {
        Path machine = state.resolve("center-machine");
        Path inventory = state.resolve("center-nodes.json");
        NodeEnrollmentClient real = new NodeEnrollmentClient(PeerIdentity.loadOrCreate(machine));
        CenterNodeRegistry.Transport disconnected = new CenterNodeRegistry.Transport() {
            private boolean interrupted;

            @Override public int enroll(URI address, String code) throws IOException, GeneralSecurityException {
                assertEquals(204, real.enroll(address, code));
                interrupted = true;
                throw new IOException("fixture dropped registration response");
            }
            @Override public int status(URI address, byte[] pin) throws IOException, GeneralSecurityException {
                if (interrupted) throw new IOException("fixture network remains interrupted");
                return real.status(address, pin);
            }
        };
        try (NodeEnrollmentServer node = NodeEnrollmentServer.open(
                new InetSocketAddress("127.0.0.1", 0), state.resolve("node"), Clock.systemUTC())) {
            URI address = URI.create("https://127.0.0.1:" + node.address().getPort());
            String code = node.registrationCode().get();
            CenterNodeRegistry first = new CenterNodeRegistry(inventory, disconnected);
            CenterNodeRegistry.NodeView pending = first.register("四川测试", address.toString(), code);
            assertFalse(pending.isRegistered());
            assertFalse(new String(Files.readAllBytes(inventory), StandardCharsets.UTF_8).contains(code));

            CenterNodeRegistry restarted = new CenterNodeRegistry(inventory,
                    new NodeEnrollmentClient(PeerIdentity.loadOrCreate(machine)));
            assertEquals(pending.getId(), restarted.list().get(0).getId());
            assertTrue(restarted.recover(pending.getId()).isRegistered());
            assertTrue(new CenterNodeRegistry(inventory, real).list().get(0).isRegistered());
            assertFalse(node.registrationCode().isPresent());
        }
    }

    @Test
    void addressAliasesReuseTheSameEntryAndDifferentPinsCannotReplaceIt() throws Exception {
        byte[] pin = new byte[32];
        byte[] other = new byte[32];
        other[0] = 2;
        String code = NodeEnrollmentCode.encode(pin, new byte[24]);
        String wrongPin = NodeEnrollmentCode.encode(other, new byte[24]);
        CenterNodeRegistry registry = new CenterNodeRegistry(state.resolve("center-nodes.json"), new CenterNodeRegistry.Transport() {
            @Override public int enroll(URI address, String code) { return 204; }
            @Override public int status(URI address, byte[] fingerprint) { return 204; }
        });
        CenterNodeRegistry.NodeView registered = registry.register("测试节点", "https://ToolKit.test:18443/", code);
        assertTrue(registered.isRegistered());
        assertEquals(registered.getId(), registry.register("测试节点", "https://toolkit.test:18443", code).getId());
        assertEquals(1, registry.list().size());
        assertThrows(IllegalArgumentException.class,
                () -> registry.register("测试节点", "https://toolkit.test:18443", wrongPin));
        assertThrows(IllegalArgumentException.class,
                () -> registry.register("测试节点", "https://toolkit.test:18443/api", code));
        assertThrows(IllegalArgumentException.class,
                () -> registry.register("测试节点", "http://toolkit.test:18443", code));
    }

    @Test
    void unmatchedNodeCertificateDoesNotReserveItsAddress() throws Exception {
        NodeEnrollmentClient client = new NodeEnrollmentClient(PeerIdentity.loadOrCreate(state.resolve("client")));
        CenterNodeRegistry registry = new CenterNodeRegistry(state.resolve("nodes.json"), client);
        try (NodeEnrollmentServer actual = NodeEnrollmentServer.open(
                new InetSocketAddress("127.0.0.1", 0), state.resolve("actual"), Clock.systemUTC());
             NodeEnrollmentServer another = NodeEnrollmentServer.open(
                     new InetSocketAddress("127.0.0.1", 0), state.resolve("another"), Clock.systemUTC())) {
            String address = "https://127.0.0.1:" + actual.address().getPort();
            assertThrows(IllegalArgumentException.class,
                    () -> registry.register("测试节点", address, another.registrationCode().get()));
            assertTrue(registry.list().isEmpty());
            assertTrue(registry.register("测试节点", address, actual.registrationCode().get()).isRegistered());
        }
    }
}
