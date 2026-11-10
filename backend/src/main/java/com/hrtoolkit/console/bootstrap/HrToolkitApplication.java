package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.components.ApplicationComponentsService;
import com.hrtoolkit.console.features.components.RuntimeComponentProbe;
import com.hrtoolkit.console.features.database.upgrade.DatabaseUpgradeService;
import com.hrtoolkit.console.features.database.upgrade.EmbeddedUpdTabRuntime;
import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalService;
import com.hrtoolkit.console.features.database.terminal.EmbeddedDatabaseTerminalRuntime;
import com.hrtoolkit.console.features.database.terminal.DatabaseExcelExporter;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.features.database.backup.JschDmBackupRuntime;
import com.hrtoolkit.console.features.files.FileTransferService;
import com.hrtoolkit.console.features.host.LocalHostProbe;
import com.hrtoolkit.console.features.host.HostEnvironmentService;
import com.hrtoolkit.console.features.initialization.ApplicationConfigDetector;
import com.hrtoolkit.console.features.initialization.InitializationService;
import com.hrtoolkit.console.features.initialization.ConfigurationDriftService;
import com.hrtoolkit.console.features.initialization.RuntimeInitializationDependencyVerifier;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.features.metrics.LinuxResourceCollector;
import com.hrtoolkit.console.features.metrics.LogUsageHistoryRepository;
import com.hrtoolkit.console.features.metrics.MetricHistoryRepository;
import com.hrtoolkit.console.features.metrics.ResourceMetricsService;
import com.hrtoolkit.console.features.middleware.LinuxMiddlewareRuntime;
import com.hrtoolkit.console.features.middleware.MiddlewareControlService;
import com.hrtoolkit.console.features.logs.LogCenterService;
import com.hrtoolkit.console.features.logs.LogCleanupService;
import com.hrtoolkit.console.features.notifications.JsonNotificationRepository;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.notifications.ResourceAlertThresholds;
import com.hrtoolkit.console.features.packages.LinuxInterfacePackageRuntime;
import com.hrtoolkit.console.features.packages.PackageUpgradeService;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.features.terminal.PtyTerminalProcessFactory;
import com.hrtoolkit.console.features.terminal.TerminalService;
import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.SecondaryPasswordRecoveryService;
import com.hrtoolkit.console.platform.auth.LoginPasswordRecoveryService;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.capability.CapabilityService;
import com.hrtoolkit.console.platform.config.RuntimeLayout;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.platform.settings.PlatformSettingsService;
import com.hrtoolkit.console.platform.http.ToolkitHttpServer;
import com.hrtoolkit.console.platform.usage.UsageJournal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;

public final class HrToolkitApplication {
    private static final Logger LOG = LoggerFactory.getLogger(HrToolkitApplication.class);

    private HrToolkitApplication() {
    }

    public static void main(String[] args) throws Exception {
        RuntimeOptions options = RuntimeOptions.parse(args, applicationDirectory());
        RuntimeInstanceLock instanceLock = RuntimeInstanceLock.acquire(options.getWorkDir());
        try {
        if (options.getRole() == RuntimeRole.NODE) {
            try (NodeRuntime node = NodeRuntime.start(options.getConfigPath(), options.getEdition(), options.getScopeConfigPath(), options.getWorkDir())) {
                Runtime.getRuntime().addShutdownHook(new Thread(node::close, "hr-toolkit-node-shutdown"));
                LOG.info("Node control channel started; execution remains gated by authenticated center lease");
                node.awaitClose();
            }
            return;
        }
        if (options.getRole() == RuntimeRole.CENTER) {
            try (com.hrtoolkit.console.platform.center.CenterRuntime center =
                         com.hrtoolkit.console.platform.center.CenterRuntime.start(options.getWorkDir(),
                                 new java.net.InetSocketAddress(options.getHost(), options.getPort()),
                                 new java.net.InetSocketAddress(options.getNodeHost(), options.getNodePort()), options.getBasePath(),options.getEdition())) {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try { center.close(); }
                    catch (Exception failure) { LOG.warn("Center shutdown did not fully complete"); }
                }, "hr-toolkit-center-shutdown"));
                LOG.info("Center browser listener started at http://{}:{}{}", options.getHost(), center.browserPort(), options.getBasePath());
                LOG.info("Machine channel TLS SHA-256 fingerprint: {}", center.machineFingerprint());
                LOG.info("Initial administrator credentials, if not yet changed: {}", options.getWorkDir().resolve("bootstrap-admin.txt"));
                center.awaitClose();
            }
            return;
        }
        RuntimeLayout layout = new RuntimeLayout(options.getConfigPath(), options.getWorkDir());
        layout.initialize();

        YamlConfigStore configStore = new YamlConfigStore(options.getConfigPath());
        ToolkitConfig config = configStore.load();
        SessionService sessions = new SessionService(
                config.getLogin().getUsername(),
                config.getLogin().getPassword(),
                Duration.ofMinutes(Math.max(1, config.getSessionIdleMinutes())),
                java.time.Instant::now
        );
        InitializationService initialization = new InitializationService(
                config, configStore, options.getWorkDir(), new ApplicationConfigDetector(() -> config.getInitialization().getLogSourcePath()));
        SecondaryUnlockService unlocks = new SecondaryUnlockService(
                config.getInitialization().getSecurity(), new SecretHasher(), java.time.Instant::now);
        SecondaryPasswordRecoveryService recovery = new SecondaryPasswordRecoveryService(
                config, configStore, new SecretHasher(), unlocks, java.time.Instant::now);
        LocalHostProbe hostProbe = new LocalHostProbe();
        HostEnvironmentService hostEnvironment = new HostEnvironmentService();
        ApplicationComponentsService components = new ApplicationComponentsService(
                config, new RuntimeComponentProbe(options.getWorkDir()), java.time.Instant::now);
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(options.getWorkDir().resolve("notifications").resolve("events.json")),
                ResourceAlertThresholds.defaults(), java.time.Instant::now);
        UsageJournal usageJournal = new UsageJournal(Paths.get(System.getProperty("HR_TOOLKIT_LOG_DIR",
                options.getConfigPath().toAbsolutePath().getParent().resolve("logs").toString())).resolve("usage"), config);
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(options.getWorkDir().resolve("records")), usageJournal);
        PlatformSettingsService platformSettings = new PlatformSettingsService(
                config, configStore, notifications, records, java.time.Instant::now);
        ConfigurationDriftService configurationDrift = new ConfigurationDriftService(
                config, configStore, new ApplicationConfigDetector(() -> config.getInitialization().getLogSourcePath()),
                new RuntimeInitializationDependencyVerifier(options.getWorkDir()), notifications, java.time.Instant::now);
        configurationDrift.checkNow();
        CapabilityService capabilities = new CapabilityService(config, options.getConfigPath(), configurationDrift);
        ResourceMetricsService metrics = new ResourceMetricsService(
                new LinuxResourceCollector(), new MetricHistoryRepository(options.getWorkDir().resolve("metrics")),
                new LogUsageHistoryRepository(options.getWorkDir().resolve("metrics").resolve("logs")),
                hostProbe, config, java.time.Instant::now, notifications);
        LogCenterService logs = new LogCenterService(config, usageJournal);
        LogCleanupService logCleanup = new LogCleanupService(
                config, configStore, options.getWorkDir(), java.time.Instant::now, notifications, records,
                scope -> capabilities.decision("tomcat".equals(scope)
                        ? com.hrtoolkit.console.platform.capability.CapabilityKey.LOGS_CLEANUP_TOMCAT
                        : com.hrtoolkit.console.platform.capability.CapabilityKey.LOGS_CLEANUP_APP).isAvailable());
        LinuxMiddlewareRuntime middlewareRuntime = new LinuxMiddlewareRuntime(options.getWorkDir());
        MiddlewareControlService middleware = new MiddlewareControlService(
                config, middlewareRuntime, records, options.getWorkDir().resolve("middleware"),
                java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "hr-toolkit-middleware");
                    thread.setDaemon(true);
                    return thread;
                }), java.time.Instant::now);
        FileTransferService files = new FileTransferService(records, java.time.Instant::now, options.getWorkDir());
        TerminalService terminal = new TerminalService(new PtyTerminalProcessFactory(options.getWorkDir()), records,
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "hr-toolkit-terminal-idle");
                    thread.setDaemon(true);
                    return thread;
                }), java.time.Instant::now, java.util.concurrent.TimeUnit.MINUTES.toMillis(10L));
        DatabaseUpgradeService databaseUpgrade = new DatabaseUpgradeService(config, options.getWorkDir(),
                new EmbeddedUpdTabRuntime(options.getWorkDir()), records,
                java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "hr-toolkit-database-upgrade");
                    thread.setDaemon(true); return thread;
                }), java.time.Instant::now);
        EmbeddedDatabaseTerminalRuntime databaseRuntime = new EmbeddedDatabaseTerminalRuntime(options.getWorkDir());
        DatabaseTerminalService databaseTerminal = new DatabaseTerminalService(config,
                databaseRuntime, records, java.time.Instant::now,
                new DatabaseExcelExporter(options.getWorkDir().resolve("database-terminal").resolve("exports")),
                options.getWorkDir().resolve("database-terminal"));
        DatabaseBackupService databaseBackup = new DatabaseBackupService(config, configStore, options.getWorkDir(),
                new JschDmBackupRuntime(), records, notifications,
                java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "hr-toolkit-database-backup");
                    thread.setDaemon(true); return thread;
                }), java.time.Instant::now, databaseRuntime);
        PackageUpgradeService packageUpgrade = new PackageUpgradeService(config, configStore, options.getWorkDir(),
                middlewareRuntime, new LinuxInterfacePackageRuntime(), records,
                java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "hr-toolkit-package-upgrade");
                    thread.setDaemon(true); return thread;
                }), java.time.Instant::now);
        metrics.start();
        logCleanup.start();
        platformSettings.start();
        configurationDrift.start();
        final ToolkitHttpServer server = new ToolkitHttpServer(
                options.getHost(), options.getPort(), options.getBasePath(), config, sessions, unlocks, recovery,
                hostProbe, initialization, capabilities, metrics, hostEnvironment, components, notifications,
                logs, logCleanup, records, middleware, files, terminal, databaseUpgrade, databaseTerminal,
                databaseBackup, packageUpgrade, platformSettings, configurationDrift);
        server.setUsageJournal(usageJournal);
        server.setSqlDebug(new com.hrtoolkit.console.features.database.debug.SqlDebugService(config, databaseRuntime));
        server.setDatabaseRelations(new com.hrtoolkit.console.features.database.relations.DatabaseRelationsService(config, databaseRuntime));
        server.setLoginPasswordRecovery(new LoginPasswordRecoveryService(
                config, configStore, new SecretHasher(), sessions, unlocks, java.time.Instant::now));
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "hr-toolkit-shutdown"));
        int boundPort = server.start();
        LOG.info("HR Toolkit Console started at http://{}:{}{}", options.getHost(), boundPort,
                options.getBasePath().isEmpty() ? "/" : options.getBasePath() + "/");
        server.awaitClose();
        } finally {
            instanceLock.close();
        }
    }

    private static Path applicationDirectory() {
        try {
            URI location = HrToolkitApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            Path path = Paths.get(location).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path.getParent();
            }
        } catch (Exception ignored) {
            // Fall back to the working directory for IDE and unusual class loaders.
        }
        return Paths.get(".").toAbsolutePath().normalize();
    }
}
