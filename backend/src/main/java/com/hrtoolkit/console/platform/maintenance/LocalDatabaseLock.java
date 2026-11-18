package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Coordinates local database operations across the maintenance and backup processes. */
public final class LocalDatabaseLock {
    public enum Engine {
        DM("dm", "[A-Za-z][A-Za-z0-9_]{0,127}"),
        MYSQL("mysql", "[A-Za-z0-9_][A-Za-z0-9_-]{0,63}");

        private final String prefix;
        private final Pattern databaseName;

        Engine(String prefix, String databaseName) {
            this.prefix = prefix;
            this.databaseName = Pattern.compile(databaseName);
        }
    }
    private static final String UNIX_ATTRIBUTES = "unix:uid,gid,mode,nlink,fileKey,isDirectory,isRegularFile";
    private static final String UPGRADE_MARKER = "upgrade.pending.json";
    private static final Set<Object> ACTIVE_INODES = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private final Path root;

    public LocalDatabaseLock(Path root) {
        if (root == null || !root.isAbsolute() || root.getParent() == null || !root.equals(root.normalize())) {
            throw new IllegalArgumentException("Expected a normalized absolute database lock registry path");
        }
        this.root = root;
    }

    /** Checks the provisioned layout and the current service's access without opening the lock file. */
    public void verifyTarget(int port, String schema) throws IOException {
        verifyTarget(Engine.DM, port, schema);
    }

    public void verifyTarget(Engine engine, int port, String schema) throws IOException {
        inspect(root.resolve(targetName(engine, port, schema)));
    }

    public void verifyUpgradeTarget(int port, String schema) throws IOException {
        verifyUpgradeTarget(Engine.DM, port, schema);
    }

    public void verifyUpgradeTarget(Engine engine, int port, String schema) throws IOException {
        Target target = inspect(root.resolve(targetName(engine, port, schema)));
        if (target.upgradeAttributes == null || !Files.isWritable(target.upgrade)) {
            throw new IOException("Database upgrade state directory is unavailable");
        }
    }

    public Optional<Lease> tryAcquire(int port, String schema) throws IOException {
        return tryAcquire(Engine.DM, port, schema);
    }

    public Optional<Lease> tryAcquire(Engine engine, int port, String schema) throws IOException {
        Path directory = root.resolve(targetName(engine, port, schema));
        Target target = inspect(directory);
        Object inode = target.lockAttributes.get("fileKey");
        // Closing any descriptor for an inode can release this JVM's POSIX locks on it.
        if (!ACTIVE_INODES.add(inode)) return Optional.empty();

        boolean handedOff = false;
        try {
            FileChannel channel = FileChannel.open(target.lockFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    Target checked = inspect(directory);
                    if (!target.lockAttributes.equals(checked.lockAttributes)
                            || !target.stateAttributes.equals(checked.stateAttributes)
                            || !Objects.equals(target.upgradeAttributes, checked.upgradeAttributes)) {
                        throw new IOException("Database lock target changed during acquisition: " + directory);
                    }
                    Lease lease = new Lease(channel, lock, inode, target);
                    handedOff = true;
                    return Optional.of(lease);
                }
            } catch (IOException | RuntimeException | Error failure) {
                try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
            channel.close();
            return Optional.empty();
        } finally {
            if (!handedOff) ACTIVE_INODES.remove(inode);
        }
    }

    public static String targetName(Engine engine, int port, String schema) {
        if (engine == null || port < 1 || port > 65535 || schema == null || !engine.databaseName.matcher(schema).matches()) {
            throw new IllegalArgumentException("Invalid database lock port or schema");
        }
        // Case variants share the lock even on MySQL hosts that distinguish them.
        return engine.prefix + "-" + port + "-" + schema.toUpperCase(Locale.ROOT);
    }

    private Target inspect(Path directory) throws IOException {
        Path ancestor = root.getRoot();
        requireTrustedDirectory(ancestor);
        for (Path component : root) {
            ancestor = ancestor.resolve(component);
            requireTrustedDirectory(ancestor);
        }

        Map<String, Object> target = requireTrustedDirectory(directory);
        int targetMode = permissions(target);
        if (targetMode != 0750 && targetMode != 0755) {
            throw new IOException("Invalid database lock target directory mode: " + directory);
        }
        int group = number(target, "gid");

        Path lockFile = directory.resolve("operation.lock");
        Map<String, Object> lock = attributes(lockFile);
        if (!Boolean.TRUE.equals(lock.get("isRegularFile")) || number(lock, "uid") != 0
                || number(lock, "gid") != group || permissions(lock) != 0660 || number(lock, "nlink") != 1
                || !Files.isWritable(lockFile)) {
            throw new IOException("Invalid or inaccessible pre-provisioned database lock file: " + lockFile);
        }

        Path state = directory.resolve("state");
        Map<String, Object> stateAttributes = attributes(state);
        requireStateDirectory(state, stateAttributes, group);

        Path upgrade = directory.resolve("upgrade-state");
        Map<String, Object> upgradeAttributes = null;
        if (!Files.notExists(upgrade, LinkOption.NOFOLLOW_LINKS)) {
            upgradeAttributes = attributes(upgrade);
            requireStateDirectory(upgrade, upgradeAttributes, group);
            if (number(upgradeAttributes, "uid") == number(stateAttributes, "uid")) {
                throw new IOException("Database upgrade and backup state must have different owners: " + upgrade);
            }
        }
        return new Target(lockFile, lock, state, stateAttributes, upgrade, upgradeAttributes);
    }

    private static void requireStateDirectory(Path directory, Map<String, Object> state, int group)
            throws IOException {
        int mode = permissions(state);
        if (!Boolean.TRUE.equals(state.get("isDirectory")) || number(state, "uid") == 0
                || number(state, "gid") != group || (mode != 0750 && mode != 02750)
                || !Files.isExecutable(directory) || !Files.isReadable(directory)) {
            throw new IOException("Invalid or inaccessible database lock state directory: " + directory);
        }
    }

    private static Map<String, Object> requireTrustedDirectory(Path directory) throws IOException {
        Map<String, Object> attributes = attributes(directory);
        if (!Boolean.TRUE.equals(attributes.get("isDirectory")) || number(attributes, "uid") != 0
                || (permissions(attributes) & 0022) != 0) {
            throw new IOException("Expected a trusted root-owned database lock directory: " + directory);
        }
        return attributes;
    }

    private static Map<String, Object> attributes(Path path) throws IOException {
        try {
            Map<String, Object> attributes = Files.readAttributes(path, UNIX_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
            if (attributes.get("fileKey") == null) {
                throw new IOException("Database lock path has no stable file identity: " + path);
            }
            return attributes;
        } catch (UnsupportedOperationException | IllegalArgumentException | SecurityException unsupported) {
            throw new IOException("Cannot validate Linux database lock path: " + path, unsupported);
        }
    }

    private static int permissions(Map<String, Object> attributes) {
        return number(attributes, "mode") & 07777;
    }

    private static int number(Map<String, Object> attributes, String name) {
        return ((Number) attributes.get(name)).intValue();
    }

    private static final class Target {
        private final Path lockFile;
        private final Map<String, Object> lockAttributes;
        private final Path state;
        private final Map<String, Object> stateAttributes;
        private final Path upgrade;
        private final Map<String, Object> upgradeAttributes;

        private Target(Path lockFile, Map<String, Object> lockAttributes, Path state,
                       Map<String, Object> stateAttributes, Path upgrade, Map<String, Object> upgradeAttributes) {
            this.lockFile = lockFile;
            this.lockAttributes = lockAttributes;
            this.state = state;
            this.stateAttributes = stateAttributes;
            this.upgrade = upgrade;
            this.upgradeAttributes = upgradeAttributes;
        }
    }

    public static final class Lease implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;
        private final Object inode;
        private final Target target;
        private boolean closed;

        private Lease(FileChannel channel, FileLock lock, Object inode, Target target) {
            this.channel = channel;
            this.lock = lock;
            this.inode = inode;
            this.target = target;
        }

        public Path pendingMarker() {
            return target.state.resolve("backup.pending.json");
        }

        synchronized void archiveUpgradeMarker(UUID task, String inspectionReference) throws IOException {
            if (closed || target.upgradeAttributes == null
                    || !target.upgradeAttributes.equals(attributes(target.upgrade))) {
                throw new IOException("Database upgrade state directory is unavailable");
            }
            if (!inspectionReference.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
                throw new IOException("Invalid inspection reference");
            }
            Path marker = target.upgrade.resolve(UPGRADE_MARKER);
            Path archived = target.upgrade.resolve(task + "." + inspectionReference + ".reviewed.json");
            byte[] expected = ("{\"taskId\":\"" + task + "\"}\n").getBytes(StandardCharsets.UTF_8);
            if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
                requireMarker(archived, expected);
            } else {
                requireMarker(marker, expected);
                if (!Files.notExists(archived, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Database upgrade review archive already exists");
                }
                Files.move(marker, archived, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
            try (FileChannel directory = FileChannel.open(target.upgrade, StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS)) {
                directory.force(true);
            }
        }

        private static void requireMarker(Path file, byte[] expected) throws IOException {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != expected.length
                    || !Arrays.equals(Files.readAllBytes(file), expected)) {
                throw new IOException("Database upgrade marker does not match the task");
            }
        }

        /** Any entry at the marker path, or an indeterminate lookup, is treated as pending. */
        public synchronized boolean hasPending() {
            if (closed) return true;
            try {
                // An absent path can also mean a missing ancestor. Recheck the provisioned state directory.
                if (!Files.notExists(pendingMarker(), LinkOption.NOFOLLOW_LINKS)
                        || !target.stateAttributes.equals(attributes(target.state))) return true;
                if (target.upgradeAttributes == null) {
                    return !Files.notExists(target.upgrade, LinkOption.NOFOLLOW_LINKS);
                }
                return !Files.notExists(target.upgrade.resolve(UPGRADE_MARKER), LinkOption.NOFOLLOW_LINKS)
                        || !target.upgradeAttributes.equals(attributes(target.upgrade));
            } catch (IOException | SecurityException unavailable) {
                return true;
            }
        }

        /**
         * Runs a database upgrade while the lease is held. Work must return only after the
         * child has exited and its confirmed result is durable. An exception leaves the
         * marker for recovery, including when the work cannot determine whether a child started.
         */
        private synchronized <T> T runUpgrade(UUID taskId, BooleanSupplier eligible, UpgradeWork<T> work)
                throws IOException {
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(work, "work");
            if (target.upgradeAttributes == null || hasPending()) {
                throw new IOException("Database upgrade state is unavailable or an operation needs recovery");
            }
            requireUpgradeEligibility(eligible);
            Path marker = target.upgrade.resolve(UPGRADE_MARKER);
            ByteBuffer payload = StandardCharsets.UTF_8.encode("{\"taskId\":\"" + taskId + "\"}\n");
            try (FileChannel file = FileChannel.open(marker, new HashSet<>(Arrays.asList(
                    StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS)),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r-----")))) {
                while (payload.hasRemaining()) file.write(payload);
                file.force(true);
            }
            try (FileChannel directory = FileChannel.open(target.upgrade, StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS)) {
                directory.force(true);
                if (!eligible.getAsBoolean()) {
                    Files.delete(marker);
                    directory.force(true);
                    throw new IOException("Database upgrade eligibility expired");
                }
                T result = work.run();
                Files.delete(marker);
                directory.force(true);
                return result;
            }
        }

        /**
         * Waits for the directly launched upgrade process even if the worker is interrupted.
         * The result writer must durably record the exit and any diagnostics before returning.
         */
        <T> T runUpgradeProcess(UUID taskId, ProcessBuilder command, UpgradeResult<T> resultWriter)
                throws IOException {
            return runUpgradeProcess(taskId, command, () -> true, resultWriter);
        }

        <T> T runUpgradeProcess(UUID taskId, ProcessBuilder command, BooleanSupplier eligible,
                                UpgradeResult<T> resultWriter) throws IOException {
            return runUpgradeProcess(taskId, command, eligible, () -> { }, resultWriter);
        }

        <T> T runUpgradeProcess(UUID taskId, ProcessBuilder command, BooleanSupplier eligible,
                                Runnable launching, UpgradeResult<T> resultWriter) throws IOException {
            return runUpgradeProcess(taskId, command, eligible, launching, null, resultWriter);
        }

        <T> T runUpgradeProcess(UUID taskId, ProcessBuilder command, BooleanSupplier eligible,
                                Runnable launching, UpgradeOutput output, UpgradeResult<T> resultWriter) throws IOException {
            Objects.requireNonNull(command, "command");
            Objects.requireNonNull(resultWriter, "resultWriter");
            if (command.redirectInput() == ProcessBuilder.Redirect.PIPE
                    || (command.redirectOutput() == ProcessBuilder.Redirect.PIPE) != (output != null)
                    || (!command.redirectErrorStream() && command.redirectError() == ProcessBuilder.Redirect.PIPE)) {
                throw new IllegalArgumentException("Redirect database upgrade input and output before launching");
            }
            boolean[] interrupted = {Thread.interrupted()};
            try {
                return runUpgrade(taskId, eligible, () -> {
                    launching.run();
                    Process child = command.start();
                    IOException captureFailure = null;
                    if (output != null) {
                        try (InputStream stream = child.getInputStream()) {
                            output.read(stream);
                        } catch (IOException failure) {
                            captureFailure = failure;
                        }
                    }
                    int exit;
                    for (;;) {
                        try {
                            exit = child.waitFor();
                            break;
                        } catch (InterruptedException waitInterrupted) {
                            interrupted[0] = true;
                        }
                    }
                    T result;
                    try {
                        result = resultWriter.record(exit);
                    } catch (IOException recordFailure) {
                        if (captureFailure != null && captureFailure != recordFailure) {
                            recordFailure.addSuppressed(captureFailure);
                        }
                        throw recordFailure;
                    }
                    if (captureFailure != null) throw captureFailure;
                    return result;
                });
            } finally {
                if (interrupted[0]) Thread.currentThread().interrupt();
            }
        }

        @Override
        public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            try (FileChannel ignored = channel) {
                lock.release();
            } finally {
                ACTIVE_INODES.remove(inode);
            }
        }
    }

    @FunctionalInterface
    interface UpgradeOutput {
        void read(InputStream stream) throws IOException;
    }

    static void requireUpgradeEligibility(BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean()) throw new IOException("Database upgrade eligibility expired");
    }

    @FunctionalInterface
    private interface UpgradeWork<T> {
        T run() throws IOException;
    }

    @FunctionalInterface
    interface UpgradeResult<T> {
        T record(int exitCode) throws IOException;
    }
}
