package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** One private copy of a retained package. The caller owns its lifetime and must close it. */
public final class PreviousPackageSnapshot implements AutoCloseable {
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private static final String TEMP_PREFIX = ".previous-package-";
    private static final String TEMP_SUFFIX = ".part";
    private static final Pattern TEMP_NAME = Pattern.compile(
            Pattern.quote(TEMP_PREFIX) + "[0-9]+" + Pattern.quote(TEMP_SUFFIX));
    private static final int BUFFER_BYTES = 64 * 1024;
    private final Path file;
    private final BasicFileAttributes identity;
    private final String digest;

    private PreviousPackageSnapshot(Path file, BasicFileAttributes identity, String digest) {
        this.file = file;
        this.identity = identity;
        this.digest = digest;
    }

    public static PreviousPackageSnapshot prepare(Path source, boolean frontend, Path staging, BooleanSupplier eligible)
            throws IOException {
        requireEligible(eligible);
        requireStagingDirectory(staging);
        BasicFileAttributes original = canonicalAttributes(source);
        if (frontend ? !original.isDirectory() : !original.isRegularFile()) {
            throw new IOException("Unexpected retained package type");
        }
        Path pending = Files.createTempFile(staging, TEMP_PREFIX, TEMP_SUFFIX);
        MessageDigest hash = sha256Digest();
        try {
            try (DigestOutputStream output = new DigestOutputStream(Files.newOutputStream(pending, NOFOLLOW), hash)) {
                if (frontend) {
                    try (ZipOutputStream zip = new ZipOutputStream(output)) {
                        archive(source, zip, eligible);
                    }
                } else {
                    copyRegularFile(source, original, output, eligible);
                }
            }
            requireEligible(eligible);
            requireUnchanged(source, original);
            return new PreviousPackageSnapshot(pending, canonicalAttributes(pending), hex(hash.digest()));
        } catch (IOException | RuntimeException unavailable) {
            try { Files.deleteIfExists(pending); }
            catch (IOException cleanup) { unavailable.addSuppressed(cleanup); }
            throw unavailable;
        }
    }

    /** Used at node startup while holding the exclusive maintenance work-directory lock. */
    public static void removeAbandoned(Path staging) throws IOException {
        requireStagingDirectory(staging);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(staging,
                entry -> TEMP_NAME.matcher(entry.getFileName().toString()).matches())) {
            for (Path part : files) {
                if (Files.isRegularFile(part, NOFOLLOW)) Files.deleteIfExists(part);
            }
        }
    }

    private static void requireStagingDirectory(Path staging) throws IOException {
        if (!staging.equals(staging.toRealPath()) || !Files.isDirectory(staging, NOFOLLOW)) {
            throw new IOException("Expected a private package staging directory");
        }
    }

    public long sizeBytes() { return identity.size(); }
    public String sha256() { return digest; }

    public void transferTo(OutputStream output, BooleanSupplier eligible) throws IOException {
        copyRegularFile(file, identity, output, eligible);
    }

    @Override public void close() throws IOException { Files.deleteIfExists(file); }

    private static void archive(Path root, ZipOutputStream output, BooleanSupplier eligible) throws IOException {
        Map<Path, BasicFileAttributes> directories = new HashMap<>();
        byte[] buffer = new byte[BUFFER_BYTES];
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                requireEligible(eligible);
                BasicFileAttributes selected = canonicalAttributes(dir);
                if (!selected.isDirectory()) throw new IOException("Retained frontend directory changed");
                directories.put(dir, selected);
                ZipEntry directory = new ZipEntry(dir.equals(root) ? "webapp/" : entryName(root, dir) + "/");
                directory.setTime(selected.lastModifiedTime().toMillis());
                output.putNextEntry(directory);
                output.closeEntry();
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                requireEligible(eligible);
                BasicFileAttributes selected = canonicalAttributes(file);
                if (!attrs.isRegularFile() || !selected.isRegularFile()) {
                    throw new IOException("Unsupported entry in retained frontend tree");
                }
                ZipEntry entry = new ZipEntry(entryName(root, file));
                entry.setTime(selected.lastModifiedTime().toMillis());
                output.putNextEntry(entry);
                copyRegularFile(file, selected, output, eligible, buffer);
                output.closeEntry();
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                requireUnchanged(dir, directories.remove(dir));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String entryName(Path root, Path entry) throws IOException {
        StringBuilder name = new StringBuilder("webapp");
        for (Path part : root.relativize(entry)) {
            String segment = part.toString();
            if (segment.indexOf('\\') >= 0 || segment.chars().anyMatch(Character::isISOControl)) {
                throw new IOException("Invalid retained frontend entry name");
            }
            name.append('/').append(segment);
        }
        return name.toString();
    }

    private static void copyRegularFile(Path file, BasicFileAttributes selected, OutputStream output,
                                        BooleanSupplier eligible) throws IOException {
        copyRegularFile(file, selected, output, eligible, new byte[BUFFER_BYTES]);
    }

    private static void copyRegularFile(Path file, BasicFileAttributes selected, OutputStream output,
                                        BooleanSupplier eligible, byte[] buffer) throws IOException {
        requireEligible(eligible);
        requireUnchanged(file, selected);
        long remaining = selected.size();
        try (InputStream input = Files.newInputStream(file, StandardOpenOption.READ, NOFOLLOW)) {
            while (remaining > 0) {
                requireEligible(eligible);
                int read = input.read(buffer, 0, (int)Math.min(buffer.length, remaining));
                if (read <= 0) throw new IOException("Retained package shrank during read");
                output.write(buffer, 0, read);
                remaining -= read;
            }
            if (input.read() != -1) throw new IOException("Retained package grew during read");
        }
        requireEligible(eligible);
        requireUnchanged(file, selected);
    }

    private static BasicFileAttributes canonicalAttributes(Path path) throws IOException {
        if (!path.equals(path.toRealPath())) throw new IOException("Retained package moved outside its registered path");
        return Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
    }

    private static void requireUnchanged(Path path, BasicFileAttributes before) throws IOException {
        BasicFileAttributes after = canonicalAttributes(path);
        if (!Objects.equals(before.fileKey(), after.fileKey()) || before.isDirectory() != after.isDirectory()
                || before.isRegularFile() != after.isRegularFile() || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())) {
            throw new IOException("Retained package changed during read");
        }
    }

    private static void requireEligible(BooleanSupplier eligible) throws IOException {
        if (Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) {
            throw new IOException("Previous package read is no longer active");
        }
    }

    private static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String hex(byte[] digest) {
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            result.append(Character.forDigit((value & 255) >>> 4, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }
}
