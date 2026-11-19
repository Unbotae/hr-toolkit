package com.hrtoolkit.console.features.host;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class LocalHostProbe implements HostProbe {
    private final Path osReleasePath;
    private final Path fallbackOsReleasePath;
    private final Path memInfoPath;
    private final Path mountsPath;

    public LocalHostProbe() {
        this(Paths.get("/etc/os-release"), Paths.get("/usr/lib/os-release"),
                Paths.get("/proc/meminfo"), Paths.get("/proc/mounts"));
    }

    LocalHostProbe(Path osReleasePath, Path fallbackOsReleasePath, Path memInfoPath, Path mountsPath) {
        this.osReleasePath = osReleasePath;
        this.fallbackOsReleasePath = fallbackOsReleasePath;
        this.memInfoPath = memInfoPath;
        this.mountsPath = mountsPath;
    }

    @Override
    public HostSnapshot probe() throws Exception {
        LinuxSystemParser.OsRelease os = LinuxSystemParser.parseOsRelease(readFirstExisting(osReleasePath, fallbackOsReleasePath));
        LinuxSystemParser.MemoryInfo memory = LinuxSystemParser.parseMemoryInfo(readIfPresent(memInfoPath));
        List<HostSnapshot.Disk> disks = inspectDisks(readIfPresent(mountsPath));
        return new HostSnapshot(
                fallback(os.getName(), System.getProperty("os.name", "unknown")),
                fallback(os.getVersion(), System.getProperty("os.version", "unknown")),
                LinuxSystemParser.normalizeArchitecture(System.getProperty("os.arch")),
                hostname(),
                Runtime.getRuntime().availableProcessors(),
                memory.getTotalBytes(),
                memory.getAvailableBytes(),
                disks
        );
    }

    private static List<HostSnapshot.Disk> inspectDisks(String mountsText) {
        List<HostSnapshot.Disk> disks = new ArrayList<HostSnapshot.Disk>();
        Set<String> seenMountPoints = new HashSet<String>();
        for (LinuxSystemParser.Mount mount : LinuxSystemParser.parseMounts(mountsText)) {
            if (!seenMountPoints.add(mount.getMountPoint())) {
                continue;
            }
            Path mountPath = Paths.get(mount.getMountPoint());
            try {
                if (!Files.exists(mountPath)) {
                    continue;
                }
                FileStore store = Files.getFileStore(mountPath);
                disks.add(new HostSnapshot.Disk(mount.getDevice(), mount.getMountPoint(),
                        store.getTotalSpace(), store.getUsableSpace()));
            } catch (IOException ignored) {
                // One inaccessible mount must not prevent the host page from loading.
            }
        }
        return disks;
    }

    private static String readFirstExisting(Path primary, Path fallback) throws IOException {
        if (Files.isRegularFile(primary)) {
            return read(primary);
        }
        return Files.isRegularFile(fallback) ? read(fallback) : "";
    }

    private static String readIfPresent(Path path) throws IOException {
        return Files.isRegularFile(path) ? read(path) : "";
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static String fallback(String value, String defaultValue) {
        return value == null || value.trim().isEmpty() ? defaultValue : value;
    }

    private static String hostname() {
        try {
            // The kernel name is available even on an isolated host without DNS or an /etc/hosts entry.
            String kernelName = readIfPresent(Paths.get("/proc/sys/kernel/hostname")).trim();
            if (!kernelName.isEmpty()) {
                return kernelName;
            }
        } catch (IOException ignored) {
            // Continue with platform lookup when procfs is unavailable.
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception exception) {
            String environment = System.getenv("HOSTNAME");
            return environment == null || environment.trim().isEmpty() ? "unknown" : environment;
        }
    }
}
