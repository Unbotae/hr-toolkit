package com.hrtoolkit.console.features.database.backup;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Node-owned temporary receiver for a registered database-side artifact. */
public final class ScheduledBackupSpool {
    private static final String RECEIVING = ".receiving";
    private ScheduledBackupSpool() { }

    public static Path root(Path work) throws IOException {
        Path root = work.resolve("database-backup/scheduled-downloads").toAbsolutePath().normalize();
        Files.createDirectories(root);
        if (!root.equals(root.toRealPath())) throw new IOException("自动备份下载目录无效");
        return root;
    }

    public static Path require(Path root, String value) throws IOException {
        Path file = java.nio.file.Paths.get(value).toAbsolutePath().normalize();
        Path parent = file.getParent();
        if (parent == null || !root.equals(parent.getParent()) || !privateDirectory(parent)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !file.equals(file.toRealPath())) {
            throw new IOException("自动备份下载文件无效");
        }
        return file;
    }

    public static Path prepare(Path work) throws IOException {
        Path directory = Files.createTempDirectory(root(work), "download-");
        try {
            Files.createFile(directory.resolve(RECEIVING));
            return directory;
        } catch (IOException failure) {
            Files.deleteIfExists(directory);
            throw failure;
        }
    }

    public static Path receivingDirectory(Path work, String name) throws IOException {
        if (name == null || !name.matches("download-[0-9]+")) throw new IOException("自动备份接收目录无效");
        Path directory = root(work).resolve(name);
        if (!privateDirectory(directory) || !receiving(directory)) throw new IOException("自动备份接收已取消");
        return directory;
    }

    public static boolean receiving(Path directory) {
        return Files.isRegularFile(directory.resolve(RECEIVING), LinkOption.NOFOLLOW_LINKS);
    }

    public static void cancel(Path directory) {
        try { Files.deleteIfExists(directory.resolve(RECEIVING)); }
        catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger(ScheduledBackupSpool.class).warn("无法取消待接收的自动备份下载");
        }
    }

    public static void release(Path file) {
        discard(file.getParent());
    }

    public static void discard(Path directory) {
        try {
            if (!privateDirectory(directory)) return;
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
                for (Path file : files) if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(directory);
        } catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger(ScheduledBackupSpool.class).warn("自动备份接收目录清理失败");
        }
    }

    public static void cleanAtNodeStartup(Path work) throws IOException {
        if (!Files.exists(work.resolve("database-backup/scheduled-downloads"), LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> directories = Files.newDirectoryStream(root(work), "download-*")) {
            for (Path directory : directories) discard(directory);
        }
    }

    private static boolean privateDirectory(Path directory) {
        return directory.getFileName().toString().matches("download-[0-9]+")
                && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS);
    }
}
