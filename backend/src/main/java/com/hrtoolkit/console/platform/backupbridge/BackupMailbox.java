package com.hrtoolkit.console.platform.backupbridge;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Two bounded message slots and a worker lock in a root-provisioned Linux directory. */
public final class BackupMailbox {
    public enum Side { MAINTENANCE, BACKUP }

    private static final int MODE_BITS = 07777;
    private static final int FILE_TYPE = 0170000;
    private static final int DIRECTORY = 0040000;
    private static final int REGULAR_FILE = 0100000;
    private static final int REQUEST_LIMIT = 8192;
    private static final int RESPONSE_LIMIT = 65536;
    private static final int MAGIC = 0x48424d31; // HBM1
    private static final int DIGEST_BYTES = 32;
    private static final int FRAME_HEADER = 2 * Integer.BYTES + DIGEST_BYTES;
    private static final int BINDING_BYTES = 2 * DIGEST_BYTES;
    private static final Pattern HEX_DIGEST = Pattern.compile("[0-9a-f]{64}");
    // Closing a second descriptor for the same inode can release this process's fcntl locks.
    private static final Set<Object> LOCAL_LOCKS = ConcurrentHashMap.newKeySet();

    private final Path root;
    private final Side side;
    private final FileIdentity rootIdentity;
    private final Slot request;
    private final Slot response;
    private final Slot worker;
    private final Slot binding;

    public BackupMailbox(Path root, Side side) throws IOException {
        if (!"Linux".equals(System.getProperty("os.name"))) {
            throw new IOException("Backup mailbox requires Linux");
        }
        if (root == null || !root.isAbsolute() || !root.equals(root.normalize()) || side == null) {
            throw new IOException("Backup mailbox requires an absolute normalized root and a role");
        }
        this.root = root;
        this.side = side;
        rootIdentity = protectedRoot();

        request = new Slot(root.resolve("request.slot"), 0640, rootIdentity.gid);
        response = new Slot(root.resolve("response.slot"), 0640, rootIdentity.gid);
        long uid = effectiveUid();
        if (request.identity.uid == 0 || response.identity.uid == 0 || request.identity.uid == response.identity.uid
                || uid != (side == Side.MAINTENANCE ? request.identity.uid : response.identity.uid)) {
            throw new IOException("Backup mailbox owners do not match the running role");
        }

        worker = new Slot(root.resolve("worker.lock"), 0600, rootIdentity.gid);
        binding = new Slot(root.resolve("plan.binding"), 0640, rootIdentity.gid);
        if (worker.identity.uid != response.identity.uid || binding.identity.uid != 0) {
            throw new IOException("Backup mailbox worker lock or plan binding has the wrong owner");
        }
    }

    /** The maintenance identity listens only for the backup identity bound to this mailbox. */
    public LocalBackupStream.Receiver listenForDownload(byte[] requestDigest, long deadline,
                                                       BooleanSupplier eligible) throws IOException {
        requireSide(Side.MAINTENANCE);
        verifyStreamRoles();
        return LocalBackupStream.listen(requestDigest, (int) response.identity.uid, deadline, eligible);
    }

    /** The backup identity connects only to the maintenance identity bound to this mailbox. */
    public LocalBackupStream connectDownload(byte[] requestDigest, long deadline,
                                             BooleanSupplier eligible) throws IOException {
        requireSide(Side.BACKUP);
        verifyStreamRoles();
        return LocalBackupStream.connect(requestDigest, (int) request.identity.uid, deadline, eligible);
    }

    private void verifyStreamRoles() throws IOException {
        rootIdentity.verify(protectedRoot());
        request.verify();
        response.verify();
    }

    public void postRequest(byte[] message) throws IOException {
        postRequest(message, () -> true);
    }

    /** Authorizes the handoff under the slot lock immediately before any bytes are written. */
    public boolean postRequest(byte[] message, BooleanSupplier authorize) throws IOException {
        requireSide(Side.MAINTENANCE);
        return writeFrame(request, message, REQUEST_LIMIT, authorize);
    }

    public Optional<byte[]> readRequest() throws IOException {
        requireSide(Side.BACKUP);
        return readFrame(request, REQUEST_LIMIT);
    }

    /** Reads the maintenance identity's own request for offline reconciliation. */
    public Optional<byte[]> readRequestForVerification() throws IOException {
        requireSide(Side.MAINTENANCE);
        return readFrame(request, REQUEST_LIMIT);
    }

    public void postResponse(byte[] message) throws IOException {
        requireSide(Side.BACKUP);
        writeFrame(response, message, RESPONSE_LIMIT, () -> true);
    }

    public Optional<byte[]> readResponse() throws IOException {
        return readFrame(response, RESPONSE_LIMIT);
    }

    public void verifyBinding(String expectedDigest) throws IOException {
        if (expectedDigest == null || !HEX_DIGEST.matcher(expectedDigest).matches()) {
            throw new IOException("Expected backup plan binding is invalid");
        }
        try (LockedSlot locked = tryLock(binding, true)) {
            if (locked == null) throw new IOException("Backup plan binding is busy");
            ByteBuffer contents = readBounded(locked.channel, BINDING_BYTES + 1);
            binding.verify();
            if (contents == null || contents.remaining() < BINDING_BYTES
                    || (contents.remaining() == BINDING_BYTES + 1 && contents.get(BINDING_BYTES) != '\n')
                    || !MessageDigest.isEqual(expectedDigest.getBytes(StandardCharsets.US_ASCII),
                            Arrays.copyOf(contents.array(), BINDING_BYTES))) {
                throw new IOException("Backup plan binding does not match");
            }
        }
    }

    public Optional<WorkerLease> tryAcquireWorker() throws IOException {
        requireSide(Side.BACKUP);
        LockedSlot locked = tryLock(worker, false);
        return locked == null ? Optional.empty() : Optional.of(new WorkerLease(locked));
    }

    /** Reserves response capacity before a worker operation that may make a durable change. */
    public Optional<WorkerResponseLease> tryAcquireWorkerResponse() throws IOException {
        requireSide(Side.BACKUP);
        LockedSlot locked = tryLock(response, false, true);
        return locked == null ? Optional.empty() : Optional.of(new WorkerResponseLease(locked));
    }

    public static final class WorkerLease implements Closeable {
        private final LockedSlot locked;

        private WorkerLease(LockedSlot locked) {
            this.locked = locked;
        }

        @Override public void close() throws IOException {
            locked.close();
        }
    }

    public final class WorkerResponseLease implements Closeable {
        private final LockedSlot locked;

        private WorkerResponseLease(LockedSlot locked) {
            this.locked = locked;
        }

        public Optional<byte[]> read() throws IOException {
            return readFrame(response, locked.channel, RESPONSE_LIMIT);
        }

        public void post(byte[] message) throws IOException {
            writeFrame(response, locked.channel, prepareFrame(message, RESPONSE_LIMIT));
        }

        @Override public void close() throws IOException {
            locked.close();
        }
    }

    private void requireSide(Side expected) throws IOException {
        if (side != expected) throw new IOException("Backup mailbox operation is unavailable to this role");
    }

    private boolean writeFrame(Slot slot, byte[] message, int limit, BooleanSupplier authorize) throws IOException {
        ByteBuffer frame = prepareFrame(message, limit);
        try (LockedSlot locked = tryLock(slot, false)) {
            if (locked == null) throw new IOException("Backup mailbox slot is busy");
            if (!authorize.getAsBoolean()) return false;
            writeFrame(slot, locked.channel, frame);
            return true;
        }
    }

    private static ByteBuffer prepareFrame(byte[] message, int limit) throws IOException {
        if (message == null || message.length > limit) throw new IOException("Backup mailbox message is too large or missing");
        byte[] snapshot = message.clone();
        ByteBuffer frame = ByteBuffer.allocate(FRAME_HEADER + snapshot.length);
        frame.putInt(MAGIC).putInt(snapshot.length).put(digest(snapshot)).put(snapshot).flip();
        return frame;
    }

    private static void writeFrame(Slot slot, FileChannel channel, ByteBuffer frame) throws IOException {
        slot.verify();
        channel.position(0);
        while (frame.hasRemaining()) channel.write(frame);
        channel.truncate(frame.limit());
        channel.force(true);
        slot.verify();
    }

    private Optional<byte[]> readFrame(Slot slot, int limit) throws IOException {
        try (LockedSlot locked = tryLock(slot, true)) {
            return locked == null ? Optional.empty() : readFrame(slot, locked.channel, limit);
        }
    }

    private static Optional<byte[]> readFrame(Slot slot, FileChannel channel, int limit) throws IOException {
        channel.position(0);
        ByteBuffer frame = readBounded(channel, FRAME_HEADER + limit);
        slot.verify();
        if (frame == null || frame.remaining() < FRAME_HEADER || frame.getInt() != MAGIC) return Optional.empty();
        int size = frame.getInt();
        if (size != frame.remaining() - DIGEST_BYTES) return Optional.empty();
        byte[] expectedDigest = new byte[DIGEST_BYTES];
        frame.get(expectedDigest);
        byte[] message = new byte[size];
        frame.get(message);
        return MessageDigest.isEqual(expectedDigest, digest(message)) ? Optional.of(message) : Optional.empty();
    }

    private static ByteBuffer readBounded(FileChannel channel, int limit) throws IOException {
        long size = channel.size();
        if (size > limit) return null;
        ByteBuffer bytes = ByteBuffer.allocate((int) size);
        while (bytes.hasRemaining()) {
            if (channel.read(bytes) < 0) return null;
        }
        if (channel.size() != size) return null;
        bytes.flip();
        return bytes;
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private LockedSlot tryLock(Slot slot, boolean shared) throws IOException {
        return tryLock(slot, shared, false);
    }

    private LockedSlot tryLock(Slot slot, boolean shared, boolean readWrite) throws IOException {
        rootIdentity.verify(protectedRoot());
        slot.verify();
        Object key = slot.identity.key;
        if (!LOCAL_LOCKS.add(key)) return null;

        FileChannel channel = null;
        boolean acquired = false;
        try {
            channel = readWrite
                    ? FileChannel.open(slot.path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                    : FileChannel.open(slot.path, shared ? StandardOpenOption.READ : StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS);
            slot.verify();
            if (channel.tryLock(0, Long.MAX_VALUE, shared) == null) return null;
            acquired = true;
            return new LockedSlot(channel, key);
        } catch (OverlappingFileLockException e) {
            throw new IOException("Backup mailbox slot has an unexpected JVM lock", e);
        } finally {
            if (!acquired) {
                try {
                    if (channel != null) channel.close();
                } finally {
                    LOCAL_LOCKS.remove(key);
                }
            }
        }
    }

    private FileIdentity protectedRoot() throws IOException {
        Path current = root.getRoot();
        FileIdentity identity = FileIdentity.read(current);
        requireProtectedDirectory(identity);
        for (Path component : root) {
            current = current.resolve(component);
            identity = FileIdentity.read(current);
            requireProtectedDirectory(identity);
        }
        if ((identity.mode & MODE_BITS) != 0750 || !root.equals(root.toRealPath())) {
            throw new IOException("Backup mailbox root is not a canonical root-owned 0750 directory");
        }
        return identity;
    }

    private static void requireProtectedDirectory(FileIdentity identity) throws IOException {
        if ((identity.mode & FILE_TYPE) != DIRECTORY || identity.uid != 0 || (identity.mode & 0022) != 0) {
            throw new IOException("Backup mailbox ancestry is not root-owned and protected");
        }
    }

    private static long effectiveUid() throws IOException {
        try (BufferedReader status = Files.newBufferedReader(
                Paths.get("/proc/self/status"), StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = status.readLine()) != null) {
                if (!line.startsWith("Uid:")) continue;
                String[] ids = line.substring(4).trim().split("\\s+");
                if (ids.length == 4 && ids[1].equals(ids[3])) return Long.parseLong(ids[1]);
                break;
            }
        } catch (NumberFormatException e) {
            throw new IOException("Invalid backup mailbox process UID", e);
        }
        throw new IOException("Cannot determine the backup mailbox process UID");
    }

    private static final class Slot {
        private final Path path;
        private final FileIdentity identity;

        private Slot(Path path, int mode, long gid) throws IOException {
            this.path = path;
            identity = FileIdentity.read(path);
            if (identity.mode != (REGULAR_FILE | mode) || identity.gid != gid || identity.links != 1) {
                throw new IOException("Backup mailbox slot has unsafe type, links, mode or group");
            }
        }

        private void verify() throws IOException {
            identity.verify(FileIdentity.read(path));
        }
    }

    private static final class FileIdentity {
        private final Object key;
        private final int mode;
        private final long uid;
        private final long gid;
        private final int links;

        private FileIdentity(Map<String, Object> attributes) throws IOException {
            key = attributes.get("fileKey");
            if (key == null) throw new IOException("Backup mailbox filesystem does not expose inode identities");
            mode = (Integer) attributes.get("mode");
            uid = Integer.toUnsignedLong((Integer) attributes.get("uid"));
            gid = Integer.toUnsignedLong((Integer) attributes.get("gid"));
            links = (Integer) attributes.get("nlink");
        }

        private static FileIdentity read(Path path) throws IOException {
            try {
                return new FileIdentity(Files.readAttributes(path, "unix:fileKey,mode,uid,gid,nlink",
                        LinkOption.NOFOLLOW_LINKS));
            } catch (UnsupportedOperationException | IllegalArgumentException e) {
                throw new IOException("Backup mailbox requires Linux Unix file attributes", e);
            }
        }

        private void verify(FileIdentity current) throws IOException {
            if (!key.equals(current.key) || mode != current.mode || uid != current.uid
                    || gid != current.gid || links != current.links) {
                throw new IOException("Backup mailbox filesystem identity changed");
            }
        }
    }

    private static final class LockedSlot implements Closeable {
        private final FileChannel channel;
        private final Object key;
        private boolean closed;

        private LockedSlot(FileChannel channel, Object key) {
            this.channel = channel;
            this.key = key;
        }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            try {
                channel.close();
            } finally {
                closed = true;
                LOCAL_LOCKS.remove(key);
            }
        }
    }
}
