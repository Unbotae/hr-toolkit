package com.hrtoolkit.console.features.terminal;

import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class PtyTerminalProcessFactory implements TerminalProcessFactory {
    private final Path workingDirectory;

    public PtyTerminalProcessFactory(Path workDirectory) throws Exception {
        this.workingDirectory = workDirectory.toAbsolutePath().normalize();
        Path nativeDirectory = this.workingDirectory.resolve("pty-native");
        Files.createDirectories(nativeDirectory);
        if (!Files.isWritable(nativeDirectory)) throw new IllegalArgumentException("PTY 运行目录不可写");
        System.setProperty("pty4j.tmpdir", nativeDirectory.toString());
    }

    @Override public TerminalProcess open(int columns, int rows) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String[] command = new String[] {"cmd.exe", "/Q"};
        Map<String, String> environment = new HashMap<String, String>(System.getenv());
        String directory = new File(System.getProperty("user.home", workingDirectory.toString())).getCanonicalPath();
        if (!windows) {
            LinuxLoginShellResolver.Launch launch = new LinuxLoginShellResolver().resolve(environment, workingDirectory);
            command = launch.command;
            environment = launch.environment;
            directory = launch.directory;
        }
        environment.put("TERM", "xterm-256color");
        environment.put("COLORTERM", "truecolor");
        PtyProcess process = new PtyProcessBuilder(command).setEnvironment(environment)
                .setDirectory(directory)
                .setInitialColumns(columns).setInitialRows(rows).setRedirectErrorStream(true).start();
        return new TerminalProcess() {
            @Override public InputStream output() { return process.getInputStream(); }
            @Override public OutputStream input() { return process.getOutputStream(); }
            @Override public void resize(int valueColumns, int valueRows) { process.setWinSize(new WinSize(valueColumns, valueRows)); }
            @Override public boolean isAlive() { return process.isAlive(); }
            @Override public void close() {
                process.destroy();
                try {
                    if (!process.waitFor(1, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        process.waitFor(1, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException interrupted) {
                    process.destroyForcibly();
                    Thread.currentThread().interrupt();
                } finally {
                    try { process.getInputStream().close(); } catch (Exception ignored) { }
                    try { process.getOutputStream().close(); } catch (Exception ignored) { }
                    try { process.getErrorStream().close(); } catch (Exception ignored) { }
                }
            }
        };
    }
}
