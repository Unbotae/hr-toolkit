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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LogCleanupServiceTest {
    @TempDir
    Path temporaryDirectory;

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
}
