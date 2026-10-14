package com.hrtoolkit.console.features.host;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class LinuxSystemParser {
    private static final Set<String> VIRTUAL_FILE_SYSTEMS = new HashSet<String>(Arrays.asList(
            "proc", "sysfs", "tmpfs", "devtmpfs", "devpts", "cgroup", "cgroup2",
            "securityfs", "pstore", "debugfs", "tracefs", "configfs", "fusectl", "mqueue",
            "hugetlbfs", "autofs", "bpf", "binfmt_misc", "rpc_pipefs", "ramfs", "nsfs"
    ));
    private LinuxSystemParser() {
    }

    public static OsRelease parseOsRelease(String content) {
        Map<String, String> values = parseKeyValueLines(content, "=");
        return new OsRelease(values.get("NAME"), values.get("VERSION"), values.get("ID"));
    }

    public static MemoryInfo parseMemoryInfo(String content) {
        Map<String, String> values = parseKeyValueLines(content, ":");
        return new MemoryInfo(toBytes(values.get("MemTotal")), toBytes(values.get("MemAvailable")));
    }

    public static String normalizeArchitecture(String architecture) {
        String normalized = architecture == null ? "unknown" : architecture.trim().toLowerCase(Locale.ROOT);
        if ("amd64".equals(normalized) || "x64".equals(normalized)) {
            return "x86_64";
        }
        if ("arm64".equals(normalized)) {
            return "aarch64";
        }
        return normalized;
    }

    public static String parseCpuModel(String content) {
        if (content == null) {
            return null;
        }
        String[] preferredKeys = { "model name", "hardware", "processor", "cpu model" };
        Map<String, String> values = parseKeyValueLines(content, ":");
        for (String key : preferredKeys) {
            for (Map.Entry<String, String> entry : values.entrySet()) {
                if (key.equals(entry.getKey().toLowerCase(Locale.ROOT))) {
                    String value = entry.getValue().trim();
                    if (!value.isEmpty() && !value.matches("\\d+")) {
                        return value;
                    }
                }
            }
        }
        return null;
    }

    public static List<Mount> parseMounts(String content) {
        List<Mount> mounts = new ArrayList<Mount>();
        if (content == null) {
            return mounts;
        }
        for (String line : content.split("\\r?\\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 3 || VIRTUAL_FILE_SYSTEMS.contains(fields[2])
                    || fields[0].startsWith("/dev/loop")) {
                continue;
            }
            mounts.add(new Mount(unescapeMountField(fields[0]), unescapeMountField(fields[1]), fields[2]));
        }
        return mounts;
    }

    private static String unescapeMountField(String value) {
        return value.replace("\\040", " ")
                .replace("\\011", "\t")
                .replace("\\012", "\n")
                .replace("\\134", "\\");
    }

    private static Map<String, String> parseKeyValueLines(String content, String delimiter) {
        Map<String, String> values = new HashMap<String, String>();
        if (content == null) {
            return values;
        }
        for (String line : content.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int separator = trimmed.indexOf(delimiter);
            if (separator <= 0) {
                continue;
            }
            String key = trimmed.substring(0, separator).trim();
            String value = trimmed.substring(separator + delimiter.length()).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            values.put(key, value);
        }
        return values;
    }

    private static long toBytes(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return 0L;
        }
        String[] parts = raw.trim().split("\\s+");
        long value = Long.parseLong(parts[0]);
        if (parts.length > 1 && "kb".equals(parts[1].toLowerCase(Locale.ROOT))) {
            return value * 1024L;
        }
        return value;
    }

    public static final class OsRelease {
        private final String name;
        private final String version;
        private final String id;

        OsRelease(String name, String version, String id) {
            this.name = name;
            this.version = version;
            this.id = id;
        }

        public String getName() { return name; }
        public String getVersion() { return version; }
        public String getId() { return id; }
    }

    public static final class MemoryInfo {
        private final long totalBytes;
        private final long availableBytes;

        MemoryInfo(long totalBytes, long availableBytes) {
            this.totalBytes = totalBytes;
            this.availableBytes = availableBytes;
        }

        public long getTotalBytes() { return totalBytes; }
        public long getAvailableBytes() { return availableBytes; }
    }

    public static final class Mount {
        private final String device;
        private final String mountPoint;
        private final String fileSystemType;

        Mount(String device, String mountPoint, String fileSystemType) {
            this.device = device;
            this.mountPoint = mountPoint;
            this.fileSystemType = fileSystemType;
        }

        public String getDevice() { return device; }
        public String getMountPoint() { return mountPoint; }
        public String getFileSystemType() { return fileSystemType; }
    }
}
