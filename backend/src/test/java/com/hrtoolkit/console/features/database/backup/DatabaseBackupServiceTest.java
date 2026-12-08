package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.features.notifications.JsonNotificationRepository;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.notifications.ResourceAlertThresholds;
import com.hrtoolkit.console.features.records.ExecutionRecordFilter;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseBackupServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void scheduledHistoryUsesTheDatabaseJournalWithoutExposingFilePaths() throws Exception {
        ToolkitConfig config = configured();
        Instant due = Instant.parse("2026-11-27T06:00:00Z");
        configureDatabaseServerSchedule(config, due);
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("server.yml"));
        store.save(config);
        DatabaseBackupView.Record saved = runServerSchedule(store, new FakeRuntime(), due).getRecords().get(0);
        DatabaseBackupService.ScheduledHistory result = DatabaseBackupService.scheduledHistory(
                store.load(), temporaryDirectory.resolve("server-work"));
        assertThat(result.getRecords()).hasSize(1);
        DatabaseBackupView.Record listed = result.getRecords().get(0);
        assertThat(listed.getId()).isEqualTo(saved.getId());
        assertThat(listed.getSizeBytes()).isPositive().isEqualTo(saved.getSizeBytes());
        assertThat(listed.isFileAvailable()).isTrue();
        assertThat(listed.getFilePath()).isEmpty();
        assertThat(listed.getLogPath()).isEmpty();
        assertThat(listed.getCommand()).isEmpty();
        assertThat(result.isActiveMarker()).isFalse();
        Path work = temporaryDirectory.resolve("server-work");
        assertThat(DatabaseBackupService.scheduledArtifact(store.load(), work, saved.getId(), false).getPath())
                .isEqualTo(java.nio.file.Paths.get(saved.getFilePath()).toRealPath());
        assertThat(DatabaseBackupService.scheduledArtifact(store.load(), work, saved.getId(), true).getPath())
                .isEqualTo(java.nio.file.Paths.get(saved.getLogPath()).toRealPath());
        assertThatThrownBy(() -> DatabaseBackupService.scheduledArtifact(store.load(), work, "../plan.yml", false))
                .isInstanceOf(IllegalArgumentException.class);
        Files.write(java.nio.file.Paths.get(saved.getFilePath()), new byte[0]);
        assertThatThrownBy(() -> DatabaseBackupService.scheduledArtifact(store.load(), work, saved.getId(), false))
                .isInstanceOf(IllegalArgumentException.class);
        Files.createFile(temporaryDirectory.resolve("server-work/database-backup/automatic-running.json"));
        DatabaseBackupService.ScheduledHistory changed = DatabaseBackupService.scheduledHistory(
                store.load(), temporaryDirectory.resolve("server-work"));
        assertThat(changed.isActiveMarker()).isTrue();
        assertThat(changed.getRecords().get(0).getId()).isEqualTo(saved.getId());
        assertThat(changed.getRecords().get(0).isFileAvailable()).isFalse();
    }

    @Test
    void applicationNodeRunsADueScheduleOnceAndReusesOriginalRecordsAndRetention() throws Exception {
        ToolkitConfig config = configured();
        Instant due = Instant.parse("2026-11-27T06:00:00Z");
        configureDatabaseServerSchedule(config, due);
        config.getDatabaseBackup().getSchedule().setRetentionCopies(1);
        FakeRuntime runtime = new FakeRuntime();
        runtime.sharedLockBusy = true;
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("server.yml"));
        store.save(config);
        assertThat(runServerSchedule(store, runtime, due.plusSeconds(5)).getRecords()).isEmpty();
        assertThat(store.load().getDatabaseBackup().getSchedule().getRetryAt()).isEqualTo(due.toString());
        assertThat(runtime.attempts).isZero();
        runtime.sharedLockBusy = false;
        DatabaseBackupView first = runServerSchedule(store, runtime, due.plusSeconds(200));
        assertThat(first.getRecords()).hasSize(1);
        assertThat(first.getRecords().get(0).getKind()).isEqualTo("SCHEMA_AUTO");
        assertThat(first.getRecords().get(0).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(first.getRecords().get(0).getCommand()).contains("FILE_VERSION='9'", "CONFIG_FILE=", "PARALLEL='1'", "TABLE_PARALLEL='1'");
        assertThat(first.getSettings().getLastRunAt()).isEqualTo(due.plusSeconds(200).toString());
        assertThat(runServerSchedule(store, runtime, due.plusSeconds(240)).getRecords()).hasSize(1);
        assertThat(runtime.attempts).isEqualTo(1);

        Instant next = Instant.parse(first.getSettings().getNextRunAt());
        DatabaseBackupView second = runServerSchedule(store, runtime, next);
        assertThat(second.getRecords()).hasSize(2);
        assertThat(second.getRecords().get(0).isFileAvailable()).isTrue();
        assertThat(second.getRecords().get(1).isFileAvailable()).isFalse();
    }

    @Test
    void applicationNodeDoesNotKeepAnOperationMarkerWhenSavingAConfirmedDeferralFails() throws Exception {
        ToolkitConfig config = configured();
        Instant due = Instant.parse("2026-11-27T06:00:00Z");
        configureDatabaseServerSchedule(config, due);
        FakeRuntime runtime = new FakeRuntime();
        runtime.sharedLockBusy = true;
        Path unavailable = Files.createFile(temporaryDirectory.resolve("unavailable-plan-parent"));
        YamlConfigStore store = new YamlConfigStore(unavailable.resolve("plan.yml"));
        Path work = temporaryDirectory.resolve("server-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (DatabaseBackupService service = DatabaseBackupService.manualMaintenance(
                config, store, work, runtime, records, Runnable::run, () -> due, null)) {
            assertThatThrownBy(service::runApplicationNodeSchedule).isInstanceOf(IOException.class);
            assertThat(work.resolve("database-backup/automatic-running.json")).doesNotExist();
            assertThat(runtime.attempts).isZero();
        }
    }

    @Test
    void applicationNodeRetriesKnownFailureButKeepsUnconfirmedRunOccupied() throws Exception {
        ToolkitConfig config = configured();
        Instant due = Instant.parse("2026-11-27T06:00:00Z");
        configureDatabaseServerSchedule(config, due);
        FakeRuntime runtime = new FakeRuntime();
        runtime.failFirstAttempt = true;
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("server.yml"));
        store.save(config);
        assertThat(runServerSchedule(store, runtime, due).getRecords().get(0).getStatus()).isEqualTo("FAILED");
        assertThat(runServerSchedule(store, runtime, due.plusSeconds(299)).getRecords()).hasSize(1);
        runtime.unconfirmed = true;
        runtime.requireSharedLock = true;
        // The retry remains due after a temporary scheduler outage and is run only once.
        DatabaseBackupView interrupted = runServerSchedule(store, runtime, due.plusSeconds(600));
        assertThat(interrupted.getRecords()).hasSize(2);
        assertThat(interrupted.getRecords().get(0).getStatus()).isEqualTo("INTERRUPTED");
        assertThat(interrupted.isRunning()).isTrue();
        assertThat(runServerSchedule(store, runtime, due.plusSeconds(900)).isRunning()).isTrue();
        assertThat(runtime.attempts).isEqualTo(2);
        assertThat(runtime.sharedLockHeld).isTrue();
        assertThat(runtime.sharedLockReleases).isZero();
    }

    @Test
    void applicationNodeAdvancesAnExpiredScheduleWithoutRepeatingMissedExports() throws Exception {
        ToolkitConfig config = configured();
        Instant due = Instant.parse("2026-11-27T06:00:00Z");
        configureDatabaseServerSchedule(config, due);
        FakeRuntime runtime = new FakeRuntime();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("server.yml"));
        store.save(config);
        Instant later = due.plusSeconds(92000);
        DatabaseBackupView result = runServerSchedule(store, runtime, later);
        assertThat(result.getRecords()).isEmpty();
        assertThat(Instant.parse(result.getSettings().getNextRunAt())).isAfter(later);
        assertThat(runtime.attempts).isZero();
    }

    private void configureDatabaseServerSchedule(ToolkitConfig config, Instant due) {
        ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup();
        backup.setVerified(true);
        backup.setDexpPath("/dm/bin/dexp");
        backup.setLocalDirectory(temporaryDirectory.resolve("database-artifacts").toString());
        ToolkitConfig.BackupSchedule schedule = backup.getSchedule();
        schedule.setEnabled(true);
        schedule.setNextRunAt(due.toString());
        schedule.setHour(due.atZone(java.time.ZoneId.systemDefault()).getHour());
        schedule.setFileVersion("9");
    }

    private DatabaseBackupView runServerSchedule(YamlConfigStore store, FakeRuntime runtime, Instant now) throws IOException {
        Path work = temporaryDirectory.resolve("server-work");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (DatabaseBackupService service = DatabaseBackupService.manualMaintenance(
                store.load(), store, work, runtime, records, Runnable::run, () -> now, null)) {
            return service.runApplicationNodeSchedule();
        }
    }

    @Test
    void manualServiceKeepsScheduleDormantAndMasksCredentialsFromTheJobAndJournal() throws Exception {
        ToolkitConfig config = configured();
        config.getInitialization().getDatabase().setPassword("fixture'private");
        ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
        schedule.setEnabled(true);
        String past = Instant.now().minusSeconds(400).toString();
        schedule.setNextRunAt(past);
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("manual.yml"));
        store.save(config);
        Path work = temporaryDirectory.resolve("manual-work");
        Path journal = work.resolve("database-backup/records.json");
        FakeRuntime runtime = new FakeRuntime();
        runtime.diagnostic = "USERID=HR3/fixture'private@127.0.0.1:5236";
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("manual-records")));
        try (DatabaseBackupService service = DatabaseBackupService.manualMaintenance(
                config, store, work, runtime, records, Runnable::run, Instant::now, null)) {
            service.verify(new DatabaseBackupService.VerificationInput("127.0.0.1", 22, "fixture", "ssh-secret",
                    "/dm/bin/dexp", "/dm/bin/dimp", "/remote", temporaryDirectory.resolve("output").toString()), "operator");
            service.runScheduledCheck();
            assertThat(runtime.attempts).isZero();
            assertThat(store.load().getDatabaseBackup().getSchedule().getNextRunAt()).isEqualTo(past);
            DatabaseBackupView result = service.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput("HR3", "fixture.dmp", ""), "operator");
            DatabaseBackupView.Record record = result.getRecords().get(0);
            assertThat(record.getStatus()).isEqualTo("SUCCEEDED");
            assertThat(record.getCommand()).contains("CONFIG_FILE=", "SCHEMAS='HR3'").doesNotContain("fixture'", "private@");
            assertThat(new String(Files.readAllBytes(journal), StandardCharsets.UTF_8)).doesNotContain("private@");
            assertThat(new String(Files.readAllBytes(java.nio.file.Paths.get(record.getLogPath())), StandardCharsets.UTF_8))
                    .doesNotContain("private@");
            assertThat(work.resolve("database-backup/active-operation.json")).doesNotExist();

            runtime.unconfirmed = true;
            DatabaseBackupView interrupted = service.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput("HR3", "uncertain.dmp", ""), "operator");
            assertThat(interrupted.getRecords().get(0).getStatus()).isEqualTo("INTERRUPTED");
            assertThat(work.resolve("database-backup/active-operation.json")).exists();
            assertThatThrownBy(() -> service.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput("HR3", "uncertain.dmp", ""), "operator"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("待核查");
            assertThat(runtime.attempts).isEqualTo(2);
        }
    }

    @Test
    void manualServiceDoesNotReplayOrClearAnUnconfirmedBackup() throws Exception {
        ToolkitConfig config = configured();
        Path work = temporaryDirectory.resolve("uncertain-work");
        Path backup = Files.createDirectories(work.resolve("database-backup"));
        Path marker = Files.write(backup.resolve("active-operation.json"),
                "{\"id\":\"pending-demo\"}".getBytes(StandardCharsets.UTF_8));
        FakeRuntime runtime = new FakeRuntime();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("uncertain.yml"));
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("uncertain-records")));
        try (DatabaseBackupService service = DatabaseBackupService.manualMaintenance(
                config, store, work, runtime, records, Runnable::run, Instant::now, null)) {
            service.verify(new DatabaseBackupService.VerificationInput("127.0.0.1", 22, "fixture", "ssh-secret",
                    "/dm/bin/dexp", "/dm/bin/dimp", "/remote", temporaryDirectory.resolve("output").toString()), "operator");
            assertThatThrownBy(() -> service.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput("HR3", "", ""), "operator"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("待核查");
            assertThat(service.view().isRunning()).isTrue();
            assertThat(runtime.attempts).isZero();
            assertThat(new String(Files.readAllBytes(marker), StandardCharsets.UTF_8)).isEqualTo("{\"id\":\"pending-demo\"}");
        }
    }

    @Test
    void acknowledgesManualRestoreBeforeRunningTheProtectionBackupAndKeepsItsOwnMarker() throws Exception {
        ToolkitConfig config = configured();
        Path work = temporaryDirectory.resolve("restore-work");
        Path root = Files.createDirectories(work.resolve("database-backup"));
        Path source = Files.write(root.resolve("source.dmp"), new byte[]{1, 2, 3});
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        mapper.writeValue(root.resolve("records.json").toFile(), mapper.createArrayNode().add(mapper.createObjectNode()
                .put("id", "sample").put("fileName", "source.dmp").put("kind", "TABLE_MANUAL")
                .put("databaseIdentity", DatabaseBackupService.databaseIdentity(config.getInitialization().getDatabase()))
                .put("status", "SUCCEEDED").put("target", "HR3.SAMPLE").put("fileAvailable", true)
                .put("filePath", source.toString()).put("sizeBytes", 3)));
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("manual-restore.yml"));
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("manual-restore-records")));
        FakeRuntime runtime = new FakeRuntime();
        runtime.requireSharedLock = true;
        runtime.beforeSharedRelease = () -> {
            assertThat(root.resolve("records.json").toFile()).content().contains("TABLE_RESTORE", "SUCCEEDED");
            assertThat(root.resolve("active-operation.json")).exists();
        };
        java.util.Queue<Runnable> operations = new java.util.ArrayDeque<>();
        try (DatabaseBackupService service = DatabaseBackupService.manualMaintenance(
                config, store, work, runtime, records, operations::add, Instant::now, null)) {
            service.verify(new DatabaseBackupService.VerificationInput("127.0.0.1", 22, "fixture", "ssh-secret",
                    "/dm/bin/dexp", "/dm/bin/dimp", "/remote", temporaryDirectory.resolve("output").toString()), "operator");
            DatabaseBackupView.Job accepted = service.restoreTable("sample", "operator").getActiveJob();
            assertThat(accepted.getStatus()).isEqualTo("RUNNING");
            assertThat(runtime.attempts).isZero();
            assertThat(mapper.readTree(root.resolve("active-operation.json").toFile()).path("id").asText())
                    .isEqualTo(accepted.getId());
            assertThatThrownBy(() -> service.restoreTable("sample", "operator"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("正在执行");
            operations.remove().run();
            assertThat(runtime.attempts).isEqualTo(1);
            assertThat(runtime.restores).isEqualTo(1);
            assertThat(runtime.sharedLockHolders).containsExactly(accepted.getId());
            assertThat(runtime.sharedLockReleases).isEqualTo(1);
            assertThat(service.view().getActiveJob().getId()).isEqualTo(accepted.getId());
            assertThat(service.view().getActiveJob().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(root.resolve("active-operation.json")).doesNotExist();
        }
    }

    @Test
    void exposesChineseSshFailureAndPersistsOnlySanitizedTechnicalDetails() throws Exception {
        ToolkitConfig config = configured();
        config.getInitialization().getModules().put("BACKUP", new ToolkitConfig.ModuleState());
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("ssh-failure.yml"));
        FakeRuntime runtime = new FakeRuntime();
        runtime.verificationFailure = new com.jcraft.jsch.JSchException("Auth fail password=server-secret");
        DatabaseBackupService service = service(config, store, runtime, Runnable::run);

        assertThatThrownBy(() -> service.verify(new DatabaseBackupService.VerificationInput(
                "10.0.0.8", 22, "dmdba", "server-secret", "/dm/bin/dexp", "/dm/bin/dimp",
                "/remote", temporaryDirectory.resolve("backup").toString()), "admin"))
                .isInstanceOf(com.hrtoolkit.console.features.initialization.InitializationConnectionDiagnostics.Failure.class)
                .hasMessageContaining("SSH 账号认证失败").hasMessageNotContaining("Auth fail");
        ToolkitConfig.ModuleState failure = store.load().getInitialization().getModules().get("BACKUP");
        assertThat(failure.getMessage()).contains("SSH 账号认证失败").doesNotContain("Auth fail");
        assertThat(failure.getDetail()).contains("Auth fail").doesNotContain("server-secret");
        assertThat(config.getDatabaseBackup().isVerified()).isFalse();
    }

    @Test
    void verifiesSshWithoutPersistingPasswordAndRunsSchemaBackup() throws Exception {
        ToolkitConfig config = configured();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml"));
        store.save(config);
        FakeRuntime runtime = new FakeRuntime();
        DatabaseBackupService service = service(config, store, runtime, Runnable::run);

        DatabaseBackupView verified = service.verify(new DatabaseBackupService.VerificationInput(
                "10.0.0.8", 22, "dmdba", "server-secret", "/dm/bin/dexp", "/dm/bin/dimp",
                "/home/dmdba/hr-toolkit", temporaryDirectory.resolve("backups").toString()), "admin");
        DatabaseBackupView completed = service.startSchemaBackup(new DatabaseBackupService.SchemaBackupInput(
                "HR3", "", ""), "admin");

        assertThat(verified.isConfigured()).isTrue();
        assertThat(completed.getRecords()).hasSize(1);
        assertThat(completed.getRecords().get(0).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(completed.getRecords().get(0).getSizeBytes()).isGreaterThan(0L);
        assertThat(runtime.lastCommand.getCommand()).contains("SCHEMAS='HR3'", "PARALLEL='1'", "TABLE_PARALLEL='1'");
        assertThat(new String(Files.readAllBytes(temporaryDirectory.resolve("hr-toolkit.yml")), StandardCharsets.UTF_8))
                .doesNotContain("server-secret");
    }

    @Test
    void discoversNativeDmExecutablesFromInstallationDirectoryWithoutPersistingSshPassword() throws Exception {
        ToolkitConfig config = configured();
        Path configFile = temporaryDirectory.resolve("hr-toolkit-discovery.yml");
        YamlConfigStore store = new YamlConfigStore(configFile);
        store.save(config);
        FakeRuntime runtime = new FakeRuntime();
        DatabaseBackupService service = service(config, store, runtime, Runnable::run);

        service.verify(new DatabaseBackupService.VerificationInput(
                "10.0.0.8", 22, "dmdba", "server-secret", "/opt/dmdbms",
                "/home/dmdba/hr-toolkit", temporaryDirectory.resolve("backups").toString()), "admin");

        assertThat(runtime.lastVerificationRequest.getInstallationDirectory()).isEqualTo("/opt/dmdbms");
        assertThat(runtime.lastVerificationRequest.getDexpPath()).isBlank();
        assertThat(runtime.lastVerificationRequest.getDimpPath()).isBlank();
        assertThat(config.getDatabaseBackup().getDexpPath()).isEqualTo("/opt/dmdbms/bin/dexp");
        assertThat(config.getDatabaseBackup().getDimpPath()).isEqualTo("/opt/dmdbms/bin/dimp");
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(store.load().getDatabaseBackup())
                .path("installationDirectory").asText()).isEqualTo("/opt/dmdbms");
        assertThat(new String(Files.readAllBytes(configFile), StandardCharsets.UTF_8))
                .doesNotContain("server-secret");
    }

    @Test
    void reEnablesTheBackupModuleAfterSettingsVerification() throws Exception {
        ToolkitConfig config = configured();
        config.getInitialization().getModules().put("BACKUP",
                new ToolkitConfig.ModuleState("SKIPPED", "已跳过此模块", "该模块不会启用相关功能", "before"));
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit-module.yml"));
        store.save(config);
        DatabaseBackupService service = service(config, store, new FakeRuntime(), Runnable::run);

        service.verify(new DatabaseBackupService.VerificationInput(
                "10.0.0.8", 22, "dmdba", "server-secret", "/dm/bin/dexp", "/dm/bin/dimp",
                "/home/dmdba/hr-toolkit", temporaryDirectory.resolve("backups").toString()), "admin");

        assertThat(config.getInitialization().getModules().get("BACKUP").getStatus()).isEqualTo("PASSED");
        assertThat(store.load().getInitialization().getModules().get("BACKUP").getStatus()).isEqualTo("PASSED");
    }

    @Test
    void exposesVerificationBeforeInitializationIsComplete() throws Exception {
        ToolkitConfig config = configured();
        config.setInitializationState("UNINITIALIZED");
        config.getInitialization().setDatabaseVerified(false);
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit-uninitialized.yml"));
        store.save(config);
        DatabaseBackupService service = service(config, store, new FakeRuntime(), Runnable::run);

        assertThat(service.verify(new DatabaseBackupService.VerificationInput(
                "10.0.0.8", 22, "dmdba", "secret", "/dm/bin/dexp", "/dm/bin/dimp",
                "/remote", temporaryDirectory.resolve("backup").toString()), "admin").isConfigured()).isTrue();
    }

    @Test
    void manualSchemaBackupUsesTaskOverridesWithoutPersistingTheDatabasePassword() throws Exception {
        ToolkitConfig config = configured();
        Path configFile = temporaryDirectory.resolve("hr-toolkit-manual.yml");
        YamlConfigStore store = new YamlConfigStore(configFile); store.save(config);
        FakeRuntime runtime = new FakeRuntime();
        DatabaseBackupService service = service(config, store, runtime, Runnable::run);
        service.verify(new DatabaseBackupService.VerificationInput("10.0.0.8", 22, "dmdba", "ssh-secret",
                "/dm/bin/dexp", "/dm/bin/dimp", "/remote/default",
                temporaryDirectory.resolve("default-backup").toString()), "admin");
        Path customLocal = temporaryDirectory.resolve("manual-backup");

        DatabaseBackupView completed = service.startSchemaBackup(new DatabaseBackupService.SchemaBackupInput(
                "10.20.30.40", 5237, "MANUAL_USER", "task-only-secret", "MANUAL_SCHEMA",
                "manual_20260927.dmp", customLocal.toString(), "/remote/manual", "8.1"), "admin");

        assertThat(completed.getRecords().get(0).getFileName()).isEqualTo("manual_20260927.dmp");
        assertThat(runtime.lastLocalTarget).isEqualTo(customLocal.resolve(completed.getRecords().get(0).getId()).resolve("manual_20260927.dmp").toAbsolutePath().normalize());
        assertThat(runtime.lastCommand.getCommand())
                .doesNotContain("task-only-secret","USERID=")
                .contains("CONFIG_FILE=")
                .contains("SCHEMAS='MANUAL_SCHEMA'")
                .contains("DIRECTORY='/remote/manual'")
                .contains("FILE='manual_20260927.dmp'")
                .contains("FILE_VERSION='8.1'");
        assertThat(new String(Files.readAllBytes(configFile), StandardCharsets.UTF_8))
                .doesNotContain("task-only-secret", "MANUAL_USER", "10.20.30.40");
    }

    @Test
    void rejectsBackupUntilSshIsVerifiedAndSerializesJobs() throws Exception {
        ToolkitConfig config = configured();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml")); store.save(config);
        DatabaseBackupService service = service(config, store, new FakeRuntime(), command -> { });
        assertThatThrownBy(() -> service.startSchemaBackup(new DatabaseBackupService.SchemaBackupInput("HR3", "", ""), "admin"))
                .hasMessageContaining("SSH");
    }

    @Test
    void savesARestrictedAutomaticScheduleForTheCurrentApplicationSchema() throws Exception {
        ToolkitConfig config = configured(); YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml")); store.save(config);
        DatabaseBackupService service = service(config, store, new FakeRuntime(), Runnable::run);
        service.verify(new DatabaseBackupService.VerificationInput("10.0.0.8", 22, "dmdba", "secret",
                "/dm/bin/dexp", "/dm/bin/dimp", "/remote", temporaryDirectory.resolve("backup").toString()), "admin");
        DatabaseBackupService.ScheduleInput input = new DatabaseBackupService.ScheduleInput();
        input.enabled = true; input.cycle = "WEEKLY"; input.weekday = 5; input.hour = 23;
        input.retentionCopies = 4; input.retentionDays = 14; input.fileVersion = "8.1";

        DatabaseBackupView result = service.saveSchedule(input, "admin");

        assertThat(result.getSettings().isScheduleEnabled()).isTrue();
        assertThat(result.getSettings().getNextRunAt()).isNotBlank();
        assertThat(store.load().getDatabaseBackup().getSchedule().getRetentionCopies()).isEqualTo(4);
    }

    @Test
    void closesScheduleAndWorkerExecutors() throws Exception {
        ToolkitConfig config = configured();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit-close.yml"));
        store.save(config);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        DatabaseBackupService service = service(config, store, new FakeRuntime(), worker);

        service.close();

        assertThat(worker.isShutdown()).isTrue();
    }

    @Test
    void keepsTheBackupChannelBusyWhileAnAutomaticRetryIsPending() throws Exception {
        ToolkitConfig config = configured();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit-retry.yml"));
        store.save(config);
        FakeRuntime runtime = new FakeRuntime();
        DatabaseBackupService service = service(config, store, runtime, Runnable::run);
        try {
            service.verify(new DatabaseBackupService.VerificationInput("10.0.0.8", 22, "dmdba", "secret",
                    "/dm/bin/dexp", "/dm/bin/dimp", "/remote",
                    temporaryDirectory.resolve("retry-backup").toString()), "admin");
            ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
            schedule.setEnabled(true); schedule.setCycle("DAILY"); schedule.setHour(0);
            schedule.setRetentionCopies(3); schedule.setRetentionDays(7);
            schedule.setNextRunAt(Instant.now().minusSeconds(1).toString());
            runtime.failBackup = true;

            service.runScheduledCheck();
            long deadline = System.currentTimeMillis() + 2000L;
            while (runtime.attempts == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10L);

            assertThat(runtime.attempts).isEqualTo(1);
            while (!service.view().getActiveJob().getMessage().contains("等待第 2 次尝试")
                    && System.currentTimeMillis() < deadline) Thread.sleep(10L);
            assertThat(service.view().getActiveJob().getMessage()).contains("等待第 2 次尝试");
            assertThat(service.view().getActiveJob().getStages()).noneSatisfy(stage ->
                    assertThat(stage.getStatus()).isEqualTo("RUNNING"));
            assertThat(service.view().getActiveJob().getStages()).anySatisfy(stage -> {
                assertThat(stage.getKey()).isEqualTo("EXPORT");
                assertThat(stage.getStatus()).isEqualTo("FAILED");
            });
            assertThat(Files.isRegularFile(temporaryDirectory.resolve("work/database-backup/automatic-running.json"))).isTrue();
            assertThat(service.view().isRunning()).isTrue();
            assertThatThrownBy(() -> service.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput("HR3", "", ""), "admin"))
                    .hasMessageContaining("等待重试");

            DatabaseBackupService.ScheduleInput disabled = new DatabaseBackupService.ScheduleInput();
            disabled.enabled = false; disabled.cycle = "DAILY"; disabled.weekday = 1; disabled.hour = 0;
            disabled.retentionCopies = 3; disabled.retentionDays = 7; disabled.fileVersion = "";
            service.saveSchedule(disabled, "admin");
            runtime.failBackup = false;

            assertThat(service.view().isRunning()).isFalse();
            assertThat(temporaryDirectory.resolve("work/database-backup/automatic-running.json")).doesNotExist();
            assertThat(service.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput("HR3", "", ""), "admin")
                    .getRecords().get(0).getStatus()).isEqualTo("SUCCEEDED");
        } finally {
            service.close();
        }
    }

    @Test
    void recordsAnInterruptedAutomaticBackupWhenAStartupMarkerExists() throws Exception {
        ToolkitConfig config = configured();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit-interrupted.yml"));
        store.save(config);
        Path marker = temporaryDirectory.resolve("work/database-backup/automatic-running.json");
        Files.createDirectories(marker.getParent());
        Files.write(marker, ("{\"jobId\":\"job-1\",\"schema\":\"HR3\"," +
                "\"startedAt\":\"2026-09-27T01:02:03Z\"}").getBytes(StandardCharsets.UTF_8));
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("interrupted-records")));
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("interrupted-notifications.json")),
                ResourceAlertThresholds.defaults(), Instant::now);

        DatabaseBackupService service = new DatabaseBackupService(config, store, temporaryDirectory.resolve("work"),
                new FakeRuntime(), records, notifications, Runnable::run, Instant::now);
        try {
            assertThat(marker).doesNotExist();
            assertThat(notifications.view().getEvents())
                    .anySatisfy(event -> {
                        assertThat(event.getResourceKey()).isEqualTo("DB_BACKUP_INTERRUPTED");
                        assertThat(event.getSeverity()).isEqualTo("WARNING");
                    });
            assertThat(records.query(new ExecutionRecordFilter(null, null, "DATABASE", null,
                    "FAILED", null, null, 1, 20)).getRecords())
                    .anySatisfy(record -> {
                        assertThat(record.getOperation()).isEqualTo("自动模式备份");
                        assertThat(record.getErrorCategory()).isEqualTo("INTERRUPTED");
                    });
        } finally {
            service.close();
        }
    }

    @Test
    void recordsAnInterruptedManualBackupWhenAStartupMarkerExists() throws Exception {
        ToolkitConfig config = configured();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit-manual-interrupted.yml"));
        store.save(config);
        Path marker = temporaryDirectory.resolve("work/database-backup/active-operation.json");
        Files.createDirectories(marker.getParent());
        Files.write(marker, ("{\"id\":\"manual-1\",\"kind\":\"TABLE_RESTORE\"," +
                "\"target\":\"HR3.A01\",\"executor\":\"admin\"," +
                "\"startedAt\":\"2026-09-27T01:02:03Z\"}").getBytes(StandardCharsets.UTF_8));
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("manual-interrupted-records")));
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("manual-interrupted-notifications.json")),
                ResourceAlertThresholds.defaults(), () -> Instant.parse("2026-09-27T01:05:00Z"));

        DatabaseBackupService service = new DatabaseBackupService(config, store, temporaryDirectory.resolve("work"),
                new FakeRuntime(), records, notifications, Runnable::run,
                () -> Instant.parse("2026-09-27T01:05:00Z"));
        try {
            assertThat(marker).doesNotExist();
            assertThat(service.view().getRecords()).anySatisfy(record -> {
                assertThat(record.getKind()).isEqualTo("TABLE_RESTORE");
                assertThat(record.getStatus()).isEqualTo("INTERRUPTED");
                assertThat(record.getMessage()).contains("未正常结束");
            });
            assertThat(records.query(new ExecutionRecordFilter(null, null, "DATABASE", null,
                    "INTERRUPTED", null, null, 1, 20)).getRecords()).anySatisfy(record ->
                    assertThat(record.getErrorCategory()).isEqualTo("INTERRUPTED"));
        } finally {
            service.close();
        }
    }

    @Test
    void clearsTheStartupMarkerAfterASuccessfulAutomaticBackup() throws Exception {
        ToolkitConfig config = configured();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit-auto-success.yml"));
        store.save(config);
        FakeRuntime runtime = new FakeRuntime();
        DatabaseBackupService service = service(config, store, runtime, Runnable::run);
        try {
            service.verify(new DatabaseBackupService.VerificationInput("10.0.0.8", 22, "dmdba", "secret",
                    "/dm/bin/dexp", "/dm/bin/dimp", "/remote",
                    temporaryDirectory.resolve("auto-success-backup").toString()), "admin");
            ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
            schedule.setEnabled(true); schedule.setCycle("DAILY"); schedule.setHour(0);
            schedule.setRetentionCopies(3); schedule.setRetentionDays(7);
            schedule.setNextRunAt(Instant.now().minusSeconds(1).toString());

            service.runScheduledCheck();
            long deadline = System.currentTimeMillis() + 2000L;
            while (service.view().isRunning() && System.currentTimeMillis() < deadline) Thread.sleep(10L);

            assertThat(runtime.attempts).isEqualTo(1);
            assertThat(service.view().getRecords()).anySatisfy(record -> {
                assertThat(record.getKind()).isEqualTo("SCHEMA_AUTO");
                assertThat(record.getStatus()).isEqualTo("SUCCEEDED");
            });
            assertThat(temporaryDirectory.resolve("work/database-backup/automatic-running.json")).doesNotExist();
        } finally {
            service.close();
        }
    }

    @Test
    void preservesAFutureAutomaticRunAcrossProcessRestarts() throws Exception {
        ToolkitConfig config = configured();
        Instant now = Instant.parse("2026-09-27T08:00:00Z");
        Instant future = Instant.parse("2026-09-29T00:00:00Z");
        ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
        schedule.setEnabled(true); schedule.setCycle("THREE_DAYS"); schedule.setHour(0);
        schedule.setRetentionCopies(3); schedule.setRetentionDays(7); schedule.setNextRunAt(future.toString());
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit-future.yml"));
        store.save(config);
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("future-records")));
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("future-notifications.json")),
                ResourceAlertThresholds.defaults(), () -> now);

        DatabaseBackupService service = service(config, store, new FakeRuntime(), Runnable::run,
                () -> now, records, notifications);
        try {
            assertThat(service.view().getSettings().getNextRunAt()).isEqualTo(future.toString());
            assertThat(store.load().getDatabaseBackup().getSchedule().getNextRunAt()).isEqualTo(future.toString());
            assertThat(notifications.view().getEvents()).isEmpty();
        } finally {
            service.close();
        }
    }

    @Test
    void doesNotScheduleAgainstABindingAwaitingFinalConfirmation() throws Exception {
        ToolkitConfig config = configured();
        config.getDatabaseBackup().setVerified(true);
        config.getInitialization().setRevalidationPending(true);
        ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
        schedule.setEnabled(true); schedule.setCycle("DAILY"); schedule.setHour(0);
        schedule.setNextRunAt(Instant.now().plusSeconds(3600).toString());
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("pending-binding.yml"));
        store.save(config);
        FakeRuntime runtime = new FakeRuntime();
        DatabaseBackupService service = service(config, store, runtime, Runnable::run);
        try {
            String due = Instant.now().minusSeconds(1).toString();
            schedule.setNextRunAt(due);
            service.runScheduledCheck();
            Thread.sleep(100L);
            assertThat(runtime.attempts).isZero();
            assertThat(schedule.getNextRunAt()).isEqualTo(due);
        } finally { service.close(); }
    }

    private DatabaseBackupService service(ToolkitConfig config, YamlConfigStore store, FakeRuntime runtime, Executor executor) {
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records")));
        NotificationService notifications = new NotificationService(new JsonNotificationRepository(temporaryDirectory.resolve("notifications.json")),
                ResourceAlertThresholds.defaults(), Instant::now);
        return service(config, store, runtime, executor, Instant::now, records, notifications);
    }

    @Test
    void successfulRetryPublishesAReminderAndResolvesThePreviousFailureWarning() throws Exception {
        ToolkitConfig config = configured();
        config.getDatabaseBackup().setVerified(true);
        config.getDatabaseBackup().setLocalDirectory(temporaryDirectory.resolve("retry-output").toString());
        config.getDatabaseBackup().setRemoteDirectory("/remote");
        config.getDatabaseBackup().setDexpPath("/dm/bin/dexp");
        ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
        schedule.setEnabled(true); schedule.setCycle("DAILY"); schedule.setHour(0);
        schedule.setRetentionCopies(3); schedule.setRetentionDays(7);
        schedule.setNextRunAt(Instant.now().plusSeconds(3600).toString());
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("retry-recovery.yml"));
        store.save(config);
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("retry-notifications.json")),
                ResourceAlertThresholds.defaults(), Instant::now);
        notifications.publishWarning("DB_BACKUP", "数据库自动备份", "上次备份失败");
        FakeRuntime runtime = new FakeRuntime(); runtime.failFirstAttempt = true;
        DatabaseBackupService service = new DatabaseBackupService(config, store, temporaryDirectory.resolve("retry-work"),
                runtime, new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("retry-records"))),
                notifications, Runnable::run, Instant::now, null, 10L);
        try {
            schedule.setNextRunAt(Instant.now().minusSeconds(1).toString());
            service.runScheduledCheck();
            long deadline = System.currentTimeMillis() + 3000L;
            while (service.view().isRunning() && System.currentTimeMillis() < deadline) Thread.sleep(10L);
            assertThat(runtime.attempts).isEqualTo(2);
            assertThat(service.view().getRecords()).extracting(record -> record.getStatus()).contains("SUCCEEDED", "FAILED");
            assertThat(notifications.view().getEvents()).anySatisfy(event -> {
                assertThat(event.getResourceKey()).isEqualTo("DB_BACKUP_RECOVERED");
                assertThat(event.getSeverity()).isEqualTo("REMINDER");
            });
            assertThat(notifications.view().getEvents()).filteredOn(event -> "DB_BACKUP".equals(event.getResourceKey()))
                    .allSatisfy(event -> assertThat(event.isActive()).isFalse());
        } finally { service.close(); }
    }

    private DatabaseBackupService service(ToolkitConfig config, YamlConfigStore store, FakeRuntime runtime, Executor executor,
                                          Supplier<Instant> clock, ExecutionRecordService records,
                                          NotificationService notifications) {
        return new DatabaseBackupService(config, store, temporaryDirectory.resolve("work"), runtime, records,
                notifications, executor, clock);
    }

    @Test
    void cancelsPendingRetryWhenApplicationBindingChanges() throws Exception {
        ToolkitConfig config = configured();
        config.getDatabaseBackup().setVerified(true);
        config.getDatabaseBackup().setLocalDirectory(temporaryDirectory.resolve("cancel-retry-output").toString());
        config.getDatabaseBackup().setRemoteDirectory("/remote");
        config.getDatabaseBackup().setDexpPath("/dm/bin/dexp");
        ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
        schedule.setEnabled(true); schedule.setCycle("DAILY"); schedule.setHour(0);
        schedule.setRetentionCopies(3); schedule.setRetentionDays(7);
        schedule.setNextRunAt(Instant.now().plusSeconds(3600).toString());
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("cancel-retry.yml")); store.save(config);
        FakeRuntime runtime = new FakeRuntime(); runtime.failFirstAttempt = true;
        NotificationService notifications = new NotificationService(new JsonNotificationRepository(temporaryDirectory.resolve("cancel-retry-notifications")),
                ResourceAlertThresholds.defaults(), Instant::now);
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("cancel-retry-records")));
        DatabaseBackupService service = new DatabaseBackupService(config, store, temporaryDirectory.resolve("cancel-retry-work"), runtime,
                records,
                notifications, Runnable::run, Instant::now, null, 300L);
        try {
            schedule.setNextRunAt(Instant.now().minusSeconds(1).toString()); service.runScheduledCheck();
            long deadline = System.currentTimeMillis() + 2000L;
            while (runtime.attempts == 0 && System.currentTimeMillis() < deadline) Thread.sleep(5L);
            config.getInitialization().setRevalidationPending(true);
            ExecutionRecordFilter cancellation = new ExecutionRecordFilter(null, null, "SETTINGS",
                    "停止自动备份重试", "FAILED", null, null, 1, 1);
            while (System.currentTimeMillis() < deadline && records.query(cancellation).getRecords().isEmpty()) {
                Thread.sleep(10L);
            }
            assertThat(records.query(cancellation).getRecords()).hasSize(1);
            assertThat(runtime.attempts).isEqualTo(1);
            assertThat(service.view().isRunning()).isFalse();
            assertThat(notifications.view().getEvents()).anySatisfy(event -> assertThat(event.getResourceKey()).isEqualTo("DB_BACKUP_BINDING_CHANGED"));
        } finally { service.close(); }
    }

    @Test
    void sameFileNameAndHistoricalRestoreCannotDestroyAnotherBackup() throws Exception {
        ToolkitConfig config = configured();
        Path work = temporaryDirectory.resolve("ownership-work");
        FakeRuntime runtime = new FakeRuntime();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("node-fixture.yml"));
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (DatabaseBackupService service = DatabaseBackupService.manualMaintenance(config, store, work, runtime,
                records, Runnable::run, Instant::now, null)) {
            service.verify(new DatabaseBackupService.VerificationInput("127.0.0.1", 22, "fixture", "fixture-key",
                    "/dm/bin/dexp", "/dm/bin/dimp", "/remote", temporaryDirectory.resolve("owner-output").toString()), "operator");
            DatabaseBackupView.Record first = service.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput("HR3", "same.dmp", ""), "operator").getRecords().get(0);
            DatabaseBackupView.Record second = service.startSchemaBackup(
                    new DatabaseBackupService.SchemaBackupInput("HR3", "same.dmp", ""), "operator").getRecords().get(0);
            assertThat(second.getFilePath()).isNotEqualTo(first.getFilePath());
            service.deleteBackup(second.getId(), "operator");assertThat(service.backupFile(first.getId())).exists();
            DatabaseBackupView.Record table = service.startTableBackup("A01", "", "operator").getRecords().get(0);
            config.getInitialization().getDatabase().setHost("other.fixture");
            assertThatThrownBy(() -> service.restoreTable(table.getId(),"operator")).hasMessageContaining("绑定");
            assertThat(runtime.restores).isZero();
        }
    }

    @Test
    void nativeDiagnosticCannotEchoPasswordOutsideUserId() throws Exception {
        ToolkitConfig config = configured();config.getInitialization().getDatabase().setPassword("sensitive fixture");
        Path work = temporaryDirectory.resolve("redaction-work");
        FakeRuntime runtime = new FakeRuntime();runtime.diagnostic = "native message: sensitive fixture";
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("redaction-fixture.yml"));
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        try (DatabaseBackupService service = DatabaseBackupService.manualMaintenance(config, store, work, runtime,
                records, Runnable::run, Instant::now, null)) {
            service.verify(new DatabaseBackupService.VerificationInput("127.0.0.1",22,"fixture","fixture-key",
                    "/dm/bin/dexp","/dm/bin/dimp","/remote",temporaryDirectory.resolve("redacted-output").toString()),"operator");
            DatabaseBackupView view=service.startTableBackup("A01","","operator");
            assertThat(view.getActiveJob().getLog()).doesNotContain("sensitive fixture");
            assertThat(new String(Files.readAllBytes(service.logFile(view.getRecords().get(0).getId())),StandardCharsets.UTF_8)).doesNotContain("sensitive fixture");
        }
    }

    @Test
    void lookupResourceFailureIsRetryableAndDoesNotExposeTheJdbcDiagnosticOrCreateAJob() throws Exception {
        ToolkitConfig config = configured();
        config.getDatabaseBackup().setVerified(true);
        config.getDatabaseBackup().setPrivateKeyPath(Files.createFile(temporaryDirectory.resolve("lookup-key.vault")).toString());
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("lookup.yml"));
        store.save(config);
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records")));
        try (DatabaseBackupService service = DatabaseBackupService.manualMaintenance(config, store, temporaryDirectory,
                new FakeRuntime(), records, Runnable::run, Instant::now,
                (db,user,password) -> {throw new java.sql.SQLException("protected text", "HY001", -42);})) {
            assertThatThrownBy(() -> service.startTableBackup("A01","9","operator"))
                    .isInstanceOf(DatabaseBackupService.TableLookupUnavailable.class)
                    .hasMessageContaining("-42").hasMessageNotContaining("protected text");
            assertThat(service.view().isRunning()).isFalse();
            assertThat(service.view().getRecords()).isEmpty();
        }
    }

    private static ToolkitConfig configured() {
        ToolkitConfig config = ToolkitConfig.defaults(); config.setInitializationState("READY");
        config.getInitialization().setDatabaseVerified(true); config.getInitialization().setDatabaseType("DM");
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        database.setType("DM"); database.setHost("127.0.0.1"); database.setPort(5236);
        database.setDatabase("HR3"); database.setUsername("HR3"); database.setPassword("Admin1234");
        return config;
    }

    private final class FakeRuntime implements DmBackupRuntime {
        @Override public String dexpHelp(ToolkitConfig.DatabaseBackup connection) { return "PARALLEL    workers\nTABLE_PARALLEL    workers per table"; }
        BackupCommand lastCommand;
        Path lastLocalTarget;
        VerificationRequest lastVerificationRequest;
        volatile boolean failBackup;
        volatile boolean failFirstAttempt;
        volatile int attempts;
        int restores;
        Exception verificationFailure;
        String diagnostic;
        boolean unconfirmed;
        boolean sharedLockBusy;
        boolean requireSharedLock;
        boolean sharedLockHeld;
        final java.util.List<String> sharedLockHolders = new java.util.ArrayList<>();
        int sharedLockReleases;
        Runnable beforeSharedRelease = () -> { };
        @Override public OperationLease acquireOperation(ToolkitConfig.DatabaseBackup connection, int port, String id) throws Exception {
            if (sharedLockBusy) throw new OperationBusyException();
            if (!requireSharedLock) return () -> { };
            assertThat(sharedLockHeld).isFalse();
            assertThat(port).isEqualTo(5236);
            sharedLockHeld = true;
            sharedLockHolders.add(id);
            return () -> { beforeSharedRelease.run(); sharedLockHeld = false; sharedLockReleases++; };
        }
        @Override public Verification verifyAndInstallKey(VerificationRequest request) throws Exception {
            if (verificationFailure != null) throw verificationFailure;
            lastVerificationRequest = request;
            Files.createDirectories(request.getPrivateKeyPath().getParent());
            Files.write(request.getPrivateKeyPath(), "private-key".getBytes(StandardCharsets.UTF_8));
            String installationDirectory = request.getInstallationDirectory();
            if (installationDirectory != null && !installationDirectory.trim().isEmpty()) {
                return new Verification("Linux x86_64", "DM8", installationDirectory + "/bin/dexp",
                        installationDirectory + "/bin/dimp");
            }
            return new Verification("Linux x86_64", "DM8");
        }
        @Override public RunResult execute(BackupCommand command, Path localTarget, LineListener listener) throws Exception {
            if (requireSharedLock) assertThat(sharedLockHeld).isTrue();
            attempts++;
            if (unconfirmed) throw new OperationUnconfirmedException(new IOException("fixture link cut"));
            if (failBackup || failFirstAttempt && attempts == 1) throw new IOException("simulated export failure");
            lastCommand = command; lastLocalTarget = localTarget; listener.onLine("成功终止导出过程");
            if (diagnostic != null) listener.onLine(diagnostic);
            Files.createDirectories(localTarget.getParent());
            Files.write(localTarget, "dmp-content".getBytes(StandardCharsets.UTF_8));
            return new RunResult(0, Files.size(localTarget));
        }
        @Override public RunResult restore(RestoreCommand command, LineListener listener) {
            if (requireSharedLock) assertThat(sharedLockHeld).isTrue();
            restores++;
            return new RunResult(0, 0L);
        }
    }
}
