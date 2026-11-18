package com.hrtoolkit.console.platform.backupbridge;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Bounded backup body framing. Connection owners must enforce I/O deadlines and close on cancellation. */
public final class BackupDownloadFrames {
    private static final int STREAM_VERSION = 0x48524401;
    private static final int DIGEST_BYTES = 32;
    private static final int CHUNK_BYTES = 64 * 1024;

    private BackupDownloadFrames() { }

    public static final class Writer extends OutputStream {
        private final DataOutputStream wire;
        private final BooleanSupplier eligible;
        private long remaining;
        private boolean ended;

        public Writer(OutputStream destination, long size, byte[] requestDigest, BooleanSupplier eligible) throws IOException {
            if (size <= 0) throw new IllegalArgumentException("Expected a positive backup length");
            this.wire = new DataOutputStream(Objects.requireNonNull(destination));
            this.eligible = Objects.requireNonNull(eligible);
            requireDigest(requestDigest);
            check(eligible);
            wire.writeInt(STREAM_VERSION);
            wire.write(requestDigest);
            wire.writeLong(size);
            this.remaining = size;
        }

        @Override public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override public void write(byte[] data, int offset, int length) throws IOException {
            if (offset < 0 || length < 0 || offset > data.length - length) throw new IndexOutOfBoundsException();
            if (ended || length > remaining) throw new IOException("Unexpected backup body length");
            while (length > 0) {
                check(eligible);
                int count = Math.min(length, CHUNK_BYTES);
                try {
                    wire.writeInt(count);
                    wire.write(data, offset, count);
                } catch (IOException failure) {
                    ended = true;
                    throw failure;
                }
                remaining -= count;
                length -= count;
                offset += count;
            }
        }

        /** Call only after the producer has verified the complete source. */
        public void finish() throws IOException {
            if (ended || remaining != 0) throw new IOException("Backup body did not finish");
            ended = true;
            check(eligible);
            wire.writeInt(0);
            wire.flush();
        }
    }

    public static void relay(InputStream source, OutputStream destination, long size, byte[] requestDigest, BooleanSupplier eligible)
            throws IOException {
        relay(source, destination, size, requestDigest, null, eligible);
    }

    /** When a content digest was registered, withhold the final block until verification. */
    public static void relay(InputStream source, OutputStream destination, long size, byte[] requestDigest,
                             byte[] expectedContentSha256, BooleanSupplier eligible) throws IOException {
        MessageDigest content = expectedContentSha256 == null ? null : contentDigest(expectedContentSha256);
        if (size <= 0) throw new IllegalArgumentException("Expected a positive backup length");
        DataInputStream wire = new DataInputStream(source);
        requireDigest(requestDigest);
        check(eligible);
        if (wire.readInt() != STREAM_VERSION) throw new IOException("Invalid backup stream version");
        byte[] actualDigest = new byte[DIGEST_BYTES];
        wire.readFully(actualDigest);
        if (!MessageDigest.isEqual(actualDigest, requestDigest) || wire.readLong() != size) {
            throw new IOException("Backup stream does not match the request");
        }
        byte[] bytes = new byte[(int) Math.min(CHUNK_BYTES, size)];
        long remaining = size;
        while (remaining > 0) {
            check(eligible);
            int count = wire.readInt();
            if (count <= 0 || count > bytes.length || count > remaining) throw new IOException("Invalid backup frame length");
            wire.readFully(bytes, 0, count);
            remaining -= count;
            if (content != null) content.update(bytes, 0, count);
            if (remaining == 0) {
                check(eligible);
                if (wire.readInt() != 0) throw new IOException("Missing backup completion frame");
                if (content != null && !MessageDigest.isEqual(content.digest(), expectedContentSha256)) {
                    throw new IOException("Download content SHA-256 does not match");
                }
            }
            check(eligible);
            destination.write(bytes, 0, count);
        }
    }

    private static MessageDigest contentDigest(byte[] expectedContentSha256) {
        requireDigest(expectedContentSha256);
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static void requireDigest(byte[] digest) {
        if (digest.length != DIGEST_BYTES) throw new IllegalArgumentException("Expected a SHA-256 request digest");
    }

    private static void check(BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean()) throw new IOException("Backup transfer authorization expired");
    }
}
