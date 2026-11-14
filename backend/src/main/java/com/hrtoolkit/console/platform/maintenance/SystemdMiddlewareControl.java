package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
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
