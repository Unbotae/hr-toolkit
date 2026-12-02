package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.transport.NodeEnrollmentServer;
import com.hrtoolkit.console.platform.http.ToolkitHttpServer;
import com.hrtoolkit.console.features.components.ApplicationComponentsService;
import com.hrtoolkit.console.features.components.RuntimeComponentProbe;
import com.hrtoolkit.console.features.database.backup.ScheduledBackupSpool;
import com.hrtoolkit.console.features.host.HostEnvironmentService;
import com.hrtoolkit.console.features.host.LocalHostProbe;
import com.hrtoolkit.console.features.initialization.ApplicationConfigDetector;
import com.hrtoolkit.console.features.initialization.ConfigurationDriftService;
import com.hrtoolkit.console.features.initialization.InitializationService;
import com.hrtoolkit.console.features.initialization.RuntimeInitializationDependencyVerifier;
import com.hrtoolkit.console.features.logs.LogCenterService;
import com.hrtoolkit.console.features.metrics.LinuxResourceCollector;
import com.hrtoolkit.console.features.metrics.LogUsageHistoryRepository;
import com.hrtoolkit.console.features.metrics.MetricHistoryRepository;
import com.hrtoolkit.console.features.metrics.ResourceMetricsService;
import com.hrtoolkit.console.features.notifications.JsonNotificationRepository;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.notifications.ResourceAlertThresholds;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.capability.CapabilityService;
import com.hrtoolkit.console.platform.config.RuntimeLayout;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.platform.usage.UsageJournal;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;

final class NodeProcess {
    private NodeProcess() {
    }

    static void run(RuntimeOptions options) throws Exception {
        Path identityDirectory = options.getWorkDir().resolve("machine-channel");
        if (options.getRole() == RuntimeOptions.Role.NODE_RESET) {
            NodeEnrollmentServer.resetBinding(identityDirectory);
            System.out.println("节点已解除原主控绑定，重新启动生成新登记码。");
            return;
        }
        try (ToolkitHttpServer workbench = readWorkbench(options);
             NodeEnrollmentServer node = NodeEnrollmentServer.open(
                new InetSocketAddress(options.getHost(), options.getPort()), identityDirectory, Clock.systemUTC(),
                workbench::installNodeRoutes)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                node.close();
                workbench.close();
            }, "hr-toolkit-node-shutdown"));
            System.out.println("HR 实施工具箱节点已启动 " + node.address());
            node.registrationCode().ifPresent(code -> System.out.println("首次登记码（20 分钟内有效） " + code));
            node.awaitClose();
        }
    }

    private static ToolkitHttpServer readWorkbench(RuntimeOptions options) throws Exception {
        Path work = options.getWorkDir();
        Path configuration = options.getConfigPath();
        new RuntimeLayout(configuration, work).initialize();
        ScheduledBackupSpool.cleanAtNodeStartup(work);
        YamlConfigStore store = new YamlConfigStore(configuration);
        ToolkitConfig config = store.load();
        ApplicationConfigDetector detector = new ApplicationConfigDetector(() -> config.getInitialization().getLogSourcePath());
        InitializationService initialization = new InitializationService(config, store, work, detector);
        LocalHostProbe host = new LocalHostProbe();
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(work.resolve("notifications").resolve("events.json")),
                ResourceAlertThresholds.defaults(), Instant::now);
        ConfigurationDriftService drift = new ConfigurationDriftService(config, store, detector,
                new RuntimeInitializationDependencyVerifier(work), notifications, Instant::now);
        ResourceMetricsService metrics = new ResourceMetricsService(new LinuxResourceCollector(),
                new MetricHistoryRepository(work.resolve("metrics")),
                new LogUsageHistoryRepository(work.resolve("metrics").resolve("logs")), host, config, Instant::now, notifications);
        UsageJournal usage = new UsageJournal(work.resolve("logs").resolve("usage"), config);
        CapabilityService capabilities = new CapabilityService(config, configuration, drift);
        NodeMaintenance maintenance = new NodeMaintenance(config,store,configuration,work,System::nanoTime,() -> !drift.isAffected("DATABASE"));
        ToolkitHttpServer workbench = ToolkitHttpServer.nodeReadOnly(config, host, initialization,
                capabilities, metrics, new HostEnvironmentService(),
                new ApplicationComponentsService(config, new RuntimeComponentProbe(work), Instant::now), notifications,
                new LogCenterService(config, usage, false),
                ExecutionRecordService.readSharedHistory(new JsonExecutionRecordRepository(work.resolve("records"))), drift,
                maintenance);
        workbench.setUsageJournal(usage);
        try {
            drift.checkNow();
            drift.start();
            maintenance.startLogCleanup(capabilities,notifications);
            metrics.start();
            return workbench;
        } catch (Exception failure) {
            workbench.close();
            throw failure;
        }
    }
}
