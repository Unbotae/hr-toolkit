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
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private final Path root;
    private final long maximumBytes;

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
        if (expectedBytes < 1 || expectedBytes > maximumBytes) throw new IllegalArgumentException("Invalid package length");
        requireEligible(eligible);
        Path pending = Files.createTempFile(root, ".upload-", ".part");
        try {
            MessageDigest hash = sha256();
            try (FileChannel channel = FileChannel.open(pending, StandardOpenOption.WRITE, NOFOLLOW)) {
                OutputStream output = Channels.newOutputStream(channel);
                byte[] buffer = new byte[64 * 1024];
                long remaining = expectedBytes;
                while (remaining > 0) {
                    requireEligible(eligible);
                    int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    if (read <= 0) throw new IOException("Package body ended before its declared length");
                    output.write(buffer, 0, read);
                    hash.update(buffer, 0, read);
                    remaining -= read;
                }
                if (input.read() != -1) throw new IOException("Package body exceeds its declared length");
                channel.force(true);
            }
            String digest = hex(hash.digest());
            requireEligible(eligible);
            Path object = objectPath(digest);
            try {
                // A hard link publishes a complete object without ever replacing an existing name.
                Files.createLink(object, pending);
            } catch (FileAlreadyExistsException duplicate) {
                try (InputStream stored = open(digest)) {
                    MessageDigest existing = sha256();
                    byte[] buffer = new byte[64 * 1024];
                    long remaining = expectedBytes;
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
            if (Files.getFileAttributeView(root, PosixFileAttributeView.class, NOFOLLOW) != null) {
                try (FileChannel directory = FileChannel.open(root, StandardOpenOption.READ, NOFOLLOW)) {
                    directory.force(true);
                }
            }
            return digest;
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    public InputStream open(String digest) throws IOException {
        Path file = objectPath(digest);
        if (!Files.isRegularFile(file, NOFOLLOW)) throw new IOException("Package object is unavailable");
        return Files.newInputStream(file, StandardOpenOption.READ, NOFOLLOW);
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
