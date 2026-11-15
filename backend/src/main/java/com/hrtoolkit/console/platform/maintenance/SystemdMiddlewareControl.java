package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Runs a fixed service action using the node's locally provisioned systemd unit. */
public final class SystemdMiddlewareControl {
    private static final Pattern UNIT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.@-]{0,246}\\.service");
    private static final Duration MAX_WAIT = Duration.ofMinutes(10);

    public enum Action {
        START("start"), STOP("stop"), RESTART("restart");

        private final String verb;

        Action(String verb) { this.verb = verb; }
    }

    public enum Outcome { NOT_STARTED, COMPLETED, UNKNOWN }

    @FunctionalInterface
    interface CommandRunner {
        /** An IOException is reserved for failure to launch the client. A null exit code indicates timeout. */
        Integer run(List<String> command, Duration timeout) throws IOException, InterruptedException;
    }

    private final Path systemctl;
    private final String unit;
    private final Duration timeout;
    private final CommandRunner runner;

    public SystemdMiddlewareControl(Path systemctl, String unit, Duration timeout) {
        this(systemctl, unit, timeout, SystemdMiddlewareControl::runClient);
    }

    SystemdMiddlewareControl(Path systemctl, String unit, Duration timeout, CommandRunner runner) {
        if (systemctl == null || !systemctl.isAbsolute() || !systemctl.equals(systemctl.normalize())
                || systemctl.getFileName() == null || !"systemctl".equals(systemctl.getFileName().toString())) {
            throw new IllegalArgumentException("Expected an absolute local systemctl path");
        }
        if (unit == null || !UNIT.matcher(unit).matches() || unit.endsWith("@.service")) {
            throw new IllegalArgumentException("Expected a concrete systemd service unit");
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_WAIT) > 0) {
            throw new IllegalArgumentException("Invalid systemd command timeout");
        }
        this.systemctl = systemctl;
        this.unit = unit;
        this.timeout = timeout;
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    public Outcome execute(Action action, BooleanSupplier eligibleToStart) {
        List<String> command = Collections.unmodifiableList(Arrays.asList(systemctl.toString(),
                "--no-ask-password", Objects.requireNonNull(action, "action").verb, "--", unit));
        if (Thread.currentThread().isInterrupted() || !eligibleToStart.getAsBoolean()) return Outcome.NOT_STARTED;
        try {
            Integer exitCode = runner.run(command, timeout);
            return exitCode != null && exitCode == 0 ? Outcome.COMPLETED : Outcome.UNKNOWN;
        } catch (IOException launchFailure) {
            return Outcome.NOT_STARTED;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Outcome.UNKNOWN;
        }
    }

    boolean ownsListener(int port) {
        try {
            int pid = currentMainPid();
            return pid != 0 && LinuxProcessSockets.ownsListener(Paths.get("/proc", Integer.toString(pid)),
                    port, path -> Files.readSymbolicLink(path).toString(), () -> currentMainPid() == pid);
        } catch (IOException unavailable) {
            return false;
        }
    }

    private int currentMainPid() throws IOException {
        if (Thread.currentThread().isInterrupted()) return 0;
        java.io.File nullDevice = Paths.get("/dev/null").toFile();
        ProcessBuilder query = new ProcessBuilder(systemctl.toString(), "--no-ask-password", "show",
                "--property=MainPID", "--value", "--", unit).directory(Paths.get("/").toFile())
                .redirectInput(nullDevice).redirectError(nullDevice);
        query.environment().clear();
        Process client = query.start();
        try (InputStream output = client.getInputStream()) {
            if (!client.waitFor(2, TimeUnit.SECONDS) || client.exitValue() != 0) return 0;
            byte[] pid = new byte[32];
            int length = 0;
            int count;
            while (length < pid.length && (count = output.read(pid, length, pid.length - length)) > 0) length += count;
            return length == pid.length ? 0 : parseMainPid(new String(pid, 0, length, StandardCharsets.US_ASCII));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return 0;
        } finally {
            if (client.isAlive()) client.destroyForcibly();
        }
    }

    static int parseMainPid(String output) {
        String value = output.trim();
        if (!value.matches("[1-9][0-9]{0,9}")) return 0;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    private static Integer runClient(List<String> command, Duration timeout) throws IOException, InterruptedException {
        java.io.File nullDevice = Paths.get("/dev/null").toFile();
        ProcessBuilder builder = new ProcessBuilder(command).directory(Paths.get("/").toFile())
                .redirectInput(nullDevice).redirectOutput(nullDevice).redirectError(nullDevice);
        builder.environment().clear();
        Process client = builder.start();
        try {
            return client.waitFor(timeout.toNanos(), TimeUnit.NANOSECONDS) ? client.exitValue() : null;
        } finally {
            // The system manager owns any submitted job. Only the local client can be terminated here.
            if (client.isAlive()) client.destroyForcibly();
        }
    }
}
