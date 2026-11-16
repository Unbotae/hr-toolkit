package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.registration.*;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class NodeRuntimeTest {
    @TempDir Path root;

    @Test void acceptsSlowFirstEnrollmentOverPinnedTls() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(root.resolve("slow-center"));
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(identity.serverContext()));
        String token = String.join("", java.util.Collections.nCopies(43, "a"));
        server.createContext("/v1/pair", exchange -> {
            try {
                // Exercise the real client with a response beyond the background probe budget.
                Thread.sleep(2700);
                byte[] body = ("{\"nodeId\":\"slow-node\",\"credential\":\"" + token + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
            Path file = root.resolve("slow-node.yml");
            yaml.writeValue(file.toFile(), new ObjectMapper().createObjectNode()
                    .put("centerUrl", "https://127.0.0.1:" + server.getAddress().getPort())
                    .put("centerFingerprint", identity.fingerprint()).put("nodeId", "slow-node")
                    .put("pairingCode", token));
            try (NodeRuntime node = NodeRuntime.start(file)) {
                assertThat(yaml.readTree(file.toFile()).path("credential").asText()).isEqualTo(token);
                assertThat(yaml.readTree(file.toFile()).has("pairingCode")).isFalse();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test void nodeEnrollsOverPinnedTlsAndRestartsWithoutReusingInvitation() throws Exception {
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        TlsIdentity identity = TlsIdentity.loadOrCreate(root.resolve("center-identity"));
        try (ToolkitDatabase database = new ToolkitDatabase(root.resolve("center-data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(database);
            Invitation invitation = registration.createInvitation("测试节点", Duration.ofMinutes(5));
            try (MachineControlServer machine = new MachineControlServer(identity, registration)) {
                machine.start(new InetSocketAddress("127.0.0.1", 0));
                Path file = root.resolve("node.yml");
                Map<String, String> input = new LinkedHashMap<>();
                input.put("centerUrl", "https://127.0.0.1:" + machine.port());
                input.put("centerFingerprint", identity.fingerprint());
                input.put("nodeId", invitation.getNodeId());
                input.put("pairingCode", invitation.getCode());
                yaml.writeValue(file.toFile(), input);
                try (NodeRuntime node = NodeRuntime.start(file)) { awaitLease(node); }
                Path firstHistory = root.resolve("read-state").resolve(invitation.getNodeId()).resolve("metrics");
                assertThat(firstHistory).isDirectory();
                Invitation second = registration.createInvitation("第二节点", Duration.ofMinutes(5));
                input.put("nodeId", second.getNodeId()); input.put("pairingCode", second.getCode());
                Path secondFile = root.resolve("second-node.yml");
                yaml.writeValue(secondFile.toFile(), input);
                try (NodeRuntime node = NodeRuntime.start(secondFile)) { awaitLease(node); }
                Path secondHistory = root.resolve("read-state").resolve(second.getNodeId()).resolve("metrics");
                assertThat(secondHistory).isDirectory().isNotEqualTo(firstHistory);
                try (java.util.stream.Stream<Path> files = Files.list(firstHistory)) {
                    Path sampleFile = files.filter(p -> p.getFileName().toString().startsWith("metrics-")).findFirst().get();
                    assertThat(Files.readAllLines(sampleFile)).hasSize(1);
                }
                Map<?, ?> saved = yaml.readValue(file.toFile(), Map.class);
                assertThat(saved.containsKey("pairingCode")).isFalse();
                assertThat(registration.authenticate(invitation.getNodeId(), (String) saved.get("credential"))).isTrue();
                try (NodeRuntime node = NodeRuntime.start(file)) { awaitLease(node); }
                Path explicitWork = root.resolve("explicit-work");
                try (NodeRuntime node = NodeRuntime.start(file, com.hrtoolkit.console.platform.security.RuntimeEdition.REGULAR,
                        null, explicitWork)) { awaitLease(node); }
                assertThat(explicitWork.resolve("read-state").resolve(invitation.getNodeId()).resolve("metrics")).isDirectory();
            }
        }
    }

    private void awaitLease(NodeRuntime runtime) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!runtime.connector().currentLease().isPresent() && System.nanoTime() < until) Thread.sleep(10);
        assertThat(runtime.connector().currentLease()).isPresent();
    }
}
