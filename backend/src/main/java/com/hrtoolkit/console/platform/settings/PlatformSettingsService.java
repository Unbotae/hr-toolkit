package com.hrtoolkit.console.platform.settings;

import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.notifications.ResourceAlertThresholds;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.features.records.ExecutionArtifact;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public final class PlatformSettingsService {
    private final ToolkitConfig config;
    private final YamlConfigStore store;
    private final NotificationService notifications;
    private final ExecutionRecordService records;
    private final Supplier<Instant> clock;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "hr-toolkit-retention");
        thread.setDaemon(true); return thread;
    });

    public PlatformSettingsService(ToolkitConfig config, YamlConfigStore store,
                                   NotificationService notifications) {
        this(config, store, notifications, null, Instant::now);
    }

    public PlatformSettingsService(ToolkitConfig config, YamlConfigStore store,
                                   NotificationService notifications, ExecutionRecordService records,
                                   Supplier<Instant> clock) {
        this.config = config;
        this.store = store;
        this.notifications = notifications;
        this.records = records;
        this.clock = clock;
        applyNotificationSettings();
    }

    public synchronized View view() {
        ToolkitConfig.Monitoring monitoring = config.getMonitoring();
        ToolkitConfig.Retention retention = config.getRetention();
        return new View(new ThresholdView(monitoring), new RetentionView(retention));
    }

    public synchronized View saveThresholds(ThresholdInput input) throws IOException {
        return saveThresholds(input, "admin");
    }

    public synchronized View saveThresholds(ThresholdInput input, String executor) throws IOException {
        Instant startedAt = clock.get();
        if (input == null) throw new IllegalArgumentException("资源阈值不能为空");
        ResourceAlertThresholds validated = thresholds(input);
        ToolkitConfig.Monitoring monitoring = config.getMonitoring();
        monitoring.setCpuReminder(input.cpuReminder);
        monitoring.setCpuWarning(input.cpuWarning);
        monitoring.setMemoryReminder(input.memoryReminder);
        monitoring.setMemoryWarning(input.memoryWarning);
        monitoring.setDiskReminder(input.diskReminder);
        monitoring.setDiskWarning(input.diskWarning);
        store.save(config);
        notifications.updateSettings(validated, config.getRetention().getNotificationDays());
        audit("保存资源阈值", "资源监控", executor, startedAt, thresholdParameters(input));
        return view();
    }

    public synchronized View saveRetention(RetentionInput input) throws IOException {
        return saveRetention(input, "admin");
    }

    public synchronized View saveRetention(RetentionInput input, String executor) throws IOException {
        Instant startedAt = clock.get();
        if (input == null) throw new IllegalArgumentException("保留设置不能为空");
        range(input.executionRecordDays, "执行记录");
        range(input.notificationDays, "提醒记录");
        ToolkitConfig.Retention retention = config.getRetention();
        retention.setExecutionRecordDays(input.executionRecordDays);
        retention.setNotificationDays(input.notificationDays);
        store.save(config);
        applyNotificationSettings();
        safePruneExecutionRecords();
        Map<String, String> parameters = new LinkedHashMap<String, String>();
        parameters.put("executionRecordDays", String.valueOf(input.executionRecordDays));
        parameters.put("notificationDays", String.valueOf(input.notificationDays));
        audit("保存保留设置", "平台记录", executor, startedAt, parameters);
        return view();
    }

    public void start() {
        safePruneExecutionRecords();
        scheduler.scheduleWithFixedDelay(this::safePruneExecutionRecords, 24L, 24L, TimeUnit.HOURS);
    }

    public synchronized int pruneExecutionRecords() {
        if (records == null) return 0;
        Instant startedAt = clock.get();
        int removed = records.prune(config.getRetention().getExecutionRecordDays(), startedAt);
        if (removed > 0) {
            Map<String, String> parameters = new LinkedHashMap<String, String>();
            parameters.put("retentionDays", String.valueOf(config.getRetention().getExecutionRecordDays()));
            parameters.put("removed", String.valueOf(removed));
            audit("清理过期执行记录", "执行记录", "system", startedAt, parameters);
        }
        return removed;
    }

    private void safePruneExecutionRecords() {
        try {
            pruneExecutionRecords();
            notifications.resolve("EXECUTION_RETENTION", "执行记录保留清理已恢复");
        } catch (RuntimeException exception) {
            notifications.publishWarningOnce("EXECUTION_RETENTION", "执行记录",
                    "过期执行记录清理失败，请检查工作目录权限和磁盘状态");
        }
    }

    public void close() { scheduler.shutdownNow(); }

    private void applyNotificationSettings() {
        ToolkitConfig.Monitoring monitoring = config.getMonitoring();
        ResourceAlertThresholds thresholds = new ResourceAlertThresholds(
                new ResourceAlertThresholds.Threshold(monitoring.getCpuReminder(), monitoring.getCpuWarning()),
                new ResourceAlertThresholds.Threshold(monitoring.getMemoryReminder(), monitoring.getMemoryWarning()),
                new ResourceAlertThresholds.Threshold(monitoring.getDiskReminder(), monitoring.getDiskWarning()));
        notifications.updateSettings(thresholds, config.getRetention().getNotificationDays());
    }

    private void audit(String operation, String target, String executor, Instant startedAt,
                       Map<String, String> parameters) {
        if (records == null) return;
        Instant finishedAt = clock.get();
        records.record(new ExecutionRecordInput("PLATFORM", "平台设置", operation, target,
                executor == null ? "" : executor, "SUCCEEDED", operation + "完成", null,
                parameters, Collections.<String, String>emptyMap(), Collections.<ExecutionStep>emptyList(),
                operation + " completed", Collections.<String>emptyList(),
                Collections.<ExecutionArtifact>emptyList(), startedAt, finishedAt));
    }

    private static Map<String, String> thresholdParameters(ThresholdInput input) {
        Map<String, String> values = new LinkedHashMap<String, String>();
        values.put("cpu", input.cpuReminder + "/" + input.cpuWarning);
        values.put("memory", input.memoryReminder + "/" + input.memoryWarning);
        values.put("disk", input.diskReminder + "/" + input.diskWarning);
        return values;
    }

    private static ResourceAlertThresholds thresholds(ThresholdInput input) {
        try {
            return new ResourceAlertThresholds(
                    threshold(input.cpuReminder, input.cpuWarning, "CPU"),
                    threshold(input.memoryReminder, input.memoryWarning, "内存"),
                    threshold(input.diskReminder, input.diskWarning, "磁盘"));
        } catch (IllegalArgumentException exception) {
            throw exception;
        }
    }

    private static ResourceAlertThresholds.Threshold threshold(double reminder, double warning, String label) {
        try {
            return new ResourceAlertThresholds.Threshold(reminder, warning);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(label + "提醒阈值必须低于警告阈值，且范围为 0 至 100");
        }
    }

    private static void range(int value, String label) {
        if (value < 1 || value > 3650) throw new IllegalArgumentException(label + "保留天数应为 1 至 3650");
    }

    public static final class ThresholdInput {
        public double cpuReminder, cpuWarning, memoryReminder, memoryWarning, diskReminder, diskWarning;
    }

    public static final class RetentionInput {
        public int executionRecordDays, notificationDays;
    }

    public static final class View {
        private final ThresholdView thresholds;
        private final RetentionView retention;
        View(ThresholdView thresholds, RetentionView retention) {
            this.thresholds = thresholds; this.retention = retention;
        }
        public ThresholdView getThresholds() { return thresholds; }
        public RetentionView getRetention() { return retention; }
    }

    public static final class ThresholdView {
        private final double cpuReminder, cpuWarning, memoryReminder, memoryWarning, diskReminder, diskWarning;
        ThresholdView(ToolkitConfig.Monitoring value) {
            cpuReminder = value.getCpuReminder(); cpuWarning = value.getCpuWarning();
            memoryReminder = value.getMemoryReminder(); memoryWarning = value.getMemoryWarning();
            diskReminder = value.getDiskReminder(); diskWarning = value.getDiskWarning();
        }
        public double getCpuReminder() { return cpuReminder; }
        public double getCpuWarning() { return cpuWarning; }
        public double getMemoryReminder() { return memoryReminder; }
        public double getMemoryWarning() { return memoryWarning; }
        public double getDiskReminder() { return diskReminder; }
        public double getDiskWarning() { return diskWarning; }
    }

    public static final class RetentionView {
        private final int executionRecordDays, notificationDays;
        RetentionView(ToolkitConfig.Retention value) {
            executionRecordDays = value.getExecutionRecordDays(); notificationDays = value.getNotificationDays();
        }
        public int getExecutionRecordDays() { return executionRecordDays; }
        public int getNotificationDays() { return notificationDays; }
    }
}
