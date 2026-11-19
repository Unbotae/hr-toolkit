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
    private final BooleanSupplier publicationIdentity;

    public SystemdMiddlewareControl(Path systemctl, String unit, Duration timeout) {
        this(systemctl, unit, timeout, SystemdMiddlewareControl::runClient);
    }

    SystemdMiddlewareControl(Path systemctl, String unit, Duration timeout, CommandRunner runner) {
        this(systemctl, unit, timeout, runner, null);
    }

    SystemdMiddlewareControl(Path systemctl, String unit, Duration timeout, CommandRunner runner,
                             BooleanSupplier publicationIdentity) {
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
        this.publicationIdentity = publicationIdentity == null ? this::verifyPublicationIdentity : publicationIdentity;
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

    boolean ownsBesListeners(Path pidFile, int adminPort, int applicationPort) {
        try {
            int pid = readBesPid(pidFile);
            if (pid == 0) return false;
            Path process = Paths.get("/proc", Integer.toString(pid));
            long uid = Integer.toUnsignedLong((Integer) Files.getAttribute(process, "unix:uid"));
            String user = queryProperty("User", 256).trim();
            String cgroup = queryProperty("ControlGroup", 4096).trim();
            long nodeUid = Integer.toUnsignedLong((Integer) Files.getAttribute(Paths.get("/proc/self"), "unix:uid"));
            if (uid == 0 || nodeUid != uid || user.isEmpty() || !(user.equals(Long.toString(uid))
                    || user.equals(Files.getOwner(process).getName())) || !cgroup.startsWith("/")
                    || !cgroup.endsWith("/" + unit)
                    || !Files.isSameFile(process.resolve("ns/net"), Paths.get("/proc/self/ns/net"))) return false;
            LinuxProcessSockets.ProcessCheck stillBound = () -> readBesPid(pidFile) == pid
                    && queryProperty("ControlGroup", 4096).trim().equals(cgroup)
                    && Files.readAllLines(process.resolve("cgroup"), StandardCharsets.US_ASCII).stream()
                        .anyMatch(line -> {
                            String[] fields = line.split(":", 3);
                            return fields.length == 3 && ("".equals(fields[1]) || "name=systemd".equals(fields[1]))
                                    && cgroup.equals(fields[2]);
                        })
                    && Files.readAllLines(process.resolve("status"), StandardCharsets.US_ASCII).stream()
                        .anyMatch(line -> hasOnlyExpectedUid(line, uid));
            return stillBound.stillMatches()
                    && LinuxProcessSockets.ownsListener(process, adminPort, path -> Files.readSymbolicLink(path).toString(), stillBound)
                    && LinuxProcessSockets.ownsListener(process, applicationPort, path -> Files.readSymbolicLink(path).toString(), stillBound);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            return false;
        }
    }

    private static int readBesPid(Path file) throws IOException {
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())) return 0;
        try (InputStream input = Files.newInputStream(file)) {
            byte[] value = new byte[32];
            int length = input.read(value);
            return length > 0 && length < value.length
                    ? parseMainPid(new String(value, 0, length, StandardCharsets.US_ASCII)) : 0;
        }
    }

    boolean canRunPublishedCodeWithoutRoot() {
        return publicationIdentity.getAsBoolean();
    }

    private boolean verifyPublicationIdentity() {
        try {
            String user = queryProperty("User", 256).trim();
            if (user.isEmpty() || "root".equals(user)) return false;
            int pid = currentMainPid();
            if (pid == 0) return false;
            Path process = Paths.get("/proc", Integer.toString(pid));
            long uid = Integer.toUnsignedLong((Integer) Files.getAttribute(process, "unix:uid"));
            if (uid == 0 || !(user.equals(Long.toString(uid)) || user.equals(Files.getOwner(process).getName()))) {
                return false;
            }
            for (String line : Files.readAllLines(process.resolve("status"), StandardCharsets.US_ASCII)) {
                if (line.startsWith("Uid:")) {
                    return hasOnlyExpectedUid(line, uid) && currentMainPid() == pid;
                }
            }
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            return false;
        }
        return false;
    }

    static boolean hasOnlyExpectedUid(String line, long uid) {
        if (uid <= 0 || !line.startsWith("Uid:")) return false;
        String expected = Long.toString(uid);
        String[] fields = line.substring(4).trim().split("\\s+");
        return fields.length == 4 && Arrays.stream(fields).allMatch(expected::equals);
    }

    private int currentMainPid() throws IOException {
        return parseMainPid(queryProperty("MainPID", 32));
    }

    private String queryProperty(String property, int sizeLimit) throws IOException {
        if (Thread.currentThread().isInterrupted()) return "";
        java.io.File nullDevice = Paths.get("/dev/null").toFile();
        ProcessBuilder query = new ProcessBuilder(systemctl.toString(), "--no-ask-password", "show",
                "--property=" + property, "--value", "--", unit).directory(Paths.get("/").toFile())
                .redirectInput(nullDevice).redirectError(nullDevice);
        query.environment().clear();
        Process client = query.start();
        try (InputStream output = client.getInputStream()) {
            if (!client.waitFor(2, TimeUnit.SECONDS) || client.exitValue() != 0) return "";
            byte[] propertyValue = new byte[sizeLimit];
            int length = 0;
            int count;
            while (length < propertyValue.length
                    && (count = output.read(propertyValue, length, propertyValue.length - length)) > 0) length += count;
            return length == propertyValue.length ? "" : new String(propertyValue, 0, length, StandardCharsets.UTF_8);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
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
