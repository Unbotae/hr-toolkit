package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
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
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.assertThat;

class NodeBackupExecutionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TASK = "a2345678-abcd-1234-9876-abcdef123456";
    private static final String DISPATCH = "b2345678-abcd-1234-9876-abcdef123456";
    private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final Operation OPERATION = Operation.BACKUP_PLAN_UPDATE;
    @TempDir Path directory;

    private enum Scenario {
        RENEWAL_DURING_DRAIN, RENEWAL_BEFORE_START, WINDOW_CLOSED_AFTER_ACCEPTANCE,
        WINDOW_CLOSED_BEFORE_HANDOFF, DISCONNECTED_AFTER_HANDOFF, HARD_LIMIT_AFTER_HANDOFF
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void journaledBackupUpdateHonorsLocalLeaseAndNeverReplays(Scenario scenario) throws Exception {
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
            Invitation invitation = registration.createInvitation("backup-node", Duration.ofMinutes(1));
            NodeCredential credential = registration.pair(invitation.getNodeId(), invitation.getCode());
            nodeId = credential.getNodeId();
            MachineControlServer.LeasedEndpoint endpoint = new MachineControlServer.LeasedEndpoint() {
                @Override public String path() { return MaintenanceClaimEndpoint.PATH; }
                @Override public JsonNode poll(String node, String epoch, BooleanSupplier eligible) {
                    ObjectNode claim = JSON.createObjectNode().put("taskId", TASK).put("dispatchId", DISPATCH)
                            .put("executorNodeId", node).put("executorRevision", 1).put("executorTargetId", "backup")
                            .put("resourceId", "plan").put("operation", OPERATION.name()).put("centerEpoch", epoch)
                            .put("scopeFingerprint", FINGERPRINT);
                    claim.set("update", update());
                    return claim;
                }
            };
            MaintenanceNodeScope scope = new MaintenanceNodeScope(nodeId, 1, Collections.singletonList(
                    new ExecutionTarget("backup", OPERATION, "plan", FINGERPRINT)));
            try (MachineControlServer server = new MachineControlServer(identity, registration, endpoint, leaseClock::get);
                 NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(state, nodeId)) {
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
                        @Override public Optional<byte[]> readResponse() throws IOException {
                            ObjectNode reply = JSON.createObjectNode().put("version", 1).put("requestId", TASK)
                                    .put("requestSha256", digest(request)).put("status", "OK");
                            reply.putObject("plan").put("revision", 1).put("enabled", true)
                                    .put("zone", "UTC").put("time", "01:00");
                            return Optional.of(JSON.writeValueAsBytes(reply));
                        }
                    }, Clock.systemUTC());
                    try (NodeMaintenanceRunner runner = new NodeMaintenanceRunner(connector, journal, scope,
                            open::get, Collections.emptyMap(), Collections.singletonMap("plan", mailbox))) {
                        NodeConnector.LeaseReceipt receipt = connector.currentLeaseReceipt().get();
                        MaintenanceDispatch unrecorded = new MaintenanceDispatch(TASK, DISPATCH, nodeId, 1, "backup",
                                "plan", OPERATION, receipt.centerEpoch, receipt.sequence, FINGERPRINT, update());
                        assertThat(runner.execute(unrecorded, hardRemaining)).isEmpty();
                        assertThat(posts.get()).isZero();
                        AtomicInteger windowChecks = new AtomicInteger();
                        BooleanSupplier pollWindow = () -> {
                            // Close admission on the journal's last successful eligibility check, before it returns NEW.
                            if (scenario == Scenario.WINDOW_CLOSED_AFTER_ACCEPTANCE && windowChecks.incrementAndGet() == 5) {
                                open.set(false);
                                return true;
                            }
                            return open.get();
                        };
                        NodeMaintenancePoller poller = new NodeMaintenancePoller(connector, RuntimeEdition.MAINTENANCE,
                                journal, scope, pollWindow);
                        dispatch = poller.pollOnce(hardRemaining).get();
                        if (scenario == Scenario.RENEWAL_BEFORE_START) {
                            assertThat(connector.heartbeatOnce()).isTrue();
                            assertThat(connector.currentLeaseReceipt().get().sequence).isGreaterThan(dispatch.getLeaseSequence());
                        }
                        result = runner.execute(dispatch, hardRemaining).get();
                        boolean safe = scenario == Scenario.RENEWAL_BEFORE_START
                                || scenario == Scenario.WINDOW_CLOSED_AFTER_ACCEPTANCE
                                || scenario == Scenario.WINDOW_CLOSED_BEFORE_HANDOFF;
                        Outcome expected = scenario == Scenario.RENEWAL_DURING_DRAIN ? Outcome.SUCCEEDED
                                : safe ? Outcome.FAILED_SAFE : Outcome.UNKNOWN;
                        assertThat(result.getOutcome()).isEqualTo(expected);
                        assertThat(result.getOperation()).isEqualTo(OPERATION);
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

    private static ObjectNode update() {
        return JSON.createObjectNode().put("expectedRevision", 0).put("enabled", true).put("zone", "UTC").put("time", "01:00");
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
