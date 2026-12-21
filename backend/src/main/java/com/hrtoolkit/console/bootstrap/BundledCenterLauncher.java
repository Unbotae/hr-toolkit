package com.hrtoolkit.console.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Uses the same PID checks and role scripts as a source installation. */
final class BundledCenterLauncher {
    private static final String[] SCRIPTS = {"center.sh", "process-identity.sh", "start.sh", "stop.sh"};

    private BundledCenterLauncher() { }

    static int run(Path base, String action) throws IOException, InterruptedException {
        if (!"center".equals(ReleaseRole.read())) throw new IOException("请使用主控发行包");
        if (!"start".equals(action) && !"stop".equals(action) && !"config".equals(action)) {
            System.err.println("用法：sh center.sh [start|stop|config]");
            return 2;
        }
        if (!"stop".equals(action)) {
            Path config = base.resolve("center.conf");
            try (InputStream in = resource("center.conf")) { configure(config, in); }
            if ("config".equals(action)) {
                System.out.println("主控配置文件 " + config + "（保留已有配置）");
                return 0;
            }
        }
        Path folder = Files.createTempDirectory(base, ".center-launch-");
        try {
            for (String script : SCRIPTS) {
                try (InputStream in = resource("deploy/" + script)) { Files.copy(in, folder.resolve(script)); }
            }
            Process operation = new ProcessBuilder("/bin/sh", folder.resolve("center.sh").toString(), action).inheritIO().start();
            Thread stop = new Thread(operation::destroy, "center-script-shutdown");
            Runtime.getRuntime().addShutdownHook(stop);
            try { return operation.waitFor(); }
            finally { Runtime.getRuntime().removeShutdownHook(stop); }
        } finally {
            for (String script : SCRIPTS) Files.deleteIfExists(folder.resolve(script));
            Files.deleteIfExists(folder);
        }
    }

    static void configure(Path file, InputStream defaults) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            Path staging = Files.createTempFile(file.getParent(), ".center-config-", ".tmp");
            try {
                Files.copy(defaults, staging, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                try { Files.move(staging, file); }
                catch (FileAlreadyExistsException ignored) { /* Another first run completed. */ }
            } finally { Files.deleteIfExists(staging); }
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(file))
            throw new IOException("请确认 center.conf 是可读取的普通文件");
    }

    private static InputStream resource(String file) throws IOException {
        InputStream input = BundledCenterLauncher.class.getResourceAsStream("/META-INF/hr-toolkit/" + file);
        if (input == null) throw new IOException("主控发行包缺少 " + file);
        return input;
    }
}
