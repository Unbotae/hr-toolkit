package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.SystemdMiddlewareControl.Action;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Replaces one locally registered backend package under its existing systemd unit. */
public final class BackendPackagePublication {
    @FunctionalInterface
    interface RecordStopIntent {
        void persist() throws IOException;
    }

    private final Path target;
    private final Path historyDirectory;
    private final SystemdMiddlewareControl service;

    public BackendPackagePublication(Path target, Path historyDirectory, SystemdMiddlewareControl service) throws IOException {
        requireRegisteredPaths(target, historyDirectory);
        this.target = target;
        this.historyDirectory = historyDirectory;
        this.service = Objects.requireNonNull(service, "service");
    }

    Outcome publish(Path source, UUID task, BooleanSupplier eligible, RecordStopIntent recordStopIntent,
                    BooleanSupplier applicationReady) {
        boolean stopMayHaveRun = false;
        try {
            if (!eligible.getAsBoolean() || target.equals(source)
                    || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return Outcome.FAILED_SAFE;
            requireRegisteredPaths(target, historyDirectory);
            try (PackageFileReplacement replacement = PackageFileReplacement.prepare(source, target)) {
                if (!eligible.getAsBoolean()) return Outcome.FAILED_SAFE;
                retainBaseline(task);
                if (Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) return Outcome.FAILED_SAFE;
                recordStopIntent.persist();

                stopMayHaveRun = true;
                SystemdMiddlewareControl.Outcome stop = service.execute(Action.STOP, eligible);
                if (stop == SystemdMiddlewareControl.Outcome.NOT_STARTED) return Outcome.FAILED_SAFE;
                if (stop != SystemdMiddlewareControl.Outcome.COMPLETED) return Outcome.UNKNOWN;

                replacement.publish();
                forceDirectory(target.getParent());
                // Once a stop has completed, losing the admission lease must not strand the service.
                return service.execute(Action.START, () -> true) == SystemdMiddlewareControl.Outcome.COMPLETED
                        && applicationReady.getAsBoolean() ? Outcome.SUCCEEDED : Outcome.UNKNOWN;
            }
        } catch (IOException | RuntimeException failure) {
            return stopMayHaveRun ? Outcome.UNKNOWN : Outcome.FAILED_SAFE;
        }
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
