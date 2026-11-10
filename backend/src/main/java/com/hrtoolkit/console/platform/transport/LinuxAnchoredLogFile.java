package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Function;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.NativeLong;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Linux64/JDK8 adapter using the already bundled JNA. No shell or external executable. */
final class LinuxAnchoredLogFile {
    private static final int O_NONBLOCK = 1 << 11, O_CLOEXEC = 1 << 19;
    private LinuxAnchoredLogFile() { }

    static void requireSupported(SecureDirectoryStream<Path> anchor) throws IOException {
        try {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).equals("linux")
                    || Native.POINTER_SIZE != 8) throw new IOException("Safe log access is unsupported by this ABI");
            openFlags(System.getProperty("os.arch", ""));
            descriptor(anchor);
            if (Calls.OPEN == null || Calls.READ == null || Calls.CLOSE == null) throw new IOException("Missing native file functions");
        }
        catch (LinkageError | RuntimeException unavailable) { throw new IOException("Safe file access unavailable"); }
    }

    static int openFlags(String architecture) {
        switch (architecture.toLowerCase(Locale.ROOT)) {
            case "aarch64":
                return O_NONBLOCK | (1 << 15) | O_CLOEXEC;
            case "amd64":
            case "x86_64":
                return O_NONBLOCK | (1 << 17) | O_CLOEXEC;
            default:
                throw new IllegalArgumentException("Unsupported Linux architecture");
        }
    }

    static ObjectNode read(SecureDirectoryStream<Path> anchor, Path name, Object expectedKey, long offset, int limit) throws IOException {
        if (offset < -1 || limit < 1 || limit > NodeReadOperation.MAX_LOG_BYTES)
            throw new IllegalArgumentException("Invalid anchored fragment");
        try (OpenedFile file = new OpenedFile(anchor, name)) {
            BasicFileAttributes attrs = file.attributes();
            requireIdentity(attrs, expectedKey);
            long size = attrs.size();
            boolean truncated = offset > size;
            long start = offset == -1 ? Math.max(0, size - limit) : truncated ? 0 : offset;
            byte[] bytes = file.read(start, (int)Math.min(limit, size - start));
            return fragment(start, size, bytes).put("truncated", truncated);
        }
    }

    static ObjectNode history(SecureDirectoryStream<Path> anchor, Path name, Object expectedKey,
                              long offset, int limit, String version) throws IOException {
        try (OpenedFile file = new OpenedFile(anchor, name)) {
            Map<String, Object> before = file.versionAttributes();
            if (!expectedKey.equals(before.get("fileKey"))) throw new ScopedLogReader.SourceChangedException();
            long size = (Long) before.get("size");
            String actualVersion = versionOf(before);
            if (offset > size || (version != null && !actualVersion.equals(version)))
                return ScopedLogReader.historyChanged();
            int length = (int)Math.min(limit, size - offset);
            byte[] bytes = file.read(offset, length);
            if (bytes.length != length || !before.equals(file.versionAttributes()))
                return ScopedLogReader.historyChanged();
            requireIdentity(ScopedLogReader.attributes(anchor, name), expectedKey);
            return fragment(offset, size, bytes).put("version", actualVersion);
        }
    }

    static BasicFileAttributes inspect(SecureDirectoryStream<Path> anchor, Path name) throws IOException {
        try (OpenedFile file = new OpenedFile(anchor, name)) {
            BasicFileAttributes opened = file.attributes();
            requireIdentity(ScopedLogReader.attributes(anchor, name), opened.fileKey());
            if (!opened.isRegularFile()) throw new IOException("Log source is unavailable");
            return opened;
        }
    }

    static void requireIdentity(BasicFileAttributes attrs, Object expectedKey) throws IOException {
        if (!attrs.isRegularFile() || attrs.fileKey() == null || expectedKey == null)
            throw new IOException("Log source is unavailable");
        if (!expectedKey.equals(attrs.fileKey())) throw new ScopedLogReader.SourceChangedException();
    }

    private static String versionOf(Map<String, Object> attrs) {
        try {
            String identity = attrs.get("fileKey") + "\n" + attrs.get("size") + "\n"
                    + attrs.get("lastModifiedTime") + "\n" + attrs.get("ctime");
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            StringBuilder version = new StringBuilder(64);
            for (byte value : hash) {
                version.append(Character.forDigit((value & 0xff) >>> 4, 16));
                version.append(Character.forDigit(value & 0x0f, 16));
            }
            return version.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static ObjectNode fragment(long start, long size, byte[] bytes) {
        long next = start + bytes.length;
        return JsonNodeFactory.instance.objectNode().put("startOffset", start).put("nextOffset", next)
                .put("size", size).put("eof", next >= size)
                .put("dataBase64", Base64.getEncoder().encodeToString(bytes));
    }

    private static final class OpenedFile implements AutoCloseable {
        private final int fd;
        private final Path handle;

        OpenedFile(SecureDirectoryStream<Path> anchor, Path name) throws IOException {
            requireSupported(anchor);
            if (name.getNameCount() != 1 || name.isAbsolute() || ".".equals(name.toString()) || "..".equals(name.toString()))
                throw new IllegalArgumentException("Invalid anchored filename");
            int flags = openFlags(System.getProperty("os.arch", ""));
            fd = Calls.OPEN.invokeInt(new Object[]{descriptor(anchor), nativeName(name), flags});
            if (fd < 0) {
                try {
                    ScopedLogReader.attributes(anchor, name);
                } catch (NoSuchFileException absent) {
                    throw absent;
                } catch (IOException unavailable) {
                    // Only a confirmed absent directory entry identifies a rotation gap.
                }
                throw new IOException("Log source cannot be opened");
            }
            // Metadata follows the descriptor of the exact object opened by openat.
            handle = Paths.get("/proc/self/fd/" + fd);
        }

        BasicFileAttributes attributes() throws IOException {
            try {
                return Files.readAttributes(handle, BasicFileAttributes.class);
            } catch (NoSuchFileException unavailable) {
                throw new IOException("Open log metadata is unavailable");
            }
        }

        Map<String, Object> versionAttributes() throws IOException {
            Map<String, Object> attrs;
            try {
                attrs = Files.readAttributes(handle, "unix:isRegularFile,fileKey,size,lastModifiedTime,ctime");
            } catch (NoSuchFileException unavailable) {
                throw new IOException("Open log metadata is unavailable");
            }
            if (!Boolean.TRUE.equals(attrs.get("isRegularFile")) || attrs.get("fileKey") == null
                    || attrs.get("size") == null || attrs.get("lastModifiedTime") == null || attrs.get("ctime") == null)
                throw new IOException("Log history version is unavailable");
            return attrs;
        }

        byte[] read(long start, int length) throws IOException {
            byte[] bytes = new byte[length];
            int used = 0;
            while (used < length) {
                byte[] part = used == 0 ? bytes : new byte[length - used];
                long count = ((NativeLong) Calls.READ.invoke(NativeLong.class,
                        new Object[]{fd, part, new NativeLong(part.length), start + used})).longValue();
                if (count < 0 || count > part.length) throw new IOException("Log fragment read failed");
                if (count == 0) break;
                if (used > 0) System.arraycopy(part, 0, bytes, used, (int) count);
                used += (int) count;
            }
            return used == length ? bytes : Arrays.copyOf(bytes, used);
        }

        @Override public void close() {
            Calls.CLOSE.invokeInt(new Object[]{fd});
        }
    }

    private static int descriptor(SecureDirectoryStream<Path> anchor) throws IOException {
        try {
            Field field = anchor.getClass().getDeclaredField("dfd"); field.setAccessible(true);
            int value = field.getInt(anchor);
            if (value < 0) throw new IOException("Log directory handle is closed");
            return value;
        } catch (ReflectiveOperationException | RuntimeException unsupported) {
            throw new IOException("Safe directory access is unsupported by this runtime");
        }
    }
    private static byte[] nativeName(Path name) throws IOException {
        try {
            // UnixPath preserves exact filesystem bytes, including names outside the process locale encoding.
            Field field = name.getClass().getDeclaredField("path"); field.setAccessible(true);
            byte[] raw = (byte[])field.get(name);
            if (raw.length == 0) throw new IOException("Empty log filename");
            for (byte value : raw) if (value == 0 || value == '/') throw new IOException("Invalid log filename");
            return Arrays.copyOf(raw, raw.length + 1);
        } catch (ReflectiveOperationException | RuntimeException unsupported) {
            throw new IOException("Native log filename access unavailable");
        }
    }
    private static final class Calls {
        private static final NativeLibrary LIBC = NativeLibrary.getInstance("c");
        private static final Function OPEN = LIBC.getFunction("openat"), READ = LIBC.getFunction("pread64"), CLOSE = LIBC.getFunction("close");
    }
}
