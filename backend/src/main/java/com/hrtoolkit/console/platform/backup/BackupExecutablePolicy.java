package com.hrtoolkit.console.platform.backup;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

final class BackupExecutablePolicy {
    private BackupExecutablePolicy() { }

    static long ownerUid(Path path) throws IOException {
        return Integer.toUnsignedLong((Integer) Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS));
    }

    static void verify(Path executable, long trustedOwner, long backupUid) throws IOException {
        if (backupUid == 0 || backupUid == trustedOwner || ownerUid(executable) != trustedOwner) {
            throw new IOException("Backup and native tool must use distinct trusted identities");
        }
        verifyInstallationPath(executable, trustedOwner);
        if (!Files.isExecutable(executable)) throw new IOException("Native export tool is not executable");

        try (DirectoryStream<Path> libraries = Files.newDirectoryStream(executable.getParent(), "*.so*")) {
            for (Path library : libraries) {
                Path resolved = library.toRealPath();
                if (resolved.equals(library)) requireTrusted(resolved, false, trustedOwner);
                else verifyInstallationPath(resolved, trustedOwner);
            }
        }
    }

    private static void verifyInstallationPath(Path file, long trustedOwner) throws IOException {
        if (!file.equals(file.toRealPath())) throw new IOException("Native tool path traverses a symbolic link");
        requireTrusted(file, false, trustedOwner);
        for (Path parent = file.getParent(); parent != null; parent = parent.getParent()) {
            requireTrusted(parent, true, trustedOwner);
        }
    }

    private static void requireTrusted(Path path, boolean directory, long trustedOwner) throws IOException {
        PosixFileAttributes attributes = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        long owner = ownerUid(path);
        Set<PosixFilePermission> permissions = attributes.permissions();
        if ((directory ? !attributes.isDirectory() : !attributes.isRegularFile())
                || (owner != 0 && owner != trustedOwner) || permissions.contains(PosixFilePermission.GROUP_WRITE)
                || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new IOException("Untrusted native tool installation path");
        }
    }
}
