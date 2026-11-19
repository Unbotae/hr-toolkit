package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Enumeration;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** Prepares a front-end tree on the destination filesystem without changing the live directory. */
final class FrontendPackageStaging {
    private static final int MAX_ENTRIES = 500_000;
    private static final int MAX_DEPTH = 64;

    private FrontendPackageStaging() { }

    /** The returned payload is inside a private wrapper. The caller owns that wrapper and its cleanup. */
    static Path prepare(Path archive, Path parent, long expandedLimit, Set<PosixFilePermission> directoryMode,
                        Set<PosixFilePermission> fileMode, BooleanSupplier eligible) throws IOException {
        requireEligible(eligible);
        if (expandedLimit < 1) throw new IllegalArgumentException("Invalid package expansion limit");
        if (!directoryMode.containsAll(PosixFilePermissions.fromString("rwx------"))
                || !fileMode.contains(PosixFilePermission.OWNER_READ)) {
            throw new IllegalArgumentException("Publication owner requires directory access and file read permission");
        }
        if (!parent.isAbsolute() || !parent.equals(parent.toRealPath()) || !Files.isDirectory(parent)) {
            throw new IOException("Expected the canonical local publication parent");
        }
        Path wrapper = Files.createTempDirectory(parent, ".hr-toolkit-stage-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            Path payload = Files.createDirectory(wrapper.resolve("payload"));
            extract(archive, payload, expandedLimit, eligible);
            Path webapp = payload.resolve("webapp");
            try (java.nio.file.DirectoryStream<Path> children = Files.newDirectoryStream(payload)) {
                java.util.Iterator<Path> entries = children.iterator();
                if (entries.hasNext() && webapp.equals(entries.next()) && !entries.hasNext() && Files.isDirectory(webapp)) {
                    payload = webapp;
                }
            }
            applyModes(payload, directoryMode, fileMode, eligible);
            return payload;
        } catch (IOException | RuntimeException failure) {
            try {
                removeTree(wrapper);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** A rollback stages a copy without consuming the historical tree. */
    static Path copyRetained(Path source, Path parent, long expandedLimit, Set<PosixFilePermission> directoryMode,
                             Set<PosixFilePermission> fileMode, BooleanSupplier eligible) throws IOException {
        requireEligible(eligible);
        Path wrapper = Files.createTempDirectory(parent, ".hr-toolkit-stage-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path payload = wrapper.resolve("payload");
        try {
            Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
                private final byte[] buffer = new byte[64 * 1024];
                private long remaining = expandedLimit;
                private int entries;

                private Path destination(Path path) throws IOException {
                    requireEligible(eligible);
                    Path relative = source.relativize(path);
                    if (++entries > MAX_ENTRIES || relative.getNameCount() > MAX_DEPTH) {
                        throw new IOException("Retained frontend tree exceeds staging limits");
                    }
                    return payload.resolve(relative);
                }

                @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                    Files.createDirectory(destination(path));
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                    Path output = destination(path);
                    if (attrs.isSymbolicLink()) {
                        Files.copy(path, output, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
                    } else {
                        if (!attrs.isRegularFile() || attrs.size() > remaining) {
                            throw new IOException("Retained frontend file exceeds staging limits or has an unsupported type");
                        }
                        copyFile(path, output, attrs.size());
                        remaining -= attrs.size();
                    }
                    return FileVisitResult.CONTINUE;
                }

                private void copyFile(Path path, Path output, long expected) throws IOException {
                    try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                         OutputStream out = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        long left = expected;
                        while (left > 0) {
                            requireEligible(eligible);
                            int size = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                            if (size <= 0) throw new IOException("Retained frontend file changed during staging");
                            out.write(buffer, 0, size);
                            left -= size;
                        }
                        if (in.read() != -1) throw new IOException("Retained frontend file changed during staging");
                    }
                }
            });
            applyModes(payload, directoryMode, fileMode, eligible);
            return payload;
        } catch (IOException | RuntimeException failure) {
            try { removeTree(wrapper); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static void removeTree(Path root) throws IOException {
        if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void requireEligible(BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean()) throw new IOException("Publication eligibility expired");
    }

    private static void extract(Path archive, Path payload, long remaining, BooleanSupplier eligible) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        Charset charset = entryNameCharset(archive, eligible);
        try (ZipFile zip = new ZipFile(archive.toFile(), charset)) {
            if (zip.size() < 1 || zip.size() > MAX_ENTRIES) throw new IOException("Invalid ZIP entry count");
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                requireEligible(eligible);
                ZipEntry entry = entries.nextElement();
                Path destination = resolveEntry(payload, entry.getName(), entry.isDirectory());
                if (entry.isDirectory()) {
                    Files.createDirectories(destination);
                    continue;
                }
                Files.createDirectories(destination.getParent());
                try (InputStream in = zip.getInputStream(entry);
                     OutputStream out = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW,
                             StandardOpenOption.WRITE)) {
                    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                    long bytes = 0;
                    int count;
                    while ((count = in.read(buffer)) != -1) {
                        requireEligible(eligible);
                        if (count > remaining) throw new IOException("Expanded package exceeds configured limit");
                        out.write(buffer, 0, count);
                        crc.update(buffer, 0, count);
                        bytes += count;
                        remaining -= count;
                    }
                    if (bytes != entry.getSize() || crc.getValue() != entry.getCrc()) {
                        throw new IOException("Invalid ZIP member");
                    }
                }
            }
        }
    }

    private static Charset entryNameCharset(Path archive, BooleanSupplier eligible) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8)) {
            if (zip.size() > MAX_ENTRIES) throw new IOException("Invalid ZIP entry count");
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                requireEligible(eligible);
                try {
                    entries.nextElement();
                } catch (IllegalArgumentException malformedUtf8) {
                    return Charset.forName("GBK");
                }
            }
            return StandardCharsets.UTF_8;
        } catch (ZipException malformedArchiveOrName) {
            // Newer ZIP implementations can report a name decoding error when opening the archive.
            return Charset.forName("GBK");
        }
    }

    private static Path resolveEntry(Path payload, String name, boolean directory) throws IOException {
        String path = directory ? name.substring(0, name.length() - 1) : name;
        String[] parts = path.split("/", -1);
        if (parts.length > MAX_DEPTH || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0
                || path.chars().anyMatch(Character::isISOControl)) throw new IOException("Unsafe ZIP member path");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) throw new IOException("Unsafe ZIP member path");
        }
        return payload.resolve(path);
    }

    private static void applyModes(Path payload, Set<PosixFilePermission> directories, Set<PosixFilePermission> files,
                                   BooleanSupplier eligible)
            throws IOException {
        Files.walkFileTree(payload, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                requireEligible(eligible);
                if (!attributes.isSymbolicLink()) Files.setPosixFilePermissions(file, files);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                requireEligible(eligible);
                Files.setPosixFilePermissions(dir, directories);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
