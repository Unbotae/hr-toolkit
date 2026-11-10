package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.center.CenterRuntime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

final class RuntimeBootstrap {
    private static final class Logging {
        private static final Logger LOG = LoggerFactory.getLogger(RuntimeBootstrap.class);
    }

    private RuntimeBootstrap() {
    }

    static void run(RuntimeOptions options) throws Exception {
        try (RuntimeInstanceLock lock = RuntimeInstanceLock.acquire(options.getWorkDir())) {
            switch (options.getRole()) {
                case NODE:
                    runNode(options);
                    break;
                case CENTER:
                    runCenter(options);
                    break;
                default:
                    throw new IllegalArgumentException("runtime role must be center or node");
            }
        }
    }

    private static void runNode(RuntimeOptions options) throws Exception {
        try (NodeRuntime node = NodeRuntime.start(options.getConfigPath(), options.getEdition(),
                options.getScopeConfigPath(), options.getWorkDir())) {
            Runtime.getRuntime().addShutdownHook(new Thread(node::close, "hr-toolkit-node-shutdown"));
            Logging.LOG.info("Node control channel started; execution remains gated by authenticated center lease");
            node.awaitClose();
        }
    }

    private static void runCenter(RuntimeOptions options) throws Exception {
        try (CenterRuntime center = CenterRuntime.start(options.getWorkDir(),
                new InetSocketAddress(options.getHost(), options.getPort()),
                new InetSocketAddress(options.getNodeHost(), options.getNodePort()),
                options.getBasePath(), options.getEdition())) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    center.close();
                } catch (Exception failure) {
                    Logging.LOG.warn("Center shutdown did not fully complete");
                }
            }, "hr-toolkit-center-shutdown"));
            Logging.LOG.info("Center browser listener started at http://{}:{}{}", options.getHost(), center.browserPort(),
                    options.getBasePath());
            Logging.LOG.info("Machine channel TLS SHA-256 fingerprint: {}", center.machineFingerprint());
            Logging.LOG.info("Initial administrator credentials, if not yet changed: {}",
                    options.getWorkDir().resolve("bootstrap-admin.txt"));
            center.awaitClose();
        }
    }

    static Path applicationDirectory() {
        try {
            URI location = RuntimeBootstrap.class.getProtectionDomain().getCodeSource().getLocation().toURI();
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
