package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResultStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResultEndpoint;
import com.hrtoolkit.console.platform.maintenance.JdbcRelationOverview;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceOfferEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceQueueRetirement;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskStore;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeCredential;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.MaintenanceNodeDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.Duration;
import java.net.URI;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import javax.net.ssl.HttpsURLConnection;
import java.net.URL;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

class MachineControlServerTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test void nodeObservationExchangeReturnsAResultThroughThePinnedTlsLease() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory);
        AtomicReference<JsonNode> submission = new AtomicReference<>();
        MachineControlServer.LeasedEndpoint observation = new MachineControlServer.LeasedEndpoint() {
            @Override public String path() { return MachineControlServer.OBSERVATION_PATH; }
            @Override public boolean requiresPayload() { return true; }
            @Override public boolean permitsRenewal() { return true; }
            @Override public JsonNode poll(String node, String epoch, BooleanSupplier eligible) {
                throw new AssertionError();
            }
            @Override public JsonNode poll(String node, String epoch, String lease, JsonNode body, BooleanSupplier eligible) {
                if (body.isEmpty()) return json.createObjectNode().put("requestId", "fixture");
                submission.set(body);
                return JsonNodeFactory.instance.booleanNode(true);
            }
        };
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("center"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential node = enroll(registration, "observer");
            MachineControlServer.LeasedEndpoint maintenance = fixtureEndpoint("/v1/maintenance/poll", "maintenance", false);
            try (MachineControlServer server = new MachineControlServer(identity, registration, maintenance, System::nanoTime)) {
                server.enableObservationEndpoint(observation);
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        node.getNodeId(), node.getCredential(), identity.fingerprint(), System::nanoTime)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    new NodeObservationExchange(connector).poll((request, lease, sequence) -> {
                        assertThat(lease).isSameAs(connector.currentLease().get());
                        return json.createObjectNode().put("total", 0);
                    }, () -> Long.MAX_VALUE);
                    assertThat(submission.get().path("requestId").asText()).isEqualTo("fixture");
                    assertThat(submission.get().path("result").path("total").intValue()).isZero();
                }
            }
        }
    }

    @Test void servesASeparateLeasedObservationEndpointWithoutReplacingMaintenancePolling() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory);
        AtomicLong clock = new AtomicLong();
        MachineControlServer.LeasedEndpoint maintenance = fixtureEndpoint("/v1/maintenance/poll", "maintenance", false);
        MachineControlServer.LeasedEndpoint observation = fixtureEndpoint("/v1/maintenance/observation", "observation", true);
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("center"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential node = enroll(registration, "node");
            try (MachineControlServer server = new MachineControlServer(identity, registration, maintenance, clock::get)) {
                server.enableObservationEndpoint(observation);
                assertThatThrownBy(() -> server.enableObservationEndpoint(observation)).isInstanceOf(IllegalStateException.class);
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        node.getNodeId(), node.getCredential(), identity.fingerprint(), clock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeConnector.LeaseReceipt receipt = connector.currentLeaseReceipt().get();
                    assertThat(connector.postLeased(receipt, maintenance.path()).get().path("claim").asText())
                            .isEqualTo("maintenance");
                    assertThat(connector.postLeased(receipt, observation.path(), json.createObjectNode()).get()
                            .path("claim").asText()).isEqualTo("observation");
                    clock.set(Duration.ofSeconds(30).toNanos());
                    assertThat(connector.postLeased(receipt, observation.path(), json.createObjectNode())).isEmpty();
                }
            }
        }
    }

    private static MachineControlServer.LeasedEndpoint fixtureEndpoint(String path, String reply, boolean payload) {
        return new MachineControlServer.LeasedEndpoint() {
            @Override public String path() { return path; }
            @Override public boolean requiresPayload() { return payload; }
            @Override public JsonNode poll(String node, String epoch, BooleanSupplier eligible) {
                assertThat(eligible.getAsBoolean()).isTrue();
                return JsonNodeFactory.instance.textNode(reply);
            }
        };
    }

    @Test void frontendNodeReceivesVerifiedChunksOverPinnedTls() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory);
        byte[] bytes = new byte[300_001];
        new java.util.Random(8).nextBytes(bytes);
        String digest = String.format("%064x", new java.math.BigInteger(1,
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
        AtomicBoolean wrongOffset = new AtomicBoolean(true);
        AtomicInteger requests = new AtomicInteger();
        MachineControlServer.LeasedEndpoint endpoint = new MachineControlServer.LeasedEndpoint() {
            @Override public String path() { return MaintenanceOfferEndpoint.PATH; }
            @Override public boolean requiresPayload() { return true; }
            @Override public boolean permitsRenewal() { return true; }
            @Override public JsonNode poll(String node, String epoch, BooleanSupplier eligible) { throw new AssertionError(); }
            @Override public JsonNode poll(String node, String epoch, String lease, JsonNode payload, BooleanSupplier eligible) {
                requests.incrementAndGet();
                int offset = payload.path("sourceOffset").intValue();
                return json.createObjectNode().put("offset", wrongOffset.get() ? offset + 1 : offset)
                        .put("bytes", java.util.Arrays.copyOfRange(bytes, offset, Math.min(bytes.length,
                                offset + payload.path("sourceBlockBytes").asInt(32768))));
            }
        };
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("center"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            Invitation invitation = registration.createInvitation("node", Duration.ofMinutes(1));
            NodeCredential node = registration.pair(invitation.getNodeId(), invitation.getCode());
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, System::nanoTime)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        node.getNodeId(), node.getCredential(), identity.fingerprint(), System::nanoTime)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeConnector.LeaseReceipt receipt = connector.currentLeaseReceipt().get();
                    MaintenanceDispatch dispatch = new MaintenanceDispatch(UUID.randomUUID().toString(),
                            UUID.randomUUID().toString(), node.getNodeId(), 1, "web", "resource",
                            MaintenanceTaskRequest.Operation.FRONTEND_PUBLISH, receipt.centerEpoch, receipt.sequence, digest,
                            json.createObjectNode().put("sha256", digest).put("sizeBytes", bytes.length))
                            .withContinuousLease(receipt.lease.getGeneration());
                    Path storePath = java.nio.file.Files.createDirectory(directory.resolve("node-packages"));
                    if (java.nio.file.Files.getFileStore(storePath).supportsFileAttributeView("posix")) {
                        java.nio.file.Files.setPosixFilePermissions(storePath,
                                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
                    }
                    com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore store =
                            new com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore(storePath.toRealPath(), 400_000);
                    NodeMaintenanceSourceReceiver receiver = new NodeMaintenanceSourceReceiver(connector, store);
                    assertThatThrownBy(() -> receiver.receive(dispatch, () -> true, () -> Long.MAX_VALUE))
                            .isInstanceOf(IOException.class);
                    try (Stream<Path> pending = java.nio.file.Files.list(storePath)) {
                        assertThat(pending).isEmpty();
                    }
                    wrongOffset.set(false);
                    assertThat(java.nio.file.Files.readAllBytes(receiver.receive(dispatch, () -> true, () -> Long.MAX_VALUE)))
                            .containsExactly(bytes);
                    assertThat(requests.get()).isEqualTo(3);
                    MaintenanceDispatch upgrade = new MaintenanceDispatch(UUID.randomUUID().toString(),
                            UUID.randomUUID().toString(), node.getNodeId(), 1, "database", "resource",
                            MaintenanceTaskRequest.Operation.DATABASE_UPGRADE, receipt.centerEpoch, receipt.sequence, digest,
                            json.createObjectNode().put("sha256", digest).put("sizeBytes", bytes.length)
                                    .put("begin", "2026-11-01 00:00:00").put("end", "2026-11-14 00:00:00")
                                    .put("dryRun", true)).withContinuousLease(receipt.lease.getGeneration());
                    assertThat(java.nio.file.Files.readAllBytes(receiver.receive(upgrade, () -> true, () -> Long.MAX_VALUE)))
                            .containsExactly(bytes);
                    assertThat(requests.get()).isEqualTo(5);
                    assertThatThrownBy(() -> connector.postContinuouslyLeased(receipt, MaintenanceOfferEndpoint.PATH,
                            json.createObjectNode().put("sourceOffset", 0).put("sourceBlockBytes", 262144),
                            () -> Long.MAX_VALUE))
                            .isInstanceOf(IOException.class).hasMessageContaining("exceeds size limit");
                    Path live = java.nio.file.Files.createDirectory(directory.resolve("live")).toRealPath();
                    java.nio.file.Files.write(live.resolve("old.js"), new byte[]{7});
                    MaintenanceNodeScope scope = new MaintenanceNodeScope(node.getNodeId(), 1, Collections.singletonList(
                            new MaintenanceTargets.ExecutionTarget("web", dispatch.getOperation(), "resource", digest)));
                    try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("frontend-journal"), node.getNodeId());
                         NodeMaintenanceRunner runner = new NodeMaintenanceRunner(connector, journal, scope, () -> true,
                                 Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(),
                                 Collections.singletonMap("resource", new com.hrtoolkit.console.platform.maintenance.FrontendPackagePublication(
                                         live, "0755", "0644", 100_000)), store)) {
                        assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NodeMaintenanceJournal.Acceptance.NEW);
                        assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
                        assertThat(runner.execute(dispatch).get().getOutcome()).isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
                        assertThat(journal.pendingResults(1)).containsExactly(MaintenanceResult.frontend(
                                dispatch.getTaskId(), dispatch.getDispatchId(), MaintenanceResult.Outcome.FAILED_SAFE, null));
                        assertThat(java.nio.file.Files.readAllBytes(live.resolve("old.js"))).containsExactly((byte) 7);
                    }
                }
            }
        }
    }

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

    @Test void maintenanceNodeAcceptsOnlyAnOpenWindowAndDurablyRecordsTheScopedClaim() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        Path state = directory.resolve("node-state");
        AtomicLong clock = new AtomicLong();
        AtomicBoolean window = new AtomicBoolean();
        MaintenanceDispatch accepted;
        String executorId;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            NodeCredential executor = enroll(registration, "executor");
            executorId = executor.getNodeId();
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            String taskId = queueTask(db, app.getNodeId(), operation);
            MaintenanceNodeScope scope = new MaintenanceNodeScope(executorId, 1, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a")));
            try (MachineControlServer server = claimServer(identity, registration, db, clock);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, executorId)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        executorId, executor.getCredential(), identity.fingerprint(), clock::get)) {
                    assertThatThrownBy(() -> new NodeMaintenancePoller(connector, RuntimeEdition.REGULAR,
                            journal, scope, window::get)).isInstanceOf(IllegalArgumentException.class);
                    NodeMaintenancePoller node = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, scope, window::get);
                    assertThat(node.pollOnce()).isEmpty();
                    assertThat(connector.heartbeatOnce()).isTrue();
                    assertThat(node.pollOnce()).isEmpty();
                    window.set(true);
                    accepted = node.pollOnce().get();
                    assertThat(accepted.getTaskId()).isEqualTo(taskId);
                    assertThat(accepted.getExecutorNodeId()).isEqualTo(executorId);
                    assertThat(accepted.getLeaseSequence()).isEqualTo(1);
                    assertThat(journal.record(accepted)).isEqualTo(NodeMaintenanceJournal.Acceptance.DUPLICATE);
                    assertThat(node.pollOnce()).isEmpty();
                }
            }
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(state, executorId)) {
            assertThat(reopened.record(accepted)).isEqualTo(NodeMaintenanceJournal.Acceptance.DUPLICATE);
        }
    }

    @Test void maintenanceNodeDurablyRefusesACenterResourceOutsideItsLocalScope() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong clock = new AtomicLong();
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            NodeCredential executor = enroll(registration, "executor");
            String executorId = executor.getNodeId();
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            String taskId = queueTask(accounts, repository, app.getNodeId(), operation);
            MaintenanceNodeScope local = new MaintenanceNodeScope(executorId, 1, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "different-resource")));
            Path state = directory.resolve("node-state");
            try (MachineControlServer server = claimServer(identity, registration, db, clock);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, executorId)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        executorId, executor.getCredential(), identity.fingerprint(), clock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenancePoller node = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, local, () -> true);
                    assertThat(node.pollOnce()).isEmpty();
                    assertThat(connector.isCurrent(connector.currentLeaseReceipt().get())).isTrue();
                }
            }
            MaintenanceResultEndpoint endpoint = new MaintenanceResultEndpoint(new MaintenanceResultStore(accounts, repository));
            try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(state, executorId);
                 MachineControlServer restarted = new MachineControlServer(identity, registration,
                         new MaintenanceClaimEndpoint(new MaintenanceClaimStore(db)), endpoint, clock::get)) {
                assertThat(reopened.pendingResults(1)).singleElement().satisfies(result -> {
                    assertThat(result.getTaskId()).isEqualTo(taskId);
                    assertThat(result.getOutcome()).isEqualTo(MaintenanceResult.Outcome.FAILED_SAFE);
                    assertThat(result.getReason()).isEqualTo(MaintenanceResult.Reason.SCOPE_MISMATCH);
                    assertThat(result.getTableCount()).isNull();
                });
                restarted.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + restarted.port()),
                        executorId, executor.getCredential(), identity.fingerprint(), clock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenanceResultReporter reporter = new NodeMaintenanceResultReporter(connector, reopened);
                    assertThat(reporter.flushOnce()).isEqualTo(1);
                    assertThat(reporter.flushOnce()).isZero();
                    assertThat(reopened.pendingResults(1)).isEmpty();
                }
            }
            try (Connection c = db.openConnection(); Statement s = c.createStatement();
                 ResultSet rows = s.executeQuery("SELECT task_id, outcome, table_count, reason, "
                         + "(SELECT COUNT(*) FROM maintenance_resource_locks), "
                         + "(SELECT COUNT(*) FROM account_active_tasks) FROM maintenance_task_results")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo(taskId);
                assertThat(rows.getString(2)).isEqualTo("FAILED_SAFE");
                assertThat(rows.getObject(3)).isNull();
                assertThat(rows.getString(4)).isEqualTo("SCOPE_MISMATCH");
                assertThat(rows.getInt(5)).isZero();
                assertThat(rows.getInt(6)).isZero();
                assertThat(rows.next()).isFalse();
            }
            try (ToolkitDatabase nodeDb = MaintenanceNodeDatabase.open(state);
                 Connection c = nodeDb.openConnection(); Statement s = c.createStatement();
                 ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM maintenance_node_run")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
        }
    }

    private enum ScopeDecision { ACCEPTED, REFUSED, FOREIGN, INVALID }

    private static Stream<Arguments> maintenanceScopeClaims() {
        String fingerprint = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String different = "1123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String uppercase = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF";
        JsonNodeFactory json = JsonNodeFactory.instance;
        return Stream.of(
                Arguments.of("equal fingerprints", fingerprint, json.objectNode().put("scopeFingerprint", fingerprint),
                        ScopeDecision.ACCEPTED),
                Arguments.of("different fingerprints", fingerprint, json.objectNode().put("scopeFingerprint", different),
                        ScopeDecision.REFUSED),
                Arguments.of("center only", null, json.objectNode().put("scopeFingerprint", fingerprint),
                        ScopeDecision.REFUSED),
                Arguments.of("node only", fingerprint, json.objectNode(), ScopeDecision.REFUSED),
                Arguments.of("foreign executor", null, json.objectNode().put("executorNodeId", "other-node"),
                        ScopeDecision.FOREIGN),
                Arguments.of("uppercase fingerprint", fingerprint, json.objectNode().put("scopeFingerprint", uppercase),
                        ScopeDecision.INVALID),
                Arguments.of("explicit null fingerprint", null, json.objectNode().putNull("scopeFingerprint"),
                        ScopeDecision.INVALID),
                Arguments.of("unknown claim field", null, json.objectNode().put("unexpected", fingerprint),
                        ScopeDecision.INVALID));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("maintenanceScopeClaims")
    void maintenanceNodeValidatesScopeFingerprint(String scenario, String localFingerprint, ObjectNode extraFields,
                                                   ScopeDecision decision) throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong clock = new AtomicLong();
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            NodeCredential executor = enroll(registration, "executor");
            String executorId = executor.getNodeId();
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            String taskId = queueTask(db, app.getNodeId(), operation);
            MaintenanceClaimEndpoint actual = new MaintenanceClaimEndpoint(new MaintenanceClaimStore(db));
            MachineControlServer.LeasedEndpoint endpoint = new MachineControlServer.LeasedEndpoint() {
                @Override public String path() { return actual.path(); }

                @Override public JsonNode poll(String nodeId, String centerEpoch, BooleanSupplier leaseCurrent)
                        throws SQLException {
                    JsonNode claim = actual.poll(nodeId, centerEpoch, leaseCurrent);
                    return claim.isObject() ? ((ObjectNode) claim).setAll(extraFields) : claim;
                }
            };
            MaintenanceNodeScope local = new MaintenanceNodeScope(executorId, 1, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a", localFingerprint)));
            Path state = directory.resolve("node-state");
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, clock::get);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, executorId)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        executorId, executor.getCredential(), identity.fingerprint(), clock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenancePoller node = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, local, () -> true);
                    if (decision == ScopeDecision.INVALID) {
                        assertThatThrownBy(node::pollOnce).isInstanceOf(IOException.class);
                    } else {
                        Optional<MaintenanceDispatch> claim = node.pollOnce();
                        if (decision == ScopeDecision.ACCEPTED) {
                            assertThat(claim).isPresent();
                            assertThat(claim.get().getTaskId()).isEqualTo(taskId);
                            assertThat(claim.get().getScopeFingerprint()).isEqualTo(localFingerprint);
                        } else {
                            assertThat(claim).isEmpty();
                        }
                    }
                    assertThat(journal.pendingResults(1)).hasSize(decision == ScopeDecision.REFUSED ? 1 : 0);
                }
            }
            try (ToolkitDatabase nodeDb = MaintenanceNodeDatabase.open(state);
                 Connection c = nodeDb.openConnection(); Statement s = c.createStatement();
                 ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM maintenance_node_acceptance")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(
                        decision == ScopeDecision.ACCEPTED || decision == ScopeDecision.REFUSED ? 1 : 0);
            }
        }
    }

    @Test void maintenanceNodeDropsAReplyThatCrossedItsLocalLeaseDeadline() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong nodeClock = new AtomicLong();
        AtomicLong centerClock = new AtomicLong();
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            NodeCredential executor = enroll(registration, "executor");
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            String taskId = queueTask(db, app.getNodeId(), operation);
            MaintenanceClaimEndpoint actual = new MaintenanceClaimEndpoint(new MaintenanceClaimStore(db));
            AtomicBoolean claimSent = new AtomicBoolean();
            MachineControlServer.LeasedEndpoint endpoint = new MachineControlServer.LeasedEndpoint() {
                @Override public String path() { return actual.path(); }

                @Override public JsonNode poll(String nodeId, String centerEpoch, BooleanSupplier leaseCurrent)
                        throws SQLException {
                    JsonNode claim = actual.poll(nodeId, centerEpoch, leaseCurrent);
                    if (!claim.isNull()) {
                        assertThat(claim.path("taskId").asText()).isEqualTo(taskId);
                        claimSent.set(true);
                        nodeClock.set(Duration.ofSeconds(30).toNanos());
                    }
                    return claim;
                }
            };
            String executorId = executor.getNodeId();
            MaintenanceNodeScope scope = new MaintenanceNodeScope(executorId, 1, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a")));
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, centerClock::get);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("node-state"), executorId)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        executorId, executor.getCredential(), identity.fingerprint(), nodeClock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenancePoller node = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, scope, () -> true);
                    assertThat(node.pollOnce()).isEmpty();
                    assertThat(claimSent).isTrue();
                    assertThat(connector.currentLease()).isEmpty();
                    assertThat(journal.pendingResults(1)).isEmpty();
                    // Reconnection cannot repair the original one-step protocol's consumed claim.
                    assertThat(connector.heartbeatOnce()).isTrue();
                    assertThat(node.pollOnce()).isEmpty();
                }
            }
            try (Connection connection = db.openConnection(); Statement sql = connection.createStatement();
                 ResultSet row = sql.executeQuery("SELECT task_state, "
                         + "(SELECT COUNT(*) FROM maintenance_resource_locks), "
                         + "(SELECT COUNT(*) FROM account_active_tasks) FROM tasks")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("DISPATCHED");
                assertThat(row.getInt(2)).isEqualTo(1);
                assertThat(row.getInt(3)).isEqualTo(1);
            }
            try (ToolkitDatabase nodeDb = MaintenanceNodeDatabase.open(directory.resolve("node-state"));
                 Connection connection = nodeDb.openConnection(); Statement sql = connection.createStatement();
                 ResultSet row = sql.executeQuery("SELECT COUNT(*) FROM maintenance_node_acceptance")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isZero();
            }
        }
    }

    private enum OfferFailure {
        FIRST_REPLY_LOST, RECEIVER_LEASE_EXPIRED, SERVER_LEASE_EXPIRED, WINDOW_CLOSED, GRANT_REPLY_LOST, RENEWAL_DURING_GRANT
    }

    @ParameterizedTest
    @EnumSource(OfferFailure.class)
    void confirmedMaintenanceDispatchSettlesWithoutExecutingOnAnUncertainGrant(OfferFailure fault) throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong nodeClock = new AtomicLong();
        AtomicLong centerClock = new AtomicLong();
        AtomicBoolean window = new AtomicBoolean(true);
        AtomicReference<String> firstDispatch = new AtomicReference<>();
        AtomicReference<String> firstReceiver = new AtomicReference<>();
        CountDownLatch grantPersisted = new CountDownLatch(1);
        CountDownLatch releaseGrantReply = new CountDownLatch(1);
        CountDownLatch releaseLostReply = new CountDownLatch(1);
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("center"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential entry = enroll(registration, "application");
            NodeCredential executor = enroll(registration, "executor");
            String executorId = executor.getNodeId();
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, entry, executor, operation);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            String taskId = queueTask(accounts, repository, entry.getNodeId(), operation);
            String windowId = UUID.randomUUID().toString();
            try (Connection connection = db.openConnection(); java.sql.PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO maintenance_browser_admissions (task_id,window_id) VALUES (?,?)")) {
                insert.setString(1, taskId);
                insert.setString(2, windowId);
                insert.executeUpdate();
            }
            MaintenanceOfferEndpoint actual = new MaintenanceOfferEndpoint(new MaintenanceClaimStore(db, windowId), window::get);
            MachineControlServer.LeasedEndpoint wire = new MachineControlServer.LeasedEndpoint() {
                @Override public String path() { return actual.path(); }
                @Override public boolean requiresPayload() { return true; }
                @Override public boolean permitsRenewal() { return true; }
                @Override public JsonNode poll(String node, String epoch, BooleanSupplier eligible) {
                    throw new AssertionError("Expected an authenticated offer payload");
                }
                @Override public JsonNode poll(String node, String epoch, String leaseId, JsonNode payload,
                                              BooleanSupplier eligible) throws SQLException {
                    JsonNode reply = actual.poll(node, epoch, leaseId, payload, eligible);
                    if (payload.size() == 1 && reply.isObject()) {
                        String dispatchId = reply.path("dispatchId").textValue();
                        if (firstDispatch.compareAndSet(null, dispatchId)) {
                            firstReceiver.set(payload.path("receiverId").textValue());
                            if (fault == OfferFailure.FIRST_REPLY_LOST || fault == OfferFailure.SERVER_LEASE_EXPIRED) {
                                awaitFixtureRelease(releaseLostReply);
                            }
                            if (fault == OfferFailure.WINDOW_CLOSED) window.set(false);
                            if (fault == OfferFailure.RECEIVER_LEASE_EXPIRED) nodeClock.set(Duration.ofSeconds(30).toNanos());
                        } else {
                            assertThat(dispatchId).isEqualTo(firstDispatch.get());
                        }
                    } else if (reply.isBoolean() && reply.booleanValue()) {
                        if (fault == OfferFailure.GRANT_REPLY_LOST) awaitFixtureRelease(releaseLostReply);
                        if (fault == OfferFailure.RENEWAL_DURING_GRANT) {
                            grantPersisted.countDown();
                            awaitFixtureRelease(releaseGrantReply);
                        }
                    }
                    return reply;
                }
            };
            MaintenanceNodeScope scope = new MaintenanceNodeScope(executorId, 1, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a")));
            MaintenanceResultEndpoint resultEndpoint = new MaintenanceResultEndpoint(new MaintenanceResultStore(accounts, repository));
            try (MachineControlServer server = new MachineControlServer(identity, registration, wire, resultEndpoint, centerClock::get);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("node"), executorId)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        executorId, executor.getCredential(), identity.fingerprint(), nodeClock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenancePoller poller = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, scope, () -> true, true);
                    Optional<MaintenanceDispatch> firstAccepted = Optional.empty();
                    if (fault == OfferFailure.FIRST_REPLY_LOST || fault == OfferFailure.GRANT_REPLY_LOST
                            || fault == OfferFailure.SERVER_LEASE_EXPIRED) {
                        try {
                            assertThatThrownBy(poller::pollOnce).isInstanceOf(java.net.SocketTimeoutException.class);
                        } finally {
                            releaseLostReply.countDown();
                        }
                    } else if (fault == OfferFailure.RENEWAL_DURING_GRANT) {
                        ExecutorService pool = Executors.newSingleThreadExecutor();
                        try {
                            Future<Optional<MaintenanceDispatch>> polling = pool.submit(() -> poller.pollOnce());
                            assertThat(grantPersisted.await(5, TimeUnit.SECONDS)).isTrue();
                            assertThat(connector.heartbeatOnce()).isTrue();
                            TimeUnit.MILLISECONDS.sleep(2500);
                            releaseGrantReply.countDown();
                            firstAccepted = polling.get(5, TimeUnit.SECONDS);
                        } finally {
                            releaseGrantReply.countDown();
                            pool.shutdownNow();
                        }
                    } else {
                        assertThat(poller.pollOnce()).isEmpty();
                    }
                    assertThat(firstDispatch.get()).isNotNull();
                    NodeMaintenanceResultReporter reporter = new NodeMaintenanceResultReporter(connector, journal);
                    if (fault == OfferFailure.FIRST_REPLY_LOST || fault == OfferFailure.RENEWAL_DURING_GRANT) {
                        if (fault == OfferFailure.FIRST_REPLY_LOST) {
                            assertOfferState(db, "QUEUED", 0, 1);
                            assertThat(journal.pendingResults(1)).isEmpty();
                            assertThat(connector.heartbeatOnce()).isTrue();
                            firstAccepted = poller.pollOnce();
                        }
                        assertThat(firstAccepted).isPresent();
                        MaintenanceDispatch authorized = firstAccepted.get();
                        assertThat(authorized.getDispatchId()).isEqualTo(firstDispatch.get());
                        assertOfferState(db, "DISPATCHED", 1, 1);
                        assertThat(connector.heartbeatOnce()).isTrue();
                        org.h2.jdbcx.JdbcDataSource source = new org.h2.jdbcx.JdbcDataSource();
                        source.setURL("jdbc:h2:mem:OFFER_RELATIONS_FIXTURE");
                        source.setUser("sa");
                        try (Connection business = source.getConnection(); Statement setup = business.createStatement();
                             NodeMaintenanceRunner runner = new NodeMaintenanceRunner(connector, journal, scope, () -> true,
                                     Collections.singletonMap("resource-a", new JdbcRelationOverview(
                                             source, "OFFER_RELATIONS_FIXTURE", "HR_LOCAL")))) {
                            setup.execute("CREATE SCHEMA HR_LOCAL");
                            setup.execute("CREATE TABLE HR_LOCAL.EMPLOYEE(ID INT)");
                            MaintenanceResult result = runner.execute(authorized).get();
                            assertThat(result.getOutcome()).isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
                            assertThat(result.getTableCount()).isEqualTo(1);
                            assertThat(runner.execute(authorized)).isEmpty();
                        }
                        assertThat(reporter.flushOnce()).isEqualTo(1);
                        assertOfferState(db, "SUCCEEDED", 1, 0);
                    } else if (fault == OfferFailure.RECEIVER_LEASE_EXPIRED || fault == OfferFailure.SERVER_LEASE_EXPIRED) {
                        if (fault == OfferFailure.SERVER_LEASE_EXPIRED) {
                            NodeConnector.LeaseReceipt old = connector.currentLeaseReceipt().get();
                            assertThat(connector.heartbeatOnce()).isTrue();
                            ObjectNode replay = json.createObjectNode().put("receiverId", firstReceiver.get());
                            JsonNode sameLease = connector.postContinuouslyLeased(old, MaintenanceOfferEndpoint.PATH,
                                    replay, () -> Long.MAX_VALUE).get();
                            assertThat(sameLease.path("claim").path("dispatchId").asText()).isEqualTo(firstDispatch.get());
                            centerClock.set(Duration.ofSeconds(30).toNanos());
                            assertThat(connector.isContinuous(old)).isTrue();
                            assertThat(connector.heartbeatOnce()).isTrue();
                            assertThat(connector.isContinuous(old)).isFalse();
                            NodeConnector.LeaseReceipt current = connector.currentLeaseReceipt().get();
                            assertThat(connector.postContinuouslyLeased(current, MaintenanceOfferEndpoint.PATH,
                                    replay, () -> Long.MAX_VALUE).get().path("claim").isNull()).isTrue();
                            replay.put("taskId", taskId).put("dispatchId", firstDispatch.get());
                            assertThat(connector.postContinuouslyLeased(current, MaintenanceOfferEndpoint.PATH,
                                    replay, () -> Long.MAX_VALUE).get().path("claim").booleanValue()).isFalse();
                        } else {
                            assertThat(connector.currentLease()).isEmpty();
                            assertThat(connector.heartbeatOnce()).isTrue();
                        }
                        assertThat(poller.pollOnce()).isEmpty();
                        assertOfferState(db, "QUEUED", 0, 1);
                        try (Connection connection = db.openConnection(); Statement sql = connection.createStatement()) {
                            sql.executeUpdate("UPDATE maintenance_task_offers SET expires_at=DATEADD(SECOND,-1,CURRENT_TIMESTAMP)");
                        }
                        assertThat(new MaintenanceQueueRetirement(accounts, repository).retireExpiredOffers(windowId)).isEqualTo(1);
                        assertThat(journal.pendingResults(1)).isEmpty();
                        assertOfferState(db, "EXPIRED_BEFORE_DISPATCH", 0, 0);
                    } else {
                        boolean promoted = fault == OfferFailure.GRANT_REPLY_LOST;
                        assertOfferState(db, promoted ? "DISPATCHED" : "QUEUED", promoted ? 1 : 0, 1);
                        assertThat(journal.pendingResults(1)).extracting(MaintenanceResult::getOutcome)
                                .containsExactly(MaintenanceResult.Outcome.FAILED_SAFE);
                        assertThat(reporter.flushOnce()).isEqualTo(1);
                        assertOfferState(db, promoted ? "FAILED_SAFE" : "EXPIRED_BEFORE_DISPATCH", promoted ? 1 : 0, 0);
                        assertThat(poller.pollOnce()).isEmpty();
                    }
                }
            }
        }
    }

    private static void awaitFixtureRelease(CountDownLatch latch) throws SQLException {
        try {
            if (!latch.await(6, TimeUnit.SECONDS)) throw new SQLException("Fixture reply was not released");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("Fixture reply interrupted", interrupted);
        }
    }

    private static void assertOfferState(ToolkitDatabase db, String state, int dispatched, int held) throws SQLException {
        try (Connection connection = db.openConnection(); Statement sql = connection.createStatement();
             ResultSet row = sql.executeQuery("SELECT task_state, "
                     + "(SELECT COUNT(*) FROM maintenance_task_dispatches), "
                     + "(SELECT COUNT(*) FROM maintenance_resource_locks), "
                     + "(SELECT COUNT(*) FROM account_active_tasks) FROM tasks")) {
            assertThat(row.next()).isTrue();
            assertThat(row.getString(1)).isEqualTo(state);
            assertThat(row.getInt(2)).isEqualTo(dispatched);
            assertThat(row.getInt(3)).isEqualTo(held);
            assertThat(row.getInt(4)).isEqualTo(held);
        }
    }

    @Test void delayedCredentialRejectionRevokesTheSameLeaseGenerationAfterRenewal() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong clock = new AtomicLong();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch reject = new CountDownLatch(1);
        MachineControlServer.LeasedEndpoint endpoint = new MachineControlServer.LeasedEndpoint() {
            @Override public String path() { return MaintenanceClaimEndpoint.PATH; }

            @Override public JsonNode poll(String nodeId, String centerEpoch, BooleanSupplier leaseCurrent)
                    throws SQLException {
                entered.countDown();
                try {
                    if (!reject.await(5, TimeUnit.SECONDS)) throw new SQLException("Missing test release");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Interrupted test release", interrupted);
                }
                throw new SecurityException("Fixture credential denied");
            }
        };
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential executor = enroll(registration, "executor");
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, clock::get)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        executor.getNodeId(), executor.getCredential(), identity.fingerprint(), clock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeConnector.LeaseReceipt first = connector.currentLeaseReceipt().get();
                    Future<Boolean> claimed = worker.submit(() -> connector.postLeased(first, endpoint.path()).isPresent());
                    try {
                        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThat(connector.heartbeatOnce()).isTrue();
                        assertThat(connector.currentLeaseReceipt().get().sequence).isGreaterThan(first.sequence);
                    } finally {
                        reject.countDown();
                    }
                    assertThat(claimed.get(5, TimeUnit.SECONDS)).isFalse();
                    assertThat(connector.currentLease()).isEmpty();
                }
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test void backendOfferNeedsAnExecutableLocalTargetEvenWhenTheScopeListsBothKinds() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("backend-identity"));
        AtomicLong clock = new AtomicLong();
        AtomicBoolean interfaceOffer = new AtomicBoolean();
        AtomicInteger approvals = new AtomicInteger();
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        MaintenanceTaskRequest.Operation war = MaintenanceTaskRequest.Operation.WAR_PUBLISH;
        MaintenanceTaskRequest.Operation api = MaintenanceTaskRequest.Operation.INTERFACE_PUBLISH;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("backend-center"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential node = enroll(registration, "backend");
            MaintenanceNodeScope scope = new MaintenanceNodeScope(node.getNodeId(), 1, java.util.Arrays.asList(
                    new MaintenanceTargets.ExecutionTarget("service", war, "service-a", fingerprint),
                    new MaintenanceTargets.ExecutionTarget("service", api, "service-a", fingerprint)));
            MachineControlServer.LeasedEndpoint offer = new MachineControlServer.LeasedEndpoint() {
                @Override public String path() { return MaintenanceOfferEndpoint.PATH; }
                @Override public boolean requiresPayload() { return true; }
                @Override public boolean permitsRenewal() { return true; }
                @Override public JsonNode poll(String id, String epoch, BooleanSupplier eligible) {
                    throw new AssertionError("Expected a continuous lease");
                }
                @Override public JsonNode poll(String id, String epoch, String lease, JsonNode request,
                                               BooleanSupplier eligible) {
                    if (!request.path("backendPackageReady").asBoolean()) return json.nullNode();
                    if (request.has("dispatchId")) {
                        approvals.incrementAndGet();
                        return com.fasterxml.jackson.databind.node.BooleanNode.TRUE;
                    }
                    ObjectNode response = json.createObjectNode()
                            .put("taskId", UUID.randomUUID().toString()).put("dispatchId", UUID.randomUUID().toString())
                            .put("executorNodeId", id).put("executorRevision", 1)
                            .put("executorTargetId", "service").put("resourceId", "service-a")
                            .put("centerEpoch", epoch).put("scopeFingerprint", fingerprint)
                            .put("operation", (interfaceOffer.get() ? api : war).name());
                    response.putObject("update").put("sha256", fingerprint).put("sizeBytes", 2);
                    return response;
                }
            };
            try (MachineControlServer server = new MachineControlServer(identity, registration, offer, clock::get);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("backend-node"), node.getNodeId())) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        node.getNodeId(), node.getCredential(), identity.fingerprint(), clock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenancePoller poller = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, scope, () -> true, true, false, false,
                            Collections.singletonMap(war, Collections.singleton("service-a")));
                    assertThat(poller.pollOnce().get().getOperation()).isEqualTo(war);
                    interfaceOffer.set(true);
                    assertThat(poller.pollOnce()).isEmpty();
                    assertThat(approvals).hasValue(1);
                    assertThat(journal.pendingResults(1)).singleElement().satisfies(result -> {
                        assertThat(result.getOperation()).isEqualTo(api);
                        assertThat(result.getReason()).isEqualTo(MaintenanceResult.Reason.SCOPE_MISMATCH);
                    });
                }
            }
        }
    }

    @Test void scopedNodeRunsARealReadAndCenterStoresItsDurableResultOnlyOnce() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        Path state = directory.resolve("node-state");
        AtomicLong clock = new AtomicLong();
        String executorId;
        MaintenanceResult result;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            NodeCredential executor = enroll(registration, "executor");
            executorId = executor.getNodeId();
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            String taskId = queueTask(accounts, repository, app.getNodeId(), operation);
            MaintenanceNodeScope scope = new MaintenanceNodeScope(executorId, 1, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a")));
            org.h2.jdbcx.JdbcDataSource source = new org.h2.jdbcx.JdbcDataSource();
            source.setURL("jdbc:h2:mem:RELATIONS_FIXTURE");
            source.setUser("sa");
            try (java.sql.Connection business = source.getConnection(); java.sql.Statement sql = business.createStatement();
                 MachineControlServer server = claimServer(identity, registration, db, clock);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, executorId)) {
                sql.execute("CREATE SCHEMA HR_LOCAL");
                sql.execute("CREATE TABLE HR_LOCAL.EMPLOYEE(ID INT)");
                sql.execute("CREATE TABLE HR_LOCAL.DEPARTMENT(ID INT)");
                sql.execute("CREATE VIEW HR_LOCAL.VISIBLE_EMPLOYEE AS SELECT ID FROM HR_LOCAL.EMPLOYEE");
                sql.execute("CREATE TABLE PUBLIC.UNRELATED(ID INT)");
                sql.execute("CREATE USER FIXTURE_READER PASSWORD 'fixture-reader-password'");
                sql.execute("GRANT SELECT ON HR_LOCAL.EMPLOYEE, HR_LOCAL.DEPARTMENT, "
                        + "HR_LOCAL.VISIBLE_EMPLOYEE, PUBLIC.UNRELATED TO FIXTURE_READER");
                org.h2.jdbcx.JdbcDataSource readerSource = new org.h2.jdbcx.JdbcDataSource();
                readerSource.setURL(source.getURL());
                readerSource.setUser("FIXTURE_READER");
                readerSource.setPassword("fixture-reader-password");
                try (java.sql.Connection reader = readerSource.getConnection(); java.sql.Statement restricted = reader.createStatement()) {
                    assertThatThrownBy(() -> restricted.executeUpdate("INSERT INTO HR_LOCAL.EMPLOYEE VALUES (1)"))
                            .isInstanceOf(SQLException.class);
                }
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        executorId, executor.getCredential(), identity.fingerprint(), clock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenancePoller poller = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, scope, () -> true);
                    MaintenanceDispatch dispatch = poller.pollOnce().get();
                    try (NodeMaintenanceRunner runner = new NodeMaintenanceRunner(connector, journal, scope, () -> true,
                            Collections.singletonMap("resource-a", new JdbcRelationOverview(readerSource, "RELATIONS_FIXTURE", "HR_LOCAL")))) {
                        result = runner.execute(dispatch).get();
                        assertThat(result.getTaskId()).isEqualTo(taskId);
                        assertThat(result.getOutcome()).isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
                        assertThat(result.getTableCount()).isEqualTo(2);
                        assertThat(runner.execute(dispatch)).isEmpty();
                    }
                }
            }
            MaintenanceResultStore center = new MaintenanceResultStore(accounts, repository);
            MaintenanceResultEndpoint endpoint = new MaintenanceResultEndpoint(center);
            AtomicLong restartedClock = new AtomicLong();
            AtomicBoolean dropFirstAcknowledgement = new AtomicBoolean(true);
            MachineControlServer.LeasedSubmission losingResponse = new MachineControlServer.LeasedSubmission() {
                @Override public String path() { return endpoint.path(); }

                @Override public boolean submit(String node, JsonNode payload, BooleanSupplier leaseCurrent) {
                    boolean accepted = endpoint.submit(node, payload, leaseCurrent);
                    if (accepted && dropFirstAcknowledgement.compareAndSet(true, false)) {
                        restartedClock.set(Duration.ofSeconds(30).toNanos());
                    }
                    return accepted;
                }
            };
            try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, executorId);
                 MachineControlServer restarted = new MachineControlServer(identity, registration,
                         new MaintenanceClaimEndpoint(new MaintenanceClaimStore(db)), losingResponse, restartedClock::get)) {
                assertThat(journal.pendingResults(8)).containsExactly(result);
                restarted.start(new InetSocketAddress("127.0.0.1", 0));
                URI origin = URI.create("https://127.0.0.1:" + restarted.port());
                try (NodeConnector wrongNode = new NodeConnector(origin, app.getNodeId(), app.getCredential(),
                        identity.fingerprint(), clock::get);
                     NodeConnector connector = new NodeConnector(origin, executorId, executor.getCredential(),
                             identity.fingerprint(), clock::get)) {
                    assertThat(wrongNode.heartbeatOnce()).isTrue();
                    assertThat(wrongNode.postLeased(wrongNode.currentLeaseReceipt().get(), MaintenanceResultEndpoint.PATH,
                            MaintenanceResultEndpoint.payload(result)).get().path("acknowledged").booleanValue()).isFalse();
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenanceResultReporter reporter = new NodeMaintenanceResultReporter(connector, journal);
                    assertThat(reporter.flushOnce()).isZero();
                    assertThat(dropFirstAcknowledgement).isFalse();
                    assertThat(journal.pendingResults(8)).containsExactly(result);
                    assertThat(connector.heartbeatOnce()).isTrue();
                    assertThat(reporter.flushOnce()).isEqualTo(1);
                    assertThat(reporter.flushOnce()).isZero();
                    assertThat(journal.pendingResults(8)).isEmpty();
                    assertThat(connector.postLeased(connector.currentLeaseReceipt().get(), MaintenanceResultEndpoint.PATH,
                            MaintenanceResultEndpoint.payload(result)).get().path("acknowledged").booleanValue()).isTrue();
                }
            }
        }
    }

    @Test void blockingMetadataDriverLeavesADurableUnknownResultWithinTheReadDeadline() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong clock = new AtomicLong();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        javax.sql.DataSource blocked = (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { javax.sql.DataSource.class }, (proxy, method, args) -> {
                    if (!"getConnection".equals(method.getName())) throw new AssertionError(method.getName());
                    entered.countDown();
                    for (;;) {
                        try {
                            if (release.await(5, TimeUnit.SECONDS)) break;
                            throw new SQLException("Fixture driver was not released");
                        } catch (InterruptedException ignored) {
                            // Fixture intentionally does not cooperate with JDBC cancellation.
                        }
                    }
                    throw new SQLException("Fixture driver released without a connection");
                });
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            NodeCredential executor = enroll(registration, "executor");
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            queueTask(db, app.getNodeId(), operation);
            String node = executor.getNodeId();
            MaintenanceNodeScope scope = new MaintenanceNodeScope(node, 1, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a")));
            try (MachineControlServer server = claimServer(identity, registration, db, clock);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("node-state"), node)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        node, executor.getCredential(), identity.fingerprint(), clock::get);
                     NodeMaintenanceRunner runner = new NodeMaintenanceRunner(connector, journal, scope, () -> true,
                             Collections.singletonMap("resource-a", new JdbcRelationOverview(blocked, null, "LOCAL")),
                             Duration.ofMillis(500))) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    MaintenanceDispatch dispatch = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, scope, () -> true).pollOnce().get();
                    MaintenanceResult result = runner.execute(dispatch).get();
                    assertThat(entered.getCount()).isZero();
                    assertThat(result.getOutcome()).isEqualTo(MaintenanceResult.Outcome.UNKNOWN);
                    assertThat(journal.pendingResults(1)).containsExactly(result);
                }
            }
        } finally {
            release.countDown();
        }
    }

    private enum MetadataFailure {
        CONNECT, CONNECT_TIMEOUT, SETUP, READ, READ_TIMEOUT, READ_DISCONNECTED, READ_RECOVERABLE,
        READ_DM_TIMEOUT, READ_AND_CLOSE, LEASE_LOST
    }

    @ParameterizedTest
    @EnumSource(MetadataFailure.class)
    void jdbcFailureReleasesHoldsOnlyWhenExecutionEndedSafely(MetadataFailure failure) throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong clock = new AtomicLong();
        AtomicBoolean closeAttempted = new AtomicBoolean();
        JdbcRelationOverview reader = JdbcRelationOverview.forDameng(eligible -> {
            if (failure == MetadataFailure.CONNECT) throw new SQLException("fixture authentication failure");
            if (failure == MetadataFailure.CONNECT_TIMEOUT) throw new SQLTimeoutException("fixture login timeout");
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "setReadOnly":
                                if (failure == MetadataFailure.SETUP) throw new SQLException("fixture setup failure");
                                return null;
                            case "getCatalog": return null;
                            case "getMetaData":
                                if (failure == MetadataFailure.LEASE_LOST) clock.set(Duration.ofSeconds(30).toNanos());
                                if (failure == MetadataFailure.READ_TIMEOUT) throw new SQLTimeoutException("fixture timeout");
                                if (failure == MetadataFailure.READ_DISCONNECTED) {
                                    throw new SQLException("fixture disconnected", "08S01");
                                }
                                if (failure == MetadataFailure.READ_RECOVERABLE) {
                                    throw new SQLRecoverableException("fixture connection recovery required");
                                }
                                if (failure == MetadataFailure.READ_DM_TIMEOUT) {
                                    throw new SQLException("fixture DM statement timeout", "", -7049);
                                }
                                throw new SQLException("fixture metadata failure");
                            case "close":
                                closeAttempted.set(true);
                                if (failure == MetadataFailure.READ_AND_CLOSE) throw new SQLException("fixture close failure");
                                return null;
                            default: throw new AssertionError(method.getName());
                        }
                    });
        }, "LOCAL");
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential app = enroll(registration, "app");
            NodeCredential executor = enroll(registration, "executor");
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            publishRelationTarget(db, app, executor, operation);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            String taskId = queueTask(accounts, repository, app.getNodeId(), operation);
            String node = executor.getNodeId();
            MaintenanceNodeScope scope = new MaintenanceNodeScope(node, 1, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a")));
            try (MachineControlServer server = claimServer(identity, registration, db, clock);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory.resolve("node-state"), node)) {
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                        node, executor.getCredential(), identity.fingerprint(), clock::get);
                     NodeMaintenanceRunner runner = new NodeMaintenanceRunner(connector, journal, scope, () -> true,
                             Collections.singletonMap("resource-a", reader))) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    MaintenanceDispatch dispatch = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, scope, () -> true).pollOnce().get();
                    MaintenanceResult result = runner.execute(dispatch).get();
                    boolean unknown = failure == MetadataFailure.READ_TIMEOUT || failure == MetadataFailure.READ_DISCONNECTED
                            || failure == MetadataFailure.READ_RECOVERABLE || failure == MetadataFailure.READ_DM_TIMEOUT
                            || failure == MetadataFailure.READ_AND_CLOSE || failure == MetadataFailure.LEASE_LOST;
                    assertThat(closeAttempted.get()).isEqualTo(failure != MetadataFailure.CONNECT
                            && failure != MetadataFailure.CONNECT_TIMEOUT);
                    assertThat(result.getTaskId()).isEqualTo(taskId);
                    assertThat(result.getOutcome()).isEqualTo(unknown ? MaintenanceResult.Outcome.UNKNOWN
                            : MaintenanceResult.Outcome.FAILED_SAFE);
                    assertThat(result.getTableCount()).isNull();
                    assertThat(journal.pendingResults(1)).containsExactly(result);
                    assertThat(new MaintenanceResultStore(accounts, repository).accept(node, result)).isTrue();
                    try (Connection connection = db.openConnection(); Statement sql = connection.createStatement();
                         ResultSet holds = sql.executeQuery("SELECT (SELECT COUNT(*) FROM maintenance_resource_locks), "
                                 + "(SELECT COUNT(*) FROM account_active_tasks)")) {
                        assertThat(holds.next()).isTrue();
                        assertThat(holds.getInt(1)).isEqualTo(unknown ? 1 : 0);
                        assertThat(holds.getInt(2)).isEqualTo(unknown ? 1 : 0);
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = MaintenanceTaskRequest.Operation.class, names = { "RELATIONS_ANALYSIS", "RELATIONS_SOURCE" })
    void returnsAnExecutedRelationReadOverTheConfirmedTlsOffer(MaintenanceTaskRequest.Operation operation) throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("center"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential entry = enroll(registration, "application");
            NodeCredential node = enroll(registration, "database");
            boolean source = operation == MaintenanceTaskRequest.Operation.RELATIONS_SOURCE;
            MaintenanceTargets.ExecutionTarget target = new MaintenanceTargets.ExecutionTarget(
                    "local-db", operation, "resource-a", String.join("", Collections.nCopies(64, "a")));
            MaintenanceTargets targets = new MaintenanceTargets(db);
            targets.publishExecution(node.getNodeId(), 0, Collections.singletonList(target));
            targets.publishEntry(entry.getNodeId(), 0, Collections.singletonList(
                    new MaintenanceTargets.EntryTarget("db", operation, node.getNodeId(), 1, "local-db")));
            JdbcAccountRepository repo = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repo, new SecretHasher(), ignored -> { });
            ObjectNode requestParameters = source
                    ? json.createObjectNode().put("name", "P_TEST").put("type", "PROCEDURE").put("line", 0).put("offset", 0)
                    : json.createObjectNode().put("query", " EMP.ID ").put("direction", "both").put("depth", 2)
                            .put("candidates", true).put("analysis", "update");
            String taskId = queueTask(accounts, repo, entry.getNodeId(), operation, requestParameters);
            org.h2.jdbcx.JdbcDataSource fixture = new org.h2.jdbcx.JdbcDataSource();
            fixture.setURL("jdbc:h2:mem:" + UUID.randomUUID());
            try (Connection dictionary = fixture.getConnection();
                 Statement sql = dictionary.createStatement();
                 MachineControlServer server = new MachineControlServer(identity, registration,
                         new MaintenanceOfferEndpoint(new MaintenanceClaimStore(db), () -> true),
                         new MaintenanceResultEndpoint(new MaintenanceResultStore(accounts, repo)), System::nanoTime);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(
                         directory.resolve("relations-node"), node.getNodeId())) {
                sql.execute("CREATE SCHEMA HR_LOCAL");
                sql.execute("CREATE TABLE ALL_OBJECTS(OWNER VARCHAR, OBJECT_ID INT, OBJECT_NAME VARCHAR, OBJECT_TYPE VARCHAR)");
                sql.execute("INSERT INTO ALL_OBJECTS VALUES ('HR_LOCAL',1,'EMP','TABLE')");
                sql.execute("CREATE TABLE ALL_TAB_COLUMNS(OWNER VARCHAR, TABLE_NAME VARCHAR, COLUMN_NAME VARCHAR, COLUMN_ID INT)");
                sql.execute("INSERT INTO ALL_TAB_COLUMNS VALUES ('HR_LOCAL','EMP','ID',1)");
                if (source) {
                    sql.execute("CREATE TABLE ALL_SOURCE(OWNER VARCHAR, NAME VARCHAR, TYPE VARCHAR, LINE INT, TEXT VARCHAR)");
                    sql.execute("INSERT INTO ALL_OBJECTS VALUES ('HR_LOCAL',2,'P_TEST','PROCEDURE')");
                    sql.execute("INSERT INTO ALL_SOURCE VALUES ('HR_LOCAL','P_TEST','PROC',1,'BEGIN NULL; END;')");
                }
                JdbcRelationOverview reader = JdbcRelationOverview.forDameng(eligible -> {
                    Connection delegate = fixture.getConnection();
                    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                            new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                                if (method.getName().equals("getCatalog")) return null;
                                if (method.getName().equals("getMetaData")) {
                                    return (java.sql.DatabaseMetaData) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                                            new Class<?>[] { java.sql.DatabaseMetaData.class }, (meta, info, parameters) -> {
                                                if (info.getName().equals("getSearchStringEscape")) return "!";
                                                if (!info.getName().equals("getSchemas")) throw new AssertionError(info.getName());
                                                assertThat(parameters).containsExactly(null, "HR!_LOCAL");
                                                // Dameng reports no JDBC catalog for a schema, unlike H2.
                                                javax.sql.rowset.CachedRowSet schemas = javax.sql.rowset.RowSetProvider
                                                        .newFactory().createCachedRowSet();
                                                try (Statement metadata = delegate.createStatement();
                                                     ResultSet rows = metadata.executeQuery("SELECT 'HR_LOCAL' AS TABLE_SCHEM, "
                                                             + "CAST(NULL AS VARCHAR) AS TABLE_CATALOG")) {
                                                    schemas.populate(rows);
                                                }
                                                return schemas;
                                            });
                                }
                                try {
                                    return method.invoke(delegate, args);
                                } catch (java.lang.reflect.InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                            });
                }, "HR_LOCAL");
                MaintenanceNodeScope scope = new MaintenanceNodeScope(node.getNodeId(), 1, Collections.singletonList(target));
                server.start(new InetSocketAddress("127.0.0.1", 0));
                try (NodeConnector connector = new NodeConnector(URI.create("https://127.0.0.1:" + server.port()),
                            node.getNodeId(), node.getCredential(), identity.fingerprint(), System::nanoTime);
                     NodeMaintenanceRunner runner = new NodeMaintenanceRunner(connector, journal, scope, () -> true,
                             Collections.singletonMap("resource-a", reader))) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeMaintenancePoller poller = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                            journal, scope, () -> true, true);
                    MaintenanceDispatch dispatch = poller.pollOnce().orElseThrow(AssertionError::new);
                    assertThat(dispatch.getTaskId()).isEqualTo(taskId);
                    assertThat(dispatch.getLeaseGeneration()).isPositive();
                    MaintenanceResult result = runner.execute(dispatch).orElseThrow(AssertionError::new);
                    assertThat(result.getOutcome()).isEqualTo(MaintenanceResult.Outcome.SUCCEEDED);
                    if (source) {
                        assertThat(result.getData().path("text").textValue()).isEqualTo("BEGIN NULL; END;\n");
                        assertThat(result.getData().path("name").textValue()).isEqualTo("P_TEST");
                    } else {
                        assertThat(result.getData().path("query").textValue()).isEqualTo("EMP.ID");
                        assertThat(result.getData().path("rootId").textValue()).isEqualTo("object:1:column:ID");
                    }
                    assertThat(new NodeMaintenanceResultReporter(connector, journal).flushOnce()).isEqualTo(1);
                    assertThat(journal.pendingResults(1)).isEmpty();
                    assertThat(runner.execute(dispatch)).isEmpty();
                }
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
        return queueTask(accounts, repo, node, operation);
    }

    private static String queueTask(AccountService accounts, JdbcAccountRepository repo, String node,
                                    MaintenanceTaskRequest.Operation operation) {
        return queueTask(accounts, repo, node, operation, null);
    }

    private static String queueTask(AccountService accounts, JdbcAccountRepository repo, String node,
                                    MaintenanceTaskRequest.Operation operation, JsonNode parameters) {
        String admin = accounts.initializeAdministrator("admin", "fixture-admin-initial").getId();
        accounts.changeLoginPassword(admin, "fixture-admin-initial", "fixture-admin-login");
        accounts.setSecondaryPassword(admin, "fixture-admin-login", "fixture-admin-secondary");
        String operator = accounts.createOperator(admin, "operator", "fixture-operator-initial",
                Collections.singleton(node), Collections.singleton("db.relations")).getId();
        accounts.changeLoginPassword(operator, "fixture-operator-initial", "fixture-operator-login");
        accounts.setSecondaryPassword(operator, "fixture-operator-login", "fixture-operator-secondary");
        AccountService.SessionAuthorization login = accounts.authenticateForSession("operator", "fixture-operator-login");
        return new MaintenanceTaskStore(accounts, repo).admit(login,
                new MaintenanceTaskRequest(node, "db", 1, "fixture-request", operation, parameters)).getTaskId();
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

    @Test void backupStreamAcceptsOnlyAuthenticatedContinuousLeaseOverTls() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("stream-tls"));
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("stream-db"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            Invitation invite = registration.createInvitation("backup stream", Duration.ofMinutes(1));
            NodeCredential node = registration.pair(invite.getNodeId(), invite.getCode());
            MachineControlServer.LeasedEndpoint endpoint = new MachineControlServer.LeasedEndpoint() {
                @Override public String path() { return "/v1/maintenance/test"; }
                @Override public boolean permitsRenewal() { return true; }
                @Override public JsonNode poll(String nodeId, String epoch, BooleanSupplier current) {
                    return com.fasterxml.jackson.databind.node.NullNode.getInstance();
                }
            };
            java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong();
            java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger();
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, now::get)) {
                server.enableBackupStream((nodeId, dispatch, body, current) -> {
                    assertThat(nodeId).isEqualTo(node.getNodeId());
                    byte[] buffer = new byte[8192];
                    for (int n; (n = body.read(buffer)) >= 0;) {
                        if (!current.getAsBoolean()) throw new java.io.IOException("Lease ended");
                        count.addAndGet(n);
                    }
                });
                server.start(new InetSocketAddress("127.0.0.1", 0));
                String heartbeat = json.createObjectNode().put("nodeId", node.getNodeId()).toString();
                JsonNode lease = request(server, identity, "/v1/heartbeat", node.getCredential(), heartbeat);
                now.set(java.util.concurrent.TimeUnit.SECONDS.toNanos(1));
                request(server, identity, "/v1/heartbeat", node.getCredential(), heartbeat);
                assertThat(uploadBackupStream(server, identity, node, lease, "wrong", 0)).isEqualTo(401);
                assertThat(count.get()).isZero();
                assertThat(uploadBackupStream(server, identity, node, lease, node.getCredential(), 150_000)).isEqualTo(200);
                assertThat(count.get()).isEqualTo(150_000);
                now.set(java.util.concurrent.TimeUnit.SECONDS.toNanos(31));
                assertThat(uploadBackupStream(server, identity, node, lease, node.getCredential(), 0)).isEqualTo(409);
                assertThat(count.get()).isEqualTo(150_000);
            }
        }
    }

    @Test void nodeSenderDeliversOneDispatchAndWithholdsFailedTransferCompletion() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("sender-tls"));
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("sender-db"));
             BackupDownloadBroker broker = new BackupDownloadBroker()) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            Invitation invite = registration.createInvitation("sender", Duration.ofMinutes(1));
            NodeCredential node = registration.pair(invite.getNodeId(), invite.getCode());
            MachineControlServer.LeasedEndpoint endpoint = new MachineControlServer.LeasedEndpoint() {
                @Override public String path() { return "/v1/maintenance/test"; }
                @Override public boolean permitsRenewal() { return true; }
                @Override public JsonNode poll(String nodeId, String epoch, BooleanSupplier active) {
                    return com.fasterxml.jackson.databind.node.NullNode.getInstance();
                }
            };
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, System::nanoTime)) {
                server.enableBackupStream(broker::receive);
                server.start(new InetSocketAddress("127.0.0.1", 0));
                URI origin = URI.create("https://127.0.0.1:" + server.port());
                try (NodeConnector connector = new NodeConnector(origin, node.getNodeId(), node.getCredential(),
                        identity.fingerprint()); NodeBackupStreamSender sender = new NodeBackupStreamSender(connector)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeConnector.LeaseReceipt lease = connector.currentLeaseReceipt().get();
                    byte[] contents = new byte[150_000];
                    new java.util.Random(31).nextBytes(contents);
                    for (int scenario = 0; scenario < 3; scenario++) {
                        boolean complete = scenario == 0;
                        boolean expire = scenario == 2;
                        java.util.concurrent.atomic.AtomicBoolean live = new java.util.concurrent.atomic.AtomicBoolean(true);
                        String id = UUID.randomUUID().toString();
                        String scope = String.join("", Collections.nCopies(64, "a"));
                        MaintenanceDispatch dispatch = new MaintenanceDispatch(id, UUID.randomUUID().toString(),
                                node.getNodeId(), 1, "backup", "backup", MaintenanceTaskRequest.Operation.BACKUP_ARTIFACT_DOWNLOAD,
                                lease.centerEpoch, lease.sequence, scope, json.createObjectNode().put("attemptId", id)
                                .put("artifactToken", scope).put("sizeBytes", contents.length))
                                .withContinuousLease(lease.lease.getGeneration());
                        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
                        try (BackupDownloadBroker.Transfer transfer = broker.reserve(dispatch, output,
                                System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8), () -> true)) {
                            assertThat(sender.send(dispatch,
                                    () -> live.get() ? java.util.concurrent.TimeUnit.SECONDS.toNanos(8) : 0,
                                    stream -> {
                                        stream.write(contents);
                                        if (expire) live.set(false);
                                        return complete || expire;
                                    })).isEqualTo(complete);
                            assertThat(transfer.completion().get(3, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(complete);
                            if (complete) assertThat(output.toByteArray()).isEqualTo(contents);
                            else assertThat(output.size()).isLessThan(contents.length);
                        }
                    }
                    for (boolean intact : new boolean[]{true, false}) {
                        String requestId = UUID.randomUUID().toString();
                        byte[] sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(contents);
                        byte[] upload = contents.clone();
                        if (!intact) upload[0] ^= 1;
                        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
                        try (BackupDownloadBroker.Transfer transfer = broker.reservePreviousPackage(requestId,
                                node.getNodeId(), contents.length, sha256, output, System.nanoTime()
                                + java.util.concurrent.TimeUnit.SECONDS.toNanos(8), () -> true)) {
                            assertThat(sender.sendPreviousPackage(requestId, contents.length, sha256, lease,
                                    () -> java.util.concurrent.TimeUnit.SECONDS.toNanos(8), stream -> {
                                        stream.write(upload);
                                        return true;
                                    })).isEqualTo(intact);
                            assertThat(transfer.completion().get(3, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(intact);
                            if (intact) assertThat(output.toByteArray()).isEqualTo(contents);
                            else assertThat(output.size()).isLessThan(contents.length);
                        }
                    }
                }
            }
        }
    }

    private int uploadBackupStream(MachineControlServer server, TlsIdentity identity, NodeCredential node,
                                   JsonNode lease, String token, int bytes) throws Exception {
        if (bytes == 0) {
            // Authentication is decided from headers. A rejected producer need not finish sending a body.
            try (javax.net.ssl.SSLSocket socket = (javax.net.ssl.SSLSocket) TlsIdentity
                    .pinnedClient(identity.fingerprint()).getSocketFactory().createSocket("127.0.0.1", server.port())) {
                socket.setSoTimeout(3000);
                String headers = "POST " + MachineBackupStream.PATH + " HTTP/1.1\r\nHost: 127.0.0.1"
                        + "\r\nTransfer-Encoding: chunked\r\nAuthorization: Bearer " + token
                        + "\r\nX-HR-Node: " + node.getNodeId()
                        + "\r\nX-HR-Center-Epoch: " + lease.path("centerSessionId").textValue()
                        + "\r\nX-HR-Lease: " + lease.path("leaseId").textValue()
                        + "\r\nX-HR-Dispatch: " + UUID.randomUUID() + "\r\n\r\n";
                socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                String status = new java.io.BufferedReader(new java.io.InputStreamReader(
                        socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
                return Integer.parseInt(status.split(" ")[1]);
            }
        }
        URL url = new URL("https://127.0.0.1:" + server.port() + MachineBackupStream.PATH);
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        connection.setSSLSocketFactory(TlsIdentity.pinnedClient(identity.fingerprint()).getSocketFactory());
        connection.setHostnameVerifier((host, session) -> true);
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(3000);
        connection.setDoOutput(true);
        connection.setChunkedStreamingMode(8192);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setRequestProperty("X-HR-Node", node.getNodeId());
        connection.setRequestProperty("X-HR-Center-Epoch", lease.path("centerSessionId").textValue());
        connection.setRequestProperty("X-HR-Lease", lease.path("leaseId").textValue());
        connection.setRequestProperty("X-HR-Dispatch", UUID.randomUUID().toString());
        try {
            try (java.io.OutputStream out = connection.getOutputStream()) { out.write(new byte[bytes]); }
            return connection.getResponseCode();
        } finally { connection.disconnect(); }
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
