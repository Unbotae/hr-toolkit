package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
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
        try (FileChannel file = FileChannel.open(path, createOptions(),
                PosixFilePermissions.asFileAttribute(PRIVATE_FILE))) {
            writeAndSync(file, contents);
        }
    }

    static void createPrivateFile(SecureDirectoryStream<Path> directory, Path name, byte[] contents) throws IOException {
        try (SeekableByteChannel channel = directory.newByteChannel(name, createOptions(),
                PosixFilePermissions.asFileAttribute(PRIVATE_FILE))) {
            writeAndSync(fileChannel(channel), contents);
        }
    }

    private static Set<OpenOption> createOptions() {
        return new HashSet<>(Arrays.asList(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS));
    }

    private static void writeAndSync(FileChannel file, byte[] contents) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(contents);
        while (buffer.hasRemaining()) file.write(buffer);
        file.force(true);
    }

    static FileChannel fileChannel(SeekableByteChannel channel) throws IOException {
        if (!(channel instanceof FileChannel)) throw new IOException("File channels unavailable");
        return (FileChannel) channel;
    }

    static void syncDirectory(SecureDirectoryStream<Path> directory, Path dot) throws IOException {
        Set<OpenOption> options = new HashSet<>(Arrays.asList(
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        try (SeekableByteChannel channel = directory.newByteChannel(dot, options)) {
            fileChannel(channel).force(true);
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

    static FileIdentity privateFileIdentity(Path path, UserPrincipal owner) throws IOException {
        return fileIdentity(path, owner, true);
    }

    static FileIdentity protectAndIdentifyArtifact(Path path, UserPrincipal owner) throws IOException {
        FileIdentity before = fileIdentity(path, owner, false);
        long size = protectAndSyncFile(path, owner);
        FileIdentity after = privateFileIdentity(path, owner);
        if (size != before.size || !before.published.matches(after)) {
            throw new IOException("Backup artifact changed before publication");
        }
        return after;
    }

    private static FileIdentity fileIdentity(Path path, UserPrincipal owner, boolean requirePrivate) throws IOException {
        if (!path.equals(path.toRealPath())) throw new IOException("Path traverses a symbolic link");
        return checkedIdentity(path, owner, requirePrivate, LinkOption.NOFOLLOW_LINKS);
    }

    static FileIdentity openFileIdentity(Path descriptor, UserPrincipal owner) throws IOException {
        return checkedIdentity(descriptor, owner, true);
    }

    private static FileIdentity checkedIdentity(Path path, UserPrincipal owner, boolean requirePrivate,
                                                LinkOption... options) throws IOException {
        Map<String, Object> attrs = Files.readAttributes(path,
                "unix:isRegularFile,owner,permissions,nlink,dev,ino,ctime,size,fileKey,lastModifiedTime",
                options);
        if (!Boolean.TRUE.equals(attrs.get("isRegularFile")) || !owner.equals(attrs.get("owner"))
                || (requirePrivate && !PRIVATE_FILE.containsAll((Set<?>) attrs.get("permissions")))
                || !Integer.valueOf(1).equals(attrs.get("nlink")) || attrs.get("fileKey") == null) {
            throw new IOException("Unexpected backup file owner, type, link count or permissions");
        }
        return new FileIdentity(attrs);
    }

    static FileIdentity privateFileIfPresent(Path path, UserPrincipal owner) throws IOException {
        try {
            return privateFileIdentity(path, owner);
        } catch (NoSuchFileException absent) {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
            throw absent;
        }
    }

    static String sha256(byte[] input) {
        byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
        StringBuilder encoded = new StringBuilder(64);
        for (byte value : hash) {
            encoded.append(Character.forDigit((value & 0xf0) >>> 4, 16));
            encoded.append(Character.forDigit(value & 0xf, 16));
        }
        return encoded.toString();
    }

    static final class FileIdentity {
        final Object key;
        final long size;
        final String version;
        final PublishedIdentity published;

        FileIdentity(Map<String, Object> attrs) {
            key = attrs.get("fileKey");
            size = (Long) attrs.get("size");
            published = new PublishedIdentity((Long) attrs.get("dev"), (Long) attrs.get("ino"),
                    ((FileTime) attrs.get("lastModifiedTime")).toInstant(), size);
            version = published.device + "\0" + published.inode + "\0" + attrs.get("ctime")
                    + "\0" + size + "\0" + published.modifiedAt;
        }
    }

    // Unlike ctime, these attributes survive renaming the file within the backup filesystem.
    static final class PublishedIdentity {
        private final long device;
        private final long inode;
        private final Instant modifiedAt;
        private final long size;

        PublishedIdentity(long device, long inode, Instant modifiedAt, long size) {
            this.device = device;
            this.inode = inode;
            this.modifiedAt = modifiedAt;
            this.size = size;
        }

        static PublishedIdentity parse(JsonNode raw, long size) {
            JsonNode data = IndependentBackupPlan.validateObject(raw, Arrays.asList("device", "inode", "modifiedAt"));
            JsonNode device = data.path("device");
            JsonNode inode = data.path("inode");
            String time = IndependentBackupPlan.text(data, "modifiedAt");
            Instant modifiedAt = Instant.parse(time);
            if (!device.isIntegralNumber() || !device.canConvertToLong() || !inode.isIntegralNumber()
                    || !inode.canConvertToLong() || !modifiedAt.toString().equals(time)) {
                throw new IllegalArgumentException("Invalid published backup identity");
            }
            return new PublishedIdentity(device.longValue(), inode.longValue(), modifiedAt, size);
        }

        boolean matches(FileIdentity file) {
            return file != null && device == file.published.device && inode == file.published.inode
                    && size == file.size && modifiedAt.equals(file.published.modifiedAt);
        }

        ObjectNode json() {
            return IndependentBackupPlan.JSON.createObjectNode().put("device", device).put("inode", inode)
                    .put("modifiedAt", modifiedAt.toString());
        }
    }
}
