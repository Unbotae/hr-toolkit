package com.hrtoolkit.console.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/** Binds a private work directory to one maintenance role before application data is opened. */
final class MaintenanceWorkDirectory {
    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY = PosixFilePermissions.fromString("rwx------");

    private MaintenanceWorkDirectory() { }

    static RuntimeInstanceLock acquire(Path work, RuntimeRole role) throws IOException {
        Path directory = work.toAbsolutePath().normalize();
        Path existing = directory;
        while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
        if (!existing.equals(existing.toRealPath())) throw new IOException("Maintenance work path contains an alias");
        if (Files.getFileAttributeView(existing, PosixFileAttributeView.class) != null) {
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY));
            if (!PRIVATE_DIRECTORY.equals(Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("Maintenance work directory must be private");
            }
        } else {
            Files.createDirectories(directory);
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
            throw new IOException("Maintenance work path must be a real directory");
        }

        Path marker = directory.resolve(".maintenance-role");
        Path pending = directory.resolve(".maintenance-role.pending");
        byte[] expected = ("hr-toolkit-maintenance-v1:" + role.name() + "\n").getBytes(StandardCharsets.US_ASCII);
        verifyExisting(directory, marker, pending, expected);
        RuntimeInstanceLock lock = RuntimeInstanceLock.acquire(directory);
        try {
            verifyExisting(directory, marker, pending, expected);
            if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(pending);
                Files.write(pending, expected, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
                Files.move(pending, marker, StandardCopyOption.ATOMIC_MOVE);
            }
            for (String name : new String[] { "data", "machine-identity", "maintenance-journal", "read-state", "source-packages" }) {
                Path child = directory.resolve(name);
                if (Files.exists(child, LinkOption.NOFOLLOW_LINKS)
                        && (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) || !child.equals(child.toRealPath()))) {
                    throw new IOException("Maintenance state must stay inside its dedicated work directory");
                }
            }
            return lock;
        } catch (IOException | RuntimeException | Error failure) {
            lock.close();
            throw failure;
        }
    }

    private static void verifyExisting(Path directory, Path marker, Path pending, byte[] expected) throws IOException {
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) != expected.length
                    || !java.util.Arrays.equals(expected, Files.readAllBytes(marker))) {
                throw new IOException("Maintenance work directory belongs to a different role");
            }
            return;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                if (".instance.lock".equals(entry.getFileName().toString())) continue;
                if (!entry.equals(pending) || !isOwnedPending(pending, expected)) {
                    throw new IOException("Maintenance requires a dedicated empty work directory");
                }
            }
        }
    }

    private static boolean isOwnedPending(Path pending, byte[] expected) throws IOException {
        if (!Files.isRegularFile(pending, LinkOption.NOFOLLOW_LINKS) || Files.size(pending) > expected.length) return false;
        byte[] bytes = Files.readAllBytes(pending);
        return java.util.Arrays.equals(bytes, java.util.Arrays.copyOf(expected, bytes.length));
    }}
