package com.hrtoolkit.console.platform.backup;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

final class BackupFiles {
    static final Set<PosixFilePermission> PRIVATE_FILE = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY = PosixFilePermissions.fromString("rwx------");
    private static final int MAX_CONFIGURATION_BYTES = 8192;

    private BackupFiles() { }

    static UserPrincipal requireDirectory(Path path, UserPrincipal owner) throws IOException {
        PosixFileAttributes attributes = attributes(path);
        if (!attributes.isDirectory() || !attributes.permissions().equals(PRIVATE_DIRECTORY)
                || (owner != null && !owner.equals(attributes.owner()))) {
            throw new IOException("Expected owner-private backup directory");
        }
        return attributes.owner();
    }

    static PosixFileAttributes attributes(Path path) throws IOException {
        if (!path.equals(path.toRealPath())) throw new IOException("Path traverses a symbolic link");
        return Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    static void requireEffectiveOwner(Path path) throws IOException {
        int uid = (Integer) Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        String owner = Integer.toUnsignedString(uid);
        for (String line : Files.readAllLines(Paths.get("/proc/self/status"), StandardCharsets.ISO_8859_1)) {
            if (line.startsWith("Uid:")) {
                String[] ids = line.substring(4).trim().split("\\s+");
                if (ids.length == 4 && owner.equals(ids[1]) && owner.equals(ids[3])) return;
                break;
            }
        }
        throw new IOException("Backup configuration must be owned by the running Linux identity");
    }

    static void requireRegularFile(Path path, UserPrincipal owner) throws IOException {
        PosixFileAttributes attributes = attributes(path);
        if (!attributes.isRegularFile() || (owner != null && !owner.equals(attributes.owner()))
                || ((Number) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).longValue() != 1) {
            throw new IOException("Expected an owned regular file with a single link");
        }
    }

    static void requirePrivateFile(Path path, UserPrincipal owner) throws IOException {
        requireRegularFile(path, owner);
        if (!PRIVATE_FILE.containsAll(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Expected an owner-private backup file");
        }
    }

    static String readPrivateFile(Path path, UserPrincipal owner) throws IOException {
        requirePrivateFile(path, owner);
        ByteBuffer data = ByteBuffer.allocate(MAX_CONFIGURATION_BYTES + 1);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (data.hasRemaining() && channel.read(data) >= 0) { }
        }
        if (!data.hasRemaining()) throw new IOException("Backup configuration is too large");
        data.flip();
        return StandardCharsets.UTF_8.newDecoder().decode(data).toString();
    }

    static Path ensureDirectory(Path path, UserPrincipal owner) throws IOException {
        try {
            Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY));
            syncDirectory(path.getParent());
        } catch (FileAlreadyExistsException existing) {
            // Validate the existing directory before entering it.
        }
        requireDirectory(path, owner);
        return path;
    }

    static void createPrivateFile(Path path, byte[] contents) throws IOException {
        Set<OpenOption> options = new HashSet<>(Arrays.asList(
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS));
        try (FileChannel file = FileChannel.open(path, options,
                PosixFilePermissions.asFileAttribute(PRIVATE_FILE))) {
            ByteBuffer buffer = ByteBuffer.wrap(contents);
            while (buffer.hasRemaining()) file.write(buffer);
            file.force(true);
        }
    }

    static void syncDirectory(Path path) throws IOException {
        try (FileChannel directory = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            directory.force(true);
        }
    }

    static long protectAndSyncFile(Path path, UserPrincipal owner) throws IOException {
        requireRegularFile(path, owner);
        Files.setPosixFilePermissions(path, PRIVATE_FILE);
        try (FileChannel file = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            file.force(true);
            return file.size();
        }
    }
}
