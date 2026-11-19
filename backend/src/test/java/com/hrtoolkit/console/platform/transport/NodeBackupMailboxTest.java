package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.BackupTaskPayload;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NodeBackupMailboxTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-11T12:00:00Z");
    private static final String TASK = "a2345678-abcd-1234-9876-abcdef123456";
    private static final String DISPATCH = "b2345678-abcd-1234-9876-abcdef123456";
    private static final String EPOCH = "c2345678-abcd-1234-9876-abcdef123456";
    private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test void oneTimeExportBindsAcceptanceAndOutcomeToTheCorrectAttempt() {
        Channel accepted = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                JsonNode sent = JSON.readTree(request);
                assertThat(sent.path("operation").asText()).isEqualTo("START_EXPORT");
                assertThat(sent.path("options").path("volumeSize").asText()).isEqualTo("128M");
                return Optional.of(JSON.writeValueAsBytes(response(request, "ACCEPTED").put("attemptId", TASK)));
            }
        };
        MaintenanceResult result = mailbox(accepted).exchange(dispatch(Operation.BACKUP_EXPORT_START),
                () -> true, () -> true, () -> Long.MAX_VALUE);
        assertThat(result.getOutcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(result.getData().path("exportState").asText()).isEqualTo("ACCEPTED");
        Channel forgedAttempt = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                return Optional.of(JSON.writeValueAsBytes(response(request, "ACCEPTED").put("attemptId", DISPATCH)));
            }
        };
        assertThat(mailbox(forgedAttempt).exchange(dispatch(Operation.BACKUP_EXPORT_START), () -> true, () -> true,
                () -> Long.MAX_VALUE).getOutcome()).isEqualTo(Outcome.UNKNOWN);
        Channel terminal = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                JsonNode sent = JSON.readTree(request);
                assertThat(sent.path("operation").asText()).isEqualTo("READ_EXPORT");
                assertThat(sent.path("attemptId").asText()).isEqualTo(EPOCH);
                return Optional.of(JSON.writeValueAsBytes(response(request, "EXPORTED").put("attemptId", EPOCH)));
            }
        };
        MaintenanceResult observed = mailbox(terminal).exchange(dispatch(Operation.BACKUP_EXPORT_STATUS),
                () -> true, () -> true, () -> Long.MAX_VALUE);
        assertThat(observed.getData().path("exportState").asText()).isEqualTo("EXPORTED");
    }

    @Test void downloadBindsTheListenerBeforePostingAndRejectsHandoffAfterRevocation() throws Exception {
        AtomicBoolean eligible = new AtomicBoolean(true);
        AtomicBoolean listening = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        Channel channel = new Channel() {
            @Override public NodeBackupMailbox.DownloadListener listenForDownload(byte[] digest, long deadline,
                    BooleanSupplier active) {
                listening.set(true);
                eligible.set(false);
                return new NodeBackupMailbox.DownloadListener() {
                    @Override public void relay(java.io.OutputStream out, long size) {
                        throw new AssertionError("Revoked request was handed off");
                    }
                    @Override public void close() { closed.set(true); }
                };
            }
        };
        ObjectNode artifact = JSON.createObjectNode().put("attemptId", TASK).put("artifactToken", FINGERPRINT);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> mailbox(channel).download(
                DISPATCH, artifact, 3, new java.io.ByteArrayOutputStream(), eligible::get, () -> true,
                () -> TimeUnit.SECONDS.toNanos(4))).isInstanceOf(IOException.class);
        assertThat(listening).isTrue();
        assertThat(closed).isTrue();
        assertThat(channel.request).isNull();
    }

    @Test void downloadPostsOnlyTheBoundArtifactAndKeepsTheMailboxExclusiveThroughRelay() throws Exception {
        ObjectNode artifact = JSON.createObjectNode().put("attemptId", TASK).put("artifactToken", FINGERPRINT);
        NodeBackupMailbox[] owner = new NodeBackupMailbox[1];
        Channel channel = new Channel() {
            @Override public NodeBackupMailbox.DownloadListener listenForDownload(byte[] digest, long deadline,
                    BooleanSupplier active) {
                return new NodeBackupMailbox.DownloadListener() {
                    @Override public void relay(java.io.OutputStream out, long size) throws IOException {
                        assertThat(digest).isEqualTo(sha256(request));
                        JsonNode sent = JSON.readTree(request);
                        assertThat(sent.path("artifact")).isEqualTo(artifact);
                        assertThat(sent.path("operation").asText()).isEqualTo("DOWNLOAD_ARTIFACT");
                        assertThat(sent.size()).isEqualTo(5);
                        assertThat(size).isEqualTo(3);
                        assertThat(active.getAsBoolean()).isTrue();
                        MaintenanceResult conflicting = owner[0].exchange(dispatch(Operation.BACKUP_PLAN_UPDATE),
                                () -> true, () -> true, () -> Long.MAX_VALUE);
                        assertThat(conflicting.getOutcome()).isEqualTo(Outcome.FAILED_SAFE);
                        out.write(new byte[]{1, 2, 3});
                    }
                    @Override public void close() { }
                };
            }
        };
        owner[0] = mailbox(channel);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        owner[0].download(DISPATCH, artifact, 3, out, () -> true, () -> true, () -> TimeUnit.SECONDS.toNanos(4));
        assertThat(out.toByteArray()).containsExactly((byte) 1, (byte) 2, (byte) 3);
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    @Test void verifiesOnlyAnExpiredOriginalRequestWithABoundSuccessWithoutReposting() throws Exception {
        MaintenanceDispatch dispatch = dispatch(Operation.BACKUP_PLAN_UPDATE);
        ObjectNode original = BackupTaskPayload.mailboxRequest(dispatch.getOperation(), TASK, NOW.minusSeconds(1), dispatch.getUpdate());
        AtomicBoolean conflict = new AtomicBoolean();
        Channel channel = new Channel() {
            @Override public Optional<byte[]> readRequestForVerification() { return Optional.of(request); }
            @Override public Optional<byte[]> readResponse() throws IOException {
                if (conflict.get()) {
                    return Optional.of(JSON.writeValueAsBytes(response(request, "REVISION_CONFLICT").put("currentRevision", 2)));
                }
                ObjectNode reply = response(request, "OK");
                reply.putObject("plan").put("revision", 1).put("enabled", true).put("zone", "UTC").put("time", "01:00");
                return Optional.of(JSON.writeValueAsBytes(reply));
            }
            @Override public boolean postRequest(byte[] bytes, BooleanSupplier eligible) { throw new AssertionError("Reposted"); }
        };
        channel.request = JSON.writeValueAsBytes(original);
        ObjectNode evidence = mailbox(channel).verifyExpiredMutation(dispatch).get();
        assertThat(evidence.path("verifiedOutcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(evidence.path("data").path("plan").path("time").asText()).isEqualTo("01:00");
        conflict.set(true);
        assertThat(mailbox(channel).verifyExpiredMutation(dispatch)).isEmpty();
        conflict.set(false);
        channel.request = JSON.writeValueAsBytes(original.deepCopy().put("expiresAt", NOW.plusSeconds(1).toString()));
        assertThat(mailbox(channel).verifyExpiredMutation(dispatch)).isEmpty();
        channel.request = JSON.writeValueAsBytes(original.deepCopy().put("requestId", EPOCH));
        assertThat(mailbox(channel).verifyExpiredMutation(dispatch)).isEmpty();
        ((ObjectNode) original.path("update")).put("time", "01:01");
        channel.request = JSON.writeValueAsBytes(original);
        assertThat(mailbox(channel).verifyExpiredMutation(dispatch)).isEmpty();
    }

    @Test void usesTaskIdAndHardDeadlineAndIgnoresStaleReplyDigest() throws Exception {
        Channel channel = new Channel() {
            int reads;
            @Override public Optional<byte[]> readResponse() throws IOException {
                ObjectNode reply = response(request, "OK");
                if (++reads == 1) reply.put("requestSha256", FINGERPRINT);
                reply.putObject("plan").put("revision", 1).put("enabled", true)
                        .put("zone", "UTC").put("time", "01:00");
                return Optional.of(JSON.writeValueAsBytes(reply));
            }
        };
        MaintenanceResult result = mailbox(channel).exchange(dispatch(Operation.BACKUP_PLAN_UPDATE),
                () -> true, () -> true, () -> TimeUnit.SECONDS.toNanos(4));
        JsonNode sent = JSON.readTree(channel.request);
        assertThat(sent.path("requestId").textValue()).isEqualTo(TASK);
        assertThat(sent.path("expiresAt").textValue()).isEqualTo(NOW.plusSeconds(4).toString());
        assertThat(sent.path("operation").textValue()).isEqualTo("UPDATE_PLAN");
        assertThat(sent.path("update").path("expectedRevision").longValue()).isZero();
        assertThat(result.getOutcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(result.getData().path("plan").path("revision").longValue()).isEqualTo(1);
    }

    @Test void matchingRevisionConflictIsSafeAndHasNoPrivateResponseFields() throws Exception {
        Channel channel = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                return Optional.of(JSON.writeValueAsBytes(response(request, "REVISION_CONFLICT")
                        .put("currentRevision", 2)));
            }
        };
        MaintenanceResult result = mailbox(channel).exchange(dispatch(Operation.BACKUP_PLAN_UPDATE),
                () -> true, () -> true, () -> Long.MAX_VALUE);
        assertThat(JSON.readTree(channel.request).path("expiresAt").textValue())
                .isEqualTo(NOW.plusSeconds(90).toString());
        assertThat(result.getOutcome()).isEqualTo(Outcome.FAILED_SAFE);
        assertThat(result.getReason()).isEqualTo(Reason.REVISION_CONFLICT);
        assertThat(result.getData()).isNull();
    }

    @Test void exactInvalidZoneReplyIsSafeOnlyForThePlanUpdate() throws Exception {
        Channel channel = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                return Optional.of(JSON.writeValueAsBytes(response(request, "INVALID_ZONE")));
            }
        };
        MaintenanceResult update = mailbox(channel).exchange(dispatch(Operation.BACKUP_PLAN_UPDATE),
                () -> true, () -> true, () -> Long.MAX_VALUE);
        assertThat(update.getOutcome()).isEqualTo(Outcome.FAILED_SAFE);
        assertThat(update.getReason()).isEqualTo(Reason.valueOf("INVALID_ZONE"));
        assertThat(update.getData()).isNull();
        MaintenanceResult read = mailbox(channel).exchange(dispatch(Operation.BACKUP_PLAN_READ),
                () -> true, () -> true, () -> Long.MAX_VALUE);
        assertThat(read.getReason()).isNull();
    }

    @Test void disconnectedOrUnavailableAfterUpdateHandoffIsUnknown() throws Exception {
        AtomicBoolean connected = new AtomicBoolean(true);
        Channel disconnected = new Channel() {
            @Override public boolean postRequest(byte[] bytes, BooleanSupplier eligible) {
                boolean accepted = super.postRequest(bytes, eligible);
                connected.set(false);
                return accepted;
            }
        };
        assertThat(mailbox(disconnected).exchange(dispatch(Operation.BACKUP_PLAN_UPDATE), () -> true,
                connected::get, () -> Long.MAX_VALUE).getOutcome()).isEqualTo(Outcome.UNKNOWN);

        Channel unavailable = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                return Optional.of(JSON.writeValueAsBytes(response(request, "UNAVAILABLE")));
            }
        };
        assertThat(mailbox(unavailable).exchange(dispatch(Operation.BACKUP_PLAN_UPDATE), () -> true,
                () -> true, () -> Long.MAX_VALUE).getOutcome()).isEqualTo(Outcome.UNKNOWN);
    }

    @Test void refusesUpdateIfHandoffCannotStartAndReadFailureIsSafe() throws Exception {
        Channel channel = new Channel();
        assertThat(mailbox(channel).exchange(dispatch(Operation.BACKUP_PLAN_UPDATE), () -> false,
                () -> true, () -> Long.MAX_VALUE).getOutcome()).isEqualTo(Outcome.FAILED_SAFE);
        assertThat(channel.request).isNull();
        NodeBackupMailbox unavailable = new NodeBackupMailbox(() -> { throw new IOException("private path"); },
                Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(unavailable.exchange(dispatch(Operation.BACKUP_PLAN_UPDATE), () -> true,
                () -> true, () -> Long.MAX_VALUE).getOutcome()).isEqualTo(Outcome.FAILED_SAFE);
        assertThat(mailbox(channel).exchange(dispatch(Operation.BACKUP_HISTORY), () -> true,
                () -> channel.request == null, () -> Long.MAX_VALUE).getOutcome()).isEqualTo(Outcome.FAILED_SAFE);
    }

    @Test void deletionAcceptsOnlyTheMatchingRemovalOrExactSafeRefusal() throws Exception {
        Operation operation = Operation.BACKUP_ARTIFACT_DELETE;
        MaintenanceDispatch dispatch = new MaintenanceDispatch(TASK, DISPATCH, "executor", 1, "backup", "resource",
                operation, EPOCH, 1, FINGERPRINT, JSON.createObjectNode()
                .put("attemptId", TASK).put("artifactToken", FINGERPRINT));
        Channel accepted = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                JsonNode sent = JSON.readTree(request);
                assertThat(sent.path("operation").asText()).isEqualTo("DELETE_ARTIFACT");
                assertThat(sent.path("artifact")).isEqualTo(dispatch.getUpdate());
                assertThat(sent.has("update")).isFalse();
                return Optional.of(JSON.writeValueAsBytes(response(request, "OK").put("attemptId", TASK).put("removed", true)));
            }
        };
        MaintenanceResult removed = mailbox(accepted).exchange(dispatch, () -> true, () -> true, () -> Long.MAX_VALUE);
        assertThat(removed.getOutcome()).isEqualTo(Outcome.SUCCEEDED);
        assertThat(removed.getData()).isEqualTo(JSON.createObjectNode().put("attemptId", TASK).put("removed", true));

        Channel wrongAttempt = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                return Optional.of(JSON.writeValueAsBytes(response(request, "OK").put("attemptId", EPOCH).put("removed", true)));
            }
        };
        assertThat(mailbox(wrongAttempt).exchange(dispatch, () -> true, () -> true, () -> Long.MAX_VALUE).getOutcome())
                .isEqualTo(Outcome.UNKNOWN);

        Channel stale = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                return Optional.of(JSON.writeValueAsBytes(response(request, "ARTIFACT_UNAVAILABLE")));
            }
        };
        MaintenanceResult unavailable = mailbox(stale).exchange(dispatch, () -> true, () -> true, () -> Long.MAX_VALUE);
        assertThat(unavailable.getOutcome()).isEqualTo(Outcome.FAILED_SAFE);
        assertThat(unavailable.getReason()).isEqualTo(Reason.ARTIFACT_UNAVAILABLE);
        Channel malformed = new Channel() {
            @Override public Optional<byte[]> readResponse() throws IOException {
                return Optional.of(JSON.writeValueAsBytes(response(request, "ARTIFACT_BUSY").put("unexpected", true)));
            }
        };
        assertThat(mailbox(malformed).exchange(dispatch, () -> true, () -> true, () -> Long.MAX_VALUE).getOutcome())
                .isEqualTo(Outcome.UNKNOWN);
        assertThat(mailbox(accepted).exchange(dispatch, () -> false, () -> true, () -> Long.MAX_VALUE).getOutcome())
                .isEqualTo(Outcome.FAILED_SAFE);
    }

    private static NodeBackupMailbox mailbox(Channel channel) {
        return new NodeBackupMailbox(() -> channel, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static MaintenanceDispatch dispatch(Operation operation) {
        ObjectNode update = operation == Operation.BACKUP_PLAN_UPDATE ? JSON.createObjectNode()
                .put("expectedRevision", 0).put("enabled", true).put("zone", "UTC").put("time", "01:00") : null;
        if (operation == Operation.BACKUP_EXPORT_START) update = JSON.createObjectNode().put("volumeSize", "128M");
        if (operation == Operation.BACKUP_EXPORT_STATUS) update = JSON.createObjectNode().put("attemptId", EPOCH);
        return new MaintenanceDispatch(TASK, DISPATCH, "executor", 1, "backup", "resource", operation,
                EPOCH, 1, FINGERPRINT, update);
    }

    private static ObjectNode response(byte[] request, String status) throws IOException {
        byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-256").digest(request);
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
        StringBuilder digest = new StringBuilder();
        for (byte value : hash) digest.append(String.format("%02x", value & 0xff));
        return JSON.createObjectNode().put("version", 1).put("requestId", JSON.readTree(request).path("requestId").textValue())
                .put("requestSha256", digest.toString()).put("status", status);
    }

    private static class Channel implements NodeBackupMailbox.Channel {
        byte[] request;

        @Override public boolean postRequest(byte[] bytes, BooleanSupplier eligible) {
            if (!eligible.getAsBoolean()) return false;
            request = bytes;
            return true;
        }

        @Override public Optional<byte[]> readResponse() throws IOException { return Optional.empty(); }
    }
}
