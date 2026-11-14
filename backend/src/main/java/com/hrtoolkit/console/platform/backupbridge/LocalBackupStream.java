package com.hrtoolkit.console.platform.backupbridge;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** A thread-confined Linux stream. Only the owning thread reads, writes and closes its descriptor. */
public final class LocalBackupStream implements AutoCloseable {
    private static final int AF_UNIX = 1;
    private static final int STREAM_FLAGS = 1 | 0x800 | 0x80000; // SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC
    private static final int SOL_SOCKET = 1;
    private static final int SO_PEERCRED = 17;
    private static final int MSG_NOSIGNAL = 0x4000;
    private static final int EINTR = 4;
    private static final int EAGAIN = 11;
    private static final short POLLIN = 1;
    private static final short POLLOUT = 4;
    private static final int MAX_IO = 64 * 1024;
    private static final byte[] PREFIX = "hr-toolkit-backup-v1.".getBytes(StandardCharsets.US_ASCII);

    private final LibC libc;
    private final long deadline;
    private final BooleanSupplier eligible;
    private final Memory poll = new Memory(8);
    private Memory ioBuffer;
    private int fd;

    private LocalBackupStream(LibC libc, int fd, long deadline, BooleanSupplier eligible) {
        this.libc = libc;
        this.fd = fd;
        this.deadline = deadline;
        this.eligible = Objects.requireNonNull(eligible);
    }

    /** Bind before handing the request to the backup account. The kernel removes the name on close. */
    static Receiver listen(byte[] requestDigest, int peerUid, long deadline, BooleanSupplier eligible)
            throws IOException {
        Memory address = address(requestDigest);
        LocalBackupStream socket = open(deadline, eligible);
        try {
            socket.check();
            if (socket.libc.bind(socket.fd, address, (int) address.size()) < 0 || socket.libc.listen(socket.fd, 1) < 0) {
                throw new IOException("Cannot listen for the backup stream");
            }
            return new Receiver(socket, peerUid);
        } catch (IOException | RuntimeException | Error failure) {
            socket.close();
            throw failure;
        }
    }

    static LocalBackupStream connect(byte[] requestDigest, int peerUid, long deadline, BooleanSupplier eligible)
            throws IOException {
        Memory address = address(requestDigest);
        LocalBackupStream socket = open(deadline, eligible);
        try {
            while (true) {
                socket.check();
                if (socket.libc.connect(socket.fd, address, (int) address.size()) == 0) break;
                int errno = Native.getLastError();
                if (errno != EINTR && errno != EAGAIN) throw new IOException("Cannot connect the backup stream");
                // Linux UNIX sockets return EAGAIN when the listener backlog is full.
                try {
                    Thread.sleep(20);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Backup stream cancelled", interrupted);
                }
            }
            socket.verifyPeer(peerUid);
            return socket;
        } catch (IOException | RuntimeException | Error failure) {
            socket.close();
            throw failure;
        }
    }

    public static final class Receiver implements AutoCloseable {
        private final LocalBackupStream listener;
        private final int peerUid;

        private Receiver(LocalBackupStream listener, int peerUid) {
            this.listener = listener;
            this.peerUid = peerUid;
        }

        public LocalBackupStream accept() throws IOException {
            try {
                while (true) {
                    listener.check();
                    int client = listener.libc.accept4(listener.fd, null, null, STREAM_FLAGS & ~1);
                    if (client >= 0) {
                        LocalBackupStream stream = new LocalBackupStream(listener.libc, client,
                                listener.deadline, listener.eligible);
                        try {
                            stream.verifyPeer(peerUid);
                            return stream;
                        } catch (IOException | RuntimeException | Error failure) {
                            stream.close();
                            throw failure;
                        }
                    }
                    listener.waitAfterError(POLLIN);
                }
            } finally {
                close();
            }
        }

        @Override public void close() {
            listener.close();
        }
    }

    public InputStream input() {
        return new InputStream() {
            private final byte[] single = new byte[1];

            @Override public int read() throws IOException {
                return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                checkBounds(bytes, offset, length);
                if (length == 0) return 0;
                while (true) {
                    check();
                    Memory buffer = ioBuffer();
                    int count = libc.recv(fd, buffer, new NativeLong(Math.min(length, MAX_IO)), 0).intValue();
                    if (count > 0) {
                        buffer.read(0, bytes, offset, count);
                        return count;
                    }
                    if (count == 0) return -1;
                    waitAfterError(POLLIN);
                }
            }

            @Override public void close() {
                LocalBackupStream.this.close();
            }
        };
    }

    public OutputStream output() {
        return new OutputStream() {
            private final byte[] single = new byte[1];

            @Override public void write(int value) throws IOException {
                single[0] = (byte) value;
                write(single, 0, 1);
            }

            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                checkBounds(bytes, offset, length);
                while (length > 0) {
                    check();
                    int block = Math.min(length, MAX_IO);
                    Memory buffer = ioBuffer();
                    buffer.write(0, bytes, offset, block);
                    for (int sent = 0; sent < block;) {
                        check();
                        int count = libc.send(fd, buffer.share(sent), new NativeLong(block - sent), MSG_NOSIGNAL).intValue();
                        if (count > 0) sent += count;
                        else if (count < 0) waitAfterError(POLLOUT);
                        else throw new IOException("Backup stream write made no progress");
                    }
                    length -= block;
                    offset += block;
                }
            }

            @Override public void close() {
                LocalBackupStream.this.close();
            }
        };
    }

    private Memory ioBuffer() {
        if (ioBuffer == null) ioBuffer = new Memory(MAX_IO);
        return ioBuffer;
    }

    private static void checkBounds(byte[] bytes, int offset, int length) {
        if (offset < 0 || length < 0 || offset > bytes.length - length) throw new IndexOutOfBoundsException();
    }

    private void verifyPeer(int uid) throws IOException {
        check();
        Memory credentials = new Memory(12); // struct ucred: pid, uid, gid
        IntByReference length = new IntByReference(12);
        if (libc.getsockopt(fd, SOL_SOCKET, SO_PEERCRED, credentials, length) < 0
                || length.getValue() != 12 || credentials.getInt(4) != uid) {
            throw new IOException("Backup stream peer identity does not match");
        }
    }

    private long check() throws IOException {
        if (fd < 0) throw new IOException("Backup stream closed");
        if (Thread.currentThread().isInterrupted() || !eligible.getAsBoolean()) {
            throw new IOException("Backup stream cancelled");
        }
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new IOException("Backup stream expired");
        return remaining;
    }

    private void waitAfterError(short events) throws IOException {
        int errno = Native.getLastError();
        if (errno == EINTR) return;
        if (errno != EAGAIN) throw new IOException("Backup stream I/O failed (errno " + errno + ")");
        poll.setInt(0, fd);
        poll.setShort(4, events);
        int timeout = (int) Math.max(1, Math.min(50, TimeUnit.NANOSECONDS.toMillis(check())));
        if (libc.poll(poll, new NativeLong(1), timeout) < 0 && Native.getLastError() != EINTR) {
            throw new IOException("Cannot wait for backup stream");
        }
    }

    @Override public void close() {
        if (fd >= 0) {
            libc.close(fd);
            fd = -1;
            poll.close();
            if (ioBuffer != null) ioBuffer.close();
        }
    }

    private static Memory address(byte[] requestDigest) {
        if (requestDigest.length != 32) throw new IllegalArgumentException("Expected a SHA-256 request digest");
        // Length is part of the abstract address. The leading zero selects the Linux abstract namespace.
        Memory address = new Memory(3 + PREFIX.length + requestDigest.length);
        address.setShort(0, (short) AF_UNIX);
        address.setByte(2, (byte) 0);
        address.write(3, PREFIX, 0, PREFIX.length);
        address.write(3 + PREFIX.length, requestDigest, 0, requestDigest.length);
        return address;
    }

    private static LocalBackupStream open(long deadline, BooleanSupplier eligible) throws IOException {
        Objects.requireNonNull(eligible);
        if (!"Linux".equals(System.getProperty("os.name"))
                || !com.sun.jna.Platform.is64Bit()
                || !System.getProperty("os.arch").matches("amd64|x86_64|aarch64")) {
            throw new IOException("Backup stream requires supported 64-bit Linux");
        }
        try {
            LibC libc = NativeCalls.LIBC;
            int fd = libc.socket(AF_UNIX, STREAM_FLAGS, 0);
            if (fd < 0) throw new IOException("Cannot open backup stream socket");
            return new LocalBackupStream(libc, fd, deadline, eligible);
        } catch (LinkageError | RuntimeException unavailable) {
            throw new IOException("Local backup stream unavailable", unavailable);
        }
    }

    public interface LibC extends Library {
        int socket(int domain, int type, int protocol);
        int bind(int fd, Pointer address, int length);
        int listen(int fd, int backlog);
        int connect(int fd, Pointer address, int length);
        int accept4(int fd, Pointer address, Pointer length, int flags);
        int getsockopt(int fd, int level, int option, Pointer value, IntByReference length);
        int poll(Pointer fds, NativeLong count, int timeout);
        NativeLong recv(int fd, Pointer buffer, NativeLong size, int flags);
        NativeLong send(int fd, Pointer buffer, NativeLong size, int flags);
        int close(int fd);
    }

    private static final class NativeCalls {
        private static final LibC LIBC = Native.load("c", LibC.class);
    }
}
