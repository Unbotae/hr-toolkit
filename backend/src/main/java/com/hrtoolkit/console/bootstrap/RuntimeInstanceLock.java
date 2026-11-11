package com.hrtoolkit.console.bootstrap;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.EnumSet;

final class RuntimeInstanceLock implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    private RuntimeInstanceLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    static RuntimeInstanceLock acquire(Path workDirectory) throws IOException {
        Path work = workDirectory.toAbsolutePath().normalize();
        Files.createDirectories(work);
        Path lockFile = work.resolve(".instance.lock");
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock;
            try { lock = channel.tryLock(); }
            catch (OverlappingFileLockException alreadyLocked) { lock = null; }
            if (lock == null) throw new IllegalStateException("工作目录正在使用，不能重复启动工作台：" + work);
            applyPrivatePermissions(lockFile);
            String owner = "runtime=" + ManagementFactory.getRuntimeMXBean().getName()
                    + System.lineSeparator() + "startedAt=" + Instant.now() + System.lineSeparator();
            channel.truncate(0L);
            channel.position(0L);
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(owner);
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(true);
            return new RuntimeInstanceLock(channel, lock);
        } catch (IOException | RuntimeException | Error failure) {
            try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static void applyPrivatePermissions(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Windows and non-POSIX file systems rely on their native ACLs.
        }
    }

    @Override
    public void close() {
        try {
            if (lock.isValid()) lock.release();
        } catch (IOException ignored) {
            // The operating system also releases the lock when the process exits.
        }
        try {
            channel.close();
        } catch (IOException ignored) {
            // Nothing useful can be recovered during shutdown.
        }
    }
}
