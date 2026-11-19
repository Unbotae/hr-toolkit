package com.hrtoolkit.console.platform.backup;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Publishes all native Dameng volumes as one downloadable backup. */
final class DamengVolumeArchive {
    private static final Pattern VOLUME = Pattern.compile("backup_([0-9]{2}|[0-9]{5})\\.dmp");

    private DamengVolumeArchive() { }

    static void protectLogs(Path attempt, UserPrincipal owner) throws IOException {
        try (DirectoryStream<Path> logs = Files.newDirectoryStream(attempt, "dexp_*.log")) {
            for (Path log : logs) BackupFiles.protectAndSyncFile(log, owner);
        }
    }

    static void create(Path attempt, Path archive, UserPrincipal owner) throws IOException {
        List<Path> volumes = orderedVolumes(attempt);
        BackupFiles.createPrivateFile(archive, new byte[0]);
        try (DirectoryStream<Path> input = Files.newDirectoryStream(attempt);
             ZipOutputStream zip = new ZipOutputStream(
                     Files.newOutputStream(archive, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
            if (!(input instanceof SecureDirectoryStream)) throw new IOException("Secure backup directory is unavailable");
            SecureDirectoryStream<Path> directory = (SecureDirectoryStream<Path>) input;
            zip.setLevel(Deflater.NO_COMPRESSION);
            byte[] buffer = new byte[64 * 1024];
            for (Path volume : volumes) {
                BackupFiles.FileIdentity identity = BackupFiles.protectAndIdentifyArtifact(volume, owner);
                if (identity.size == 0) throw new IOException("Empty native backup volume");
                try (LinuxBackupFile file = LinuxBackupFile.open(directory, volume.getFileName(), owner, identity)) {
                    zip.putNextEntry(new ZipEntry(volume.getFileName().toString()));
                    long offset = 0;
                    while (offset < identity.size) {
                        int read = file.read(offset, buffer, (int) Math.min(buffer.length, identity.size - offset));
                        if (read == 0) throw new IOException("Native backup volume ended early");
                        zip.write(buffer, 0, read);
                        offset += read;
                    }
                    file.verify(owner, identity);
                    zip.closeEntry();
                }
            }
        }
        BackupFiles.protectAndSyncFile(archive, owner);
        BackupFiles.syncDirectory(attempt);
        for (Path volume : volumes) Files.delete(volume);
        BackupFiles.syncDirectory(attempt);
    }

    private static List<Path> orderedVolumes(Path attempt) throws IOException {
        List<Path> volumes = new ArrayList<>();
        try (DirectoryStream<Path> candidates = Files.newDirectoryStream(attempt, "backup_*.dmp")) {
            for (Path volume : candidates) {
                if (volumes.size() == 99 || !VOLUME.matcher(volume.getFileName().toString()).matches()) {
                    throw new IOException("Unexpected native backup volume");
                }
                volumes.add(volume);
            }
        }
        if (volumes.isEmpty()) throw new IOException("Native backup produced no volumes");
        Collections.sort(volumes);
        int width = volumes.get(0).getFileName().toString().length() - "backup_.dmp".length();
        for (int index = 0; index < volumes.size(); index++) {
            String expected = String.format(Locale.ROOT, "backup_%0" + width + "d.dmp", index + 1);
            if (!expected.equals(volumes.get(index).getFileName().toString())) {
                throw new IOException("Native backup volume sequence is incomplete");
            }
        }
        return volumes;
    }
}
