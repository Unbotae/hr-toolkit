package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

class CenterNodeRuntimeHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String PASSWORD = "fixture-ready-123";
    @TempDir Path root;

    @Test void browserEnrollmentAndTwoProductionNodeProcessesReturnOnlyTheirOwnSamples() throws Exception {
        List<Process> children = new ArrayList<>();
        try (CenterRuntime center = CenterRuntime.start(root.resolve("center"),
                new InetSocketAddress("127.0.0.1", 0), new InetSocketAddress("127.0.0.1", 0), "/toolkit")) {
            String origin = "http://127.0.0.1:" + center.browserPort() + "/toolkit";
            String initial = Files.readAllLines(root.resolve("center/bootstrap-admin.txt"), StandardCharsets.UTF_8).get(1);
            Reply manager = login(origin, "Administrator", initial);
            assertThat(call(origin, "POST", "/api/account/change-password", JSON.createObjectNode()
                    .put("currentPassword", initial).put("newPassword", PASSWORD), manager).status).isEqualTo(204);
            assertThat(call(origin, "POST", "/api/account/setup-secondary", JSON.createObjectNode()
                    .put("loginPassword", PASSWORD).put("secondaryPassword", "fixture-secondary"), manager).status).isEqualTo(204);
            List<String> ids = new ArrayList<>();
            List<String> secrets = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Reply invitation = call(origin, "POST", "/api/admin/nodes/invitations", JSON.createObjectNode().put("name", "Node " + i), manager);
                assertThat(invitation.status).as("production center exposes manager invitation route").isEqualTo(201);
                assertThat(invitation.cacheControl).isEqualTo("no-store");
                String id = invitation.json.path("nodeId").asText(); ids.add(id);
                secrets.add(invitation.json.path("code").asText());
                assertThat(invitation.json.path("fingerprint").asText()).isEqualTo(center.machineFingerprint());
                Reply download = call(origin, "POST", "/api/admin/nodes/" + id + "/enrollment", JSON.createObjectNode()
                        .put("centerUrl", "https://127.0.0.1:" + center.machinePort()).put("code", secrets.get(i)), manager);
                assertThat(download.status).isEqualTo(200);
                assertThat(download.disposition).isEqualTo("attachment; filename=\"node-enrollment.json\"");
                assertThat(download.cacheControl).isEqualTo("no-store");
                Path config = root.resolve("node-" + i + ".json"); Files.write(config, download.body);
                Path logs = Files.createDirectory(root.resolve("logs-" + i));
                Files.write(logs.resolve("运行.log"), ("NODE_"+i+" 112233 人员\n").getBytes(StandardCharsets.UTF_8));
                Path scope = root.resolve("scope-" + i + ".json");
                ObjectNode readPolicy = JSON.createObjectNode(); readPolicy.putObject("logRoots").put("application", logs.toString());
                Files.write(scope, JSON.writeValueAsBytes(readPolicy));
                Path log = root.resolve("node-" + i + ".log");
                Process child = new ProcessBuilder(javaExecutable(), "-Duser.name=R3A_NODE_" + i,
                        "-cp", System.getProperty("java.class.path"), NodeRuntimeChild.class.getName(), config.toString(), scope.toString())
                        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                children.add(child);
            }
            awaitOnline(origin, manager, ids, children);
            for (int i = 0; i < 2; i++) {
                JsonNode saved = new com.fasterxml.jackson.databind.ObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                        .readTree(root.resolve("node-" + i + ".json").toFile());
                assertThat(saved.has("pairingCode")).isFalse();
                secrets.add(saved.path("credential").asText());
                Path log = root.resolve("node-" + i + ".log");
                String evidence = awaitReadyLog(log);
                assertThat(evidence).contains("NODE_RUNTIME_READY pid=", "marker=R3A_NODE_" + i);
                System.out.println("R3a production child: " + evidence);
            }
            // The original invitation cannot start another runtime, even though a download can be regenerated.
            Path replay = root.resolve("replay.json");
            Files.write(replay, JSON.writeValueAsBytes(JSON.createObjectNode()
                    .put("centerUrl", "https://127.0.0.1:" + center.machinePort()).put("centerFingerprint", center.machineFingerprint())
                    .put("nodeId", ids.get(0)).put("pairingCode", secrets.get(0))));
            assertThatThrownBy(() -> com.hrtoolkit.console.bootstrap.NodeRuntime.start(replay)).isInstanceOf(IOException.class);
            Reply pending = call(origin, "POST", "/api/admin/nodes/invitations", JSON.createObjectNode().put("name", "wrong pin"), manager);
            assertThat(pending.status).isEqualTo(201);
            secrets.add(pending.json.path("code").asText());
            Path badPin = root.resolve("wrong-pin.json");
            Files.write(badPin, JSON.writeValueAsBytes(JSON.createObjectNode()
                    .put("centerUrl", "https://127.0.0.1:" + center.machinePort()).put("centerFingerprint", CenterNodeRoutesHttpTest.repeat('0',64))
                    .put("nodeId", pending.json.path("nodeId").asText()).put("pairingCode", pending.json.path("code").asText())));
            assertThatThrownBy(() -> com.hrtoolkit.console.bootstrap.NodeRuntime.start(badPin)).isInstanceOf(IOException.class);
            Reply created = call(origin, "POST", "/api/admin/accounts", JSON.createObjectNode().put("username", "reader")
                    .put("initialPassword", "fixture-initial").set("nodeIds", JSON.valueToTree(ids)), manager,
                    "host.read", "metrics.read", "logs.read");
            assertThat(created.status).isEqualTo(201);
            Reply reader = readyOperator(origin, "reader");
            JsonNode inventory = call(origin, "GET", "/api/nodes", null, reader).json;
            assertThat(inventory.size()).isEqualTo(2);
            assertThat(inventory.toString()).doesNotContain("fingerprint", "code", "credential", "initialized");
            List<String> logSourceIds = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Reply sample = call(origin, "GET", "/api/nodes/" + ids.get(i) + "/host-environment", null, reader);
                assertThat(sample.status).isEqualTo(200);
                assertThat(sample.json.path("nodeId").asText()).isEqualTo(ids.get(i));
                assertThat(sample.json.path("system").path("currentUser").asText()).isEqualTo("R3A_NODE_" + i);
                assertThat(sample.json.toString()).doesNotContain("inputArguments", "credential", "commands");
                assertThat(call(origin, "GET", "/api/nodes/" + ids.get(i) + "/host-environment", null, manager).status).isEqualTo(403);
                Reply metrics = call(origin, "GET", "/api/nodes/" + ids.get(i) + "/metrics/current", null, reader);
                assertThat(metrics.status).isEqualTo(200);
                assertThat(metrics.json.path("nodeId").asText()).isEqualTo(ids.get(i));
                assertThat(metrics.json.path("timestamp").asLong()).isPositive();
                Reply catalog = call(origin, "GET", "/api/nodes/" + ids.get(i) + "/logs/sources", null, reader);
                assertThat(catalog.status).isEqualTo(200);
                assertThat(catalog.json.path("nodeId").asText()).isEqualTo(ids.get(i));
                if (System.getProperty("os.name").equals("Linux")) {
                    assertThat(catalog.json.path("sources").size()).isEqualTo(1);
                    String source = catalog.json.path("sources").get(0).path("id").asText(); logSourceIds.add(source);
                    Reply chunk = call(origin, "GET", "/api/nodes/" + ids.get(i) + "/logs/"+source+"/chunk", null, reader);
                    assertThat(chunk.status).isEqualTo(200);
                    assertThat(new String(Base64.getDecoder().decode(chunk.json.path("dataBase64").asText()), StandardCharsets.UTF_8))
                            .isEqualTo("NODE_"+i+" 112233 人员\n");
                    assertThat(chunk.json.toString()).doesNotContain(root.toString());
                } else {
                    assertThat(catalog.json.path("sources").size()).isZero();
                    assertThat(catalog.json.path("roots").get(0).path("available").asBoolean()).isFalse();
                }
            }
            if (logSourceIds.size() == 2)
                assertThat(call(origin, "GET", "/api/nodes/"+ids.get(1)+"/logs/"+logSourceIds.get(0)+"/chunk", null, reader).status).isEqualTo(503);
            Reply revoked = call(origin, "POST", "/api/admin/nodes/" + ids.get(0) + "/revoke", JSON.createObjectNode(), manager);
            assertThat(revoked.status).isEqualTo(204);
            assertThat(call(origin, "POST", "/api/admin/nodes/" + ids.get(0) + "/revoke", JSON.createObjectNode(), manager).status).isEqualTo(204);
            assertThat(call(origin, "POST", "/api/admin/nodes/unknown/revoke", JSON.createObjectNode(), manager).status).isEqualTo(404);
            assertThat(call(origin, "GET", "/api/nodes/" + ids.get(0) + "/host-environment", null, reader).status).isEqualTo(503);
            JsonNode history = call(origin, "GET", "/api/admin/nodes", null, manager).json;
            assertThat(history.toString()).contains("REVOKED", "UNVERIFIED").doesNotContain("initialized", "code", "credential");
            for (String secret : secrets) for (int i = 0; i < 2; i++)
                assertThat(new String(Files.readAllBytes(root.resolve("node-" + i + ".log")), StandardCharsets.UTF_8)).doesNotContain(secret);
        } finally {
            for (Process child : children) {
                child.getOutputStream().close();
                if (!child.waitFor(10, TimeUnit.SECONDS)) { child.destroyForcibly(); assertThat(child.waitFor(5, TimeUnit.SECONDS)).isTrue(); }
                assertThat(child.isAlive()).isFalse();
            }
            if (!children.isEmpty()) System.out.println("R3a owned node process handles terminated: " + children.size());
        }
    }

    static String javaExecutable() {
        return Paths.get(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
    }
    static String awaitReadyLog(Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        do {
            String evidence = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).trim();
            if (evidence.contains("NODE_RUNTIME_READY pid=")) return evidence;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("production node did not publish its secret-free ready evidence within 5 seconds");
    }
    static Reply readyOperator(String origin, String username) throws Exception {
        Reply reply = login(origin, username, "fixture-initial");
        assertThat(call(origin, "POST", "/api/account/change-password", JSON.createObjectNode().put("currentPassword", "fixture-initial").put("newPassword", PASSWORD), reply).status).isEqualTo(204);
        assertThat(call(origin, "POST", "/api/account/setup-secondary", JSON.createObjectNode().put("loginPassword", PASSWORD).put("secondaryPassword", "fixture-secondary"), reply).status).isEqualTo(204);
        return reply;
    }
    static void awaitOnline(String origin, Reply manager, List<String> ids, List<Process> children) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        do {
            for (Process child : children) assertThat(child.isAlive()).as("production node child remains running while awaiting heartbeat").isTrue();
            JsonNode inventory = call(origin, "GET", "/api/admin/nodes", null, manager).json;
            int online = 0; for (JsonNode item : inventory) if (ids.contains(item.path("id").asText()) && item.path("online").asBoolean()) online++;
            if (online == ids.size()) return;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail("two production NodeRuntime children did not both record authenticated TLS heartbeats within 20 seconds");
    }
    static Reply login(String origin, String username, String password) throws Exception {
        Reply reply = call(origin, "POST", "/api/auth/login", JSON.createObjectNode().put("username", username).put("password", password), null);
        assertThat(reply.status).isEqualTo(200); return reply;
    }
    static Reply call(String origin, String method, String path, JsonNode body, Reply session, String... features) throws Exception {
        if (features.length > 0) ((ObjectNode) body).set("features", JSON.valueToTree(features));
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + path).openConnection();
        connection.setRequestMethod(method); connection.setConnectTimeout(3000); connection.setReadTimeout(15000);
        if (session != null) { connection.setRequestProperty("Cookie", session.cookie); connection.setRequestProperty("X-CSRF-Token", session.csrf); }
        if (body != null) { connection.setRequestProperty("Content-Type", "application/json"); connection.setDoOutput(true);
            try (OutputStream output = connection.getOutputStream()) { output.write(JSON.writeValueAsBytes(body)); } }
        int status = connection.getResponseCode(); byte[] bytes;
        InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            if (input != null) { byte[] buffer = new byte[4096]; int count; while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count); }
            bytes = output.toByteArray();
        }
        Reply reply = new Reply(status, bytes, connection.getHeaderField("Set-Cookie"), connection.getHeaderField("Cache-Control"), connection.getHeaderField("Content-Disposition"));
        connection.disconnect(); return reply;
    }
    static final class Reply {
        final int status; final byte[] body; final JsonNode json; final String cookie, csrf, cacheControl, disposition;
        Reply(int status, byte[] body, String cookie, String cacheControl, String disposition) throws IOException {
            this.status = status; this.body = body; json = body.length == 0 ? JSON.createObjectNode() : JSON.readTree(body);
            this.cookie = cookie == null ? "" : cookie.split(";", 2)[0]; csrf = json.path("csrfToken").asText();
            this.cacheControl = cacheControl; this.disposition = disposition;
        }
    }
}
