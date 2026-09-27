package com.hrtoolkit.console.platform.settings;

import com.hrtoolkit.console.features.notifications.JsonNotificationRepository;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.notifications.ResourceAlertObservation;
import com.hrtoolkit.console.features.notifications.ResourceAlertThresholds;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlatformSettingsServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void savesValidatedThresholdsAndAppliesThemWithoutRestarting() throws Exception {
        ToolkitConfig config = ToolkitConfig.defaults();
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        store.save(config);
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("notifications.json")),
                ResourceAlertThresholds.defaults(), Instant::now);
        PlatformSettingsService service = new PlatformSettingsService(config, store, notifications);

        PlatformSettingsService.View defaults = service.view();
        assertThat(defaults.getThresholds().getCpuReminder()).isEqualTo(80.0d);
        assertThat(defaults.getRetention().getExecutionRecordDays()).isEqualTo(180);

        PlatformSettingsService.ThresholdInput input = new PlatformSettingsService.ThresholdInput();
        input.cpuReminder = 70.0d; input.cpuWarning = 90.0d;
        input.memoryReminder = 75.0d; input.memoryWarning = 92.0d;
        input.diskReminder = 78.0d; input.diskWarning = 88.0d;
        service.saveThresholds(input);

        ToolkitConfig persisted = store.load();
        assertThat(persisted.getMonitoring().getCpuReminder()).isEqualTo(70.0d);
        notifications.evaluate(new ResourceAlertObservation(75.0d, null, Collections.emptyList()));
        assertThat(notifications.view().getEvents()).extracting("resourceKey").contains("CPU");
    }

    @Test
    void rejectsInvalidThresholdOrderAndRetentionRangesWithoutChangingConfig() throws Exception {
        ToolkitConfig config = ToolkitConfig.defaults();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml"));
        store.save(config);
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("notifications.json")),
                ResourceAlertThresholds.defaults(), Instant::now);
        PlatformSettingsService service = new PlatformSettingsService(config, store, notifications);

        PlatformSettingsService.ThresholdInput invalid = new PlatformSettingsService.ThresholdInput();
        invalid.cpuReminder = 95.0d; invalid.cpuWarning = 90.0d;
        invalid.memoryReminder = 80.0d; invalid.memoryWarning = 95.0d;
        invalid.diskReminder = 80.0d; invalid.diskWarning = 90.0d;
        assertThatThrownBy(() -> service.saveThresholds(invalid)).hasMessageContaining("CPU");

        PlatformSettingsService.RetentionInput retention = new PlatformSettingsService.RetentionInput();
        retention.executionRecordDays = 0; retention.notificationDays = 180;
        assertThatThrownBy(() -> service.saveRetention(retention)).hasMessageContaining("执行记录");
        assertThat(config.getMonitoring().getCpuReminder()).isEqualTo(80.0d);
    }

    @Test
    void keepsStartingAndPublishesAWarningWhenRetentionCleanupFails() throws Exception {
        Instant now = Instant.parse("2026-09-27T00:00:00Z");
        ToolkitConfig config = ToolkitConfig.defaults();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml"));
        store.save(config);
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("notifications.json")),
                ResourceAlertThresholds.defaults(), () -> now);
        Path recordsRoot = temporaryDirectory.resolve("records");
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(recordsRoot));
        records.record(new ExecutionRecordInput("TEST", "测试", "旧操作", "目标", "system",
                "SUCCEEDED", "完成", null, Collections.emptyMap(), Collections.emptyMap(),
                Collections.emptyList(), "", Collections.emptyList(), Collections.emptyList(),
                now.minusSeconds(200L * 86400L), now.minusSeconds(200L * 86400L)));
        Files.delete(recordsRoot.resolve("records.json"));
        Files.createDirectory(recordsRoot.resolve("records.json"));
        PlatformSettingsService service = new PlatformSettingsService(config, store, notifications, records, () -> now);

        service.start();

        assertThat(notifications.view().getEvents()).extracting("resourceKey")
                .contains("EXECUTION_RETENTION");
        service.close();
    }
}
