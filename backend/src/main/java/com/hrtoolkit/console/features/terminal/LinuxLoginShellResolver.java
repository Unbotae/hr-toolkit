package com.hrtoolkit.console.features.terminal;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class LinuxLoginShellResolver {
    interface SystemAccess {
        String read(String path) throws IOException;
        String accountForUid(String uid) throws IOException;
        boolean executable(String path);
        boolean directory(String path);
    }

    private final SystemAccess system;

    LinuxLoginShellResolver() { this(new LocalSystem()); }
    LinuxLoginShellResolver(SystemAccess system) { this.system = system; }

    Launch resolve(Map<String, String> inherited, Path fallbackDirectory) throws IOException {
        String uid = effectiveUid();
        String[] account = null;
        if (uid != null) {
            try { account = account(system.accountForUid(uid), uid); } catch (IOException ignored) { }
            if (account == null) {
                try { account = account(system.read("/etc/passwd"), uid); } catch (IOException ignored) { }
            }
        }
        String shell = account == null ? null : account[6];
        if (!usableShell(shell)) {
            shell = null;
            for (String candidate : new String[]{"/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh"}) {
                if (usableShell(candidate)) { shell = candidate; break; }
            }
        }
        if (shell == null) throw new IOException("未找到可执行的登录 Shell（已尝试 Bash/sh）");
        String fallback = fallbackDirectory.toAbsolutePath().normalize().toString();
        String home = account != null && absolute(account[5]) ? account[5] : fallback;
        Map<String, String> environment = new HashMap<String, String>(inherited);
        environment.put("HOME", home);
        environment.put("SHELL", shell);
        if (account == null) {
            environment.remove("USER"); environment.remove("LOGNAME");
        } else {
            environment.put("USER", account[0]); environment.put("LOGNAME", account[0]);
        }
        String name = shell.substring(shell.lastIndexOf('/') + 1);
        String[] command = "csh".equals(name) || "tcsh".equals(name)
                ? new String[]{shell, "-l"} : new String[]{shell, "-i", "-l"};
        return new Launch(command, environment, system.directory(home) ? home : fallback);
    }

    private String effectiveUid() {
        try {
            for (String line : system.read("/proc/self/status").split("\n")) {
                if (line.startsWith("Uid:")) {
                    String[] ids = line.substring(4).trim().split("\\s+");
                    return ids.length >= 2 && ids[1].matches("[0-9]+") ? ids[1] : null;
                }
            }
        } catch (IOException ignored) { }
        return null;
    }

    private static String[] account(String records, String uid) {
        if (records == null) return null;
        for (String line : records.split("\n")) {
            String[] fields = line.split(":", -1);
            if (fields.length == 7 && uid.equals(fields[2]) && !fields[0].isEmpty()
                    && !fields[0].startsWith("+") && !fields[0].startsWith("-")) return fields;
        }
        return null;
    }

    private boolean usableShell(String shell) {
        if (!absolute(shell)) return false;
        String name = shell.substring(shell.lastIndexOf('/') + 1);
        return !"nologin".equals(name) && !"false".equals(name) && !"true".equals(name) && system.executable(shell);
    }

    private static boolean absolute(String value) { return value != null && value.startsWith("/") && value.indexOf('\0') < 0; }

    private static final class LocalSystem implements SystemAccess {
        @Override public String read(String path) throws IOException {
            return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
        }
        @Override public boolean executable(String path) {
            Path file = Paths.get(path);
            return Files.isRegularFile(file) && Files.isExecutable(file);
        }
        @Override public boolean directory(String path) {
            Path directory = Paths.get(path);
            return Files.isDirectory(directory) && Files.isExecutable(directory);
        }
        @Override public String accountForUid(String uid) throws IOException {
            // NSS is optional; minimal distributions can still use their local passwd file.
            for (String getent : new String[]{"/usr/bin/getent", "/bin/getent"}) {
                if (!executable(getent)) continue;
                Process process = new ProcessBuilder(getent, "passwd", uid).redirectErrorStream(true).start();
                try {
                    if (!process.waitFor(2, TimeUnit.SECONDS)) return null;
                    if (process.exitValue() != 0) return null;
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    InputStream input = process.getInputStream();
                    byte[] buffer = new byte[1024];
                    int count;
                    while ((count = input.read(buffer)) >= 0) {
                        if (output.size() + count > 16_384) return null;
                        output.write(buffer, 0, count);
                    }
                    return new String(output.toByteArray(), StandardCharsets.UTF_8);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("读取当前用户账户信息被中断", interrupted);
                } finally {
                    process.destroyForcibly();
                    process.getInputStream().close();
                    process.getOutputStream().close();
                    process.getErrorStream().close();
                }
            }
            return null;
        }
    }

    static final class Launch {
        final String[] command;
        final Map<String, String> environment;
        final String directory;
        Launch(String[] command, Map<String, String> environment, String directory) {
            this.command = command; this.environment = environment; this.directory = directory;
        }
    }
}
