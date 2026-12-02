package com.hrtoolkit.console.platform.config;

import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.type.ByteArrayDataType;
import org.h2.mvstore.type.StringDataType;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A short cross-process transaction in the encrypted local settings database. */
public final class PrivateStore {
    private static final ConcurrentHashMap<Path, Object> MONITORS = new ConcurrentHashMap<>();
    private final Path file;

    public PrivateStore(Path file) { this.file = file.toAbsolutePath().normalize(); }

    public interface Transaction<T> { T run(Map<String, byte[]> records) throws IOException; }

    public <T> T transact(Transaction<T> operation) throws IOException {
        Files.createDirectories(file.getParent());
        Path actual = file.getParent().toRealPath().resolve(file.getFileName());
        synchronized (MONITORS.computeIfAbsent(actual, p -> new Object())) {
            Path lock = sibling(actual, ".lock");
            privateFile(lock);
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock ignored = channel.lock()) {
                boolean existing = Files.exists(actual, LinkOption.NOFOLLOW_LINKS);
                Path keyFile = sibling(actual, ".key");
                if (!Files.exists(keyFile, LinkOption.NOFOLLOW_LINKS)) {
                    if (existing) throw new IOException("配置数据库密钥缺失，请恢复原密钥");
                    byte[] entropy = new byte[32];
                    new SecureRandom().nextBytes(entropy);
                    Path temp = Files.createTempFile(actual.getParent(), ".vault-key-", ".tmp");
                    try {
                        privateFile(temp);
                        try (FileChannel key = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                            ByteBuffer bytes = ByteBuffer.wrap(entropy);
                            while (bytes.hasRemaining()) key.write(bytes);
                            key.force(true);
                        }
                        Files.move(temp, keyFile, StandardCopyOption.ATOMIC_MOVE);
                    } finally {
                        Arrays.fill(entropy, (byte) 0);
                        Files.deleteIfExists(temp);
                    }
                }
                privateFile(keyFile);
                if (Files.size(keyFile) != 32) throw new IOException("配置数据库密钥无效");
                privateFile(actual);
                byte[] raw = Files.readAllBytes(keyFile);
                char[] secret = Base64.getEncoder().encodeToString(raw).toCharArray();
                Arrays.fill(raw, (byte) 0);
                MVStore db = null;
                try {
                    db = new MVStore.Builder().fileName(actual.toString()).encryptionKey(secret).autoCommitDisabled().open();
                    MVMap<String, byte[]> records = db.openMap("records", new MVMap.Builder<String, byte[]>()
                            .keyType(StringDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE));
                    T result = operation.run(records);
                    if (db.hasUnsavedChanges()) { db.commit(); db.sync(); }
                    db.close();
                    db = null;
                    return result;
                } catch (RuntimeException failure) {
                    throw new IOException("无法读写内部配置数据库", failure);
                } finally {
                    Arrays.fill(secret, '\0');
                    if (db != null) db.closeImmediately();
                }
            }
        }
    }

    private static Path sibling(Path p, String suffix) { return p.resolveSibling(p.getFileName() + suffix); }

    private static void privateFile(Path p) throws IOException {
        boolean posix = Files.getFileStore(p.getParent()).supportsFileAttributeView("posix");
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (posix) Files.createFile(p, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                else Files.createFile(p);
            } catch (FileAlreadyExistsException raced) { /* checked below */ }
        }
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) throw new IOException("内部配置路径无效");
        if (posix) Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
    }
}
