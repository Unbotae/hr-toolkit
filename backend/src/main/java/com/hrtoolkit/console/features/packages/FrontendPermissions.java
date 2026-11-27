package com.hrtoolkit.console.features.packages;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;

final class FrontendPermissions {
    private FrontendPermissions() { }

    static void prepare(Path staging, Path current) throws IOException {
        if (Files.getFileAttributeView(staging, PosixFileAttributeView.class) == null) return;
        final PosixFileAttributes baseline = Files.readAttributes(current, PosixFileAttributes.class);
        final Set<PosixFilePermission> directoryMode = baseline.permissions();
        final Set<PosixFilePermission> fileMode = fileMode(directoryMode);
        Files.walkFileTree(staging, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                applyMode(file, current.resolve(staging.relativize(file)), false, fileMode, baseline);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                applyMode(directory, current.resolve(staging.relativize(directory)), true, directoryMode, baseline);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void prepareFile(Path staged, Path target) throws IOException {
        if (Files.getFileAttributeView(staged, PosixFileAttributeView.class) == null) return;
        PosixFileAttributes parent = Files.readAttributes(target.getParent(), PosixFileAttributes.class);
        applyMode(staged, target, false, fileMode(parent.permissions()), parent);
    }

    private static void applyMode(Path staged, Path current, boolean directory,
                                  Set<PosixFilePermission> defaultMode, PosixFileAttributes fallback)
            throws IOException {
        boolean correspondingPath = directory
                ? Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)
                : Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS);
        PosixFileAttributes baseline = correspondingPath
                ? Files.readAttributes(current, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS) : fallback;
        Set<PosixFilePermission> permissions = correspondingPath ? baseline.permissions() : defaultMode;
        PosixFileAttributeView view = Files.getFileAttributeView(staged, PosixFileAttributeView.class);
        boolean keepSetgid = directory && Files.getFileStore(staged).supportsFileAttributeView("unix")
                && (hasSetgid(staged) || (correspondingPath && hasSetgid(current)));
        if ((keepSetgid || grantsGroupAccess(permissions)) && !view.readAttributes().group().equals(baseline.group())) {
            view.setGroup(baseline.group());
        }
        view.setPermissions(permissions);
        if (keepSetgid) {
            int mode = (Integer) Files.getAttribute(staged, "unix:mode");
            Files.setAttribute(staged, "unix:mode", (mode & 0777) | 02000);
        }
    }

    private static boolean hasSetgid(Path directory) throws IOException {
        return ((Integer) Files.getAttribute(directory, "unix:mode", LinkOption.NOFOLLOW_LINKS) & 02000) != 0;
    }

    private static boolean grantsGroupAccess(Set<PosixFilePermission> permissions) {
        return (permissions.contains(PosixFilePermission.GROUP_READ) && !permissions.contains(PosixFilePermission.OTHERS_READ))
                || (permissions.contains(PosixFilePermission.GROUP_WRITE) && !permissions.contains(PosixFilePermission.OTHERS_WRITE))
                || (permissions.contains(PosixFilePermission.GROUP_EXECUTE) && !permissions.contains(PosixFilePermission.OTHERS_EXECUTE));
    }

    private static Set<PosixFilePermission> fileMode(Set<PosixFilePermission> directoryMode) {
        Set<PosixFilePermission> permissions = EnumSet.noneOf(PosixFilePermission.class);
        permissions.addAll(directoryMode);
        permissions.remove(PosixFilePermission.OWNER_EXECUTE);
        permissions.remove(PosixFilePermission.GROUP_EXECUTE);
        permissions.remove(PosixFilePermission.OTHERS_EXECUTE);
        return permissions;
    }
}
