package com.hrtoolkit.console.platform.backup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IndependentBackupRunnerTest {
    @TempDir Path directory;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-11T01:02:03Z"), ZoneOffset.UTC);

    @Test void buildsOnlyFixedNativeArgumentsWithNoCredentialInArgv() {
        Path executable = directory.resolve("dexp");
        Path attempt = directory.resolve("attempt");
        assertThat(IndependentBackupRunner.command(executable, attempt, "JS", 9)).containsExactly(
                executable.toString(), "CONFIG_FILE=" + attempt.resolve("dexp.conf"),
                "FILE=backup.dmp", "DIRECTORY=" + attempt, "LOG=dexp.log", "SCHEMAS=JS",
                "DUMMY=N", "PARALLEL=1", "TABLE_PARALLEL=1", "FILE_VERSION=9");
        assertThat(IndependentBackupRunner.connectionConfig("JS_BACKUP", "Example_123", 5236))
                .isEqualTo("DUMP_CONN_STR=(JS_BACKUP/Example_123@127.0.0.1:5236)\n");
        assertThatThrownBy(() -> IndependentBackupRunner.connectionConfig("JS_BACKUP", "bad\nSCHEMAS=GD", 5236))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void planRejectsCaseFoldingMultipleSchemasAndUnrecognizedFields() throws Exception {
        for (String schema : Arrays.asList("Js", "JS,GD", "JS*")) {
            assertThatThrownBy(() -> IndependentBackupPlan.parse(planJson(schema), directory.resolve("plan.json")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        String extraField = planJson("JS").replace("\"version\":1", "\"version\":1,\"host\":\"10.0.0.1\"");
        assertThatThrownBy(() -> IndependentBackupPlan.parse(extraField, directory.resolve("plan.json")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void planAcceptsOnlyAnIntegerRuntimeLimitWithinOneDay() throws Exception {
        Path source = directory.resolve("plan.json");
        for (String limit : Arrays.asList("1", "86400")) {
            assertThat(IndependentBackupPlan.parse(withRuntimeLimit(limit), source)).isNotNull();
        }
        for (String limit : Arrays.asList("0", "86401", "1.0", "\"1\"", "null")) {
            assertThatThrownBy(() -> IndependentBackupPlan.parse(withRuntimeLimit(limit), source))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void publishesArtifactAndStatusTogetherAndOnlyAfterExit() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path unverified = directory.resolve("tasks/js-backup/unverified");
        Path pending = directory.resolve("locks/dm-5236-JS.pending.json");
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> {
            Path attempt = builder.directory().toPath();
            Path config = attempt.resolve("dexp.conf");
            assertThat(builder.command()).doesNotContain("Example_123");
            assertThat(Files.getPosixFilePermissions(config)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
            assertThat(Files.readAllLines(config)).containsExactly("DUMP_CONN_STR=(JS_BACKUP/Example_123@127.0.0.1:5236)");
            assertThat(pending).isRegularFile();
            Files.write(attempt.resolve("backup.dmp"), new byte[] {1, 2, 3});
            assertThat(children(unverified)).isZero();
            return exited(0);
        });
        assertThat(runner.run(plan).name()).isEqualTo("ARTIFACT_UNVERIFIED");
        Path result;
        try (Stream<Path> entries = Files.list(unverified)) { result = entries.findFirst().get(); }
        assertThat(result.resolve("backup.dmp")).hasBinaryContent(new byte[] {1, 2, 3});
        assertThat(result.resolve("status.json")).content()
                .contains("\"state\":\"ARTIFACT_UNVERIFIED\"", "\"sizeBytes\":3", "\"maxRuntimeSeconds\":43200");
        assertThat(result.resolve("dexp.conf")).doesNotExist();
        assertThat(pending).doesNotExist();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void rejectsNonzeroEvenWithOutputAndZeroWithoutOutput() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        IndependentBackupRunner partial = new IndependentBackupRunner(CLOCK, builder -> {
            Files.write(builder.directory().toPath().resolve("backup.dmp"), new byte[] {1});
            return exited(7);
        });
        IndependentBackupRunner missing = new IndependentBackupRunner(CLOCK, builder -> exited(0));
        assertThat(partial.run(plan)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
        assertThat(missing.run(plan)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
        assertThat(children(directory.resolve("tasks/js-backup/unverified"))).isZero();
        assertThat(children(directory.resolve("tasks/js-backup/failed"))).isEqualTo(2);
        assertThat(directory.resolve("locks/dm-5236-JS.pending.json")).doesNotExist();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void timedOutExportIsFailedAfterGracefulAndForceWaitAndCredentialCleanup() throws Exception {
        linuxPlan();
        IndependentBackupPlan plan = IndependentBackupPlan.parse(withRuntimeLimit("1"), directory.resolve("plan.json"));
        List<String> calls = new ArrayList<>();
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> {
            Files.write(builder.directory().toPath().resolve("backup.dmp"), new byte[] {1});
            return new FakeProcess(0) {
                @Override public boolean waitFor(long time, TimeUnit unit) {
                    calls.add("wait-" + unit.toSeconds(time));
                    return calls.contains("force");
                }
                @Override public void destroy() { calls.add("terminate"); }
                @Override public Process destroyForcibly() { calls.add("force"); return this; }
            };
        });
        assertThat(runner.run(plan)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
        assertThat(calls).containsExactly("wait-1", "terminate", "wait-5", "force", "wait-5");
        Path result;
        try (Stream<Path> entries = Files.list(directory.resolve("tasks/js-backup/failed"))) {
            result = entries.findFirst().get();
        }
        assertThat(result.resolve("status.json")).content().contains("\"reason\":\"DEXP_TIMEOUT\"");
        assertThat(result.resolve("dexp.conf")).doesNotExist();
        assertThat(directory.resolve("locks/dm-5236-JS.pending.json")).doesNotExist();
        assertThat(children(directory.resolve("tasks/js-backup/unverified"))).isZero();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void timedOutExportKeepsGuardWhenProcessExitCannotBeConfirmed() throws Exception {
        linuxPlan();
        IndependentBackupPlan plan = IndependentBackupPlan.parse(withRuntimeLimit("1"), directory.resolve("plan.json"));
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> new FakeProcess(0) {
            @Override public boolean waitFor(long time, TimeUnit unit) { return false; }
        });
        assertThat(runner.run(plan)).isEqualTo(IndependentBackupRunner.Outcome.RECOVERY_REQUIRED);
        assertThat(directory.resolve("locks/dm-5236-JS.pending.json")).isRegularFile();
        assertThat(children(directory.resolve("tasks/js-backup/failed"))).isZero();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void interruptedExportWithVerifiedExitCleansCredentialsAndPreservesInterrupt() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> new FakeProcess(143) {
            @Override public boolean waitFor(long time, TimeUnit unit) throws InterruptedException {
                if (unit.toSeconds(time) == 43200) throw new InterruptedException();
                return true;
            }
        });
        try {
            assertThat(runner.run(plan)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        Path result;
        try (Stream<Path> entries = Files.list(directory.resolve("tasks/js-backup/failed"))) {
            result = entries.findFirst().get();
        }
        assertThat(result.resolve("status.json")).content().contains("\"reason\":\"DEXP_INTERRUPTED\"");
        assertThat(result.resolve("dexp.conf")).doesNotExist();
        assertThat(directory.resolve("locks/dm-5236-JS.pending.json")).doesNotExist();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void sameDatabaseTargetCannotRunTwiceAndInterruptedWaitKeepsGuard() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        IndependentBackupPlan second = IndependentBackupPlan.parse(
                planJson("JS").replace("js-backup", "js-other"), directory.resolve("plan.json"));
        AtomicInteger launches = new AtomicInteger();
        IndependentBackupRunner contender = new IndependentBackupRunner(CLOCK, builder -> {
            launches.incrementAndGet();
            return exited(0);
        });
        IndependentBackupRunner first = new IndependentBackupRunner(CLOCK, builder -> {
            assertThat(contender.run(second)).isEqualTo(IndependentBackupRunner.Outcome.BUSY);
            return new FakeProcess(0) {
                @Override public boolean waitFor(long time, TimeUnit unit) throws InterruptedException {
                    if (unit.toSeconds(time) == 43200) throw new InterruptedException();
                    return false;
                }
            };
        });
        try {
            assertThat(first.run(plan)).isEqualTo(IndependentBackupRunner.Outcome.RECOVERY_REQUIRED);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(directory.resolve("locks/dm-5236-JS.pending.json")).isRegularFile();
        assertThat(contender.run(second)).isEqualTo(IndependentBackupRunner.Outcome.RECOVERY_REQUIRED);
        assertThat(launches).hasValue(0);
    }

    @Test @EnabledOnOs(OS.LINUX)
    void refusesCredentialSymlinkBeforeStartingNativeProgram() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path credential = directory.resolve("credential.json");
        Path actual = Files.move(credential, directory.resolve("actual.json"));
        Files.createSymbolicLink(credential, actual);
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> {
            throw new AssertionError("native program started despite symlink");
        });
        assertThatThrownBy(() -> runner.run(plan)).isInstanceOf(java.io.IOException.class);
    }

    private IndependentBackupPlan linuxPlan() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Path executable = Files.createFile(directory.resolve("dexp"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        assertThat(executable).isExecutable();
        Path credential = Files.createFile(directory.resolve("credential.json"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(credential, Collections.singletonList("{\"username\":\"JS_BACKUP\",\"password\":\"Example_123\"}"),
                StandardCharsets.UTF_8);
        return IndependentBackupPlan.parse(planJson("JS"), directory.resolve("plan.json"));
    }

    private String planJson(String schema) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                .put("version", 1).put("taskId", "js-backup").put("schema", schema).put("port", 5236)
                .put("dexpPath", directory.resolve("dexp").toString())
                .put("credentialFile", directory.resolve("credential.json").toString())
                .put("backupRoot", directory.toString()).toString();
    }

    private String withRuntimeLimit(String value) throws Exception {
        return planJson("JS").replace("\"version\":1", "\"version\":1,\"maxRuntimeSeconds\":" + value);
    }

    private static long children(Path directory) throws java.io.IOException {
        try (Stream<Path> entries = Files.list(directory)) { return entries.count(); }
    }

    private static Process exited(int code) { return new FakeProcess(code); }

    private static class FakeProcess extends Process {
        private final int code;
        FakeProcess(int code) { this.code = code; }
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { throw new AssertionError("Unbounded native wait"); }
        @Override public boolean waitFor(long time, TimeUnit unit) throws InterruptedException { return true; }
        @Override public int exitValue() { return code; }
        @Override public void destroy() { }
    }
}
