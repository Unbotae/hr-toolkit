package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.UUID;

/** Stages a complete package beside its destination before making it visible. */
public final class PackageFileReplacement implements AutoCloseable {
    static final String STAGE_PREFIX = ".hr-package-";
    static final String STAGE_SUFFIX = ".tmp";

    private final Path staged;
    private final Path target;

    private PackageFileReplacement(Path staged, Path target) {
        this.staged = staged;
        this.target = target;
    }

    public static PackageFileReplacement prepare(Path source, Path target) throws IOException {
        return prepare(source, target, null);
    }

    static PackageFileReplacement prepare(Path source, Path target, UUID task) throws IOException {
        BasicFileAttributes attributes = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                ? Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS) : null;
        if (attributes != null && !attributes.isRegularFile()) {
            throw new IOException("Package destination is not a regular file");
        }

        Path directory = target.toAbsolutePath().getParent();
        Path staged = task == null ? Files.createTempFile(directory, STAGE_PREFIX, STAGE_SUFFIX)
                : createTaskStage(directory, task);
        boolean prepared = false;
        try {
            try (FileChannel file = FileChannel.open(staged, StandardOpenOption.WRITE);
                 InputStream input = Files.newInputStream(source)) {
                byte[] bytes = new byte[64 * 1024];
                int length;
                while ((length = input.read(bytes)) != -1) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, length);
                    while (buffer.hasRemaining()) {
                        file.write(buffer);
                    }
                }
                PosixFileAttributeView current = Files.getFileAttributeView(
                        target, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes != null && current != null) {
                    PosixFileAttributes original = current.readAttributes();
                    PosixFileAttributeView replacement = Files.getFileAttributeView(staged, PosixFileAttributeView.class);
                    PosixFileAttributes stagedAttributes = replacement.readAttributes();
                    if (!original.owner().equals(stagedAttributes.owner())) {
                        replacement.setOwner(original.owner());
                    }
                    if (!original.group().equals(stagedAttributes.group())) {
                        replacement.setGroup(original.group());
                    }
                    replacement.setPermissions(original.permissions());
                }
                file.force(true);
            }
            prepared = true;
            return new PackageFileReplacement(staged, target);
        } finally {
            if (!prepared) {
                Files.deleteIfExists(staged);
            }
        }
    }

    private static Path createTaskStage(Path directory, UUID task) throws IOException {
        Path file = directory.resolve(STAGE_PREFIX + task + STAGE_SUFFIX);
        if (Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null) {
            return Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        }
        return Files.createFile(file);
    }

    public void publish() throws IOException {
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public void close() throws IOException {
        Files.deleteIfExists(staged);
    }
}
