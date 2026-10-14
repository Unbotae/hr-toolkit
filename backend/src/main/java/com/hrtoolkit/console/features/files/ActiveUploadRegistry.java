package com.hrtoolkit.console.features.files;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.UUID;

/** Owns only explicitly journaled upload fragments, never a directory-wide cleanup. */
final class ActiveUploadRegistry {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private final Path root, realRoot;
    private final String rootKey, rootCreated;

    ActiveUploadRegistry(Path workDir) throws IOException {
        if (workDir == null) {
            root = null; realRoot = null; rootKey = null; rootCreated = null;
        } else {
            root = workDir.toAbsolutePath().normalize().resolve("file-transfers/active-uploads");
            Files.createDirectories(root);
            realRoot = root.toRealPath();
            BasicFileAttributes attributes = attributes(realRoot);
            rootKey = key(attributes); rootCreated = attributes.creationTime().toString();
            checkRoot();
        }
    }

    Entry create(String id, Path target, String executor, Instant started) throws IOException {
        Entry entry = new Entry();
        entry.version = 1; entry.id = id; entry.target = target.toString();
        Path parent = target.getParent();
        entry.parent = parent.toString(); entry.realParent = parent.toRealPath().toString();
        BasicFileAttributes parentAttributes = attributes(Paths.get(entry.realParent));
        entry.parentKey = key(parentAttributes); entry.parentCreated = parentAttributes.creationTime().toString();
        entry.temporary = parent.resolve(".hr-upload-" + id + ".part").toString();
        entry.executor = executor; entry.startedAt = started.toString();
        boolean registered = false, created = false;
        try {
            checkParent(entry);
            if (root != null) { write(entry, false); registered = true; }
            Files.createFile(Paths.get(entry.temporary));
            created = true;
            BasicFileAttributes attributes = attributes(Paths.get(entry.temporary));
            entry.fileKey = key(attributes); entry.created = attributes.creationTime().toString();
            verify(entry);
            if (root != null) write(entry, true);
            return entry;
        } catch (IOException | RuntimeException exception) {
            String failure = created ? clean(entry) : null;
            if (failure == null && registered) {
                try { forget(entry); } catch (IOException cleanupFailure) { exception.addSuppressed(cleanupFailure); }
            } else if (failure != null) exception.addSuppressed(new IOException(failure));
            throw exception;
        }
    }

    void recover(RecoveryRecorder recorder) throws IOException {
        if (root == null) return;
        checkRoot();
        try (DirectoryStream<Path> markers = Files.newDirectoryStream(root, "*.json")) {
            for (Path marker : markers) {
                Entry entry = null;
                String failure;
                try {
                    checkRoot();
                    BasicFileAttributes attributes = attributes(marker);
                    if (!attributes.isRegularFile() || attributes.size() > 65536L) {
                        throw new IOException("Invalid upload marker file");
                    }
                    try (InputStream input = Files.newInputStream(marker, NOFOLLOW)) {
                        entry = JSON.readValue(input, Entry.class);
                    }
                    validate(entry);
                    if (!marker.getFileName().toString().equals(entry.id + ".json")) {
                        throw new IOException("Upload marker UUID does not match");
                    }
                    failure = clean(entry);
                } catch (IOException | RuntimeException exception) {
                    // Untrusted metadata is not used even for the audit target.
                    entry = null;
                    failure = "Invalid upload marker: " + exception.getMessage();
                }
                recorder.record(entry, marker, failure);
                // Keep evidence if deletion OR audit persistence failed.
                if (failure == null) forget(entry);
            }
        }
    }

    void verify(Entry entry) throws IOException {
        validate(entry);
        checkParent(entry);
        BasicFileAttributes attributes = attributes(Paths.get(entry.temporary));
        if (!attributes.isRegularFile() || !sameIdentity(attributes, entry.fileKey, entry.created)) {
            throw new IOException("Upload fragment identity changed or is not a regular file");
        }
    }

    String clean(Entry entry) {
        try {
            validate(entry);
            checkParent(entry);
            Path temporary = Paths.get(entry.temporary);
            BasicFileAttributes attributes;
            try { attributes = attributes(temporary); }
            catch (NoSuchFileException missing) { return null; }
            if (!attributes.isRegularFile() || !sameIdentity(attributes, entry.fileKey, entry.created)) {
                throw new IOException("Upload fragment identity changed or is not a regular file");
            }
            checkParent(entry);
            Files.delete(temporary);
            return null;
        } catch (IOException | RuntimeException exception) {
            return exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
        }
    }

    void forget(Entry entry) throws IOException {
        if (root == null) return;
        checkRoot();
        Path marker = root.resolve(uuid(entry.id) + ".json");
        try {
            if (!attributes(marker).isRegularFile()) throw new IOException("Upload marker is not a regular file");
        } catch (NoSuchFileException missing) { return; }
        Files.delete(marker);
    }

    private void write(Entry entry, boolean replace) throws IOException {
        checkRoot();
        Path marker = root.resolve(uuid(entry.id) + ".json");
        Path output = replace ? root.resolve(entry.id + ".json.next") : marker;
        boolean created = false;
        try {
            try (FileChannel channel = FileChannel.open(output, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, NOFOLLOW)) {
                created = true;
                ByteBuffer bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(entry));
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            checkRoot();
            if (replace) {
                try { Files.move(output, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException exception) {
                    Files.move(output, marker, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException | RuntimeException exception) {
            if (created) {
                try { checkRoot(); Files.deleteIfExists(output); }
                catch (IOException cleanupFailure) { exception.addSuppressed(cleanupFailure); }
            }
            throw exception;
        }
    }

    private void checkRoot() throws IOException {
        if (!root.toRealPath().equals(realRoot) || !sameIdentity(attributes(realRoot), rootKey, rootCreated)) {
            throw new IOException("Upload registry directory changed");
        }
        if (!attributes(root).isDirectory()) throw new IOException("Upload registry must not be a link");
    }

    private static void validate(Entry entry) throws IOException {
        if (entry == null || entry.version != 1) throw new IOException("Unknown upload marker version");
        uuid(entry.id);
        Path parent = absolute(entry.parent);
        Path temporary = absolute(entry.temporary);
        Path target = absolute(entry.target);
        absolute(entry.realParent);
        if (!parent.equals(temporary.getParent()) || !parent.equals(target.getParent())
                || temporary.equals(target)
                || !temporary.getFileName().toString().equals(".hr-upload-" + entry.id + ".part")) {
            throw new IOException("Invalid upload fragment path");
        }
        Instant.parse(entry.startedAt);
    }

    private static void checkParent(Entry entry) throws IOException {
        Path parent = absolute(entry.parent), realParent = absolute(entry.realParent);
        if (!parent.toRealPath().equals(realParent)) throw new IOException("Upload parent link changed");
        BasicFileAttributes attributes = attributes(realParent);
        if (!attributes.isDirectory() || !sameIdentity(attributes, entry.parentKey, entry.parentCreated)) {
            throw new IOException("Upload parent directory identity changed");
        }
    }

    private static Path absolute(String value) throws IOException {
        if (value == null) throw new IOException("Missing upload path");
        Path path = Paths.get(value);
        if (!path.isAbsolute() || !path.normalize().equals(path)) throw new IOException("Upload path is not absolute and normalized");
        return path;
    }

    private static String uuid(String value) throws IOException {
        if (value == null || !UUID.fromString(value).toString().equals(value)) throw new IOException("Invalid upload UUID");
        return value;
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW);
    }

    private static String key(BasicFileAttributes attributes) {
        return attributes.fileKey() == null ? null : attributes.fileKey().toString();
    }

    static boolean sameIdentity(BasicFileAttributes attributes, String fileKey, String created) {
        // JDK 8 Unix may report mtime as creationTime; a stable fileKey takes precedence.
        if (fileKey != null) return fileKey.equals(key(attributes));
        return created != null && created.equals(attributes.creationTime().toString());
    }

    interface RecoveryRecorder { void record(Entry entry, Path marker, String failure); }

    static final class Entry {
        public int version;
        public String id, temporary, target, parent, realParent, parentKey, parentCreated;
        public String fileKey, created, executor, startedAt;
    }
}
