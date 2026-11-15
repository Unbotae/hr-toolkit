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

/** Stages a complete package beside its destination before making it visible. */
public final class PackageFileReplacement implements AutoCloseable {
    private final Path staged;
    private final Path target;

    private PackageFileReplacement(Path staged, Path target) {
        this.staged = staged;
        this.target = target;
    }

    public static PackageFileReplacement prepare(Path source, Path target) throws IOException {
        BasicFileAttributes attributes = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                ? Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS) : null;
        if (attributes != null && !attributes.isRegularFile()) {
            throw new IOException("Package destination is not a regular file");
        }

        Path staged = Files.createTempFile(target.toAbsolutePath().getParent(), ".hr-package-", ".tmp");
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

    public void publish() throws IOException {
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public void close() throws IOException {
        Files.deleteIfExists(staged);
    }
}
