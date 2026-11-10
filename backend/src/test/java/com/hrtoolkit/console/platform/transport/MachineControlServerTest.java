package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.net.ssl.HttpsURLConnection;
import java.net.URL;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

class MachineControlServerTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test void hostProbeClaimsAndResultsAreBoundToAuthenticatedNodeAndCenterEpoch() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory);
        NodeProbeBroker broker = new NodeProbeBroker(System::nanoTime);
        try (MachineControlServer server = new MachineControlServer(identity,
                (node, token) -> "node-b".equals(node) && "fixture-node-token".equals(token), broker)) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            JsonNode heartbeat = post(server, identity, "fixture-node-token");
            String epoch = heartbeat.path("centerSessionId").asText();
            NodeProbeBroker.Request pending = broker.request("node-b");
            String poll = json.createObjectNode().put("nodeId", "node-b").put("centerSessionId", epoch).toString();
            JsonNode claimed = request(server, identity, "/v1/probe/poll", "fixture-node-token", poll);
            assertThat(claimed.path("request").path("id").asText()).isEqualTo(pending.getId());
            com.fasterxml.jackson.databind.node.ObjectNode result = json.createObjectNode().put("nodeId", "node-b")
                    .put("centerSessionId", "wrong-epoch").put("requestId", pending.getId());
            result.set("result", json.createObjectNode().put("hostname", "target-b"));
            assertThat(request(server, identity, "/v1/probe/result", "fixture-node-token", result.toString()).path("status").asInt()).isEqualTo(409);
            result.put("centerSessionId", epoch);
            assertThat(request(server, identity, "/v1/probe/result", "fixture-node-token", result.toString()).path("status").asInt()).isEqualTo(200);
            assertThat(pending.getResult().get().path("hostname").asText()).isEqualTo("target-b");
        } finally { broker.close(); }
    }

    @Test void rejectsAmbiguousMachineIdentityFields() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory);
        try (MachineControlServer server = new MachineControlServer(identity, (node, token) -> true)) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            assertThat(request(server, identity, "/v1/heartbeat", "fixture-token",
                    "{\"nodeId\":\"node-a\",\"nodeId\":\"node-b\"}").path("status").asInt()).isEqualTo(400);
        }
    }

    @Test void enrollmentUsesPinnedTlsAndCannotReplayOneTimeCode() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        try (com.hrtoolkit.console.platform.store.ToolkitDatabase database =
                     new com.hrtoolkit.console.platform.store.ToolkitDatabase(directory.resolve("data"))) {
            com.hrtoolkit.console.platform.registration.NodeRegistrationService registration =
                    new com.hrtoolkit.console.platform.registration.NodeRegistrationService(database);
            com.hrtoolkit.console.platform.registration.Invitation invitation = registration.createInvitation("应用节点", java.time.Duration.ofMinutes(5));
            try (MachineControlServer server = new MachineControlServer(identity, registration)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                String request = json.createObjectNode().put("nodeId", invitation.getNodeId()).put("code", invitation.getCode()).toString();
                JsonNode paired = request(server, identity, "/v1/pair", "", request);
                assertThat(paired.path("status").asInt()).isEqualTo(200);
                assertThat(registration.authenticate(invitation.getNodeId(), paired.path("credential").asText())).isTrue();
                assertThat(request(server, identity, "/v1/pair", "", request).path("status").asInt()).isEqualTo(401);
            }
        }
    }

    @Test void actualTlsChannelAuthenticatesNodeAndBindsHeartbeatToCenterGeneration() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory);
        try (MachineControlServer server = new MachineControlServer(identity,
                (node, token) -> "node-b".equals(node) && "fixture-node-token".equals(token))) {
            server.start(new InetSocketAddress("127.0.0.1", 0));
            assertThat(post(server, identity, "wrong-token").get("status").asInt()).isEqualTo(401);
            JsonNode first = post(server, identity, "fixture-node-token");
            JsonNode second = post(server, identity, "fixture-node-token");
            assertThat(first.get("status").asInt()).isEqualTo(200);
            assertThat(first.get("centerSessionId").asText()).isEqualTo(second.get("centerSessionId").asText());
            assertThat(second.get("sequence").asLong()).isGreaterThan(first.get("sequence").asLong());
            assertThat(first.toString()).doesNotContain("fixture-node-token");
        }
    }

    private JsonNode post(MachineControlServer server, TlsIdentity identity, String token) throws Exception {
        return request(server, identity, "/v1/heartbeat", token, "{\"nodeId\":\"node-b\"}");
    }

    private JsonNode request(MachineControlServer server, TlsIdentity identity, String path, String token, String payload) throws Exception {
        URL url = new URL("https://127.0.0.1:" + server.port() + path);
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        connection.setSSLSocketFactory(TlsIdentity.pinnedClient(identity.fingerprint()).getSocketFactory());
        // Machine identity is the explicitly pinned certificate, not a public DNS name.
        connection.setHostnameVerifier((host, session) -> true);
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(3000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Authorization", "Bearer " + token);
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        try {
            try (java.io.OutputStream out = connection.getOutputStream()) { out.write(body); }
            int status = connection.getResponseCode();
            try (java.io.InputStream in = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                com.fasterxml.jackson.databind.node.ObjectNode result = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(in);
                result.put("status", status);
                return result;
            }
        } finally { connection.disconnect(); }
    }
}
