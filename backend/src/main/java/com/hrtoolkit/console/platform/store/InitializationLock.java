package com.hrtoolkit.console.platform.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/** Sidecar lock serializes initialization across threads/class loaders/processes; never delete it. */
final class InitializationLock implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    private InitializationLock(FileChannel channel, FileLock lock) { this.channel = channel; this.lock = lock; }

    static InitializationLock acquire(Path path) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            do {
                try {
                    FileLock lock = channel.tryLock();
                    if (lock != null) return new InitializationLock(channel, lock);
                } catch (OverlappingFileLockException busy) { /* Another initializer in this JVM. */ }
                try { Thread.sleep(20); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for database initialization", interrupted);
                }
            } while (System.nanoTime() < deadline);
            throw new IOException("Timed out waiting for database initialization");
        } catch (IOException | RuntimeException | Error failure) {
            try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    @Override public void close() throws IOException {
        try { lock.release(); } finally { channel.close(); }
    }
}
