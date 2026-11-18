package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.BackupDownloadFrames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class BackupCatalogueTest {
    private static final String FAILED = "FAILED";
    private static final String UNVERIFIED = "ARTIFACT_UNVERIFIED";
    private static final Instant TIME = Instant.parse("2026-11-11T01:02:03Z");

    @TempDir Path directory;

    @Test @EnabledOnOs(OS.LINUX)
    void nativeDownloadOpensOnlyTheExpectedRegularFileAndDoesNotWaitForAPipeWriter() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        Path dump = attempt.resolve("backup.dmp");
        java.nio.file.attribute.UserPrincipal owner = Files.getOwner(attempt);
        BackupFiles.FileIdentity expected = BackupFiles.privateFileIdentity(dump, owner);
        try (BackupArtifact.AttemptLock lock = BackupArtifact.tryLock(attempt, owner)) {
            try (LinuxBackupFile file = LinuxBackupFile.open(lock.directory, lock.name(plan.artifactName()), owner, expected)) {
                byte[] result = new byte[3];
                assertThat(file.read(0, result, result.length)).isEqualTo(3);
                assertThat(result).containsExactly((byte) 1, (byte) 2, (byte) 3);
            }
            Files.move(dump, attempt.resolve("original.dmp"));
            BackupFiles.createPrivateFile(dump, new byte[]{4, 5, 6});
            assertThatThrownBy(() -> LinuxBackupFile.open(lock.directory, lock.name(plan.artifactName()), owner, expected)).isInstanceOf(IOException.class);
            Files.delete(dump);
            Files.createSymbolicLink(dump, attempt.resolve("original.dmp"));
            assertThatThrownBy(() -> LinuxBackupFile.open(lock.directory, lock.name(plan.artifactName()), owner, expected)).isInstanceOf(IOException.class);
            Files.delete(dump);
            Process fifo = new ProcessBuilder("mkfifo", "-m", "600", dump.toString()).start();
            assertThat(fifo.waitFor()).isZero();
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () ->
                    assertThatThrownBy(() -> LinuxBackupFile.open(lock.directory, lock.name(plan.artifactName()), owner, expected)).isInstanceOf(IOException.class));
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void streamsOnlyTheRegisteredDumpAndHoldsTheDeleteLockThroughDelivery() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        byte[] source = new byte[137_271];
        new java.util.Random(42).nextBytes(source);
        Path attempt = register(plan, id(100), UNVERIFIED, TIME, source);
        String token = history(plan, id(100)).path("artifactToken").textValue();
        BackupArtifact.Reference reference = BackupArtifact.Reference.parse(
                IndependentBackupPlan.JSON.createObjectNode().put("attemptId", id(100)).put("artifactToken", token));
        byte[] requestDigest = new byte[32];
        new java.util.Random(43).nextBytes(requestDigest);
        ByteArrayOutputStream framed = new ByteArrayOutputStream();
        try (BackupArtifact.Download download = BackupArtifact.openDownload(plan, reference, () -> true)) {
            assertThat(download.size()).isEqualTo(source.length);
            assertThat(BackupArtifact.delete(plan, reference, () -> true)).isEqualTo(BackupArtifact.Deletion.ARTIFACT_BUSY);
            download.transferFramedTo(framed, requestDigest);
        }
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        BackupDownloadFrames.relay(new ByteArrayInputStream(framed.toByteArray()), received, source.length, requestDigest, () -> true);
        assertThat(received.toByteArray()).isEqualTo(source);
        assertThat(BackupArtifact.delete(plan, reference, () -> true)).isEqualTo(BackupArtifact.Deletion.REMOVED);
        assertThatThrownBy(() -> BackupArtifact.openDownload(plan, reference, () -> true)).isInstanceOf(IOException.class);
        assertThat(attempt.resolve("status.json")).exists();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void refusesAReplacementAndReleasesTheAttemptAfterAConsumerFailure() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        String token = history(plan, id(100)).path("artifactToken").textValue();
        BackupArtifact.Reference reference = BackupArtifact.Reference.parse(
                IndependentBackupPlan.JSON.createObjectNode().put("attemptId", id(100)).put("artifactToken", token));
        assertThatThrownBy(() -> {
            try (BackupArtifact.Download download = BackupArtifact.openDownload(plan, reference, () -> true)) {
                download.transferTo(new java.io.OutputStream() {
                    @Override public void write(int value) throws IOException { throw new IOException("disconnected"); }
                });
            }
        }).isInstanceOf(IOException.class).hasMessage("disconnected");
        try (BackupArtifact.Download download = BackupArtifact.openDownload(plan, reference, () -> true)) {
            assertThat(download.size()).isEqualTo(3);
        }
        AtomicBoolean eligible = new AtomicBoolean(true);
        try (BackupArtifact.Download download = BackupArtifact.openDownload(plan, reference, eligible::get)) {
            eligible.set(false);
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            assertThatThrownBy(() -> download.transferTo(received)).isInstanceOf(IOException.class);
            assertThat(received.size()).isZero();
        }
        Path dump = attempt.resolve("backup.dmp");
        Files.move(dump, attempt.resolve("original.dmp"));
        BackupFiles.createPrivateFile(dump, new byte[]{4, 5, 6});
        assertThatThrownBy(() -> BackupArtifact.openDownload(plan, reference, () -> true)).isInstanceOf(IOException.class);
    }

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
                assertThat(entry.path("artifactState").asText()).isEqualTo("AVAILABLE");
                assertThat(entry.path("artifactToken").asText()).matches("[a-f0-9]{64}");
                assertThat(entry.fieldNames()).toIterable().containsExactlyInAnyOrder(
                        "attemptId", "state", "startedAt", "finishedAt", "reason", "sizeBytes",
                        "artifactState", "artifactToken");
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

    @Test @EnabledOnOs(OS.LINUX)
    void removesOnlyTheRegisteredDumpAndReplaysTheSameToken() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        BackupFiles.createPrivateFile(attempt.resolve("process.log"), new byte[]{7});
        byte[] status = Files.readAllBytes(attempt.resolve("status.json"));
        String token = history(plan, id(100)).path("artifactToken").textValue();
        JsonNode result = delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC));
        assertThat(result.path("status").asText()).isEqualTo("OK");
        assertThat(result.path("attemptId").asText()).isEqualTo(id(100));
        assertThat(result.path("removed").booleanValue()).isTrue();
        assertThat(result.size()).isEqualTo(6);
        assertThat(attempt.resolve("backup.dmp")).doesNotExist();
        assertThat(Files.readAllBytes(attempt.resolve("status.json"))).isEqualTo(status);
        assertThat(Files.readAllBytes(attempt.resolve("process.log"))).containsExactly((byte) 7);
        JsonNode record = history(plan, id(100));
        assertThat(record.path("artifactState").asText()).isEqualTo("REMOVED");
        assertThat(record.path("sizeBytes").longValue()).isEqualTo(3);
        assertThat(record.has("artifactToken")).isFalse();
        assertThat(delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC)).path("status").asText())
                .isEqualTo("OK");
        assertThat(delete(plan, id(100), differentToken(token), Clock.fixed(TIME, ZoneOffset.UTC))
                .path("status").asText()).isEqualTo("ARTIFACT_UNAVAILABLE");
    }

    @Test @EnabledOnOs(OS.LINUX)
    void rejectsAStaleTokenAndReferencesToOtherAttemptsOrPlans() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        Path other = register(plan, id(101), UNVERIFIED, TIME);
        Path failed = register(plan, id(102), FAILED, TIME);
        BackupFiles.createPrivateFile(failed.resolve("backup.dmp"), new byte[]{1, 2, 3});
        String token = history(plan, id(100)).path("artifactToken").textValue();
        Clock clock = Clock.fixed(TIME, ZoneOffset.UTC);
        assertThat(delete(plan, id(101), token, clock).path("status").asText()).isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(delete(plan, id(102), token, clock).path("status").asText()).isEqualTo("ARTIFACT_UNAVAILABLE");
        IndependentBackupPlan differentPlan = plan(directory, directory.resolve("different-plan.json"));
        assertThat(delete(differentPlan, id(100), token, clock).path("status").asText())
                .isEqualTo("ARTIFACT_UNAVAILABLE");
        Files.move(attempt.resolve("backup.dmp"), attempt.resolve("original.dmp"));
        BackupFiles.createPrivateFile(attempt.resolve("backup.dmp"), new byte[]{4, 5, 6});
        assertThat(delete(plan, id(100), token, clock).path("status").asText()).isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(history(plan, id(100)).isMissingNode()).isTrue();
        String otherToken = history(plan, id(101)).path("artifactToken").textValue();
        Files.move(other.resolve("status.json"), other.resolve("original-status.json"));
        assertThat(delete(plan, id(101), otherToken, clock).path("status").asText())
                .isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(Files.readAllBytes(attempt.resolve("backup.dmp"))).containsExactly((byte) 4, (byte) 5, (byte) 6);
        assertThat(other.resolve("backup.dmp")).exists();
        assertThat(failed.resolve("backup.dmp")).exists();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void keepsLegacyHistoryWithoutAuthorizingAnUnboundDump() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = privateDirectory(bucket(plan, UNVERIFIED).resolve(id(100)));
        writeStatus(attempt, status(plan, id(100), UNVERIFIED, TIME));
        BackupFiles.createPrivateFile(attempt.resolve("backup.dmp"), new byte[]{1, 2, 3});
        JsonNode record = history(plan, id(100));
        assertThat(record.path("sizeBytes").asLong()).isEqualTo(3);
        assertThat(record.has("artifactState")).isFalse();
        assertThat(record.has("artifactToken")).isFalse();
        assertThat(delete(plan, id(100), String.format("%064d", 0), Clock.fixed(TIME, ZoneOffset.UTC))
                .path("status").asText()).isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(attempt.resolve("backup.dmp")).exists();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void preservesAReplacementRacedIntoTheSourceDuringQuarantine() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        Path dump = attempt.resolve("backup.dmp");
        Path original = attempt.resolve("original.dmp");
        String token = history(plan, id(100)).path("artifactToken").textValue();
        AtomicBoolean replaced = new AtomicBoolean();
        Clock racing = clock(() -> {
            if (Files.exists(attempt.resolve(".artifact-delete.json")) && replaced.compareAndSet(false, true)) {
                try {
                    Files.move(dump, original);
                    BackupFiles.createPrivateFile(dump, new byte[]{4, 5, 6});
                } catch (IOException failure) {
                    throw new AssertionError(failure);
                }
            }
            return TIME;
        });
        assertThat(delete(plan, id(100), token, racing).path("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(Files.readAllBytes(original)).containsExactly((byte) 1, (byte) 2, (byte) 3);
        Path staged = staging(attempt).resolve("backup.dmp");
        assertThat(Files.readAllBytes(Files.exists(dump) ? dump : staged)).containsExactly((byte) 4, (byte) 5, (byte) 6);
        assertThat(staged.resolveSibling("ready.json")).doesNotExist();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void doesNotOverwriteAnUnexpectedStagedEntry() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        String token = history(plan, id(100)).path("artifactToken").textValue();
        AtomicBoolean planted = new AtomicBoolean();
        Clock racing = clock(() -> {
            if (Files.exists(attempt.resolve(".artifact-delete.json")) && planted.compareAndSet(false, true)) {
                try {
                    BackupFiles.createPrivateFile(staging(attempt).resolve("backup.dmp"), new byte[]{4, 5, 6});
                } catch (IOException failure) {
                    throw new AssertionError(failure);
                }
            }
            return TIME;
        });
        assertThat(delete(plan, id(100), token, racing).path("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(Files.readAllBytes(attempt.resolve("backup.dmp"))).containsExactly((byte) 1, (byte) 2, (byte) 3);
        assertThat(Files.readAllBytes(staging(attempt).resolve("backup.dmp"))).containsExactly((byte) 4, (byte) 5, (byte) 6);
    }

    @Test @EnabledOnOs(OS.LINUX)
    void resumesAfterQuarantineAndRequiresProofBeforeReportingRemoval() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        String token = history(plan, id(100)).path("artifactToken").textValue();
        Clock expiring = clock(() -> {
            try {
                return Files.exists(attempt.resolve(".artifact-delete.json"))
                        && Files.exists(staging(attempt).resolve("ready.json")) ? TIME.plusSeconds(60) : TIME;
            } catch (IOException failure) {
                throw new AssertionError(failure);
            }
        });
        assertThat(delete(plan, id(100), token, expiring).path("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(attempt.resolve("backup.dmp")).doesNotExist();
        Path stage = staging(attempt);
        assertThat(stage.resolve("backup.dmp")).exists();
        assertThat(history(plan, id(100)).path("artifactState").asText()).isEqualTo("DELETE_PENDING");
        assertThat(history(plan, id(100)).path("artifactToken").asText()).isEqualTo(token);
        assertThat(delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC)).path("status").asText()).isEqualTo("OK");
        assertThat(stage.resolve("backup.dmp")).doesNotExist();
        assertThat(history(plan, id(100)).path("artifactState").asText()).isEqualTo("REMOVED");
        Files.delete(stage.resolve("ready.json"));
        assertThat(history(plan, id(100)).isMissingNode()).isTrue();
        assertThat(delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC)).path("status").asText())
                .isEqualTo("ARTIFACT_UNAVAILABLE");
    }

    private static Path staging(Path attempt) throws IOException {
        try (Stream<Path> entries = Files.list(attempt)) {
            return entries.filter(path -> path.getFileName().toString().startsWith(".artifact-quarantine-"))
                    .findFirst().orElseThrow(() -> new IOException("No quarantine directory"));
        }
    }

    private static Clock clock(Supplier<Instant> instant) {
        return new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
            @Override public Instant instant() { return instant.get(); }
        };
    }

    @Test @EnabledOnOs(OS.LINUX)
    void returnsBusyWhileAnotherOperationHoldsTheAttemptLock() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        String token = history(plan, id(100)).path("artifactToken").textValue();
        Path lock = attempt.resolve(".artifact.lock");
        BackupFiles.createPrivateFile(lock, new byte[0]);
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.WRITE); FileLock ignored = channel.lock()) {
            JsonNode result = delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC));
            assertThat(result.path("status").asText()).isEqualTo("ARTIFACT_BUSY");
            assertThat(attempt.resolve("backup.dmp")).exists();
            assertThat(attempt.resolve(".artifact-delete.json")).doesNotExist();
        }
        assertThat(delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC)).path("status").asText())
                .isEqualTo("OK");
    }

    @Test @EnabledOnOs(OS.LINUX)
    void refusesAnUnsafeLockMarkerAndArtifactWithoutRemovingAnyFiles() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        Path outside = privateDirectory(directory.resolve("outside"));
        Path reference = outside.resolve("private-file");
        BackupFiles.createPrivateFile(reference, new byte[]{4, 5, 6});
        String token = history(plan, id(100)).path("artifactToken").textValue();
        Clock clock = Clock.fixed(TIME, ZoneOffset.UTC);
        Path lock = Files.createSymbolicLink(attempt.resolve(".artifact.lock"), reference);
        assertThat(delete(plan, id(100), token, clock).path("status").asText()).isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(Files.isSymbolicLink(lock)).isTrue();
        Files.delete(lock);
        Path marker = Files.createLink(attempt.resolve(".artifact-delete.json"), reference);
        assertThat(delete(plan, id(100), token, clock).path("status").asText()).isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(marker).exists();
        Files.delete(marker);
        Path dump = attempt.resolve("backup.dmp");
        Path secondLink = Files.createLink(outside.resolve("linked-dump"), dump);
        assertThat(delete(plan, id(100), token, clock).path("status").asText()).isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(Files.isSameFile(dump, secondLink)).isTrue();
        assertThat(Files.readAllBytes(reference)).containsExactly((byte) 4, (byte) 5, (byte) 6);
    }

    @Test @EnabledOnOs(OS.LINUX)
    void refusesTheSameAttemptIdWhenItAlsoAppearsInTheFailedBucket() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        String token = history(plan, id(100)).path("artifactToken").textValue();
        Path failed = register(plan, id(100), FAILED, TIME);
        assertThat(delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC)).path("status").asText())
                .isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(attempt.resolve("backup.dmp")).exists();
        assertThat(attempt.resolve(".artifact.lock")).doesNotExist();
        assertThat(failed.resolve("status.json")).exists();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void expiryAfterMarkingLeavesADurablePendingDeletionForRetry() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path attempt = register(plan, id(100), UNVERIFIED, TIME);
        Path marker = attempt.resolve(".artifact-delete.json");
        String token = history(plan, id(100)).path("artifactToken").textValue();
        Clock expiring = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
            @Override public Instant instant() { return Files.exists(marker) ? TIME.plusSeconds(60) : TIME; }
        };
        assertThat(delete(plan, id(100), token, expiring).path("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(attempt.resolve("backup.dmp")).exists();
        assertThat(Files.getPosixFilePermissions(marker)).isEqualTo(BackupFiles.PRIVATE_FILE);
        JsonNode pending = history(plan, id(100));
        assertThat(pending.path("artifactState").asText()).isEqualTo("DELETE_PENDING");
        assertThat(pending.path("artifactToken").textValue()).isEqualTo(token);
        assertThat(delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC)).path("status").asText())
                .isEqualTo("OK");
        assertThat(history(plan, id(100)).path("artifactState").asText()).isEqualTo("REMOVED");
        BackupFiles.createPrivateFile(attempt.resolve("backup.dmp"), new byte[]{4, 5, 6});
        assertThat(delete(plan, id(100), token, Clock.fixed(TIME, ZoneOffset.UTC)).path("status").asText())
                .isEqualTo("ARTIFACT_UNAVAILABLE");
        assertThat(history(plan, id(100)).isMissingNode()).isTrue();
        assertThat(Files.readAllBytes(attempt.resolve("backup.dmp"))).containsExactly((byte) 4, (byte) 5, (byte) 6);
    }

    private static JsonNode history(IndependentBackupPlan plan, String attemptId) throws IOException {
        for (JsonNode entry : BackupCatalogue.list(plan)) {
            if (attemptId.equals(entry.path("attemptId").asText())) return entry;
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    private static JsonNode delete(IndependentBackupPlan plan, String attemptId, String token, Clock clock)
            throws IOException {
        ObjectNode request = IndependentBackupPlan.JSON.createObjectNode()
                .put("version", 1).put("requestId", UUID.randomUUID().toString()).put("operation", "DELETE_ARTIFACT")
                .put("expiresAt", TIME.plusSeconds(60).toString());
        request.putObject("artifact").put("attemptId", attemptId).put("artifactToken", token);
        return BackupManagementWorker.respond(BackupManagementWorker.parse(
                IndependentBackupPlan.JSON.writeValueAsBytes(request), TIME), null, plan, clock);
    }

    private static String differentToken(String token) {
        return (token.charAt(0) == '0' ? "1" : "0") + token.substring(1);
    }

    private IndependentBackupPlan linuxPlan() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        return plan(directory);
    }

    private IndependentBackupPlan plan(Path root) throws Exception {
        return plan(root, directory.resolve("plan.json"));
    }

    private IndependentBackupPlan plan(Path root, Path source) throws Exception {
        return IndependentBackupPlan.parse(IndependentBackupPlan.JSON.createObjectNode()
                .put("version", 1).put("taskId", "fixture-task").put("schema", "FIXTURE").put("port", 5236)
                .put("dexpPath", directory.resolve("dexp").toString())
                .put("credentialFile", directory.resolve("credential.json").toString())
                .put("backupRoot", root.toString()).toString(), source);
    }

    private static Path bucket(IndependentBackupPlan plan, String state) throws IOException {
        Path tasks = BackupFiles.ensureDirectory(plan.backupRoot.resolve("tasks"), null);
        Path task = BackupFiles.ensureDirectory(tasks.resolve(plan.taskId), null);
        return BackupFiles.ensureDirectory(task.resolve(FAILED.equals(state) ? "failed" : "unverified"), null);
    }

    private static Path register(IndependentBackupPlan plan, String id, String state, Instant finished) throws IOException {
        return register(plan, id, state, finished, new byte[]{1, 2, 3});
    }

    private static Path register(IndependentBackupPlan plan, String id, String state, Instant finished, byte[] contents)
            throws IOException {
        Path attempt = privateDirectory(bucket(plan, state).resolve(id));
        ObjectNode status = status(plan, id, state, finished);
        if (UNVERIFIED.equals(state)) {
            Path dump = attempt.resolve("backup.dmp");
            BackupFiles.createPrivateFile(dump, contents);
            status.put("sizeBytes", contents.length);
            Map<String, Object> attrs = Files.readAttributes(dump, "unix:dev,ino,lastModifiedTime", LinkOption.NOFOLLOW_LINKS);
            status.putObject("artifactIdentity").put("device", (Long) attrs.get("dev")).put("inode", (Long) attrs.get("ino"))
                    .put("modifiedAt", ((FileTime) attrs.get("lastModifiedTime")).toInstant().toString());
        }
        writeStatus(attempt, status);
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
