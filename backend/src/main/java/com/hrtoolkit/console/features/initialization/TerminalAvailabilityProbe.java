package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.features.terminal.PtyTerminalProcessFactory;
import com.hrtoolkit.console.features.terminal.TerminalProcess;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;

final class TerminalAvailabilityProbe {
    static void verify(Path workDirectory) throws Exception {
        final TerminalProcess process = new PtyTerminalProcessFactory(workDirectory).open(80, 24);
        ExecutorService reader = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "initialization-pty-probe");
            thread.setDaemon(true);
            return thread;
        });
        try {
            if (!process.isAlive()) throw new IllegalArgumentException("终端进程未能启动");
            process.resize(100, 30);
            final String marker = "HR_TOOLKIT_" + UUID.randomUUID().toString().replace("-", "");
            Future<Boolean> response = reader.submit(() -> {
                BufferedReader stream = new BufferedReader(new InputStreamReader(process.output(), StandardCharsets.UTF_8));
                String line;
                while ((line = stream.readLine()) != null) {
                    if (line.trim().equals(marker)) return true;
                }
                return false;
            });
            process.input().write(("echo " + marker + "\r\n").getBytes(StandardCharsets.UTF_8));
            process.input().flush();
            if (!response.get(8, TimeUnit.SECONDS)) throw new IllegalArgumentException("终端未返回校验结果");
        } finally {
            process.close();
            reader.shutdownNow();
        }
    }
}
