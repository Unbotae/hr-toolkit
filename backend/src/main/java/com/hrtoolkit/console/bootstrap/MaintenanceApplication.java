package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.center.CenterRuntime;
import com.hrtoolkit.console.platform.maintenance.MaintenanceCenterRuntime;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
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
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Manually started, isolated maintenance role. No regular runtime enables it. */
public final class MaintenanceApplication {
    private static final Logger LOG = LoggerFactory.getLogger(MaintenanceApplication.class);
    private static final String TARGETS = "targets-config";
    private static final String WINDOW = "window-seconds";
    private static final String DRAIN = "drain-seconds";

    private MaintenanceApplication() { }

    public static void main(String[] args) throws Exception {
        Path application = RuntimeBootstrap.applicationDirectory();
        Map<String, String> own = new HashMap<>();
        List<String> shared = new ArrayList<>();
        for (String argument : args) {
            int equals = argument.indexOf('=');
            String name = argument.startsWith("--") && equals > 2 ? argument.substring(2, equals) : "";
            if (TARGETS.equals(name) || WINDOW.equals(name) || DRAIN.equals(name)) {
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
        String targetPath = own.get(TARGETS);
        if (isNode ? targetPath == null || targetPath.trim().isEmpty() : targetPath != null) {
            throw new IllegalArgumentException("Maintenance node requires --targets-config; center does not use it");
        }
        long duration = seconds(own, WINDOW, 900, 3600);
        long grace = seconds(own, DRAIN, 20, 60);
        MaintenanceNodeConfig nodeConfig = isNode ? MaintenanceNodeConfig.load(application.resolve(Paths.get(targetPath))) : null;
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(options.getWorkDir(), options.getRole())) {
            Window window = new Window(duration, grace);
            if (isNode) runNode(options, nodeConfig, window);
            else runCenter(options, window);
        }
    }

    private static void runCenter(RuntimeOptions options, Window window) throws Exception {
        try (CenterRuntime center = MaintenanceCenterRuntime.start(options.getWorkDir(),
                new InetSocketAddress(options.getHost(), options.getPort()),
                new InetSocketAddress(options.getNodeHost(), options.getNodePort()),
                options.getBasePath(), window::isOpen)) {
            window.arm();
            LOG.info("Maintenance center active. Machine TLS SHA-256 fingerprint: {}", center.machineFingerprint());
            while (window.isOpen()) Thread.sleep(200);
            center.closeBrowser();
            while (window.isDrainingOrOpen()) Thread.sleep(200);
        }
        LOG.info("Maintenance center window closed");
    }

    private static void runNode(RuntimeOptions options, MaintenanceNodeConfig config, Window window) throws Exception {
        String nodeId = config.getScope().getNodeId();
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(
                     options.getWorkDir().resolve("maintenance-journal"), nodeId);
             NodeRuntime node = NodeRuntime.start(options.getConfigPath(), RuntimeEdition.MAINTENANCE,
                     options.getScopeConfigPath(), options.getWorkDir(), nodeId);
             NodeMaintenanceRunner runner = new NodeMaintenanceRunner(node.connector(), journal,
                     config.getScope(), window::isOpen, config.getReaders())) {
            NodeMaintenancePoller poller = new NodeMaintenancePoller(node.connector(), RuntimeEdition.MAINTENANCE,
                    journal, config.getScope(), window::isOpen);
            NodeMaintenanceResultReporter reporter = new NodeMaintenanceResultReporter(node.connector(), journal);
            window.arm();
            LOG.info("Maintenance node active");
            boolean unavailable = false;
            while (window.isDrainingOrOpen()) {
                try {
                    reporter.flushOnce(window::remainingNanos);
                    if (window.isOpen() && runner.isAvailable()) {
                        Optional<MaintenanceDispatch> task = poller.pollOnce(window::remainingNanos);
                        if (task.isPresent()) runner.execute(task.get(), window::remainingNanos);
                    }
                    unavailable = false;
                } catch (java.io.IOException | java.sql.SQLException | RuntimeException failure) {
                    if (!unavailable) LOG.warn("Maintenance machine operation unavailable; durable evidence is retained");
                    unavailable = true;
                }
                Thread.sleep(200);
            }
        }
        LOG.info("Maintenance node window closed");
    }

    private static long seconds(Map<String, String> options, String name, long fallback, long max) {
        String value = options.get(name);
        if (value == null) return fallback;
        if (!value.matches("[0-9]{1,4}")) throw new IllegalArgumentException("Invalid maintenance duration: " + name);
        long seconds = Long.parseLong(value);
        if (seconds < 1 || seconds > max) throw new IllegalArgumentException("Invalid maintenance duration: " + name);
        return seconds;
    }

    private static final class Window {
        private long start;
        private volatile boolean armed;
        private final long admissionNanos;
        private final long shutdownNanos;

        private Window(long duration, long grace) {
            admissionNanos = TimeUnit.SECONDS.toNanos(duration);
            shutdownNanos = TimeUnit.SECONDS.toNanos(duration + grace);
        }

        private void arm() { start = System.nanoTime(); armed = true; }
        private boolean isOpen() { return armed && System.nanoTime() - start < admissionNanos; }
        private long remainingNanos() { return armed ? Math.max(0, shutdownNanos - (System.nanoTime() - start)) : 0; }
        private boolean isDrainingOrOpen() { return remainingNanos() > 0; }
    }
}
