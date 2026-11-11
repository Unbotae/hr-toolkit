package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskStore;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeCredential;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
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

    @Test void durableClaimRequiresAuthenticatedExecutorAndCurrentLeaseAcrossRestart() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        String firstEpoch;
        long firstSequence;
        NodeCredential executor;
        Path data = directory.resolve("data");
        AtomicLong clock = new AtomicLong();
        try (ToolkitDatabase db = MaintenanceDatabase.open(data)) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            executor = enroll(registration, "executor");
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            String task = queueTask(db, app.getNodeId(), operation);
            try (MachineControlServer regular = new MachineControlServer(identity, registration)) {
                regular.start(new InetSocketAddress("127.0.0.1", 0));
                assertThat(poll(regular, identity, executor, "unavailable", 1).path("status").asInt()).isEqualTo(404);
            }

            try (MachineControlServer server = claimServer(identity, registration, db, clock)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                JsonNode appHeartbeat = heartbeat(server, identity, app);
                firstEpoch = appHeartbeat.path("centerSessionId").asText();
                assertThat(poll(server, identity, app, firstEpoch, appHeartbeat.path("sequence").asLong())
                        .path("claim").isNull()).isTrue();
                assertThat(poll(server, identity, executor, firstEpoch, 1).path("status").asInt()).isEqualTo(409);

                JsonNode oldHeartbeat = heartbeat(server, identity, executor);
                JsonNode renewed = heartbeat(server, identity, executor);
                firstSequence = renewed.path("sequence").asLong();
                assertThat(poll(server, identity, executor, firstEpoch, oldHeartbeat.path("sequence").asLong())
                        .path("status").asInt()).isEqualTo(409);
                assertThat(poll(server, identity, executor, "old-epoch", firstSequence)
                        .path("status").asInt()).isEqualTo(409);
                assertThat(request(server, identity, "/v1/maintenance/claim", app.getCredential(),
                        claimRequest(executor, firstEpoch, firstSequence).toString()).path("status").asInt()).isEqualTo(401);
                ObjectNode ambiguous = claimRequest(executor, firstEpoch, firstSequence).put("targetId", "other-db");
                assertThat(request(server, identity, "/v1/maintenance/claim", executor.getCredential(),
                        ambiguous.toString()).path("status").asInt()).isEqualTo(400);

                clock.set(Duration.ofSeconds(30).toNanos());
                assertThat(poll(server, identity, executor, firstEpoch, firstSequence).path("status").asInt())
                        .isEqualTo(409);
                JsonNode live = heartbeat(server, identity, executor);
                firstSequence = live.path("sequence").asLong();
                JsonNode granted = poll(server, identity, executor, firstEpoch, firstSequence);
                assertThat(granted.path("status").asInt()).isEqualTo(200);
                assertThat(granted.path("leaseSequence").asLong()).isEqualTo(firstSequence);
                JsonNode claim = granted.path("claim");
                assertThat(claim.path("taskId").asText()).isEqualTo(task);
                assertThat(claim.path("dispatchId").asText()).isNotEmpty();
                assertThat(claim.path("executorNodeId").asText()).isEqualTo(executor.getNodeId());
                assertThat(claim.path("executorRevision").asLong()).isEqualTo(1);
                assertThat(claim.path("executorTargetId").asText()).isEqualTo("local-db");
                assertThat(claim.path("resourceId").asText()).isEqualTo("resource-a");
                assertThat(claim.path("operation").asText()).isEqualTo(operation.name());
                assertThat(claim.path("centerEpoch").asText()).isEqualTo(firstEpoch);
                assertThat(poll(server, identity, executor, firstEpoch, firstSequence).path("claim").isNull()).isTrue();
            }
        }

        try (ToolkitDatabase reopened = MaintenanceDatabase.open(data);
             MachineControlServer restarted = claimServer(identity, new NodeRegistrationService(reopened), reopened, clock)) {
            restarted.start(new InetSocketAddress("127.0.0.1", 0));
            assertThat(poll(restarted, identity, executor, firstEpoch, firstSequence).path("status").asInt())
                    .isEqualTo(409);
            JsonNode renewed = heartbeat(restarted, identity, executor);
            assertThat(renewed.path("centerSessionId").asText()).isNotEqualTo(firstEpoch);
            assertThat(poll(restarted, identity, executor, renewed.path("centerSessionId").asText(),
                    renewed.path("sequence").asLong()).path("claim").isNull()).isTrue();
        }
    }

    @Test void committedDispatchIsWithheldOnLeaseExpiryAndNeverReissued() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong clock = new AtomicLong();
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            NodeCredential executor = enroll(registration, "executor");
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            String taskId = queueTask(db, app.getNodeId(), operation);
            MaintenanceClaimEndpoint actual = new MaintenanceClaimEndpoint(new MaintenanceClaimStore(db));
            MachineControlServer.LeasedEndpoint endpoint = new MachineControlServer.LeasedEndpoint() {
                @Override public String path() { return actual.path(); }

                @Override public JsonNode poll(String nodeId, String centerEpoch, BooleanSupplier leaseCurrent)
                        throws SQLException {
                    JsonNode claim = actual.poll(nodeId, centerEpoch, leaseCurrent);
                    if (!claim.isNull()) {
                        assertThat(claim.path("taskId").asText()).isEqualTo(taskId);
                        clock.set(Duration.ofSeconds(30).toNanos());
                    }
                    return claim;
                }
            };
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, clock::get)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                JsonNode heartbeat = heartbeat(server, identity, executor);
                JsonNode reply = poll(server, identity, executor, heartbeat.path("centerSessionId").asText(),
                        heartbeat.path("sequence").asLong());
                assertThat(reply.path("status").asInt()).isEqualTo(409);
                assertThat(reply.has("claim")).isFalse();
                assertThat(reply.toString()).doesNotContain(taskId);

                JsonNode renewed = heartbeat(server, identity, executor);
                JsonNode replay = poll(server, identity, executor, renewed.path("centerSessionId").asText(),
                        renewed.path("sequence").asLong());
                assertThat(replay.path("status").asInt()).isEqualTo(200);
                assertThat(replay.path("claim").isNull()).isTrue();
            }
        }
    }

    private MachineControlServer claimServer(TlsIdentity identity, NodeRegistrationService registration,
                                             ToolkitDatabase db, AtomicLong clock) {
        return new MachineControlServer(identity, registration, new MaintenanceClaimEndpoint(new MaintenanceClaimStore(db)),
                clock::get);
    }

    private static NodeCredential enroll(NodeRegistrationService registration, String name) throws Exception {
        Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(1));
        return registration.pair(invitation.getNodeId(), invitation.getCode());
    }

    private static void publishRelationTarget(ToolkitDatabase db, NodeCredential app, NodeCredential executor,
                                              MaintenanceTaskRequest.Operation operation) throws SQLException {
        MaintenanceTargets targets = new MaintenanceTargets(db);
        targets.publishExecution(executor.getNodeId(), 0, Collections.singletonList(
                new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a")));
        targets.publishEntry(app.getNodeId(), 0, Collections.singletonList(
                new MaintenanceTargets.EntryTarget("db", operation, executor.getNodeId(), 1, "local-db")));
    }

    private static String queueTask(ToolkitDatabase db, String node, MaintenanceTaskRequest.Operation operation) {
        JdbcAccountRepository repo = new JdbcAccountRepository(db);
        AccountService accounts = new AccountService(repo, new SecretHasher(), ignored -> { });
        String admin = accounts.initializeAdministrator("admin", "fixture-admin-initial").getId();
        accounts.changeLoginPassword(admin, "fixture-admin-initial", "fixture-admin-login");
        accounts.setSecondaryPassword(admin, "fixture-admin-login", "fixture-admin-secondary");
        String operator = accounts.createOperator(admin, "operator", "fixture-operator-initial",
                Collections.singleton(node), Collections.singleton("db.relations")).getId();
        accounts.changeLoginPassword(operator, "fixture-operator-initial", "fixture-operator-login");
        accounts.setSecondaryPassword(operator, "fixture-operator-login", "fixture-operator-secondary");
        AccountService.SessionAuthorization login = accounts.authenticateForSession("operator", "fixture-operator-login");
        return new MaintenanceTaskStore(accounts, repo).admit(login,
                new MaintenanceTaskRequest(node, "db", 1, "fixture-request", operation)).getTaskId();
    }

    private JsonNode heartbeat(MachineControlServer server, TlsIdentity identity, NodeCredential node) throws Exception {
        return request(server, identity, "/v1/heartbeat", node.getCredential(),
                json.createObjectNode().put("nodeId", node.getNodeId()).toString());
    }

    private JsonNode poll(MachineControlServer server, TlsIdentity identity, NodeCredential node, String epoch, long seq)
            throws Exception {
        return request(server, identity, "/v1/maintenance/claim", node.getCredential(),
                claimRequest(node, epoch, seq).toString());
    }

    private ObjectNode claimRequest(NodeCredential node, String epoch, long seq) {
        return json.createObjectNode().put("nodeId", node.getNodeId()).put("centerSessionId", epoch).put("sequence", seq);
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
