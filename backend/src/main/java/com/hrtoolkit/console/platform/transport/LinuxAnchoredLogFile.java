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
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Linux64/JDK8 adapter using the already bundled JNA. No shell or external executable. */
final class LinuxAnchoredLogFile {
    private static final int O_NONBLOCK = 0x800, O_NOFOLLOW = 0x20000, O_CLOEXEC = 0x80000;
    private LinuxAnchoredLogFile() { }

    static void requireSupported(SecureDirectoryStream<Path> anchor) throws IOException {
        try {
            String architecture = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).equals("linux")
                    || !(architecture.equals("amd64") || architecture.equals("x86_64") || architecture.equals("aarch64"))
                    || Native.POINTER_SIZE != 8) throw new IOException("Safe log access is unsupported by this ABI");
            descriptor(anchor);
            if (Calls.OPEN == null || Calls.READ == null || Calls.CLOSE == null) throw new IOException("Missing native file functions");
        }
        catch (LinkageError | RuntimeException unavailable) { throw new IOException("Safe file access unavailable"); }
    }

    static ObjectNode read(SecureDirectoryStream<Path> anchor, Path name, Object expectedKey, long offset, int limit) throws IOException {
        requireSupported(anchor);
        if (name.getNameCount() != 1 || name.isAbsolute() || ".".equals(name.toString()) || "..".equals(name.toString())
                || offset < -1 || limit < 1 || limit > NodeReadOperation.MAX_LOG_BYTES)
            throw new IllegalArgumentException("Invalid anchored fragment");
        int fd = Calls.OPEN.invokeInt(new Object[]{descriptor(anchor), nativeName(name), O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC});
        if (fd < 0) throw new IOException("Log source cannot be opened");
        try {
            // This is the object actually opened, not the potentially replaced directory entry.
            BasicFileAttributes attrs = Files.readAttributes(Paths.get("/proc/self/fd/" + fd), BasicFileAttributes.class);
            if (!attrs.isRegularFile() || expectedKey == null || !expectedKey.equals(attrs.fileKey()))
                throw new IOException("Log source changed; refresh sources");
            long size = attrs.size(); boolean truncated = offset > size;
            long start = offset == -1 ? Math.max(0, size - limit) : truncated ? 0 : offset;
            byte[] bytes = new byte[(int)Math.min(limit, size - start)]; int used = 0;
            while (used < bytes.length) {
                byte[] part = new byte[bytes.length - used];
                long count = ((NativeLong)Calls.READ.invoke(NativeLong.class,
                        new Object[]{fd, part, new NativeLong(part.length), start + used})).longValue();
                if (count < 0 || count > part.length) throw new IOException("Log fragment read failed");
                if (count == 0) break;
                System.arraycopy(part, 0, bytes, used, (int)count); used += (int)count;
            }
            return JsonNodeFactory.instance.objectNode().put("startOffset", start).put("nextOffset", start + used)
                    .put("size", size).put("eof", start + used >= size).put("truncated", truncated)
                    .put("dataBase64", Base64.getEncoder().encodeToString(Arrays.copyOf(bytes, used)));
        } finally { Calls.CLOSE.invokeInt(new Object[]{fd}); }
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
