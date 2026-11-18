package com.hrtoolkit.console.platform.backup;

import com.sun.jna.Function;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.NativeLong;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.UserPrincipal;
import java.util.Locale;

/** Opens the fixed ASCII dump name relative to the locked Linux directory descriptor. */
final class LinuxBackupFile implements AutoCloseable {
    private static final int NONBLOCK = 1 << 11;
    private static final int CLOEXEC = 1 << 19;
    private final int fd;
    private final Path descriptorPath;
    private boolean closed;

    private LinuxBackupFile(int fd) {
        this.fd = fd;
        this.descriptorPath = Paths.get("/proc/self/fd", Integer.toString(fd));
    }

    static LinuxBackupFile open(SecureDirectoryStream<Path> directory, Path name, UserPrincipal owner,
                                BackupFiles.FileIdentity expected) throws IOException {
        int fd;
        try {
            if (!"Linux".equals(System.getProperty("os.name")) || Native.POINTER_SIZE != 8) {
                throw new IOException("Safe backup download requires supported 64-bit Linux");
            }
            String architecture = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
            int noFollow;
            switch (architecture) {
                case "aarch64": noFollow = 1 << 15; break;
                case "amd64":
                case "x86_64": noFollow = 1 << 17; break;
                default: throw new IOException("Safe backup download is unsupported on this architecture");
            }
            Field field = directory.getClass().getDeclaredField("dfd");
            field.setAccessible(true);
            int parent = field.getInt(directory);
            if (parent < 0) throw new IOException("Backup directory descriptor is closed");
            fd = Calls.OPEN.invokeInt(new Object[]{parent, name.toString(), NONBLOCK | CLOEXEC | noFollow});
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            throw new IOException("Safe backup download is unavailable", unavailable);
        }
        if (fd < 0) throw new IOException("Backup artifact cannot be opened safely");
        LinuxBackupFile file = new LinuxBackupFile(fd);
        try {
            file.verify(owner, expected);
            return file;
        } catch (IOException | RuntimeException | Error failure) {
            try { file.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    void verify(UserPrincipal owner, BackupFiles.FileIdentity expected) throws IOException {
        if (closed || !expected.version.equals(BackupFiles.openFileIdentity(descriptorPath, owner).version)) {
            throw new IOException("Opened backup artifact differs from its publication");
        }
    }

    int read(long offset, byte[] buffer, int length) throws IOException {
        if (closed) throw new IOException("Backup artifact is closed");
        long count = ((NativeLong) Calls.READ.invoke(NativeLong.class,
                new Object[]{fd, buffer, new NativeLong(length), offset})).longValue();
        if (count < 0 || count > length) throw new IOException("Backup artifact read failed");
        return (int) count;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        Calls.CLOSE.invokeInt(new Object[]{fd});
    }

    private static final class Calls {
        private static final NativeLibrary LIBC = NativeLibrary.getInstance("c");
        private static final Function OPEN = LIBC.getFunction("openat");
        private static final Function READ = LIBC.getFunction("pread64");
        private static final Function CLOSE = LIBC.getFunction("close");
    }
}
