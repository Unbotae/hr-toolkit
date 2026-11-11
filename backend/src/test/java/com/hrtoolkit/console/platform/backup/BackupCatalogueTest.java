package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackupCatalogueTest {
    private static final String FAILED = "FAILED";
    private static final String UNVERIFIED = "ARTIFACT_UNVERIFIED";
    private static final Instant TIME = Instant.parse("2026-11-11T01:02:03Z");

    @TempDir Path directory;

    @Test void refusesAMissingConfiguredBackupRoot() throws Exception {
        IndependentBackupPlan plan = plan(directory.resolve("absent"));
        assertThatThrownBy(() -> BackupCatalogue.list(plan)).isInstanceOf(IOException.class);
    }

    @Test @EnabledOnOs(OS.LINUX)
    void returnsEmptyBeforeTheFirstAttemptAndRefusesAnUnsafeTaskRoot() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        assertThat(BackupCatalogue.list(plan)).isEmpty();
        Path tasks = privateDirectory(directory.resolve("tasks"));
        Path outside = privateDirectory(directory.resolve("another-task"));
        Files.createSymbolicLink(tasks.resolve(plan.taskId), outside);
        assertThatThrownBy(() -> BackupCatalogue.list(plan)).isInstanceOf(IOException.class);
    }

    @Test @EnabledOnOs(OS.LINUX)
    void readsRecordsWrittenByTheRunnerAndProjectsOnlyPublicFields() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        BackupFiles.createPrivateFile(plan.credential, ("{\"username\":\"FIXTURE_USER\","
                + "\"password\":\"Fixture_123\"}").getBytes(StandardCharsets.UTF_8));
        Files.write(plan.executable, "#!/bin/sh\nprintf 'abc' > backup.dmp\n".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(plan.executable, PosixFilePermissions.fromString("rwx------"));
        Clock clock = Clock.fixed(TIME, ZoneOffset.UTC);
        IndependentBackupRunner runner = new IndependentBackupRunner(clock, ProcessBuilder::start);
        Path pending = directory.resolve("pending.json");
        assertThat(runner.runLocked(plan, pending, () -> true))
                .isEqualTo(IndependentBackupRunner.Outcome.ARTIFACT_UNVERIFIED);
        assertThat(new IndependentBackupRunner(clock, builder -> { throw new IOException("private diagnostic"); })
                .runLocked(plan, pending, () -> true)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);

        ArrayNode records = BackupCatalogue.list(plan);
        assertThat(records).hasSize(2);
        for (JsonNode entry : records) {
            assertThat(UUID.fromString(entry.path("attemptId").asText()).toString())
                    .isEqualTo(entry.path("attemptId").asText());
            assertThat(entry.path("startedAt").asText()).isEqualTo(TIME.toString());
            assertThat(entry.path("finishedAt").asText()).isEqualTo(TIME.toString());
            if (UNVERIFIED.equals(entry.path("state").asText())) {
                assertThat(entry.path("reason").asText()).isEqualTo("DEXP_EXIT_ZERO");
                assertThat(entry.path("sizeBytes").longValue()).isEqualTo(3);
                assertThat(entry.fieldNames()).toIterable().containsExactlyInAnyOrder(
                        "attemptId", "state", "startedAt", "finishedAt", "reason", "sizeBytes");
            } else {
                assertThat(entry.path("state").asText()).isEqualTo(FAILED);
                assertThat(entry.path("reason").asText()).isEqualTo("DEXP_START_FAILED");
                assertThat(entry.fieldNames()).toIterable().containsExactlyInAnyOrder(
                        "attemptId", "state", "startedAt", "finishedAt", "reason");
            }
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void sortsAcrossBothBucketsAndLimitsTheResultToThirty() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        for (int index = 0; index < 33; index++) {
            String state = index % 2 == 0 ? FAILED : UNVERIFIED;
            register(plan, id(index), state, TIME.plusMillis(index));
        }
        ArrayNode records = BackupCatalogue.list(plan);
        assertThat(records).hasSize(30);
        for (int index = 0; index < records.size(); index++) {
            assertThat(records.get(index).path("attemptId").asText()).isEqualTo(id(32 - index));
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void omitsRecordsWithInvalidIdentityStateTimeOrReason() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        register(plan, id(100), FAILED, TIME);
        for (String field : new String[]{"taskId", "attemptId", "schema", "port", "state", "reason", "finishedAt",
                "startedAt", "version"}) {
            String id = UUID.randomUUID().toString();
            Path attempt = privateDirectory(bucket(plan, FAILED).resolve(id));
            ObjectNode status = status(plan, id, FAILED, TIME);
            status.put(field, "forged");
            writeStatus(attempt, status);
        }
        String older = id(101);
        Path reversed = privateDirectory(bucket(plan, FAILED).resolve(older));
        writeStatus(reversed, status(plan, older, FAILED, TIME).put("startedAt", TIME.plusSeconds(1).toString()));
        register(plan, "AAAAAAAA-1111-2222-3333-444444444444", FAILED, TIME);
        privateDirectory(bucket(plan, FAILED).resolve(id(102)));
        Path malformed = privateDirectory(bucket(plan, FAILED).resolve(id(103)));
        BackupFiles.createPrivateFile(malformed.resolve("status.json"), new byte[8193]);
        Path pending = privateDirectory(directory.resolve("tasks").resolve(plan.taskId).resolve(".attempt-" + id(104)));
        writeStatus(pending, status(plan, id(104), FAILED, TIME));
        assertThat(BackupCatalogue.list(plan)).extracting(entry -> entry.path("attemptId").asText())
                .containsExactly(id(100));
    }

    @Test @EnabledOnOs(OS.LINUX)
    void omitsLinksInAttemptDirectoriesStatusAndArtifacts() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path valid = register(plan, id(100), UNVERIFIED, TIME);
        Path failed = bucket(plan, FAILED);
        Path unverified = bucket(plan, UNVERIFIED);
        Files.createSymbolicLink(failed.resolve(id(101)), valid);
        Path statusSymlink = privateDirectory(failed.resolve(id(102)));
        Path outside = privateDirectory(directory.resolve("outside"));
        writeStatus(outside, status(plan, id(102), FAILED, TIME));
        Files.createSymbolicLink(statusSymlink.resolve("status.json"), outside.resolve("status.json"));

        Path hardlinkedStatus = register(plan, id(103), FAILED, TIME);
        Files.createLink(outside.resolve("linked-status.json"), hardlinkedStatus.resolve("status.json"));

        Path artifactSymlink = privateDirectory(unverified.resolve(id(104)));
        writeStatus(artifactSymlink, status(plan, id(104), UNVERIFIED, TIME));
        Path outsideArtifact = outside.resolve("backup.dmp");
        BackupFiles.createPrivateFile(outsideArtifact, new byte[]{1, 2, 3});
        Files.createSymbolicLink(artifactSymlink.resolve("backup.dmp"), outsideArtifact);
        Path hardlinkedArtifact = register(plan, id(105), UNVERIFIED, TIME);
        Files.createLink(outside.resolve("linked.dmp"), hardlinkedArtifact.resolve("backup.dmp"));

        assertThat(BackupCatalogue.list(plan)).extracting(entry -> entry.path("attemptId").asText())
                .containsExactly(id(100));
    }

    @Test @EnabledOnOs(OS.LINUX)
    void omitsNonprivateOrSizeMismatchedPublications() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        register(plan, id(100), UNVERIFIED, TIME);
        Path wrongSize = register(plan, id(101), UNVERIFIED, TIME);
        Files.write(wrongSize.resolve("backup.dmp"), new byte[]{1, 2});
        Path publicArtifact = register(plan, id(102), UNVERIFIED, TIME);
        Files.setPosixFilePermissions(publicArtifact.resolve("backup.dmp"), PosixFilePermissions.fromString("rw-r-----"));
        Path publicStatus = register(plan, id(103), FAILED, TIME);
        Files.setPosixFilePermissions(publicStatus.resolve("status.json"), PosixFilePermissions.fromString("rw-r-----"));
        Path publicAttempt = register(plan, id(104), FAILED, TIME);
        Files.setPosixFilePermissions(publicAttempt, PosixFilePermissions.fromString("rwxr-x---"));
        Path redirectedArtifact = privateDirectory(bucket(plan, UNVERIFIED).resolve(id(105)));
        writeStatus(redirectedArtifact, status(plan, id(105), UNVERIFIED, TIME).put("artifact", "../../other.dmp"));
        Path missingArtifact = privateDirectory(bucket(plan, UNVERIFIED).resolve(id(106)));
        writeStatus(missingArtifact, status(plan, id(106), UNVERIFIED, TIME));
        assertThat(BackupCatalogue.list(plan)).extracting(entry -> entry.path("attemptId").asText())
                .containsExactly(id(100));
    }

    @Test @EnabledOnOs(OS.LINUX)
    void refusesToReturnAPartialCatalogueWhenTheScanBudgetIsExceeded() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        register(plan, id(100), FAILED, TIME);
        Path failed = bucket(plan, FAILED);
        Path unverified = bucket(plan, UNVERIFIED);
        for (int index = 0; index < 4095; index++) {
            Files.createFile((index % 2 == 0 ? failed : unverified).resolve("unregistered-" + index));
        }
        assertThat(BackupCatalogue.list(plan)).hasSize(1);
        Files.createFile(unverified.resolve("beyond-limit"));
        assertThatThrownBy(() -> BackupCatalogue.list(plan)).isInstanceOf(IOException.class)
                .hasMessage("Backup catalogue scan limit exceeded");
    }

    @Test @EnabledOnOs(OS.LINUX)
    void omitsAnAttemptRegisteredInBothTerminalBuckets() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        register(plan, id(100), FAILED, TIME);
        register(plan, id(100), UNVERIFIED, TIME);
        register(plan, id(101), FAILED, TIME);
        assertThat(BackupCatalogue.list(plan)).extracting(entry -> entry.path("attemptId").asText())
                .containsExactly(id(101));
    }

    private IndependentBackupPlan linuxPlan() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        return plan(directory);
    }

    private IndependentBackupPlan plan(Path root) throws Exception {
        return IndependentBackupPlan.parse(IndependentBackupPlan.JSON.createObjectNode()
                .put("version", 1).put("taskId", "fixture-task").put("schema", "FIXTURE").put("port", 5236)
                .put("dexpPath", directory.resolve("dexp").toString())
                .put("credentialFile", directory.resolve("credential.json").toString())
                .put("backupRoot", root.toString()).toString(), directory.resolve("plan.json"));
    }

    private static Path bucket(IndependentBackupPlan plan, String state) throws IOException {
        Path tasks = BackupFiles.ensureDirectory(plan.backupRoot.resolve("tasks"), null);
        Path task = BackupFiles.ensureDirectory(tasks.resolve(plan.taskId), null);
        return BackupFiles.ensureDirectory(task.resolve(FAILED.equals(state) ? "failed" : "unverified"), null);
    }

    private static Path register(IndependentBackupPlan plan, String id, String state, Instant finished) throws IOException {
        Path attempt = privateDirectory(bucket(plan, state).resolve(id));
        writeStatus(attempt, status(plan, id, state, finished));
        if (UNVERIFIED.equals(state)) BackupFiles.createPrivateFile(attempt.resolve("backup.dmp"), new byte[]{1, 2, 3});
        return attempt;
    }

    private static ObjectNode status(IndependentBackupPlan plan, String id, String state, Instant finished) {
        ObjectNode status = IndependentBackupPlan.JSON.createObjectNode()
                .put("version", 1).put("taskId", plan.taskId).put("attemptId", id)
                .put("port", plan.port).put("schema", plan.schema).put("state", state)
                .put("startedAt", TIME.toString()).put("finishedAt", finished.toString());
        if (UNVERIFIED.equals(state)) {
            return status.put("reason", "DEXP_EXIT_ZERO").put("nativeExitCode", 0)
                    .put("artifact", "backup.dmp").put("sizeBytes", 3);
        }
        return status.put("reason", "DEXP_EXIT_NONZERO").put("nativeExitCode", 7);
    }

    private static void writeStatus(Path attempt, ObjectNode status) throws IOException {
        BackupFiles.createPrivateFile(attempt.resolve("status.json"), IndependentBackupPlan.JSON.writeValueAsBytes(status));
    }

    private static Path privateDirectory(Path path) throws IOException {
        return Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static String id(long value) {
        return new UUID(0, value).toString();
    }
}
