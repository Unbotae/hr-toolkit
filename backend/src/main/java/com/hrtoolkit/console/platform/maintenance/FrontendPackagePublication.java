package com.hrtoolkit.console.platform.maintenance;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Atomically exchanges one existing front-end directory with a staged replacement. */
final class FrontendPackagePublication {
    private static final int AT_FDCWD = -100;
    private static final int RENAME_EXCHANGE = 2;
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

    private FrontendPackagePublication() { }

    static Path publish(Path archive, Path target, UUID task, long limit, Set<PosixFilePermission> directoryMode,
                        Set<PosixFilePermission> fileMode, BooleanSupplier eligible) throws IOException {
        if (!Platform.isLinux()) throw new IOException("Atomic front-end publication requires Linux");
        if (!target.isAbsolute() || !target.equals(target.normalize()) || target.getParent() == null
                || !target.equals(target.toRealPath()) || !Files.isDirectory(target, NOFOLLOW)) {
            throw new IOException("Expected an existing canonical publication directory");
        }
        Path parent = target.getParent();
        Path history = Files.createDirectory(parent.resolve(".hr-toolkit-version-" + task),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path previous = history.resolve("previous");
        Path prepared = null;
        Path wrapper = null;
        boolean exchanged = false;
        try {
            prepared = FrontendPackageStaging.prepare(archive, parent, limit, directoryMode, fileMode);
            wrapper = prepared.getParent();
            if ("webapp".equals(prepared.getFileName().toString())) wrapper = wrapper.getParent();
            Files.move(prepared, previous, StandardCopyOption.ATOMIC_MOVE);
            String original = Files.readAttributes(target, "unix:dev,ino", NOFOLLOW).toString();
            String replacement = Files.readAttributes(previous, "unix:dev,ino", NOFOLLOW).toString();
            Files.write(history.resolve("intent"), (original + "\n" + replacement + "\n").getBytes(StandardCharsets.US_ASCII),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            FrontendPackageStaging.removeTree(wrapper);
            wrapper = null;
            if (!eligible.getAsBoolean()) throw new IOException("Publication eligibility expired");
            exchange(target, previous);
            exchanged = true;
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
