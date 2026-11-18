package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.maintenance.MaintenanceCenterRuntime;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.maintenance.PreviousPackageSnapshot;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.hrtoolkit.console.platform.transport.NodeMaintenancePoller;
import com.hrtoolkit.console.platform.transport.NodeMaintenanceResultReporter;
import com.hrtoolkit.console.platform.transport.NodeMaintenanceRunner;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Manually started, isolated maintenance role. No regular runtime enables it. */
public final class MaintenanceApplication {
    private static final class Logging {
        private static final Logger LOG = LoggerFactory.getLogger(MaintenanceApplication.class);
    }
    private static final String TARGETS = "targets-config";
    private static final String PACKAGE_RETENTION = "package-retention-config";
    private static final String WINDOW = "window-seconds";
    private static final String DRAIN = "drain-seconds";
    private static final String IDLE = "idle-seconds";

    private MaintenanceApplication() { }

    public static void main(String[] args) throws Exception {
        Path application = RuntimeBootstrap.applicationDirectory();
        if (MaintenanceInventory.runIfRequested(args, application)) return;
        Map<String, String> own = new HashMap<>();
        List<String> shared = new ArrayList<>();
        for (String argument : args) {
            int equals = argument.indexOf('=');
            String name = argument.startsWith("--") && equals > 2 ? argument.substring(2, equals) : "";
            if (TARGETS.equals(name) || PACKAGE_RETENTION.equals(name) || WINDOW.equals(name) || DRAIN.equals(name) || IDLE.equals(name)) {
                if (own.put(name, argument.substring(equals + 1)) != null) {
                    throw new IllegalArgumentException("Duplicate maintenance option: " + name);
                }
            } else {
                shared.add(argument);
            }
        }

        RuntimeOptions options = RuntimeOptions.parseMaintenance(shared.toArray(new String[0]), application);
        if (shared.stream().noneMatch(value -> value.startsWith("--work-dir=") && !value.substring(11).trim().isEmpty())) {
            throw new IllegalArgumentException("Maintenance requires an explicit private work directory");
        }
        if (shared.stream().noneMatch(value -> value.startsWith("--role="))) {
            throw new IllegalArgumentException("Maintenance requires an explicit center or node role");
        }
        boolean isNode = options.getRole() == RuntimeRole.NODE;
        InetSocketAddress browser = isNode ? null : new InetSocketAddress(options.getHost(), options.getPort());
        if (browser != null && (browser.isUnresolved() || !browser.getAddress().isLoopbackAddress())) {
            throw new IllegalArgumentException("Maintenance browser HTTP requires a loopback address");
        }
        String targetPath = own.get(TARGETS);
        if (isNode ? targetPath == null || targetPath.trim().isEmpty() : targetPath != null) {
            throw new IllegalArgumentException("Maintenance node requires --targets-config; center does not use it");
        }
        if (isNode && own.containsKey(IDLE)) throw new IllegalArgumentException("Idle timing applies to the center");
        String retentionPath = own.get(PACKAGE_RETENTION);
        if (!isNode && retentionPath != null) throw new IllegalArgumentException("Package retention startup option requires a node");
        int keepPackages = retentionPath == null ? 0 : MaintenanceNodeConfig.readPackageRetention(
                application.resolve(Paths.get(retentionPath)).toAbsolutePath().normalize());
        long duration = seconds(own, WINDOW, 14400, 14400);
        long idle = isNode ? duration : seconds(own, IDLE, Math.min(900, duration), 14400);
        long grace = seconds(own, DRAIN, 20, 60);
        try (MaintenanceNodeConfig.PackageHistoryScopes history = new MaintenanceNodeConfig.PackageHistoryScopes()) {
            MaintenanceNodeConfig nodeConfig = isNode
                    ? MaintenanceNodeConfig.load(application.resolve(Paths.get(targetPath)), history) : null;
            run(options, browser, nodeConfig, history, duration, idle, grace, keepPackages);
        }
    }

    private static void run(RuntimeOptions options, InetSocketAddress browser, MaintenanceNodeConfig nodeConfig,
                            MaintenanceNodeConfig.PackageHistoryScopes history, long duration, long idle, long grace, int keepPackages)
            throws Exception {
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(options.getWorkDir(), options.getRole())) {
            MaintenanceWindow window = new MaintenanceWindow(duration, idle, grace, System::nanoTime);
            if (nodeConfig != null) runNode(options, nodeConfig, history, window, keepPackages);
            else runCenter(options, browser, window);
        }
    }

    private static void runCenter(RuntimeOptions options, InetSocketAddress browser, MaintenanceWindow window) throws Exception {
        try (MaintenanceCenterRuntime center = MaintenanceCenterRuntime.start(options.getWorkDir(),
                browser,
                new InetSocketAddress(options.getNodeHost(), options.getNodePort()),
                options.getBasePath(), window::isOpen, window::recordAcceptedActivity)) {
            window.arm();
            Logging.LOG.info("Maintenance center active. Machine TLS SHA-256 fingerprint: {}", center.machineFingerprint());
            long nextRetirement = System.nanoTime();
            boolean retirementUnavailable = false;
            while (window.isOpen()) {
                if (System.nanoTime() - nextRetirement >= 0) {
                    try {
                        center.retireExpiredOffers();
                        retirementUnavailable = false;
                    } catch (RuntimeException failure) {
                        if (!retirementUnavailable) Logging.LOG.warn("Maintenance offer retirement unavailable");
                        retirementUnavailable = true;
                    }
                    nextRetirement = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                }
                Thread.sleep(200);
            }
            center.closeBrowser();
            while (window.remainingNanos() > 0) Thread.sleep(200);
        }
        Logging.LOG.info("Maintenance center window closed");
    }

    private static void runNode(RuntimeOptions options, MaintenanceNodeConfig config,
                                MaintenanceNodeConfig.PackageHistoryScopes history, MaintenanceWindow window, int keepPackages) throws Exception {
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(
                options.getWorkDir().resolve("maintenance-journal"), config.getScope().getNodeId())) {
            journal.settleAbandonedRuns();
            try {
                config.removeAbandonedBackendStages(journal, history);
            } catch (java.io.IOException unavailable) {
                Logging.LOG.warn("Unable to remove abandoned backend package staging");
            }
            try {
                PreviousPackageSnapshot.removeAbandoned(options.getWorkDir().toRealPath());
            } catch (java.io.IOException unavailable) {
                Logging.LOG.warn("Unable to remove abandoned package download snapshots");
            }
            runNodeSession(options, config, history, window, journal, keepPackages);
        }
        Logging.LOG.info("Maintenance node window closed");
    }

    private static void runNodeSession(RuntimeOptions options, MaintenanceNodeConfig config,
                                       MaintenanceNodeConfig.PackageHistoryScopes history,
                                       MaintenanceWindow window, NodeMaintenanceJournal journal, int keepPackages) throws Exception {
        java.nio.file.Path upgradeJobs = null;
        if (!config.getUpgradeTargets().isEmpty()) {
            upgradeJobs = options.getWorkDir().resolve("database-upgrade-jobs");
            java.util.Set<java.nio.file.attribute.PosixFilePermission> privateMode =
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
            java.nio.file.Files.createDirectories(upgradeJobs,
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(privateMode));
            if (!upgradeJobs.equals(upgradeJobs.toRealPath())
                    || !privateMode.equals(java.nio.file.Files.getPosixFilePermissions(upgradeJobs))) {
                throw new java.io.IOException("Database upgrade jobs require a canonical private directory");
            }
        }
        try (NodeRuntime node = NodeRuntime.start(options.getConfigPath(), RuntimeEdition.MAINTENANCE,
                     options.getScopeConfigPath(), options.getWorkDir(), journal.getNodeId());
             NodeMaintenanceRunner runner = new NodeMaintenanceRunner(node.connector(), journal,
                     config.getScope(), window::isOpen, config.getReaders(), config.getBackupMailboxes(),
                     config.getMiddlewareControls(), config.getFrontendTargets(),
                     MaintenancePackageStore.openPrivate(options.getWorkDir().resolve("source-packages")),
                     config.getUpgradeTargets(), upgradeJobs, config.backendPackageTargets());
             NodeSqlObservationWorker observations = new NodeSqlObservationWorker(node.connector(), config, window, journal, history,
                     options.getWorkDir().toRealPath())) {
            NodeMaintenancePoller poller = new NodeMaintenancePoller(node.connector(), RuntimeEdition.MAINTENANCE,
                    journal, config.getScope(), window::isOpen, true, !config.getFrontendTargets().isEmpty(),
                    !config.getUpgradeTargets().isEmpty(), runner.readyBackendTargets());
            NodeMaintenanceResultReporter reporter = new NodeMaintenanceResultReporter(node.connector(), journal);
            window.arm();
            observations.start();
            Logging.LOG.info("Maintenance node active");
            boolean unavailable = false;
            while (window.remainingNanos() > 0) {
                try {
                    reporter.flushOnce(window::remainingNanos);
                    if (window.isOpen() && runner.isAvailable()) {
                        Optional<MaintenanceDispatch> task = poller.pollOnce(window::remainingNanos);
                        if (task.isPresent()) runner.execute(task.get(), window::remainingNanos,
                                (dispatch, eligible) -> config.mutatePreviousPackage(journal, history, dispatch, eligible),
                                keepPackages == 0 ? null : (dispatch, result, eligible) -> {
                                    try {
                                        int removed = config.retainPreviousPackages(journal, history, dispatch,
                                                result, keepPackages, eligible);
                                        if (removed > 0) Logging.LOG.info("Package retention removed {} copies after task {}",
                                                removed, dispatch.getTaskId());
                                    } catch (java.io.IOException | java.sql.SQLException | RuntimeException failure) {
                                        Logging.LOG.warn("Previous package retention unavailable after task {}", dispatch.getTaskId());
                                    }
                                });
                    }
                    unavailable = false;
                } catch (java.io.IOException | java.sql.SQLException | RuntimeException failure) {
                    if (!unavailable) Logging.LOG.warn(
                            "Maintenance machine operation unavailable ({}); durable evidence is retained",
                            failure.getClass().getSimpleName());
                    unavailable = true;
                }
                Thread.sleep(200);
            }
        }
    }

    private static long seconds(Map<String, String> options, String name, long fallback, long max) {
        String value = options.get(name);
        if (value == null) return fallback;
        if (!value.matches("[0-9]{1,5}")) throw new IllegalArgumentException("Invalid maintenance duration: " + name);
        long seconds = Long.parseLong(value);
        if (seconds < 1 || seconds > max) throw new IllegalArgumentException("Invalid maintenance duration: " + name);
        return seconds;
    }
}
