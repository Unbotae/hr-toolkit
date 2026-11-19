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
import java.time.LocalTime;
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

    @Test void mysqlPlanUsesOneNamedDatabaseAndASeparatePrivateOptionFile() throws Exception {
        Path attempt = directory.resolve("attempt");
        com.fasterxml.jackson.databind.node.ObjectNode mysql = mysqlPlanJson();
        IndependentBackupPlan plan = IndependentBackupPlan.parse(mysql.toString(), directory.resolve("plan.json"));
        assertThat(plan.targetName()).isEqualTo("mysql-3306-HR_WORK");
        assertThat(plan.schema).isEqualTo("Hr_Work");
        assertThat(plan.artifactName()).isEqualTo("backup.sql");
        assertThat(IndependentBackupRunner.mysqlCommand(plan, attempt)).containsExactly(
                plan.executable.toString(), "--defaults-file=" + attempt.resolve("mysqldump.cnf"),
                "--single-transaction", "--quick", "--skip-lock-tables", "--no-tablespaces", "--set-gtid-purged=OFF",
                "--default-character-set=utf8mb4", "--hex-blob", "--routines", "--events", "--triggers",
                "--result-file=" + attempt.resolve("backup.sql"), "--", "Hr_Work");
        assertThat(IndependentBackupRunner.mysqlConnectionConfig("fixture", "pa #\"\\ss", 3306))
                .isEqualTo("[mysqldump]\nprotocol=TCP\nhost=127.0.0.1\nport=3306\nuser=\"fixture\"\npassword=\"pa #\\\"\\\\ss\"\n");
        assertThatThrownBy(() -> IndependentBackupRunner.mysqlConnectionConfig("fixture", "bad\n[client]", 3306))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IndependentBackupPlan.parse(mysql.put("fileVersion", 9).toString(), directory.resolve("plan.json")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void buildsScopedDamengCompressionAndLowLoadArguments() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode settings = (com.fasterxml.jackson.databind.node.ObjectNode)
                IndependentBackupPlan.JSON.readTree(planJson("JS"));
        Path source = directory.resolve("plan.json");
        settings.put("fileVersion", 9).put("compress", true).put("compressionLevel", 6).put("lowLoad", true);
        IndependentBackupPlan plan = IndependentBackupPlan.parse(settings.toString(), source);
        assertThat(IndependentBackupRunner.dmCommand(plan, directory.resolve("attempt")))
                .contains("SCHEMAS=JS", "FILE_VERSION=9", "COMPRESS=Y", "COMPRESS_LEVEL=6",
                        "PARALLEL=1", "TABLE_PARALLEL=1", "TABLE_POOL=1");
        assertThatThrownBy(() -> IndependentBackupPlan.parse(settings.put("compress", false).toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IndependentBackupPlan.parse(
                settings.put("compress", true).put("compressionLevel", 10).toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IndependentBackupPlan.parse(mysqlPlanJson().put("lowLoad", true).toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void limitsPartialDamengExportsToTheRegisteredSchema() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode settings = (com.fasterxml.jackson.databind.node.ObjectNode)
                IndependentBackupPlan.JSON.readTree(planJson("JS"));
        Path source = directory.resolve("plan.json");
        Path attempt = directory.resolve("attempt");
        settings.put("structureOnly", true).putArray("includeTables").add("EMPLOYEE").add("DEPARTMENT");
        IndependentBackupPlan selected = IndependentBackupPlan.parse(settings.toString(), source);
        assertThat(IndependentBackupRunner.dmCommand(selected, attempt)).contains(
                "TABLES=JS.EMPLOYEE,JS.DEPARTMENT", "ROWS=N").doesNotContain("SCHEMAS=JS");
        settings.putArray("excludeTables").add("EMPLOYEE");
        assertThatThrownBy(() -> IndependentBackupPlan.parse(settings.toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
        settings.remove("includeTables");
        assertThat(IndependentBackupRunner.dmCommand(IndependentBackupPlan.parse(settings.toString(), source), attempt))
                .contains("SCHEMAS=JS", "EXCLUDE=TABLES:EMPLOYEE");
        settings.putArray("excludeTables").add("OTHER.SECRET");
        assertThatThrownBy(() -> IndependentBackupPlan.parse(settings.toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IndependentBackupPlan.parse(mysqlPlanJson().put("structureOnly", true).toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void acceptsOnlyStructuredDamengRowFiltersBoundToOneTable() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode settings = (com.fasterxml.jackson.databind.node.ObjectNode)
                IndependentBackupPlan.JSON.readTree(planJson("JS"));
        Path source = directory.resolve("plan.json");
        settings.putArray("includeTables").add("MARKERS");
        com.fasterxml.jackson.databind.node.ObjectNode filter = settings.putObject("rowFilter").put("column", "ID")
                .put("operator", "GE").put("type", "NUMBER").put("value", "-2.5");
        IndependentBackupPlan parsed = IndependentBackupPlan.parse(settings.toString(), source);
        assertThat(parsed.partial()).isTrue();
        assertThat(IndependentBackupRunner.dmCommand(parsed, directory.resolve("attempt")))
                .anyMatch(arg -> arg.startsWith("PARFILE=")).noneMatch(arg -> arg.contains("-2.5"));
        assertThatThrownBy(() -> IndependentBackupPlan.parse(
                settings.deepCopy().put("structureOnly", true).toString(), source)).isInstanceOf(IllegalArgumentException.class);
        filter.put("value", "2 OR 1=1");
        assertThatThrownBy(() -> IndependentBackupPlan.parse(settings.toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
        filter.put("value", "-2.5");
        settings.withArray("includeTables").add("AUXILIARY");
        assertThatThrownBy(() -> IndependentBackupPlan.parse(settings.toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void bindsDamengEncryptionToOneAdHocPlan() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode settings = (com.fasterxml.jackson.databind.node.ObjectNode)
                IndependentBackupPlan.JSON.readTree(planJson("JS"));
        Path source = directory.resolve("plan.json");
        IndependentBackupPlan encrypted = IndependentBackupPlan.parse(
                settings.put("encryptionAlgorithm", "AES256_CBC").toString(), source);
        assertThat(encrypted.publicationTarget()).isNotEqualTo(encrypted.targetName());
        assertThat(IndependentBackupRunner.dmCommand(encrypted, directory.resolve("attempt")))
                .contains("ENCRYPT=Y", "ENCRYPT_NAME=AES256_CBC", "COMPRESS=Y")
                .anyMatch(argument -> argument.startsWith("PARFILE="))
                .noneMatch(argument -> argument.contains("ENCRYPT_PASSWORD"));
        assertThatThrownBy(() -> IndependentBackupPlan.parse(
                settings.put("encryptionAlgorithm", "arbitrary").toString(), source)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IndependentBackupPlan.parse(
                mysqlPlanJson().put("encryptionAlgorithm", "AES128_CBC").toString(), source)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void createsNativeVolumeArgumentsOnlyForSupportedDamengSizes() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode settings = (com.fasterxml.jackson.databind.node.ObjectNode)
                IndependentBackupPlan.JSON.readTree(planJson("JS"));
        Path source = directory.resolve("plan.json");
        IndependentBackupPlan volumes = IndependentBackupPlan.parse(settings.put("volumeSize", "128M").toString(), source);
        assertThat(volumes.oneTimeExport()).isTrue();
        assertThat(volumes.artifactName()).isEqualTo("backup.zip");
        assertThat(IndependentBackupRunner.dmCommand(volumes, directory.resolve("attempt")))
                .contains("FILE=backup_%U.dmp", "DIRECTORY=.", "LOG=dexp_%U.log", "FILESIZE=128M", "FILENUM=99");
        assertThatThrownBy(() -> IndependentBackupPlan.parse(settings.put("volumeSize", "16M").toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IndependentBackupPlan.parse(mysqlPlanJson().put("volumeSize", "128M").toString(), source))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void oneTimeExportUsesInstalledTargetAndSharesTheFullPlanCatalogue() throws Exception {
        Path source = directory.resolve("plan.json");
        String installed = planJson("JS");
        IndependentBackupPlan scheduled = IndependentBackupPlan.parse(installed, source);
        com.fasterxml.jackson.databind.node.ObjectNode options = IndependentBackupPlan.JSON.createObjectNode();
        options.putArray("includeTables").add("EMPLOYEE");
        options.put("volumeSize", "128M");
        IndependentBackupPlan oneTime = IndependentBackupPlan.forOneTimeExport(installed, source, options);
        assertThat(oneTime.oneTimeExport()).isTrue();
        assertThat(oneTime.taskId).isEqualTo(scheduled.taskId);
        assertThat(oneTime.mailboxIdentity()).isEqualTo(scheduled.mailboxIdentity());
        assertThat(oneTime.publicationTarget()).isEqualTo(scheduled.publicationTarget());
        assertThat(IndependentBackupRunner.dmCommand(oneTime, directory.resolve("attempt")))
                .contains("TABLES=JS.EMPLOYEE", "FILESIZE=128M");
        assertThatThrownBy(() -> IndependentBackupPlan.forOneTimeExport(installed, source, options.put("schema", "OTHER")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IndependentBackupPlan.forOneTimeExport(mysqlPlanJson().toString(), source,
                IndependentBackupPlan.JSON.createObjectNode())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsInvalidRetentionCopies() throws Exception {
        Path source = directory.resolve("plan.json");
        for (String copies : Arrays.asList("0", "366", "1.5", "\"2\"", "null")) {
            String json = planJson("JS").replace("\"version\":1", "\"version\":1,\"retentionCopies\":" + copies);
            assertThatThrownBy(() -> IndependentBackupPlan.parse(json, source))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(IndependentBackupPlan.parse(
                planJson("JS").replace("\"version\":1", "\"version\":1,\"retentionCopies\":2"), source)).isNotNull();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void retentionProtectsAReadingArtifactAndRetriesItAfterAnotherSuccessfulBackup() throws Exception {
        IndependentBackupPlan withoutRetention = linuxPlan();
        IndependentBackupPlan withRetention = IndependentBackupPlan.parse(
                planJson("JS").replace("\"version\":1", "\"version\":1,\"retentionCopies\":1"),
                withoutRetention.source);
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> {
            Files.write(builder.directory().toPath().resolve("backup.dmp"), new byte[]{1, 2, 3});
            return exited(0);
        });
        Path marker = pending();
        assertThat(runner.runLocked(withoutRetention, marker, () -> true)).isEqualTo(IndependentBackupRunner.Outcome.ARTIFACT_UNVERIFIED);
        com.fasterxml.jackson.databind.JsonNode first = BackupCatalogue.list(withoutRetention).get(0);
        BackupArtifact.Reference reference = BackupArtifact.Reference.parse(IndependentBackupPlan.JSON.createObjectNode()
                .put("attemptId", first.path("attemptId").asText()).put("artifactToken", first.path("artifactToken").asText()));
        try (BackupArtifact.Download stream = BackupArtifact.openDownload(withRetention, reference, () -> true)) {
            assertThat(runner.runLocked(withRetention, marker, () -> true)).isEqualTo(IndependentBackupRunner.Outcome.ARTIFACT_UNVERIFIED);
            assertThat(BackupCatalogue.list(withRetention)).allMatch(row -> "AVAILABLE".equals(row.path("artifactState").asText()));
            ByteArrayOutputStream copy = new ByteArrayOutputStream();
            stream.transferTo(copy);
            assertThat(copy.toByteArray()).containsExactly((byte) 1, (byte) 2, (byte) 3);
        }
        assertThat(runner.runLocked(withRetention, marker, () -> true)).isEqualTo(IndependentBackupRunner.Outcome.ARTIFACT_UNVERIFIED);
        com.fasterxml.jackson.databind.node.ArrayNode history = BackupCatalogue.list(withRetention);
        assertThat(history).hasSize(3);
        assertThat(history).filteredOn(row -> "AVAILABLE".equals(row.path("artifactState").asText())).hasSize(1);
        assertThat(history).filteredOn(row -> "REMOVED".equals(row.path("artifactState").asText())).hasSize(2);
    }

    @Test @EnabledOnOs(OS.LINUX)
    void publishesMysqlDumpAndRemovesTemporaryCredentialsOnConfirmedExit() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Files.createFile(directory.resolve("mysqldump"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path credential = Files.createFile(directory.resolve("credential.json"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(credential, Collections.singletonList("{\"username\":\"fixture\",\"password\":\"test-credential\"}"), StandardCharsets.UTF_8);
        IndependentBackupPlan plan = IndependentBackupPlan.parse(mysqlPlanJson().toString(), directory.resolve("plan.json"));
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> {
            Path attempt = builder.directory().toPath();
            assertThat(builder.command()).noneMatch(arg -> arg.contains("test-credential"));
            assertThat(attempt.resolve("mysqldump.cnf")).content().contains("password=\"test-credential\"");
            Files.write(attempt.resolve("backup.sql"), "CREATE TABLE test (id INT);\n".getBytes(StandardCharsets.UTF_8));
            return exited(0);
        });
        assertThat(runner.runLocked(plan, pending(), () -> true)).isEqualTo(IndependentBackupRunner.Outcome.ARTIFACT_UNVERIFIED);
        Path attempt;
        try (Stream<Path> versions = Files.list(directory.resolve("tasks/js-backup/unverified"))) {
            attempt = versions.findFirst().get();
        }
        assertThat(attempt.resolve("backup.sql")).isRegularFile();
        assertThat(attempt.resolve("mysqldump.cnf")).doesNotExist();
        assertThat(attempt.resolve("status.json")).content().contains("\"databaseType\":\"MYSQL\"", "\"reason\":\"MYSQLDUMP_EXIT_ZERO\"");
        com.fasterxml.jackson.databind.JsonNode record = BackupCatalogue.list(plan).get(0);
        assertThat(record.path("databaseType").asText()).isEqualTo("MYSQL");
        assertThat(record.path("artifactState").asText()).isEqualTo("AVAILABLE");
        BackupArtifact.Reference reference = BackupArtifact.Reference.parse(IndependentBackupPlan.JSON.createObjectNode()
                .put("attemptId", record.path("attemptId").asText()).put("artifactToken", record.path("artifactToken").asText()));
        Path decoy = attempt.resolve("backup.dmp");
        BackupFiles.createPrivateFile(decoy, new byte[]{7});
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        try (BackupArtifact.Download download = BackupArtifact.openDownload(plan, reference, () -> true)) {
            assertThat(BackupArtifact.delete(plan, reference, () -> true)).isEqualTo(BackupArtifact.Deletion.ARTIFACT_BUSY);
            download.transferTo(received);
        }
        assertThat(received.toByteArray()).isEqualTo(Files.readAllBytes(attempt.resolve("backup.sql")));
        assertThat(BackupArtifact.delete(plan, reference, () -> true)).isEqualTo(BackupArtifact.Deletion.REMOVED);
        assertThat(attempt.resolve("backup.sql")).doesNotExist();
        assertThat(decoy).isRegularFile();
        assertThat(BackupCatalogue.list(plan).get(0).path("artifactState").asText()).isEqualTo("REMOVED");
    }

    private com.fasterxml.jackson.databind.node.ObjectNode mysqlPlanJson() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode plan = (com.fasterxml.jackson.databind.node.ObjectNode)
                IndependentBackupPlan.JSON.readTree(planJson("Hr_Work"));
        plan.remove("dexpPath");
        return plan.put("databaseType", "MYSQL").put("port", 3306)
                .put("mysqldumpPath", directory.resolve("mysqldump").toString());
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
    void refusesAnAlreadyClaimedScheduleWithoutStartingNativeProgramOrLeavingPending() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path pending = directory.resolve("backup.pending.json");
        AtomicInteger claims = new AtomicInteger();
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> {
            throw new AssertionError("native program started without a schedule claim");
        });
        assertThat(runner.runLocked(plan, pending, () -> {
            claims.incrementAndGet();
            assertThat(pending).isRegularFile();
            return false;
        }).name()).isEqualTo("NOT_DUE");
        assertThat(claims).hasValue(1);
        assertThat(pending).doesNotExist();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void recordsAnUnconfirmedScheduleClaimWithoutLaunching() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> {
            throw new AssertionError("native program started with an unconfirmed schedule claim");
        });
        assertThat(runner.runLocked(plan, pending(), () -> {
            throw new java.io.IOException("simulated claim storage error");
        })).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
        assertThat(pending()).doesNotExist();
        try (Stream<Path> entries = Files.list(directory.resolve("tasks/js-backup/failed"))) {
            assertThat(entries.findFirst().get().resolve("status.json")).content()
                    .contains("\"reason\":\"SCHEDULE_CLAIM_UNCONFIRMED\"");
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void disablingTheScheduleLetsItsClaimedBackupFinish() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path schedulePath = Files.createDirectory(directory.resolve("schedule"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        ScheduledBackupStore schedule = new ScheduledBackupStore(schedulePath, CLOCK, "fixture-target");
        schedule.replace(0, true, ZoneOffset.UTC, LocalTime.MIDNIGHT);
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> {
            schedule.replace(1, false, ZoneOffset.UTC, LocalTime.MIDNIGHT);
            Files.write(builder.directory().toPath().resolve("backup.dmp"), new byte[] {1});
            return exited(0);
        });
        assertThat(runner.runLocked(plan, pending(), schedule::claimDue))
                .isEqualTo(IndependentBackupRunner.Outcome.ARTIFACT_UNVERIFIED);
        assertThat(schedule.read().enabled).isFalse();
        assertThat(schedule.claimDue()).isFalse();
        assertThat(children(directory.resolve("tasks/js-backup/unverified"))).isOne();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void publishesArtifactAndStatusTogetherAndOnlyAfterExit() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        Path unverified = directory.resolve("tasks/js-backup/unverified");
        Path pending = pending();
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
        assertThat(runAttempt(runner, plan)).isEqualTo(IndependentBackupRunner.Outcome.ARTIFACT_UNVERIFIED);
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
        assertThat(runAttempt(partial, plan)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
        assertThat(runAttempt(missing, plan)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
        assertThat(children(directory.resolve("tasks/js-backup/unverified"))).isZero();
        assertThat(children(directory.resolve("tasks/js-backup/failed"))).isEqualTo(2);
        assertThat(pending()).doesNotExist();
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
        assertThat(runAttempt(runner, plan)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
        assertThat(calls).containsExactly("wait-1", "terminate", "wait-5", "force", "wait-5");
        Path result;
        try (Stream<Path> entries = Files.list(directory.resolve("tasks/js-backup/failed"))) {
            result = entries.findFirst().get();
        }
        assertThat(result.resolve("status.json")).content().contains("\"reason\":\"DEXP_TIMEOUT\"");
        assertThat(result.resolve("dexp.conf")).doesNotExist();
        assertThat(pending()).doesNotExist();
        assertThat(children(directory.resolve("tasks/js-backup/unverified"))).isZero();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void timedOutExportKeepsGuardWhenProcessExitCannotBeConfirmed() throws Exception {
        linuxPlan();
        IndependentBackupPlan plan = IndependentBackupPlan.parse(withRuntimeLimit("1"), directory.resolve("plan.json"));
        IndependentBackupRunner runner = new IndependentBackupRunner(CLOCK, builder -> new FakeProcess(0) {
            @Override public boolean waitFor(long time, TimeUnit unit) { return false; }
        });
        assertThat(runAttempt(runner, plan)).isEqualTo(IndependentBackupRunner.Outcome.RECOVERY_REQUIRED);
        assertThat(pending()).isRegularFile();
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
            assertThat(runAttempt(runner, plan)).isEqualTo(IndependentBackupRunner.Outcome.FAILED);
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
        assertThat(pending()).doesNotExist();
    }

    @Test @EnabledOnOs(OS.LINUX)
    void interruptedWaitKeepsGuardAndRecordsAttemptLocation() throws Exception {
        IndependentBackupPlan plan = linuxPlan();
        IndependentBackupRunner first = new IndependentBackupRunner(CLOCK, builder -> {
            assertThat(pending()).content().contains(builder.directory().getAbsolutePath());
            return new FakeProcess(0) {
                @Override public boolean waitFor(long time, TimeUnit unit) throws InterruptedException {
                    if (unit.toSeconds(time) == 43200) throw new InterruptedException();
                    return false;
                }
            };
        });
        try {
            assertThat(runAttempt(first, plan)).isEqualTo(IndependentBackupRunner.Outcome.RECOVERY_REQUIRED);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(pending()).isRegularFile();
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
        assertThatThrownBy(() -> runAttempt(runner, plan)).isInstanceOf(java.io.IOException.class);
    }

    private Path pending() {
        return directory.resolve("backup.pending.json");
    }

    private IndependentBackupRunner.Outcome runAttempt(IndependentBackupRunner runner, IndependentBackupPlan plan)
            throws java.io.IOException {
        return runner.runLocked(plan, pending(), () -> true);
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
