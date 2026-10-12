package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.features.terminal.PtyTerminalProcessFactory;
import com.hrtoolkit.console.features.terminal.TerminalProcess;
import java.io.InputStream;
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
            Future<Boolean> response = reader.submit(() -> containsMarker(process, marker));
            process.input().write(("echo " + marker + "\n").getBytes(StandardCharsets.UTF_8));
            process.input().flush();
            if (!response.get(8, TimeUnit.SECONDS)) throw new IllegalArgumentException("终端未返回校验结果");
        } finally {
            process.close();
            reader.shutdownNow();
        }
    }

    private static boolean containsMarker(TerminalProcess process, String marker) throws Exception {
        byte[] buffer = new byte[1024];
        StringBuilder output = new StringBuilder();
        int read;
        InputStream input = process.output();
        while ((read = input.read(buffer)) >= 0) {
            if (read == 0) continue;
            output.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            if (output.indexOf(marker) >= 0) return true;
            if (output.length() > 8192) output.delete(0, output.length() - 4096);
        }
        return false;
    }
}
