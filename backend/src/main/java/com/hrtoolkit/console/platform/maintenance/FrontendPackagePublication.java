package com.hrtoolkit.console.platform.maintenance;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Atomically exchanges one existing front-end directory with a staged replacement. */
public final class FrontendPackagePublication {
    private static final int AT_FDCWD = -100;
    private static final int RENAME_EXCHANGE = 2;
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

    enum SwitchState { APPLIED, NOT_APPLIED, UNKNOWN }

    private final Path target;
    private final Set<PosixFilePermission> directoryMode;
    private final Set<PosixFilePermission> fileMode;
    private final long expandedLimit;

    public FrontendPackagePublication(Path target, String directoryMode, String fileMode, long expandedLimit)
            throws IOException {
        requireTarget(target);
        if (expandedLimit < 1 || !directoryMode.matches("07[0-7]{2}") || !fileMode.matches("0[46][046]{2}")) {
            throw new IllegalArgumentException("Invalid frontend publication limits or modes");
        }
        this.target = target;
        this.directoryMode = mode(directoryMode);
        this.fileMode = mode(fileMode);
        this.expandedLimit = expandedLimit;
    }

    public Path publish(Path archive, UUID task, BooleanSupplier eligible) throws IOException {
        return publish(archive, target, task, expandedLimit, directoryMode, fileMode, eligible);
    }

    public Path publish(Path archive, UUID task, BooleanSupplier eligible, Runnable enteringExchange) throws IOException {
        return publish(archive, target, task, expandedLimit, directoryMode, fileMode, eligible, enteringExchange);
    }

    /** Restore a copy of one retained tree and keep both historical versions. */
    public Path rollback(UUID previousTask, UUID task, BooleanSupplier eligible, Runnable enteringExchange) throws IOException {
        if (previousTask.equals(task)) throw new IOException("Rollback requires a new task");
        FrontendPackageStaging.requireEligible(eligible);
        Path selected = previousPackage(previousTask).orElseThrow(() -> new IOException("Retained frontend package is unavailable"));
        requireUnmountedTree(selected);
        return exchangePrepared(target, task, eligible, enteringExchange, parent ->
                FrontendPackageStaging.copyRetained(selected, parent, expandedLimit, directoryMode, fileMode, eligible));
    }

    private static Set<PosixFilePermission> mode(String octal) {
        StringBuilder permissions = new StringBuilder(9);
        for (int i = 1; i < octal.length(); i++) {
            int bits = octal.charAt(i) - '0';
            permissions.append((bits & 4) != 0 ? 'r' : '-');
            permissions.append((bits & 2) != 0 ? 'w' : '-');
            permissions.append((bits & 1) != 0 ? 'x' : '-');
        }
        return PosixFilePermissions.fromString(permissions.toString());
    }

    static Path publish(Path archive, Path target, UUID task, long limit, Set<PosixFilePermission> directoryMode,
                        Set<PosixFilePermission> fileMode, BooleanSupplier eligible) throws IOException {
        return publish(archive, target, task, limit, directoryMode, fileMode, eligible, () -> { });
    }

    private static Path publish(Path archive, Path target, UUID task, long limit, Set<PosixFilePermission> directoryMode,
                                Set<PosixFilePermission> fileMode, BooleanSupplier eligible, Runnable enteringExchange)
            throws IOException {
        return exchangePrepared(target, task, eligible, enteringExchange, parent ->
                FrontendPackageStaging.prepare(archive, parent, limit, directoryMode, fileMode, eligible));
    }

    @FunctionalInterface
    private interface TreeStager {
        Path prepare(Path parent) throws IOException;
    }

    private static Path exchangePrepared(Path target, UUID task, BooleanSupplier eligible, Runnable enteringExchange,
                                         TreeStager staging) throws IOException {
        if (!Platform.isLinux()) throw new IOException("Atomic front-end publication requires Linux");
        FrontendPackageStaging.requireEligible(eligible);
        requireTarget(target);
        Path parent = target.getParent();
        Path history = Files.createDirectory(parent.resolve(".hr-toolkit-version-" + task),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path previous = history.resolve("previous");
        Path prepared = null;
        Path wrapper = null;
        boolean exchanged = false;
        try {
            prepared = staging.prepare(parent);
            wrapper = prepared.getParent();
            if ("webapp".equals(prepared.getFileName().toString())) wrapper = wrapper.getParent();
            forceTree(prepared, eligible);
            Files.move(prepared, previous, StandardCopyOption.ATOMIC_MOVE);
            String original = identity(target);
            String replacement = identity(previous);
            byte[] intent = (target.getFileName() + "\n" + original + "\n" + replacement + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(history.resolve("intent"), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(intent);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            FrontendPackageStaging.removeTree(wrapper);
            wrapper = null;
            forcePath(history);
            forcePath(parent);
            if (!original.equals(identity(target)) || !replacement.equals(identity(previous))) {
                throw new IOException("Publication directory changed before exchange");
            }
            FrontendPackageStaging.requireEligible(eligible);
            enteringExchange.run();
            exchange(target, previous);
            exchanged = true;
            forcePath(history);
            forcePath(parent);
            return previous;
        } catch (IOException | RuntimeException failure) {
            if (!exchanged) {
                try {
                    FrontendPackageStaging.removeTree(history);
                    if (wrapper != null) FrontendPackageStaging.removeTree(wrapper);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    /** Locate the retained original tree independently of any subsequent publication to the live path. */
    public Optional<Path> previousPackage(UUID task) throws IOException {
        Path history = target.getParent().resolve(".hr-toolkit-version-" + task);
        Path previous = history.resolve("previous");
        String[] intent = readIntent(target, history);
        if (intent == null || !Files.isDirectory(previous, NOFOLLOW) || !intent[1].equals(identity(previous))) {
            return Optional.empty();
        }
        return Optional.of(previous);
    }

    /** The caller must verify successful publication ownership before invoking this local operation. */
    public boolean deletePreviousPackage(UUID task, BooleanSupplier eligible) throws IOException {
        Path history = target.getParent().resolve(".hr-toolkit-version-" + task);
        String[] intent = readIntent(target, history);
        if (intent == null) return false;
        Path previous = history.resolve("previous");
        Path deleting = history.resolve("previous-deleting");
        if (Files.exists(previous, NOFOLLOW)) {
            if (!retainedTree(previous, intent[1])) return false;
            if (Files.exists(deleting, NOFOLLOW)) throw new IOException("Retained package cleanup already present");
            requireUnmountedTree(previous);
            if (!eligible.getAsBoolean()) return false;
            Files.move(previous, deleting, StandardCopyOption.ATOMIC_MOVE);
            forcePath(history);
        } else {
            if (!retainedTree(deleting, intent[1])) return false;
            if (!eligible.getAsBoolean()) return false;
        }
        requireUnmountedTree(deleting);
        FrontendPackageStaging.removeTree(deleting);
        forcePath(history);
        return true;
    }

    private static boolean retainedTree(Path path, String original) throws IOException {
        return Files.isDirectory(path, NOFOLLOW) && path.equals(path.toRealPath()) && original.equals(identity(path));
    }

    private static void requireUnmountedTree(Path directory) throws IOException {
        try (BufferedReader mounts = Files.newBufferedReader(Paths.get("/proc/self/mountinfo"), StandardCharsets.UTF_8)) {
            for (String line; (line = mounts.readLine()) != null; ) {
                String[] fields = line.split(" ", 6);
                if (fields.length != 6) throw new IOException("Unable to identify mounted paths");
                String mount = fields[4].replace("\\040", " ").replace("\\011", "\t")
                        .replace("\\012", "\n").replace("\\134", "\\");
                if (Paths.get(mount).startsWith(directory)) throw new IOException("Retained package contains a mounted path");
            }
        }
    }

    /** Classifies the current directory pair without changing either tree. */
    static SwitchState inspect(Path target, UUID task) {
        try {
            requireTarget(target);
            Path history = target.getParent().resolve(".hr-toolkit-version-" + task);
            String[] lines = readIntent(target, history);
            if (lines == null) return SwitchState.UNKNOWN;
            String live = identity(target);
            String previous = identity(history.resolve("previous"));
            if (live.equals(lines[2]) && previous.equals(lines[1])) return SwitchState.APPLIED;
            if (live.equals(lines[1]) && previous.equals(lines[2])) return SwitchState.NOT_APPLIED;
        } catch (IOException | RuntimeException unavailable) {
            return SwitchState.UNKNOWN;
        }
        return SwitchState.UNKNOWN;
    }

    private static String[] readIntent(Path target, Path history) throws IOException {
        Path intent = history.resolve("intent");
        if (!Files.isDirectory(history, NOFOLLOW) || !history.equals(history.toRealPath())
                || !Files.isRegularFile(intent, NOFOLLOW)) return null;
        ByteBuffer buffer = ByteBuffer.allocate(513);
        try (FileChannel channel = FileChannel.open(intent, StandardOpenOption.READ, NOFOLLOW)) {
            while (buffer.hasRemaining() && channel.read(buffer) > 0) { /* bounded read */ }
        }
        if (!buffer.hasRemaining()) return null;
        String[] lines = new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8).split("\n", -1);
        if (lines.length != 4 || !lines[0].equals(target.getFileName().toString()) || !lines[3].isEmpty()
                || lines[1].equals(lines[2])) return null;
        return lines;
    }

    private static void requireTarget(Path target) throws IOException {
        if (!target.isAbsolute() || !target.equals(target.normalize()) || target.getParent() == null
                || !target.equals(target.toRealPath()) || !Files.isDirectory(target, NOFOLLOW)
                || !target.getFileName().toString().matches("[^\\p{Cntrl}]+")) {
            throw new IOException("Expected an existing canonical publication directory");
        }
    }

    private static String identity(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW)) throw new IOException("Publication tree is unavailable");
        java.util.Map<String, Object> attributes = Files.readAttributes(directory, "unix:dev,ino", NOFOLLOW);
        return attributes.get("dev") + ":" + attributes.get("ino");
    }

    private static void forceTree(Path root, BooleanSupplier eligible) throws IOException {
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                FrontendPackageStaging.requireEligible(eligible);
                if (!attrs.isSymbolicLink()) forcePath(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                FrontendPackageStaging.requireEligible(eligible);
                forcePath(directory);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    private static void forcePath(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ, NOFOLLOW)) {
            channel.force(true);
        }
    }

    private static void exchange(Path live, Path prepared) throws IOException {
        try {
            int result = NativeHolder.LIBC.renameat2(AT_FDCWD, live.toString(), AT_FDCWD, prepared.toString(), RENAME_EXCHANGE);
            if (result != 0) throw new IOException("Atomic directory exchange failed (errno " + Native.getLastError() + ")");
        } catch (LinkageError unavailable) {
            throw new IOException("Atomic directory exchange is unavailable", unavailable);
        }
    }

    interface LibC extends Library {
        int renameat2(int oldDirectory, String oldPath, int newDirectory, String newPath, int flags);
    }

    private static final class NativeHolder {
        private static final LibC LIBC = Native.load("c", LibC.class);
    }
}
