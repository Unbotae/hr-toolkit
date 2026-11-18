package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.BooleanSupplier;

/** Content-addressed source packages in a directory private to the maintenance runtime. */
public final class MaintenancePackageStore {
    public static final long MAX_SOURCE_PACKAGE_BYTES = 2L * 1024 * 1024 * 1024;
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private final Path root;
    private final long maximumBytes;

    public static MaintenancePackageStore openPrivate(Path directory) throws IOException {
        if (Files.getFileStore(directory.getParent()).supportsFileAttributeView("posix")) {
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectories(directory);
        }
        return new MaintenancePackageStore(directory, MAX_SOURCE_PACKAGE_BYTES);
    }

    /** Open under the exclusive maintenance work-directory lock before starting HTTP listeners. */
    public MaintenancePackageStore(Path root, long maximumBytes) throws IOException {
        if (maximumBytes < 1) throw new IllegalArgumentException("Invalid package size limit");
        if (!root.isAbsolute() || !root.equals(root.toRealPath()) || !Files.isDirectory(root, NOFOLLOW)) {
            throw new IOException("Package store must be an existing canonical private directory");
        }
        if (Files.getFileAttributeView(root, PosixFileAttributeView.class, NOFOLLOW) != null
                && !Files.getPosixFilePermissions(root, NOFOLLOW).equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException("Package store must be owner-only");
        }
        this.root = root;
        this.maximumBytes = maximumBytes;
        try (DirectoryStream<Path> pending = Files.newDirectoryStream(root, ".upload-*.part")) {
            for (Path file : pending) {
                if (!Files.isRegularFile(file, NOFOLLOW)) throw new IOException("Unexpected package staging entry");
                Files.delete(file);
            }
        }
    }

    /** Consumes one bounded request body. The transport owns stream deadlines and closure. */
    public String receive(InputStream input, long expectedBytes, BooleanSupplier eligible) throws IOException {
        return receive(input, expectedBytes, eligible, null);
    }

    /** Receives the dispatched package into the private store and exposes it only after verification. */
    public Path receiveVerified(InputStream input, String expectedDigest, long expectedBytes,
                                BooleanSupplier eligible) throws IOException {
        Path object = objectPath(expectedDigest);
        receive(input, expectedBytes, eligible, expectedDigest);
        return object;
    }

    private String receive(InputStream input, long expectedBytes, BooleanSupplier eligible, String expectedDigest)
            throws IOException {
        try (Upload upload = begin(expectedBytes, eligible)) {
            byte[] buffer = new byte[64 * 1024];
            long remaining = expectedBytes;
            while (remaining > 0) {
                requireEligible(eligible);
                int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                if (read <= 0) throw new IOException("Package body ended before its declared length");
                upload.write(buffer, 0, read);
                remaining -= read;
            }
            if (input.read() != -1) throw new IOException("Package body exceeds its declared length");
            return upload.finish(expectedDigest);
        }
    }

    /** One serial upload. Close on disconnect or failure. */
    public Upload begin(long expectedBytes, BooleanSupplier eligible) throws IOException {
        if (expectedBytes < 1 || expectedBytes > maximumBytes) throw new IllegalArgumentException("Invalid package length");
        requireEligible(eligible);
        Path pending = Files.createTempFile(root, ".upload-", ".part");
        try {
            return new Upload(pending, FileChannel.open(pending, StandardOpenOption.WRITE, NOFOLLOW), expectedBytes, eligible);
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(pending);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public final class Upload implements AutoCloseable {
        private final Path pending;
        private final FileChannel channel;
        private final OutputStream output;
        private final long expectedBytes;
        private final BooleanSupplier eligible;
        private final MessageDigest hash = sha256();
        private long remaining;
        private boolean closed;

        private Upload(Path pending, FileChannel channel, long expectedBytes, BooleanSupplier eligible) {
            this.pending = pending;
            this.channel = channel;
            this.output = Channels.newOutputStream(channel);
            this.expectedBytes = this.remaining = expectedBytes;
            this.eligible = eligible;
        }

        public void write(byte[] bytes, int offset, int length) throws IOException {
            requireOpen();
            try {
                requireEligible(eligible);
                if (length > remaining) throw new IOException("Package body exceeds its declared length");
                output.write(bytes, offset, length);
                hash.update(bytes, offset, length);
                remaining -= length;
            } catch (IOException | RuntimeException failure) {
                abort(failure);
                throw failure;
            }
        }

        public String finish() throws IOException {
            return finish(null);
        }

        public Path finishVerified(String expectedDigest) throws IOException {
            Path object = objectPath(expectedDigest);
            finish(expectedDigest);
            return object;
        }

        private String finish(String expectedDigest) throws IOException {
            requireOpen();
            try (Upload ignored = this) {
                if (remaining != 0) throw new IOException("Package body ended before its declared length");
                String digest = hex(hash.digest());
                if (expectedDigest != null && !expectedDigest.equals(digest)) {
                    throw new IOException("Package digest does not match the dispatch");
                }
                channel.force(true);
                channel.close();
                requireEligible(eligible);
                publish(pending, digest, expectedBytes);
                return digest;
            }
        }

        private void requireOpen() throws IOException {
            if (closed) throw new IOException("Package upload is closed");
        }

        private void abort(Exception failure) {
            try {
                close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
        }

        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                channel.close();
            } catch (IOException failure) {
                try {
                    Files.deleteIfExists(pending);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
            Files.deleteIfExists(pending);
        }
    }

    private void publish(Path pending, String digest, long expectedBytes) throws IOException {
        try {
            // A hard link publishes a complete object without replacing an existing name.
            Files.createLink(objectPath(digest), pending);
        } catch (FileAlreadyExistsException duplicate) {
            verifyExisting(digest, expectedBytes);
        }
        syncObjects();
    }

    private void verifyExisting(String digest, long remaining) throws IOException {
        try (InputStream stored = open(digest)) {
            MessageDigest existing = sha256();
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = stored.read(buffer)) != -1) {
                if (read > remaining) throw new IOException("Existing package length does not match");
                existing.update(buffer, 0, read);
                remaining -= read;
            }
            if (remaining != 0 || !digest.equals(hex(existing.digest()))) {
                throw new IOException("Existing package does not match its identifier");
            }
        }
    }

    public InputStream open(String digest) throws IOException {
        Path file = objectPath(digest);
        if (!Files.isRegularFile(file, NOFOLLOW)) throw new IOException("Package object is unavailable");
        return Files.newInputStream(file, StandardOpenOption.READ, NOFOLLOW);
    }

    public boolean contains(String digest, long expectedBytes) throws IOException {
        Path file = objectPath(digest);
        if (!Files.isRegularFile(file, NOFOLLOW)) return false;
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, NOFOLLOW)) {
            return channel.size() == expectedBytes;
        }
    }

    boolean removeRegisteredObject(String digest, long expectedBytes) throws IOException {
        return contains(digest, expectedBytes) && Files.deleteIfExists(objectPath(digest));
    }

    void syncObjects() throws IOException {
        if (Files.getFileAttributeView(root, PosixFileAttributeView.class, NOFOLLOW) != null) {
            try (FileChannel directory = FileChannel.open(root, StandardOpenOption.READ, NOFOLLOW)) {
                directory.force(true);
            }
        }
    }

    byte[] readChunk(String digest, long expectedBytes, long offset, int limit) throws IOException {
        if (offset < 0 || offset >= expectedBytes || limit < 1) throw new IllegalArgumentException("Invalid package range");
        Path file = objectPath(digest);
        if (!Files.isRegularFile(file, NOFOLLOW)) throw new IOException("Package object is unavailable");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, NOFOLLOW)) {
            if (channel.size() != expectedBytes) throw new IOException("Package size changed");
            channel.position(offset);
            java.nio.ByteBuffer bytes = java.nio.ByteBuffer.allocate((int) Math.min(limit, expectedBytes - offset));
            while (bytes.hasRemaining()) {
                if (channel.read(bytes) <= 0) throw new IOException("Package range is incomplete");
            }
            return bytes.array();
        }
    }

    private Path objectPath(String digest) {
        if (digest == null || !digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid package identifier");
        return root.resolve(digest + ".pkg");
    }

    private static void requireEligible(BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean()) throw new IOException("Package upload is no longer authorized");
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static String hex(byte[] digest) {
        StringBuilder result = new StringBuilder(64);
        for (byte value : digest) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }
}
