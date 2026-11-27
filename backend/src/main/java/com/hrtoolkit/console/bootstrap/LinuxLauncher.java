package com.hrtoolkit.console.bootstrap;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/** Serializes local start and stop scripts for the same instance without a separate lock utility. */
final class LinuxLauncher {
    private LinuxLauncher() { }

    static void run(String[] args) throws IOException, InterruptedException {
        if (args.length != 3 || !("start".equals(args[1]) || "stop".equals(args[1]))) {
            throw new IllegalArgumentException("启动器参数无效");
        }
        Path pid = Paths.get(args[2]).toAbsolutePath().normalize();
        Path guard = pid.resolveSibling(pid.getFileName().toString() + ".command-lock");
        Path script = Paths.get(args[0]).resolve(args[1] + ".sh");
        int status;
        try (FileChannel channel = FileChannel.open(guard, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             FileLock lock = channel.tryLock()) {
            if (lock == null) {
                System.err.println("该实例正在启动或停止，请稍后重试");
                status = 1;
            } else {
                Process operation = new ProcessBuilder("/bin/sh", script.toString()).inheritIO().start();
                Thread stopOperation = new Thread(operation::destroy, "toolkit-launcher-shutdown");
                Runtime.getRuntime().addShutdownHook(stopOperation);
                try {
                    status = operation.waitFor();
                } finally {
                    Runtime.getRuntime().removeShutdownHook(stopOperation);
                }
            }
        }
        if (status != 0) System.exit(status);
    }
}
