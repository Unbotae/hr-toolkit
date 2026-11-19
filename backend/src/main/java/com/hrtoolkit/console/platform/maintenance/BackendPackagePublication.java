package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.SystemdMiddlewareControl.Action;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;

/** Replaces one locally registered backend package under its existing systemd unit. */
public final class BackendPackagePublication {
    @FunctionalInterface
    interface RecordStopIntent {
        void persist() throws IOException;
    }

    private final Path target;
    private final Path warExpansion;
    private final Path historyDirectory;
    private final SystemdMiddlewareControl service;
    private final int startupPort;
    private final long startupNanos;
    private final RedisLogicalDatabase redis;
    private final BesWarDeployment bes;

    public BackendPackagePublication(Path target, Path historyDirectory, SystemdMiddlewareControl service) throws IOException {
        this(target, historyDirectory, service, 0, Duration.ZERO);
    }

    public BackendPackagePublication(Path target, Path historyDirectory, SystemdMiddlewareControl service,
                                     int startupPort, Duration startupTimeout) throws IOException {
        this(target, historyDirectory, service, startupPort, startupTimeout, null);
    }

    public BackendPackagePublication(Path target, Path historyDirectory, SystemdMiddlewareControl service,
                                     int startupPort, Duration startupTimeout, RedisLogicalDatabase redis) throws IOException {
        this(target, historyDirectory, service, startupPort, startupTimeout, redis, null);
    }

    public BackendPackagePublication(Path target, Path historyDirectory, SystemdMiddlewareControl service,
                                     int startupPort, Duration startupTimeout, RedisLogicalDatabase redis,
                                     BesWarDeployment bes) throws IOException {
        requireRegisteredPaths(target, historyDirectory);
        if (startupPort < 0 || startupPort > 65535 || startupTimeout.isNegative()
                || startupTimeout.compareTo(Duration.ofHours(1)) > 0
                || (startupPort == 0) != startupTimeout.isZero()) {
            throw new IllegalArgumentException("Invalid backend startup probe");
        }
        this.target = target;
        if (bes != null && (startupPort == 0 || !bes.usesArchive(target) || !bes.allowsHistory(historyDirectory))) {
            throw new IOException("Invalid archive, history or startup binding for BES");
        }
        this.bes = bes;
        this.warExpansion = bes == null ? expandedWarDirectory(target) : null;
        if (redis != null && warExpansion == null && bes == null) throw new IllegalArgumentException("Redis cleanup requires a WAR target");
        this.redis = redis;
        if (warExpansion != null && historyDirectory.startsWith(warExpansion)) {
            throw new IOException("Package history must be outside the expanded WAR directory");
        }
        this.historyDirectory = historyDirectory;
        this.service = Objects.requireNonNull(service, "service");
        this.startupPort = startupPort;
        this.startupNanos = startupTimeout.toNanos();
    }

    public boolean hasStartupProbe() { return startupPort != 0; }

    /** Locate the original file for a task whose successful replacement was established by the journal. */
    public Optional<Path> previousPackage(UUID task) throws IOException {
        Path history = historyDirectory.resolve(task.toString());
        Path previous = history.resolve("previous");
        if (!Files.isDirectory(history, LinkOption.NOFOLLOW_LINKS) || !history.equals(history.toRealPath())
                || !Files.isRegularFile(previous, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        return Optional.of(previous);
    }

    /** The caller must verify successful publication ownership before invoking this local operation. */
    public boolean deletePreviousPackage(UUID task, BooleanSupplier eligible) throws IOException {
        Optional<Path> selected = previousPackage(task);
        if (!selected.isPresent() || !eligible.getAsBoolean()) return false;
        Path previous = selected.get();
        boolean removed = Files.deleteIfExists(previous);
        if (removed) forceDirectory(previous.getParent());
        return removed;
    }

    public MaintenanceResult execute(MaintenanceDispatch dispatch, Path source, NodeMaintenanceJournal journal,
                                     BooleanSupplier eligible) {
        return execute(dispatch, source, journal, () -> hasStartupProbe() && eligible.getAsBoolean(),
                () -> awaitStartup(dispatch.getOperation()));
    }

    MaintenanceResult execute(MaintenanceDispatch dispatch, Path source, NodeMaintenanceJournal journal,
                              BooleanSupplier eligible, BooleanSupplier applicationReady) {
        if (!dispatch.getOperation().isBackendPublication()) throw new IllegalArgumentException("Invalid publication operation");
        boolean cleanup = dispatch.getOperation() == Operation.WAR_PUBLISH && dispatch.getUpdate().path("clearRedis").asBoolean();
        Outcome outcome = cleanup && redis == null ? Outcome.FAILED_SAFE
                : publish(source, UUID.fromString(dispatch.getTaskId()), eligible, () -> {
                    try {
                        if (!journal.recordBackendStopIntent(dispatch)) {
                            throw new IOException("No matching authorized publication");
                        }
                    } catch (SQLException unavailable) {
                        throw new IOException("Cannot record backend publication stop intent", unavailable);
                    }
                }, applicationReady, cleanup);
        ObjectNode previous = null;
        if (outcome == Outcome.SUCCEEDED) {
            try {
                Optional<Path> retained = previousPackage(UUID.fromString(dispatch.getTaskId()));
                previous = JsonNodeFactory.instance.objectNode()
                        .put("retained", retained.isPresent());
                if (retained.isPresent()) {
                    BasicFileAttributes attributes = Files.readAttributes(retained.get(), BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    previous = attributes.isRegularFile() ? previous.put("sizeBytes", attributes.size()) : null;
                }
            } catch (IOException unavailable) {
                previous = null;
            }
        }
        return MaintenanceResult.publication(dispatch.getTaskId(), dispatch.getDispatchId(),
                dispatch.getOperation(), outcome, previous, null);
    }

    private boolean awaitStartup(Operation operation) {
        long started = System.nanoTime();
        do {
            boolean ready = bes != null ? besReady()
                    : service.ownsListener(startupPort) && (operation != Operation.WAR_PUBLISH
                    || (BackendApplicationProbe.tomcatReady(startupPort) && service.ownsListener(startupPort)));
            if (ready) return true;
            long left = startupNanos - (System.nanoTime() - started);
            if (left <= 0) return false;
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(left, TimeUnit.SECONDS.toNanos(1)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        } while (System.nanoTime() - started < startupNanos);
        return false;
    }
    private boolean besReady() {
        try {
            return bes.verified() && BackendApplicationProbe.tomcatReady(startupPort) && bes.verified();
        } catch (IOException unavailable) {
            return false;
        }
    }

    /** Restore a retained package using the same service control and startup check as publication. */
    public Outcome rollback(UUID previousTask, UUID task, Operation publication, BooleanSupplier eligible,
                            Runnable enteringStop) {
        if (!publication.isBackendPublication() || !hasStartupProbe()) return Outcome.FAILED_SAFE;
        return rollback(previousTask, task, eligible, enteringStop::run, () -> awaitStartup(publication));
    }

    Outcome rollback(UUID previousTask, UUID task, BooleanSupplier eligible, RecordStopIntent recordStopIntent,
                     BooleanSupplier applicationReady) {
        if (previousTask.equals(task) || !eligible.getAsBoolean()) return Outcome.FAILED_SAFE;
        Optional<Path> selected;
        try {
            selected = previousPackage(previousTask);
        } catch (IOException unavailable) {
            return Outcome.FAILED_SAFE;
        }
        return selected.isPresent()
                ? publish(selected.get(), task, eligible, recordStopIntent, applicationReady)
                : Outcome.FAILED_SAFE;
    }

    Outcome publish(Path source, UUID task, BooleanSupplier eligible, RecordStopIntent recordStopIntent,
                    BooleanSupplier applicationReady) {
        return publish(source, task, eligible, recordStopIntent, applicationReady, false);
    }

    private Outcome publish(Path source, UUID task, BooleanSupplier eligible, RecordStopIntent recordStopIntent,
                            BooleanSupplier applicationReady, boolean cleanup) {
        if (bes != null) return publishBes(source, task, eligible, recordStopIntent, applicationReady, cleanup);
        boolean stopMayHaveRun = false;
        try {
            if (!eligible.getAsBoolean() || target.equals(source)
                    || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return Outcome.FAILED_SAFE;
            if (!service.canRunPublishedCodeWithoutRoot() || !eligible.getAsBoolean()) return Outcome.FAILED_SAFE;
            requireRegisteredPaths(target, historyDirectory);
            requireWarExpansionDirectory();
            try (PackageFileReplacement replacement = PackageFileReplacement.prepare(source, target, task)) {
                if (!eligible.getAsBoolean()) return Outcome.FAILED_SAFE;
                retainBaseline(task);
                if (Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) return Outcome.FAILED_SAFE;
                if (!service.canRunPublishedCodeWithoutRoot() || !eligible.getAsBoolean()) return Outcome.FAILED_SAFE;
                recordStopIntent.persist();

                stopMayHaveRun = true;
                SystemdMiddlewareControl.Outcome stop = service.execute(Action.STOP, eligible);
                if (stop == SystemdMiddlewareControl.Outcome.NOT_STARTED) return Outcome.FAILED_SAFE;
                if (stop != SystemdMiddlewareControl.Outcome.COMPLETED) return Outcome.UNKNOWN;

                try {
                    if (warExpansion != null) {
                        requireWarExpansionDirectory();
                        FrontendPackageStaging.removeTree(warExpansion);
                    }
                    replacement.publish();
                    forceDirectory(target.getParent());
                    if (cleanup) redis.flush();
                } catch (IOException | RuntimeException publicationFailure) {
                    // Stop was confirmed. Attempt to bring the unit back with the files now on disk.
                    service.execute(Action.START, () -> true);
                    return Outcome.UNKNOWN;
                }
                // Once a stop has completed, losing the admission lease must not strand the service.
                return service.execute(Action.START, () -> true) == SystemdMiddlewareControl.Outcome.COMPLETED
                        && applicationReady.getAsBoolean() ? Outcome.SUCCEEDED : Outcome.UNKNOWN;
            }
        } catch (IOException | RuntimeException failure) {
            return stopMayHaveRun ? Outcome.UNKNOWN : Outcome.FAILED_SAFE;
        }
    }

    private Outcome publishBes(Path source, UUID task, BooleanSupplier eligible, RecordStopIntent recordIntent,
                               BooleanSupplier applicationReady, boolean cleanup) {
        Path staged = historyDirectory.resolve(task.toString()).resolve("incoming.war");
        boolean attempted = false;
        boolean confirmed = false;
        boolean stagedHere = false;
        try {
            if (!eligible.getAsBoolean() || target.equals(source)
                    || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !bes.verified()) return Outcome.FAILED_SAFE;
            requireRegisteredPaths(target, historyDirectory);
            retainBaseline(task);
            try (PackageFileReplacement candidate = PackageFileReplacement.prepare(source, staged, task)) {
                candidate.publish();
                stagedHere = true;
            }
            if (!bes.verified() || !bes.archiveMatches(staged.resolveSibling("previous"))
                    || Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) return Outcome.FAILED_SAFE;
            recordIntent.persist();
            attempted = true;
            if (!bes.redeploy(staged) || !applicationReady.getAsBoolean() || !bes.archiveMatches(staged)) {
                return Outcome.UNKNOWN;
            }
            if (cleanup) redis.flush();
            confirmed = true;
            return Outcome.SUCCEEDED;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return attempted ? Outcome.UNKNOWN : Outcome.FAILED_SAFE;
        } catch (IOException | RuntimeException failure) {
            return attempted ? Outcome.UNKNOWN : Outcome.FAILED_SAFE;
        } finally {
            if (stagedHere && (confirmed || !attempted)) {
                try {
                    Files.deleteIfExists(staged);
                } catch (IOException ignored) { /* the task directory remains private */ }
            }
        }
    }

    private static Path expandedWarDirectory(Path target) throws IOException {
        String name = target.getFileName().toString();
        if (!name.endsWith(".war")) return null;
        String context = name.substring(0, name.length() - 4);
        if (context.isEmpty() || ".".equals(context) || "..".equals(context)) {
            throw new IOException("Invalid WAR context directory");
        }
        return target.resolveSibling(context);
    }

    private void requireWarExpansionDirectory() throws IOException {
        if (warExpansion == null) return;
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(warExpansion, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException noExpansion) {
            return;
        }
        if (!attributes.isDirectory() || !warExpansion.equals(warExpansion.toRealPath())) {
            throw new IOException("WAR expansion is not the registered application's directory");
        }
    }

    /** Called before starting the node runner, under its exclusive work-directory lock. */
    public void removeAbandonedStages(NodeMaintenanceJournal journal, MaintenanceTargets.ExecutionTarget binding,
                                      long revision, LongFunction<String> expectedScope) throws IOException, SQLException {
        requireRegisteredPaths(target, historyDirectory);
        Path directory = target.getParent();
        String prefix = PackageFileReplacement.STAGE_PREFIX;
        String suffix = PackageFileReplacement.STAGE_SUFFIX;
        boolean removed = false;
        try (DirectoryStream<Path> stages = Files.newDirectoryStream(directory, prefix + "*" + suffix)) {
            for (Path path : stages) {
                String name = path.getFileName().toString();
                String id = name.substring(prefix.length(), name.length() - suffix.length());
                if (id.length() != 36 || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                UUID task;
                try { task = UUID.fromString(id); }
                catch (IllegalArgumentException unexpected) { continue; }
                if (task.toString().equals(id) && journal.hasAbandonedBackendStage(binding, revision, expectedScope, task)) {
                    removed |= Files.deleteIfExists(path);
                }
            }
        }
        if (removed) forceDirectory(directory);
    }

    private void retainBaseline(UUID task) throws IOException {
        Path history = historyDirectory.resolve(task.toString());
        if (hasPosix(historyDirectory)) {
            Files.createDirectory(history, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectory(history);
        }
        try (PackageFileReplacement previous = PackageFileReplacement.prepare(target, history.resolve("previous"))) {
            previous.publish();
        }
        forceDirectory(history);
        forceDirectory(historyDirectory);
    }

    private static void requireRegisteredPaths(Path target, Path historyDirectory) throws IOException {
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || !target.equals(target.toRealPath())
                || !Files.isDirectory(historyDirectory, LinkOption.NOFOLLOW_LINKS)
                || !historyDirectory.equals(historyDirectory.toRealPath())) {
            throw new IOException("Backend publication requires a registered regular file and a canonical history directory");
        }
    }

    private static boolean hasPosix(Path directory) {
        return directory.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    private static void forceDirectory(Path directory) throws IOException {
        if (hasPosix(directory)) {
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            }
        }
    }
}
