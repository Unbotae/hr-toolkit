package com.hrtoolkit.console.features.logs;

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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LogCleanupServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void protectsCurrentUndatedDruidLogsEvenWhenTheyHaveNotChangedForMonths() throws Exception {
        Path root=Files.createDirectories(temporaryDirectory.resolve("druid-logs"));
        Path druid=Files.createDirectories(root.resolve("druid"));
        Path current=write(druid.resolve("slow-sql.log"),"current");
        Files.setLastModifiedTime(current,FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
        assertThat(service(root,null,Instant.parse("2026-09-26T10:00:00Z")).preview("app",60).getCandidates()).isEmpty();
    }

    @Test
    void previewsOnlyExpiredApplicationArchivesWithoutFollowingLinksOrCurrentLogs() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path error = Files.createDirectories(root.resolve("error"));
        Path oldArchive = write(error.resolve("longshine.error.2026-06-01.0.log"), "old");
        write(error.resolve("longshine.error.2026-09-20.0.log"), "new");
        write(error.resolve("longshine.error.log"), "current");
        Path fallbackArchive = write(error.resolve("error-rolled.gz"), "fallback");
        Files.setLastModifiedTime(fallbackArchive, FileTime.from(Instant.parse("2026-05-01T00:00:00Z")));
        try {
            Files.createSymbolicLink(error.resolve("linked.log"), oldArchive);
        } catch (UnsupportedOperationException | java.io.IOException ignored) {
            // The remaining assertions still verify the deletion boundary on platforms without symbolic links.
        }

        LogCleanupService service = service(root, null, Instant.parse("2026-09-26T10:00:00Z"));
        LogCleanupPreview preview = service.preview("app", 60);

        assertThat(preview.getCandidates()).extracting(LogCleanupFile::getFileName)
                .containsExactlyInAnyOrder("longshine.error.2026-06-01.0.log", "error-rolled.gz");
        assertThat(preview.getCandidates()).extracting(LogCleanupFile::getFileName)
                .doesNotContain("longshine.error.log", "longshine.error.2026-09-20.0.log", "linked.log");
        assertThat(Files.exists(oldArchive)).isTrue();
    }

    @Test
    void deletesExpiredTomcatArchivesButNeverCatalinaOutAndPersistsTheRun() throws Exception {
        Path app = Files.createDirectories(temporaryDirectory.resolve("app-logs"));
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path logs = Files.createDirectories(tomcat.resolve("logs"));
        Path archive = write(logs.resolve("catalina.2026-06-01.log"), "archive");
        Path active = write(logs.resolve("catalina.out"), "active");
        LogCleanupService service = service(app, tomcat, Instant.parse("2026-09-26T10:00:00Z"));

        LogCleanupRun run = service.runNow("tomcat", 60, "MANUAL");

        assertThat(run.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(run.getDeletedFiles()).isEqualTo(1);
        assertThat(run.getReleasedBytes()).isEqualTo(7L);
        assertThat(Files.exists(archive)).isFalse();
        assertThat(Files.readAllLines(active)).containsExactly("active");
        assertThat(service.view().getRecentRuns()).extracting(LogCleanupRun::getId).contains(run.getId());
    }

    @Test
    void savesIndependentRulesToTheExternalConfiguration() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        ToolkitConfig config = readyConfig(root, null);
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        store.save(config);
        LogCleanupService service = new LogCleanupService(config, store, temporaryDirectory.resolve("work"),
                () -> Instant.parse("2026-09-26T10:00:00Z"), null);

        service.saveRule("app", new LogCleanupRule(true, 45, "02:00"));

        ToolkitConfig reloaded = store.load();
        assertThat(reloaded.getLogCleanup().getApplication().isEnabled()).isTrue();
        assertThat(reloaded.getLogCleanup().getApplication().getRetentionDays()).isEqualTo(45);
        assertThat(reloaded.getLogCleanup().getApplication().getDailyTime()).isEqualTo("02:00");
        assertThat(reloaded.getLogCleanup().getTomcat().isEnabled()).isFalse();
    }

    @Test
    void rejectsUnknownScopesAndUnsafeRetentionValues() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        LogCleanupService service = service(root, null, Instant.parse("2026-09-26T10:00:00Z"));

        assertThatThrownBy(() -> service.preview("other", 60)).hasMessageContaining("清理类型");
        assertThatThrownBy(() -> service.preview("app", 0)).hasMessageContaining("保留天数");
        assertThatThrownBy(() -> service.saveRule("app", new LogCleanupRule(true, 60, "25:00")))
                .hasMessageContaining("执行时间");
    }

    @Test
    void runsEachEnabledScheduleOnlyOncePerLocalDay() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("scheduled-logs"));
        Path error = Files.createDirectories(root.resolve("error"));
        Path first = write(error.resolve("longshine.error.2026-06-01.0.log"), "first");
        ToolkitConfig config = readyConfig(root, null);
        config.getLogCleanup().getApplication().setEnabled(true);
        config.getLogCleanup().getApplication().setRetentionDays(60);
        config.getLogCleanup().getApplication().setDailyTime("09:00");
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("scheduled.yml"));
        store.save(config);
        LogCleanupService service = new LogCleanupService(config, store, temporaryDirectory.resolve("scheduled-work"),
                () -> Instant.parse("2026-09-26T10:00:00Z"), null);

        service.runDueTasks();
        write(error.resolve("longshine.error.2026-05-01.0.log"), "second");
        service.runDueTasks();

        assertThat(Files.exists(first)).isFalse();
        assertThat(service.view().getRecentRuns()).hasSize(1);
        assertThat(service.view().getRecentRuns().get(0).getTrigger()).isEqualTo("SCHEDULED");
        assertThat(Files.exists(error.resolve("longshine.error.2026-05-01.0.log"))).isTrue();
    }

    @Test
    void recordsAnInterruptedCleanupRunAfterRestart() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("interrupted-logs"));
        ToolkitConfig config = readyConfig(root, null);
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("interrupted.yml"));
        store.save(config);
        Path work = temporaryDirectory.resolve("interrupted-work");
        Path marker = work.resolve("log-cleanup/active-run.json");
        Files.createDirectories(marker.getParent());
        Files.write(marker, ("{\"id\":\"cleanup-1\",\"scope\":\"app\"," +
                "\"trigger\":\"MANUAL\",\"executor\":\"admin\",\"retentionDays\":\"60\"," +
                "\"startedAt\":\"2026-09-27T01:00:00Z\"}").getBytes(StandardCharsets.UTF_8));
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(work.resolve("records")));
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(work.resolve("notifications.json")),
                ResourceAlertThresholds.defaults(), () -> Instant.parse("2026-09-27T01:05:00Z"));

        LogCleanupService service = new LogCleanupService(config, store, work,
                () -> Instant.parse("2026-09-27T01:05:00Z"), notifications, records);

        assertThat(marker).doesNotExist();
        assertThat(service.view().getRecentRuns()).singleElement().satisfies(run ->
                assertThat(run.getStatus()).isEqualTo("INTERRUPTED"));
        assertThat(records.query(new ExecutionRecordFilter(null, null, "LOGS", null,
                "INTERRUPTED", null, null, 1, 20)).getRecords()).singleElement().satisfies(record ->
                assertThat(record.getErrorCategory()).isEqualTo("INTERRUPTED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNINITIALIZED", "REVALIDATION_REQUIRED", "PENDING"})
    void doesNotScheduleUntilInitializationIsReady(String state) throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path archive = write(root.resolve("error.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, null);
        enableSchedule(config.getLogCleanup().getApplication());
        config.setInitializationState(state);
        ExecutionRecordService records = scheduledRecords();
        try (LogCleanupService service = scheduledService(config, records, () -> scheduledAt(), null)) {
            service.runDueTasks();

            assertScheduledSkipped(service, records, archive);
            config.setInitializationState("READY");
            service.runDueTasks();
            assertThat(archive).doesNotExist();
            assertThat(service.view().getRecentRuns()).hasSize(1);
        }
    }

    @Test
    void pendingRevalidationPreservesNewTargetAndDoesNotConsumeItsDailySchedule() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("new-logs"));
        Path archive = write(root.resolve("error.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, null);
        enableSchedule(config.getLogCleanup().getApplication());
        config.getInitialization().setRevalidationPending(true);
        ExecutionRecordService records = scheduledRecords();
        try (LogCleanupService service = scheduledService(config, records, () -> scheduledAt(), null)) {
            service.runDueTasks();

            assertScheduledSkipped(service, records, archive);
            assertThat(config.getLogCleanup().getApplication().isEnabled()).isTrue();
            assertThat(config.getLogCleanup().getApplication().getDailyTime()).isEqualTo("00:00");
            config.getInitialization().setRevalidationPending(false);
            service.runDueTasks();
            assertThat(archive).doesNotExist();
            assertThat(service.view().getRecentRuns()).hasSize(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"app,UNVERIFIED", "app,FAILED", "app,SKIPPED", "app,MISSING", "app,NULL",
            "tomcat,UNVERIFIED", "tomcat,FAILED", "tomcat,SKIPPED", "tomcat,MISSING", "tomcat,NULL"})
    void requiresPassedModuleForEachScopeWhenModuleStatesExist(String scope, String status) throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path tomcatLogs = Files.createDirectories(tomcat.resolve("logs"));
        Path archive = write(("app".equals(scope) ? root : tomcatLogs).resolve("archive.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, tomcat);
        enableSchedule("app".equals(scope) ? config.getLogCleanup().getApplication() : config.getLogCleanup().getTomcat());
        setModule(config, "WORKSPACE", "PASSED");
        if (!"MISSING".equals(status)) setModule(config, "app".equals(scope) ? "LOGS" : "MIDDLEWARE",
                "NULL".equals(status) ? null : status);
        ExecutionRecordService records = scheduledRecords();
        try (LogCleanupService service = scheduledService(config, records, () -> scheduledAt(), null)) {
            service.runDueTasks();

            assertScheduledSkipped(service, records, archive);
            setModule(config, "app".equals(scope) ? "LOGS" : "MIDDLEWARE", "PASSED");
            service.runDueTasks();
            assertThat(archive).doesNotExist();
            assertThat(service.view().getRecentRuns()).hasSize(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"app,tomcat", "tomcat,app"})
    void unavailableModuleDoesNotBlockTheOtherScope(String allowed, String denied) throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path tomcatLogs = Files.createDirectories(tomcat.resolve("logs"));
        Path appArchive = write(root.resolve("archive.2026-06-01.log"), "original");
        Path tomcatArchive = write(tomcatLogs.resolve("archive.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, tomcat);
        enableSchedule(config.getLogCleanup().getApplication());
        enableSchedule(config.getLogCleanup().getTomcat());
        setModule(config, "LOGS", "app".equals(allowed) ? "PASSED" : "FAILED");
        setModule(config, "MIDDLEWARE", "tomcat".equals(allowed) ? "PASSED" : "FAILED");
        ExecutionRecordService records = scheduledRecords();
        try (LogCleanupService service = scheduledService(config, records, () -> scheduledAt(), null)) {
            service.runDueTasks();

            assertThat("app".equals(allowed) ? appArchive : tomcatArchive).doesNotExist();
            assertThat("app".equals(denied) ? appArchive : tomcatArchive).exists();
            assertThat(service.view().getRecentRuns()).extracting(LogCleanupRun::getScope).containsExactly(allowed);
            assertThat(records.query(null).getRecords()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BES", "TONGWEB", ""})
    void neverSchedulesTomcatCleanupForOtherMiddleware(String middleware) throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path archive = write(Files.createDirectories(tomcat.resolve("logs")).resolve("archive.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, tomcat);
        config.getInitialization().setMiddlewareType(middleware);
        setModule(config, "MIDDLEWARE", "PASSED");
        enableSchedule(config.getLogCleanup().getTomcat());
        ExecutionRecordService records = scheduledRecords();
        try (LogCleanupService service = scheduledService(config, records, () -> scheduledAt(), null)) {
            service.runDueTasks();

            assertScheduledSkipped(service, records, archive);
        }
    }

    @Test
    void externalDenialThenApprovalRunsOnTheSameDayWithoutChangingTheRule() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path archive = write(root.resolve("archive.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, null);
        enableSchedule(config.getLogCleanup().getApplication());
        setModule(config, "LOGS", "PASSED");
        AtomicBoolean allowed = new AtomicBoolean(false);
        ExecutionRecordService records = scheduledRecords();
        try (LogCleanupService service = scheduledService(config, records, () -> scheduledAt(), scope -> allowed.get())) {
            service.runDueTasks();

            assertScheduledSkipped(service, records, archive);
            assertThat(config.getLogCleanup().getApplication().isEnabled()).isTrue();
            allowed.set(true);
            service.runDueTasks();
            assertThat(archive).doesNotExist();
            assertThat(service.view().getRecentRuns()).hasSize(1);
            assertThat(records.query(null).getRecords()).hasSize(1);
            Path next = write(root.resolve("archive.2026-05-01.log"), "next");
            service.runDueTasks();
            assertThat(next).exists();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"state", "pending", "module", "predicate", "enabled"})
    void rechecksGateAfterScanningBeforeWritingAnyTaskState(String changed) throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path archive = write(root.resolve("archive.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, null);
        enableSchedule(config.getLogCleanup().getApplication());
        setModule(config, "LOGS", "PASSED");
        AtomicBoolean allowed = new AtomicBoolean(true);
        AtomicInteger clockReads = new AtomicInteger();
        Supplier<Instant> clock = () -> {
            if (clockReads.incrementAndGet() == 3) {
                if ("state".equals(changed)) config.setInitializationState("UNINITIALIZED");
                if ("pending".equals(changed)) config.getInitialization().setRevalidationPending(true);
                if ("module".equals(changed)) setModule(config, "LOGS", "FAILED");
                if ("predicate".equals(changed)) allowed.set(false);
                if ("enabled".equals(changed)) config.getLogCleanup().getApplication().setEnabled(false);
            }
            return scheduledAt();
        };
        ExecutionRecordService records = scheduledRecords();
        try (LogCleanupService service = scheduledService(config, records, clock, scope -> allowed.get())) {
            service.runDueTasks();

            assertScheduledSkipped(service, records, archive);
            config.setInitializationState("READY");
            config.getInitialization().setRevalidationPending(false);
            setModule(config, "LOGS", "PASSED");
            allowed.set(true);
            config.getLogCleanup().getApplication().setEnabled(true);
            service.runDueTasks();
            assertThat(archive).doesNotExist();
            assertThat(service.view().getRecentRuns()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"denied", "exception"})
    void externalScopeDenialDoesNotBlockAnAvailableScope(String mode) throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path appArchive = write(root.resolve("archive.2026-06-01.log"), "original");
        Path tomcatArchive = write(Files.createDirectories(tomcat.resolve("logs")).resolve("archive.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, tomcat);
        enableSchedule(config.getLogCleanup().getApplication());
        enableSchedule(config.getLogCleanup().getTomcat());
        Predicate<String> allowed = scope -> {
            if ("tomcat".equals(scope)) return true;
            if ("exception".equals(mode)) throw new IllegalStateException("capability check unavailable");
            return false;
        };
        ExecutionRecordService records = scheduledRecords();
        try (LogCleanupService service = scheduledService(config, records, () -> scheduledAt(), allowed)) {
            service.runDueTasks();

            assertThat(appArchive).exists();
            assertThat(tomcatArchive).doesNotExist();
            assertThat(service.view().getRecentRuns()).extracting(LogCleanupRun::getScope).containsExactly("tomcat");
            assertThat(records.query(null).getRecords()).hasSize(1);
        }
    }

    @Test
    void scheduledGateDoesNotChangeManualCleanupBehavior() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path archive = write(root.resolve("archive.2026-06-01.log"), "original");
        ToolkitConfig config = readyConfig(root, null);
        config.getInitialization().setRevalidationPending(true);
        try (LogCleanupService service = scheduledService(config, scheduledRecords(), () -> scheduledAt(), scope -> false)) {
            assertThat(service.runNow("app", 60, "MANUAL").getStatus()).isEqualTo("SUCCEEDED");
            assertThat(archive).doesNotExist();
        }
    }

    private void assertScheduledSkipped(LogCleanupService service, ExecutionRecordService records, Path archive) throws Exception {
        assertThat(archive).exists();
        assertThat(Files.readAllBytes(archive)).isEqualTo("original".getBytes(StandardCharsets.UTF_8));
        assertThat(service.view().getRecentRuns()).isEmpty();
        assertThat(records.query(null).getRecords()).isEmpty();
        assertThat(temporaryDirectory.resolve("scheduled-work/log-cleanup/active-run.json")).doesNotExist();
        assertThat(temporaryDirectory.resolve("scheduled-work/log-cleanup/runs.json")).doesNotExist();
    }

    private ExecutionRecordService scheduledRecords() {
        return new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("scheduled-records")));
    }

    private LogCleanupService scheduledService(ToolkitConfig config, ExecutionRecordService records,
                                               Supplier<Instant> clock, Predicate<String> allowed) throws Exception {
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("scheduled.yml"));
        Path work = temporaryDirectory.resolve("scheduled-work");
        if (allowed == null) return new LogCleanupService(config, store, work, clock, null, records);
        return new LogCleanupService(config, store, work, clock, null, records, allowed);
    }

    private static void enableSchedule(ToolkitConfig.CleanupRule rule) {
        rule.setEnabled(true); rule.setRetentionDays(60); rule.setDailyTime("00:00");
    }

    private static void setModule(ToolkitConfig config, String module, String status) {
        config.getInitialization().getModules().put(module, new ToolkitConfig.ModuleState(status, null, null, null));
    }

    private static Instant scheduledAt() { return Instant.parse("2026-09-26T10:00:00Z"); }

    private LogCleanupService service(Path logs, Path tomcat, Instant now) throws Exception {
        ToolkitConfig config = readyConfig(logs, tomcat);
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml"));
        store.save(config);
        return new LogCleanupService(config, store, temporaryDirectory.resolve("work"), () -> now, null);
    }

    private ToolkitConfig readyConfig(Path logs, Path tomcat) {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setLogDirectory(logs.toString());
        if (tomcat != null) {
            config.getInitialization().setMiddlewareType("TOMCAT");
            config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
            config.getInitialization().getPaths().setTomcatVerified(true);
        }
        return config;
    }

    private Path write(Path file, String content) throws Exception {
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test
    void cannotDeleteMixedFilesOrDescendIntoUnrelatedDirectories() throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("mixed"));
        Path archive = write(root.resolve("longshine.error.2026-06-01.0.log"), "archive");
        Path nested = Files.createDirectories(root.resolve("other-service/config"));
        Path other = write(nested.resolve("error.2026-06-01.log"), "foreign log");
        for (String name : new String[]{"app.2026-01-01.jar", "old.2026-01-01.dmp", "2026-01-01.yml",
                "backup.2026-01-01.gz", "notes.2026-01-01.txt", "catalina.out", "app.yml", "old.zip"}) {
            Files.setLastModifiedTime(write(root.resolve(name), "keep"), FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
        }
        LogCleanupService service = service(root, null, Instant.parse("2026-09-26T10:00:00Z"));
        assertThat(service.preview("app", 60).getCandidates()).extracting(LogCleanupFile::getFileName)
                .containsExactly(archive.getFileName().toString());
        service.runNow("app", 60, "MANUAL");
        assertThat(archive).doesNotExist();
        assertThat(other).exists();
        assertThat(root.resolve("app.2026-01-01.jar")).exists();
        assertThat(root.resolve("old.2026-01-01.dmp")).exists();
    }

    @Test
    void refusesCleanupOfToolkitWorkspace() throws Exception {
        Path work = Files.createDirectories(temporaryDirectory.resolve("work"));
        LogCleanupService service = service(work, null, Instant.parse("2026-09-26T10:00:00Z"));
        assertThatThrownBy(() -> service.preview("app", 60)).isInstanceOf(IllegalArgumentException.class);
    }

}
