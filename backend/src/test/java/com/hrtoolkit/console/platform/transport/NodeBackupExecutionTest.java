package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceOfferEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskStore;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeCredential;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.assertj.core.api.Assertions.assertThat;

class NodeBackupExecutionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DISPATCH = "b2345678-abcd-1234-9876-abcdef123456";
    private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String ATTEMPT = "383339ee-71ca-4ea0-b46b-33918507b034";
    @TempDir Path directory;

    private enum Scenario {
        RENEWAL_DURING_DRAIN, RENEWAL_BEFORE_START, WINDOW_CLOSED_AFTER_ACCEPTANCE,
        WINDOW_CLOSED_BEFORE_HANDOFF, DISCONNECTED_AFTER_HANDOFF, HARD_LIMIT_AFTER_HANDOFF, TLS_RELAY
    }

    private static Stream<Arguments> mutationsAndScenarios() {
        return Stream.of(Operation.BACKUP_PLAN_UPDATE, Operation.BACKUP_ARTIFACT_DELETE)
                .flatMap(operation -> Arrays.stream(Scenario.values()).filter(scenario -> scenario != Scenario.TLS_RELAY).map(scenario -> Arguments.of(operation, scenario)));
    }

    private static Stream<Arguments> operationsAndScenarios() {
        return Stream.concat(mutationsAndScenarios(), Stream.of(Scenario.RENEWAL_BEFORE_START,
                Scenario.WINDOW_CLOSED_BEFORE_HANDOFF, Scenario.DISCONNECTED_AFTER_HANDOFF,
                Scenario.HARD_LIMIT_AFTER_HANDOFF, Scenario.RENEWAL_DURING_DRAIN, Scenario.TLS_RELAY)
                .map(scenario -> Arguments.of(Operation.BACKUP_ARTIFACT_DOWNLOAD, scenario)));
    }

    @ParameterizedTest
    @MethodSource("operationsAndScenarios")
    void journaledBackupOperationHonorsLocalLeaseAndNeverReplays(Operation operation, Scenario scenario) throws Exception {
        boolean download = operation == Operation.BACKUP_ARTIFACT_DOWNLOAD;
        java.io.ByteArrayOutputStream destination = new java.io.ByteArrayOutputStream();
        TlsIdentity identity = TlsIdentity.loadOrCreate(directory.resolve("identity"));
        AtomicLong leaseClock = new AtomicLong();
        AtomicBoolean open = new AtomicBoolean(true);
        AtomicBoolean hardOpen = new AtomicBoolean(true);
        LongSupplier hardRemaining = () -> hardOpen.get() ? TimeUnit.SECONDS.toNanos(10) : 0;
        AtomicInteger posts = new AtomicInteger();
        Path state = directory.resolve("node-state");
        MaintenanceDispatch dispatch;
        MaintenanceResult result;
        String nodeId;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory.resolve("center"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential credential = enroll(registration, "backup-node");
            String entry = enroll(registration, "application").getNodeId();
            nodeId = credential.getNodeId();
            ExecutionTarget target = new ExecutionTarget("backup", operation, "plan", FINGERPRINT);
            MaintenanceTargets targets = new MaintenanceTargets(db);
            targets.publishExecution(nodeId, 0, Collections.singletonList(target));
            targets.publishEntry(entry, 0, Collections.singletonList(
                    new MaintenanceTargets.EntryTarget("linked", operation, nodeId, 1, "backup")));
            ObjectNode parameters = parameters(operation);
            String taskId = admit(db, entry, operation, parameters);
            MaintenanceOfferEndpoint endpoint = new MaintenanceOfferEndpoint(new MaintenanceClaimStore(db), () -> true);
            MaintenanceNodeScope scope = new MaintenanceNodeScope(nodeId, 1, Collections.singletonList(target));
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, leaseClock::get);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, nodeId);
                 BackupDownloadBroker broker = new BackupDownloadBroker()) {
                if (scenario == Scenario.TLS_RELAY) server.enableBackupStream(broker::receive);
                server.start(new InetSocketAddress("127.0.0.1", 0));
                URI origin = URI.create("https://127.0.0.1:" + server.port());
                try (NodeConnector connector = new NodeConnector(origin, nodeId, credential.getCredential(),
                        identity.fingerprint(), leaseClock::get)) {
                    assertThat(connector.heartbeatOnce()).isTrue();
                    NodeBackupMailbox mailbox = new NodeBackupMailbox(() -> new NodeBackupMailbox.Channel() {
                        private byte[] request;
                        @Override public boolean postRequest(byte[] bytes, BooleanSupplier authorize) throws IOException {
                            if (scenario == Scenario.WINDOW_CLOSED_BEFORE_HANDOFF) open.set(false);
                            if (!authorize.getAsBoolean()) return false;
                            request = bytes;
                            posts.incrementAndGet();
                            if (scenario == Scenario.RENEWAL_DURING_DRAIN) {
                                open.set(false);
                                assertThat(connector.heartbeatOnce()).isTrue();
                            } else if (scenario == Scenario.DISCONNECTED_AFTER_HANDOFF) {
                                leaseClock.set(TimeUnit.SECONDS.toNanos(31));
                            } else if (scenario == Scenario.HARD_LIMIT_AFTER_HANDOFF) {
                                hardOpen.set(false);
                            }
                            return true;
                        }
                        @Override public NodeBackupMailbox.DownloadListener listenForDownload(byte[] digest, long deadline,
                                BooleanSupplier active) {
                            assertThat(download).isTrue();
                            return new NodeBackupMailbox.DownloadListener() {
                                @Override public void relay(java.io.OutputStream out, long size) throws IOException {
                                    assertThat(size).isEqualTo(3);
                                    if (!active.getAsBoolean()) throw new IOException("Test lease expired");
                                    assertThat(JSON.readTree(request).path("artifact").path("attemptId").asText())
                                            .isEqualTo(ATTEMPT);
                                    out.write(new byte[]{1, 2, 3});
                                }
                                @Override public void close() { }
                            };
                        }

                        @Override public Optional<byte[]> readResponse() throws IOException {
                            ObjectNode reply = JSON.createObjectNode().put("version", 1).put("requestId", taskId)
                                    .put("requestSha256", digest(request)).put("status", "OK");
                            if (operation == Operation.BACKUP_ARTIFACT_DELETE) {
                                assertThat(JSON.readTree(request).path("artifact")).isEqualTo(parameters);
                                reply.put("attemptId", ATTEMPT).put("removed", true);
                            } else {
                                reply.putObject("plan").put("revision", 1).put("enabled", true)
                                        .put("zone", "UTC").put("time", "01:00");
                            }
                            return Optional.of(JSON.writeValueAsBytes(reply));
                        }
                    }, Clock.systemUTC());
                    try (NodeMaintenanceRunner runner = new NodeMaintenanceRunner(connector, journal, scope,
                            open::get, Collections.emptyMap(), Collections.singletonMap("plan", mailbox))) {
                        NodeConnector.LeaseReceipt receipt = connector.currentLeaseReceipt().get();
                        MaintenanceDispatch unrecorded = new MaintenanceDispatch(taskId, DISPATCH, nodeId, 1, "backup",
                                "plan", operation, receipt.centerEpoch, receipt.sequence, FINGERPRINT, parameters);
                        assertThat(runner.execute(unrecorded, hardRemaining)).isEmpty();
                        assertThat(posts.get()).isZero();
                        NodeMaintenancePoller poller = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                                journal, scope, open::get, true);
                        dispatch = poller.pollOnce(hardRemaining).get();
                        assertThat(dispatch.getTaskId()).isEqualTo(taskId);
                        assertThat(dispatch.getUpdate()).isEqualTo(parameters);
                        if (scenario == Scenario.WINDOW_CLOSED_AFTER_ACCEPTANCE) open.set(false);
                        if (scenario == Scenario.RENEWAL_BEFORE_START) {
                            assertThat(connector.heartbeatOnce()).isTrue();
                            assertThat(connector.currentLeaseReceipt().get().sequence).isGreaterThan(dispatch.getLeaseSequence());
                        }
                        if (scenario == Scenario.TLS_RELAY) {
                            try (BackupDownloadBroker.Transfer transfer = broker.reserve(dispatch, destination,
                                    System.nanoTime() + hardRemaining.getAsLong(), open::get)) {
                                result = runner.execute(dispatch, hardRemaining).get();
                                assertThat(transfer.completion().get(3, TimeUnit.SECONDS)).isTrue();
                            }
                        } else {
                            result = (download ? runner.executeDownload(dispatch, hardRemaining, destination)
                                    : runner.execute(dispatch, hardRemaining)).get();
                        }
                        boolean safe = scenario == Scenario.WINDOW_CLOSED_AFTER_ACCEPTANCE
                                || scenario == Scenario.WINDOW_CLOSED_BEFORE_HANDOFF;
                        Outcome expected = (scenario == Scenario.RENEWAL_DURING_DRAIN && !download)
                                || scenario == Scenario.RENEWAL_BEFORE_START || scenario == Scenario.TLS_RELAY
                                ? Outcome.SUCCEEDED
                                : safe || download ? Outcome.FAILED_SAFE : Outcome.UNKNOWN;
                        assertThat(result.getOutcome()).isEqualTo(expected);
                        assertThat(result.getOperation()).isEqualTo(operation);
                        if (download) {
                            assertThat(destination.size()).isEqualTo(expected == Outcome.SUCCEEDED ? 3 : 0);
                            assertThat(runner.executeDownload(dispatch, hardRemaining, destination)).isEmpty();
                        }
                        assertThat(journal.pendingResults(1)).containsExactly(result);
                        assertThat(posts.get()).isEqualTo(safe ? 0 : 1);
                        assertThat(runner.execute(dispatch, hardRemaining)).isEmpty();
                        assertThat(journal.begin(dispatch, () -> true)).isFalse();
                    }
                }
            }
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(state, nodeId)) {
            assertThat(reopened.record(dispatch)).isEqualTo(NodeMaintenanceJournal.Acceptance.DUPLICATE);
            assertThat(reopened.begin(dispatch, () -> true)).isFalse();
            assertThat(reopened.pendingResults(1)).containsExactly(result);
        }
    }

    private static NodeCredential enroll(NodeRegistrationService registration, String name) throws Exception {
        Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(1));
        return registration.pair(invitation.getNodeId(), invitation.getCode());
    }

    private static String admit(ToolkitDatabase db, String entry, Operation operation, ObjectNode parameters) {
        JdbcAccountRepository repository = new JdbcAccountRepository(db);
        AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
        String admin = accounts.initializeAdministrator("administrator", "fixture-admin-initial").getId();
        accounts.changeLoginPassword(admin, "fixture-admin-initial", "fixture-admin-login");
        accounts.setSecondaryPassword(admin, "fixture-admin-login", "fixture-admin-secondary");
        String operator = accounts.createOperator(admin, "operator", "fixture-operator-initial",
                Collections.singleton(entry), new HashSet<>(Arrays.asList("db.backup.mode", operation.getFeature()))).getId();
        accounts.changeLoginPassword(operator, "fixture-operator-initial", "fixture-operator-login");
        accounts.setSecondaryPassword(operator, "fixture-operator-login", "fixture-operator-secondary");
        AccountService.SessionAuthorization login = accounts.authenticateForSession("operator", "fixture-operator-login");
        return new MaintenanceTaskStore(accounts, repository).admit(login,
                new MaintenanceTaskRequest(entry, "linked", 1, "fixture-write", operation, parameters)).getTaskId();
    }

    private static ObjectNode parameters(Operation operation) {
        if (operation == Operation.BACKUP_ARTIFACT_DOWNLOAD) {
            return JSON.createObjectNode().put("attemptId", ATTEMPT).put("artifactToken", FINGERPRINT).put("sizeBytes", 3L);
        }
        if (operation == Operation.BACKUP_ARTIFACT_DELETE) {
            return JSON.createObjectNode().put("attemptId", ATTEMPT).put("artifactToken", FINGERPRINT);
        }
        return JSON.createObjectNode().put("expectedRevision", 0L).put("enabled", true).put("zone", "UTC").put("time", "01:00");
    }

    private static String digest(byte[] request) {
        try {
            StringBuilder digest = new StringBuilder();
            for (byte value : MessageDigest.getInstance("SHA-256").digest(request)) {
                digest.append(String.format("%02x", value & 0xff));
            }
            return digest.toString();
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }
}
