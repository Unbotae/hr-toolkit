package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackupManagementWorkerTest {
    private static final Instant NOW = Instant.parse("2026-11-11T05:00:00Z");
    private static final String ID = "383339ee-71ca-4ea0-b46b-33918507b034";
    @TempDir Path temporary;

    @Test void acceptsOnlyTypedCanonicalAndFreshRequests() throws Exception {
        BackupManagementWorker.Request valid = parse("READ_PLAN", "");
        assertThat(valid.id).isEqualTo(UUID.fromString(ID));
        assertThat(valid.operation).isEqualTo(BackupManagementWorker.Operation.READ_PLAN);
        assertThat(parse("LIST_HISTORY", "").operation).isEqualTo(BackupManagementWorker.Operation.LIST_HISTORY);
        assertThatThrownBy(() -> parse("READ_PLAN", ",\"backupRoot\":\"/other\""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("RUN_COMMAND", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("UPDATE_PLAN", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("UPDATE_PLAN", ",\"update\":{\"expectedRevision\":1,\"enabled\":true,"
                + "\"zone\":\"UTC\",\"time\":\"03:00\",\"dexpPath\":\"/any\"}"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupManagementWorker.parse(bytes(request("READ_PLAN", "").replace(ID, "1-1-1-1-1")), NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupManagementWorker.parse(bytes(request("READ_PLAN", "").replace("05:01:00", "05:00:00")), NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupManagementWorker.parse(bytes(request("READ_PLAN", "").replace("05:01:00", "05:03:01")), NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupManagementWorker.parse(new byte[8193], NOW)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void completedResponseMatchesTheExactRequestAndRetryableResponsesDoNotSuppressReprocessing() throws Exception {
        BackupManagementWorker.Request first = parse("READ_PLAN", "");
        BackupManagementWorker.Request changed = parse("LIST_HISTORY", "");
        byte[] okay = IndependentBackupPlan.JSON.writeValueAsBytes(BackupManagementWorker.reply(first, "OK"));
        assertThat(BackupManagementWorker.isCompletedReply(okay, first)).isTrue();
        assertThat(BackupManagementWorker.isCompletedReply(okay, changed)).isFalse();
        byte[] unavailable = IndependentBackupPlan.JSON.writeValueAsBytes(BackupManagementWorker.reply(first, "UNAVAILABLE"));
        assertThat(BackupManagementWorker.isCompletedReply(unavailable, first)).isFalse();
        assertThat(BackupManagementWorker.isCompletedReply(bytes("{bad"), first)).isFalse();
    }

    @Test void oneTimeExportAcceptsOptionsAndStatusQueriesByCanonicalAttemptId() throws Exception {
        BackupManagementWorker.Request start = parse("START_EXPORT", ",\"options\":{\"volumeSize\":\"128M\"}");
        assertThat(start.operation.name()).isEqualTo("START_EXPORT");
        assertThat(start.exportOptions.path("volumeSize").asText()).isEqualTo("128M");
        assertThatThrownBy(() -> parse("START_EXPORT", ",\"options\":{\"dexpPath\":\"/any\"}"))
                .isInstanceOf(IllegalArgumentException.class);
        BackupManagementWorker.Request read = parse("READ_EXPORT", ",\"attemptId\":\"" + ID + "\"");
        assertThat(read.exportAttempt.toString()).isEqualTo(ID);
        assertThatThrownBy(() -> parse("READ_EXPORT", ",\"attemptId\":\"1-1-1-1-1\""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("READ_HISTORY", ",\"options\":{}")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void deletionRequiresExactlyOneCanonicalArtifactReference() throws Exception {
        String artifact = ",\"artifact\":{\"attemptId\":\"" + ID + "\",\"artifactToken\":\"" + token() + "\"}";
        BackupManagementWorker.Request request = parse("DELETE_ARTIFACT", artifact);
        assertThat(request.operation.name()).isEqualTo("DELETE_ARTIFACT");
        assertThatThrownBy(() -> parse("DELETE_ARTIFACT", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("LIST_HISTORY", artifact)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("DELETE_ARTIFACT", artifact.replace(ID, ID.toUpperCase(java.util.Locale.ROOT))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("DELETE_ARTIFACT", artifact.replace(token(), "ab")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("DELETE_ARTIFACT", artifact.replace(token(), token().toUpperCase(java.util.Locale.ROOT))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("DELETE_ARTIFACT", artifact.replace("}", ",\"path\":\"/tmp/other\"}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("DELETE_ARTIFACT", artifact + ",\"update\":null"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void deletionCompletionRequiresTheExactBoundResultAndRefusal() throws Exception {
        BackupManagementWorker.Request request = parse("DELETE_ARTIFACT",
                ",\"artifact\":{\"attemptId\":\"" + ID + "\",\"artifactToken\":\"" + token() + "\"}");
        assertThat(BackupManagementWorker.isCompletedReply(IndependentBackupPlan.JSON.writeValueAsBytes(
                BackupManagementWorker.reply(request, "OK").put("attemptId", ID).put("removed", true)), request)).isTrue();
        assertThat(BackupManagementWorker.isCompletedReply(IndependentBackupPlan.JSON.writeValueAsBytes(
                BackupManagementWorker.reply(request, "OK").put("attemptId", ID).put("removed", "true")), request)).isFalse();
        assertThat(BackupManagementWorker.isCompletedReply(IndependentBackupPlan.JSON.writeValueAsBytes(
                BackupManagementWorker.reply(request, "OK").put("attemptId", UUID.randomUUID().toString())
                        .put("removed", true)), request)).isFalse();
        for (String refusal : new String[]{"ARTIFACT_UNAVAILABLE", "ARTIFACT_BUSY", "UNAVAILABLE"}) {
            assertThat(BackupManagementWorker.isCompletedReply(IndependentBackupPlan.JSON.writeValueAsBytes(
                    BackupManagementWorker.reply(request, refusal)), request)).isTrue();
        }
        assertThat(BackupManagementWorker.isCompletedReply(IndependentBackupPlan.JSON.writeValueAsBytes(
                BackupManagementWorker.reply(request, "UNAVAILABLE").put("removed", true)), request)).isFalse();
        assertThat(BackupManagementWorker.isCompletedReply(IndependentBackupPlan.JSON.writeValueAsBytes(
                BackupManagementWorker.reply(request, "UNAVAILABLE").put("requestSha256", token())), request)).isFalse();
    }

    @Test void downloadRequiresAnExactArtifactReferenceAndHasNoJsonCompletionReceipt() throws Exception {
        String artifact = ",\"artifact\":{\"attemptId\":\"" + ID + "\",\"artifactToken\":\"" + token() + "\"}";
        BackupManagementWorker.Request request = parse("DOWNLOAD_ARTIFACT", artifact);
        assertThat(request.operation.name()).isEqualTo("DOWNLOAD_ARTIFACT");
        assertThatThrownBy(() -> parse("DOWNLOAD_ARTIFACT", "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("DOWNLOAD_ARTIFACT", artifact + ",\"sizeBytes\":3"))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] syntheticReceipt = IndependentBackupPlan.JSON.writeValueAsBytes(BackupManagementWorker.reply(request, "OK"));
        assertThat(BackupManagementWorker.isCompletedReply(syntheticReceipt, request)).isFalse();
    }

    private static String token() {
        return "1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef";
    }

    @Test void unavailableOrNoncanonicalZoneIsAnExactTerminalRefusalBeforeOpeningTheSchedule() throws Exception {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        for (String zone : new String[] {"America/Future_City", "UTC+8"}) {
            BackupManagementWorker.Request update = parse("UPDATE_PLAN", ",\"update\":{\"expectedRevision\":0,\"enabled\":true,"
                    + "\"zone\":\"" + zone + "\",\"time\":\"01:30\"}");
            JsonNode result = BackupManagementWorker.respond(update, null, null, clock);
            assertThat(result.path("status").textValue()).isEqualTo("INVALID_ZONE");
            assertThat(result.size()).isEqualTo(4);
            assertThat(BackupManagementWorker.isCompletedReply(IndependentBackupPlan.JSON.writeValueAsBytes(result), update))
                    .isTrue();
        }
    }

    @Test void mailboxBindingDistinguishesPlanFilesWithSeparateScheduleState() throws Exception {
        String planJson = IndependentBackupPlan.JSON.createObjectNode()
                .put("version", 1).put("taskId", "fixture-backup").put("schema", "FIXTURE").put("port", 5236)
                .put("dexpPath", temporary.resolve("dexp").toString())
                .put("credentialFile", temporary.resolve("credential.json").toString())
                .put("backupRoot", temporary.resolve("exports").toString()).toString();
        IndependentBackupPlan first = IndependentBackupPlan.parse(planJson, temporary.resolve("a.json"));
        IndependentBackupPlan second = IndependentBackupPlan.parse(planJson, temporary.resolve("b.json"));
        assertThat(first.bindingIdentity()).isEqualTo(second.bindingIdentity());
        assertThat(first.mailboxIdentity()).isNotEqualTo(second.mailboxIdentity());
    }

    @Test @EnabledOnOs(OS.LINUX)
    void appliesVersionedUpdatesThroughThePrivateStoreAndProjectsOnlyPublicFields() throws Exception {
        Path schedule = Files.createDirectory(temporary.resolve("schedule"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        ScheduledBackupStore store = new ScheduledBackupStore(schedule, clock, "fixture-binding");
        BackupManagementWorker.Request invalid = parse("UPDATE_PLAN", ",\"update\":{\"expectedRevision\":0,\"enabled\":true,"
                + "\"zone\":\"America/Future_City\",\"time\":\"01:30\"}");
        assertThat(BackupManagementWorker.respond(invalid, store, null, clock).path("status").textValue())
                .isEqualTo("INVALID_ZONE");
        assertThat(store.read().revision).isZero();
        assertThat(store.read().enabled).isFalse();
        BackupManagementWorker.Request update = parse("UPDATE_PLAN", ",\"update\":{\"expectedRevision\":0,\"enabled\":true,"
                + "\"zone\":\"Asia/Shanghai\",\"time\":\"01:30\"}");
        JsonNode applied = BackupManagementWorker.respond(update, store, null, clock);
        assertThat(applied.path("status").asText()).isEqualTo("OK");
        assertThat(applied.path("plan").path("revision").longValue()).isEqualTo(1);
        assertThat(applied.path("plan").size()).isEqualTo(4);
        assertThat(applied.toString()).doesNotContain("fixture-binding", schedule.toString(), "expectedRevision");
        assertThat(BackupManagementWorker.respond(update, store, null, clock)).isEqualTo(applied);
        BackupManagementWorker.Request stale = BackupManagementWorker.parse(
                bytes(request("UPDATE_PLAN", ",\"update\":{\"expectedRevision\":0,\"enabled\":false,"
                        + "\"zone\":\"UTC\",\"time\":\"01:30\"}").replace(ID, "495136bb-4113-46d4-bd0d-e2c6944f2d12")), NOW);
        JsonNode conflict = BackupManagementWorker.respond(stale, store, null, clock);
        assertThat(conflict.path("status").asText()).isEqualTo("REVISION_CONFLICT");
        assertThat(conflict.path("currentRevision").longValue()).isEqualTo(1);
        assertThat(store.read().enabled).isTrue();
    }

    private static BackupManagementWorker.Request parse(String operation, String tail) throws Exception {
        return BackupManagementWorker.parse(bytes(request(operation, tail)), NOW);
    }

    private static String request(String operation, String tail) {
        return "{\"version\":1,\"requestId\":\"" + ID + "\",\"expiresAt\":\"2026-11-11T05:01:00Z\","
                + "\"operation\":\"" + operation + "\"" + tail + "}";
    }

    private static byte[] bytes(String json) { return json.getBytes(StandardCharsets.UTF_8); }
}
