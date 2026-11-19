package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.BackupDownloadFrames;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

final class BackupArtifact {
    private static final String PROCESS_LOG = "process.log";
    private static final String MARKER = ".artifact-delete.json";
    private static final String QUARANTINE_PREFIX = ".artifact-quarantine-";
    private static final String READY = "ready.json";
    private static final String LOCK = ".artifact.lock";
    private static final Pattern TOKEN = Pattern.compile("[a-f0-9]{64}");
    private static final Set<Path> LOCAL_LOCKS = Collections.synchronizedSet(new HashSet<>());

    private enum State { AVAILABLE, DELETE_PENDING, REMOVED }
    enum Deletion { REMOVED, ARTIFACT_UNAVAILABLE, ARTIFACT_BUSY }

    private BackupArtifact() { }

    static Snapshot inspect(IndependentBackupPlan plan, UserPrincipal owner, Path attempt,
                            BackupCatalogue.Entry entry) throws IOException {
        if (entry.artifactIdentity == null) throw new IOException("Backup artifact predates recorded identity");
        BackupFiles.FileIdentity log = BackupFiles.privateFileIfPresent(attempt.resolve(PROCESS_LOG), owner);
        String publication = sha256("hr-toolkit-backup-publication-v1\0" + plan.mailboxIdentity() + "\0"
                + attempt.getFileName() + "\0" + entry.statusVersion + "\0" + (log == null ? "" : log.version));
        BackupFiles.FileIdentity dump = BackupFiles.privateFileIfPresent(attempt.resolve(entry.artifactName), owner);
        Marker marker = readMarker(attempt.resolve(MARKER), owner, publication);
        if (marker == null) {
            requirePublished(entry, dump);
            return new Snapshot(State.AVAILABLE, publication, artifactToken(publication, dump), null, dump, null, false,
                    entry.artifactName);
        }

        Path quarantine = attempt.resolve(marker.quarantine);
        BackupFiles.FileIdentity staged = null;
        String ready = null;
        if (!Files.notExists(quarantine, LinkOption.NOFOLLOW_LINKS)) {
            BackupFiles.requireDirectory(quarantine, owner);
            staged = BackupFiles.privateFileIfPresent(quarantine.resolve(entry.artifactName), owner);
            ready = readReady(quarantine.resolve(READY), owner, marker.token);
        }
        if (dump != null) {
            requirePublished(entry, dump);
            if (staged != null || ready != null || !marker.token.equals(artifactToken(publication, dump))) {
                throw new IOException("Backup artifact no longer matches marker");
            }
        } else if (staged != null) {
            requirePublished(entry, staged);
            if (ready != null && !ready.equals(stagedVersion(staged))) {
                throw new IOException("Quarantined backup artifact changed");
            }
        } else if (ready == null) {
            throw new IOException("Missing durable proof of backup artifact removal");
        }
        State state = dump == null && staged == null ? State.REMOVED : State.DELETE_PENDING;
        return new Snapshot(state, publication, marker.token, marker, dump, staged, ready != null, entry.artifactName);
    }

    private static void requirePublished(BackupCatalogue.Entry entry, BackupFiles.FileIdentity file) throws IOException {
        if (!entry.artifactIdentity.matches(file)) throw new IOException("Backup artifact differs from publication");
    }

    private static String artifactToken(String publication, BackupFiles.FileIdentity file) {
        return sha256("hr-toolkit-backup-artifact-v1\0" + publication + "\0" + file.version);
    }

    private static String stagedVersion(BackupFiles.FileIdentity file) {
        return sha256("hr-toolkit-backup-quarantine-v1\0" + file.version);
    }

    /**
     * Reads within the backup identity's private directory. Every application writer of a published
     * attempt must hold its attempt lock. The caller owns this handle and its destination deadline.
     */
    static Download openDownload(IndependentBackupPlan plan, Reference reference, BooleanSupplier eligible)
            throws IOException {
        requireDownloadEligibility(eligible);
        UserPrincipal owner = BackupCatalogue.requireOwner(plan);
        Path attempt = BackupCatalogue.requireUnverifiedAttempt(plan, owner, reference.attemptId);
        AttemptLock lock = tryLock(attempt, owner);
        if (lock == null) throw new IOException("Backup artifact is busy");
        try {
            Snapshot current = readCurrent(plan, reference, owner, lock);
            if (current.state != State.AVAILABLE || !reference.token.equals(current.token)) {
                throw new IOException("Backup artifact is unavailable");
            }
            Path name = lock.name(current.artifactName);
            requireEntry(lock.directory, name, current.dump);
            LinuxBackupFile input = LinuxBackupFile.open(lock.directory, name, owner, current.dump);
            try {
                Download download = new Download(lock, name, input, current.dump, owner, eligible);
                download.verify();
                return download;
            } catch (IOException | RuntimeException | Error failure) {
                try { input.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        } catch (IOException | RuntimeException | Error failure) {
            try { lock.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static void requireDownloadEligibility(BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean()) throw new IOException("Backup download is no longer authorized");
    }

    static final class Download implements AutoCloseable {
        private final AttemptLock lock;
        private final Path name;
        private final LinuxBackupFile input;
        private final BackupFiles.FileIdentity identity;
        private final UserPrincipal owner;
        private final BooleanSupplier eligible;
        private boolean started;
        private boolean closed;

        private Download(AttemptLock lock, Path name, LinuxBackupFile input, BackupFiles.FileIdentity identity,
                         UserPrincipal owner, BooleanSupplier eligible) {
            this.lock = lock;
            this.name = name;
            this.input = input;
            this.identity = identity;
            this.owner = owner;
            this.eligible = eligible;
        }

        long size() { return identity.size; }

        void transferFramedTo(OutputStream destination, byte[] requestDigest) throws IOException {
            BackupDownloadFrames.Writer frames = new BackupDownloadFrames.Writer(destination, size(), requestDigest, eligible);
            transferTo(frames);
            frames.finish();
        }

        void transferTo(OutputStream destination) throws IOException {
            if (started || closed) throw new IOException("Backup download is no longer available");
            started = true;
            byte[] buffer = new byte[64 * 1024];
            long offset = 0;
            while (offset < size()) {
                verify();
                int read = input.read(offset, buffer, (int) Math.min(buffer.length, size() - offset));
                if (read <= 0) throw new IOException("Backup artifact ended before its recorded size");
                verify();
                destination.write(buffer, 0, read);
                offset += read;
            }
            verify();
        }

        private void verify() throws IOException {
            requireDownloadEligibility(eligible);
            lock.verifyDirectory();
            input.verify(owner, identity);
            if (!identity.version.equals(BackupFiles.privateFileIdentity(lock.attempt.resolve(name), owner).version)) {
                throw new IOException("Backup artifact changed during download");
            }
            requireEntry(lock.directory, name, identity);
        }

        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            try (AttemptLock held = lock) {
                input.close();
            }
        }
    }

    static Deletion delete(IndependentBackupPlan plan, Reference reference, BooleanSupplier eligible) throws IOException {
        if (reference.mysql && !plan.mysql()) {
            return Deletion.ARTIFACT_UNAVAILABLE;
        }
        UserPrincipal owner;
        Path attempt;
        AttemptLock lock;
        try {
            owner = BackupCatalogue.requireOwner(plan);
            attempt = BackupCatalogue.requireUnverifiedAttempt(plan, owner, reference.attemptId);
            if (BackupCatalogue.requireUnverifiedStatus(plan, owner, attempt).artifactIdentity == null) {
                return Deletion.ARTIFACT_UNAVAILABLE;
            }
            lock = tryLock(attempt, owner);
        } catch (IOException unsafe) {
            return Deletion.ARTIFACT_UNAVAILABLE;
        }
        if (lock == null) return Deletion.ARTIFACT_BUSY;
        try (AttemptLock ignored = lock) {
            Snapshot original;
            try {
                original = readCurrent(plan, reference, owner, lock);
            } catch (IOException unsafe) {
                return Deletion.ARTIFACT_UNAVAILABLE;
            }
            if (!reference.token.equals(original.token) || !eligible.getAsBoolean()) return Deletion.ARTIFACT_UNAVAILABLE;
            if (original.marker == null) {
                writeMarker(lock, original);
                // Commit the intent before the source name may change.
                lock.sync();
            }
            Snapshot current = readCurrent(plan, reference, owner, lock);
            if (current.marker == null || !reference.token.equals(current.token)) {
                throw new IOException("Backup artifact deletion intent changed");
            }
            try (Staging stage = Staging.open(lock, owner, current.marker, current.state != State.REMOVED)) {
                if (current.state == State.REMOVED) {
                    // A prior unlink may have completed before its caller could sync the directory or send a reply.
                    stage.sync();
                    return Deletion.REMOVED;
                }
                removeQuarantined(plan, reference, owner, lock, stage, current, eligible);
                return Deletion.REMOVED;
            }
        }
    }

    private static void removeQuarantined(IndependentBackupPlan plan, Reference reference, UserPrincipal owner,
                                          AttemptLock lock, Staging stage, Snapshot current, BooleanSupplier eligible)
            throws IOException {
        Path dumpName = lock.name(current.artifactName);
        if (current.dump != null) {
            lock.verifyDirectory();
            stage.verifyDirectory();
            requireEntry(lock.directory, dumpName, current.dump);
            requireEligible(eligible);
            requireAbsent(stage.directory, dumpName);
            // The attempt lock serializes all writers. The unique private destination is never reused for another intent.
            lock.directory.move(dumpName, stage.directory, dumpName);
        }
        // Persist both sides of the move before writing the proof that permits an eventual unlink.
        stage.sync();
        lock.sync();
        Snapshot staged = requireStaged(plan, reference, owner, lock, stage);
        if (!staged.ready) {
            ObjectNode proof = IndependentBackupPlan.JSON.createObjectNode().put("version", 1)
                    .put("artifactToken", staged.token).put("stagedSha256", stagedVersion(staged.staged));
            writeProof(stage.directory, lock.name(READY), proof);
            stage.sync();
        }
        Snapshot ready = requireStaged(plan, reference, owner, lock, stage);
        if (!ready.ready) throw new IOException("Backup artifact removal is not durably prepared");
        BackupFiles.FileIdentity latest = BackupFiles.privateFileIdentity(stage.path.resolve(dumpName), owner);
        if (!ready.staged.version.equals(latest.version)) throw new IOException("Quarantined backup artifact changed");
        requireEntry(stage.directory, dumpName, latest);
        requireEligible(eligible);
        stage.directory.deleteFile(dumpName);
        stage.sync();
    }

    private static Snapshot requireStaged(IndependentBackupPlan plan, Reference reference, UserPrincipal owner,
                                          AttemptLock lock, Staging stage) throws IOException {
        Snapshot snapshot = readCurrent(plan, reference, owner, lock);
        stage.verifyDirectory();
        if (snapshot.state != State.DELETE_PENDING || snapshot.staged == null || !reference.token.equals(snapshot.token)
                || !stage.path.getFileName().toString().equals(snapshot.marker.quarantine)) {
            throw new IOException("Quarantined backup artifact does not match the deletion intent");
        }
        return snapshot;
    }

    private static void requireEligible(BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean()) throw new IOException("Backup artifact deletion expired");
    }

    private static Snapshot readCurrent(IndependentBackupPlan plan, Reference reference, UserPrincipal owner,
                                        AttemptLock lock) throws IOException {
        Path attempt = BackupCatalogue.requireUnverifiedAttempt(plan, owner, reference.attemptId);
        lock.verifyDirectory();
        BackupCatalogue.Entry entry = BackupCatalogue.requireUnverifiedStatus(plan, owner, attempt);
        if (reference.zip != entry.summary.has("artifactFormat")) throw new IOException("Backup artifact format differs");
        Snapshot snapshot = inspect(plan, owner, attempt, entry);
        lock.verifyDirectory();
        return snapshot;
    }

    private static Marker readMarker(Path file, UserPrincipal owner, String publication) throws IOException {
        try {
            JsonNode data = readProof(file, owner, Arrays.asList("version", "publication", "artifactToken", "quarantine"));
            if (data == null) return null;
            String token = IndependentBackupPlan.text(data, "artifactToken");
            String quarantine = IndependentBackupPlan.text(data, "quarantine");
            if (TOKEN.matcher(token).matches() && publication.equals(IndependentBackupPlan.text(data, "publication"))
                    && quarantine.startsWith(QUARANTINE_PREFIX)
                    && BackupCatalogue.isAttemptId(quarantine.substring(QUARANTINE_PREFIX.length()))) {
                return new Marker(token, quarantine);
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid artifact deletion marker", invalid);
        }
        throw new IOException("Invalid artifact deletion marker");
    }

    private static String readReady(Path file, UserPrincipal owner, String token) throws IOException {
        try {
            JsonNode data = readProof(file, owner, Arrays.asList("version", "artifactToken", "stagedSha256"));
            if (data == null) return null;
            String staged = IndependentBackupPlan.text(data, "stagedSha256");
            if (token.equals(IndependentBackupPlan.text(data, "artifactToken")) && TOKEN.matcher(staged).matches()) {
                return staged;
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid backup removal proof", invalid);
        }
        throw new IOException("Invalid backup removal proof");
    }

    private static JsonNode readProof(Path file, UserPrincipal owner, List<String> fields) throws IOException {
        BackupFiles.FileIdentity identity = BackupFiles.privateFileIfPresent(file, owner);
        if (identity == null) return null;
        JsonNode data = IndependentBackupPlan.object(BackupFiles.readPrivateFile(file, owner), fields);
        if (data.path("version").isInt() && data.path("version").intValue() == 1
                && identity.version.equals(BackupFiles.privateFileIdentity(file, owner).version)) return data;
        throw new IOException("Invalid backup artifact proof");
    }

    private static void writeMarker(AttemptLock lock, Snapshot snapshot) throws IOException {
        lock.verifyDirectory();
        ObjectNode marker = IndependentBackupPlan.JSON.createObjectNode().put("version", 1)
                .put("publication", snapshot.publication).put("artifactToken", snapshot.token)
                .put("quarantine", QUARANTINE_PREFIX + UUID.randomUUID());
        writeProof(lock.directory, lock.name(MARKER), marker);
    }

    private static void writeProof(SecureDirectoryStream<Path> directory, Path name, ObjectNode proof) throws IOException {
        Path temporary = name.getFileSystem().getPath(".artifact-proof-" + UUID.randomUUID() + ".tmp");
        BackupFiles.createPrivateFile(directory, temporary, IndependentBackupPlan.JSON.writeValueAsBytes(proof));
        requireAbsent(directory, name);
        directory.move(temporary, directory, name);
    }

    private static void requireAbsent(SecureDirectoryStream<Path> directory, Path name) throws IOException {
        try {
            entryKey(directory, name);
        } catch (NoSuchFileException absent) {
            return;
        }
        throw new FileAlreadyExistsException(name.toString());
    }

    private static void requireEntry(SecureDirectoryStream<Path> directory, Path name, BackupFiles.FileIdentity identity)
            throws IOException {
        if (!identity.key.equals(entryKey(directory, name))) throw new IOException("Backup artifact entry changed");
    }

    private static Object entryKey(SecureDirectoryStream<Path> directory, Path name) throws IOException {
        return directory.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .readAttributes().fileKey();
    }

    private static String sha256(String text) {
        return BackupFiles.sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    static AttemptLock tryLock(Path attempt, UserPrincipal owner) throws IOException {
        if (!LOCAL_LOCKS.add(attempt)) return null;
        DirectoryStream<Path> stream = null;
        SeekableByteChannel channel = null;
        boolean acquired = false;
        try {
            BackupFiles.requireDirectory(attempt, owner);
            Object key = BackupFiles.attributes(attempt).fileKey();
            if (key == null) throw new IOException("Backup attempt identity unavailable");
            stream = Files.newDirectoryStream(attempt);
            if (!(stream instanceof SecureDirectoryStream)) throw new IOException("Secure directory handles unavailable");
            SecureDirectoryStream<Path> directory = (SecureDirectoryStream<Path>) stream;
            if (!key.equals(directory.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey())) {
                throw new IOException("Backup attempt changed");
            }
            Path lockName = attempt.getFileSystem().getPath(LOCK);
            try {
                BackupFiles.createPrivateFile(directory, lockName, new byte[0]);
            } catch (FileAlreadyExistsException existing) {
                // Keep a stable inode for all operations that hold the attempt lock.
            }
            BackupFiles.FileIdentity lockFile = BackupFiles.privateFileIdentity(attempt.resolve(lockName), owner);
            Set<OpenOption> options = new HashSet<>(Arrays.asList(StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS));
            channel = directory.newByteChannel(lockName, options);
            FileLock lease = BackupFiles.fileChannel(channel).tryLock();
            if (lease == null) return null;
            AttemptLock result = new AttemptLock(attempt, key, directory, channel, lease);
            result.verifyDirectory();
            if (!lockFile.key.equals(result.entryKey(lockName))
                    || !lockFile.version.equals(BackupFiles.privateFileIdentity(attempt.resolve(lockName), owner).version)) {
                throw new IOException("Backup attempt lock changed");
            }
            acquired = true;
            return result;
        } catch (OverlappingFileLockException busy) {
            return null;
        } finally {
            if (!acquired) closeLock(attempt, stream, channel);
        }
    }

    private static void closeLock(Path attempt, DirectoryStream<Path> directory, SeekableByteChannel channel)
            throws IOException {
        try {
            if (channel != null) channel.close();
        } finally {
            try {
                if (directory != null) directory.close();
            } finally {
                LOCAL_LOCKS.remove(attempt);
            }
        }
    }

    static final class AttemptLock implements AutoCloseable {
        final Path attempt;
        final Object key;
        final SecureDirectoryStream<Path> directory;
        final SeekableByteChannel channel;
        final FileLock lease;

        AttemptLock(Path attempt, Object key, SecureDirectoryStream<Path> directory, SeekableByteChannel channel,
                    FileLock lease) {
            this.attempt = attempt;
            this.key = key;
            this.directory = directory;
            this.channel = channel;
            this.lease = lease;
        }

        Path name(String filename) {
            return attempt.getFileSystem().getPath(filename);
        }

        Object entryKey(Path filename) throws IOException {
            return BackupArtifact.entryKey(directory, filename);
        }

        void verifyDirectory() throws IOException {
            if (!Objects.equals(key, BackupFiles.attributes(attempt).fileKey())) throw new IOException("Backup attempt changed");
        }

        void sync() throws IOException {
            BackupFiles.syncDirectory(directory, name("."));
        }

        @Override public void close() throws IOException {
            try {
                lease.release();
            } finally {
                closeLock(attempt, directory, channel);
            }
        }
    }

    private static final class Staging implements AutoCloseable {
        final Path path;
        final Object key;
        final SecureDirectoryStream<Path> directory;

        private Staging(Path path, Object key, SecureDirectoryStream<Path> directory) {
            this.path = path;
            this.key = key;
            this.directory = directory;
        }

        static Staging open(AttemptLock lock, UserPrincipal owner, Marker marker, boolean create) throws IOException {
            lock.verifyDirectory();
            Path name = lock.name(marker.quarantine);
            Path path = lock.attempt.resolve(name);
            if (create) BackupFiles.ensureDirectory(path, owner);
            else BackupFiles.requireDirectory(path, owner);
            Object key = BackupFiles.attributes(path).fileKey();
            if (key == null || !key.equals(lock.entryKey(name))) throw new IOException("Backup quarantine changed");
            SecureDirectoryStream<Path> directory = lock.directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS);
            Staging result = new Staging(path, key, directory);
            try {
                result.verifyDirectory();
                return result;
            } catch (IOException unsafe) {
                directory.close();
                throw unsafe;
            }
        }

        void verifyDirectory() throws IOException {
            if (!key.equals(BackupFiles.attributes(path).fileKey())
                    || !key.equals(directory.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey())) {
                throw new IOException("Backup quarantine changed");
            }
        }

        void sync() throws IOException {
            BackupFiles.syncDirectory(directory, path.getFileSystem().getPath("."));
        }

        @Override public void close() throws IOException {
            directory.close();
        }
    }

    private static final class Marker {
        final String token;
        final String quarantine;

        Marker(String token, String quarantine) {
            this.token = token;
            this.quarantine = quarantine;
        }
    }

    static final class Reference {
        final String attemptId;
        final String token;

        final boolean mysql;

        final boolean zip;

        private Reference(String attemptId, String token, boolean mysql, boolean zip) {
            this.zip = zip;
            this.mysql = mysql;
            this.attemptId = attemptId;
            this.token = token;
        }

        static Reference parse(JsonNode raw) {
            JsonNode data = IndependentBackupPlan.validateObject(raw, Arrays.asList("attemptId", "artifactToken", "databaseType", "artifactFormat"));
            String attemptId = IndependentBackupPlan.text(data, "attemptId");
            String token = IndependentBackupPlan.text(data, "artifactToken");
            if (!BackupCatalogue.isAttemptId(attemptId) || !TOKEN.matcher(token).matches()) {
                throw new IllegalArgumentException("Invalid backup artifact reference");
            }
            boolean mysql = data.has("databaseType");
            if (mysql && !"MYSQL".equals(IndependentBackupPlan.text(data, "databaseType"))) {
                throw new IllegalArgumentException("Invalid backup artifact type");
            }
            boolean zip = data.has("artifactFormat");
            if (zip && (mysql || !"ZIP".equals(IndependentBackupPlan.text(data, "artifactFormat")))) {
                throw new IllegalArgumentException("Invalid backup artifact format");
            }
            return new Reference(attemptId, token, mysql, zip);
        }
    }

    static final class Snapshot {
        final State state;
        final String publication;
        final String token;
        final Marker marker;
        final BackupFiles.FileIdentity dump;
        final BackupFiles.FileIdentity staged;
        final boolean ready;
        final String artifactName;

        Snapshot(State state, String publication, String token, Marker marker, BackupFiles.FileIdentity dump,
                 BackupFiles.FileIdentity staged, boolean ready, String artifactName) {
            this.state = state;
            this.publication = publication;
            this.token = token;
            this.marker = marker;
            this.dump = dump;
            this.staged = staged;
            this.ready = ready;
            this.artifactName = artifactName;
        }

        void addTo(ObjectNode summary) {
            summary.put("artifactState", state.name());
            if (state != State.REMOVED) summary.put("artifactToken", token);
        }
    }
}
