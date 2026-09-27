package com.hrtoolkit.console.features.metrics;

import java.util.HashMap;
import java.util.Map;

public final class LinuxMetricParser {
    private LinuxMetricParser() {
    }

    public static CpuCounters parseCpu(String content) {
        if (content != null) {
            for (String line : content.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("cpu ")) {
                    continue;
                }
                String[] values = trimmed.split("\\s+");
                if (values.length < 5) {
                    break;
                }
                long total = 0L;
                int upper = Math.min(values.length, 9);
                for (int index = 1; index < upper; index++) {
                    total += Long.parseLong(values[index]);
                }
                long idle = Long.parseLong(values[4]);
                if (values.length > 5) {
                    idle += Long.parseLong(values[5]);
                }
                return new CpuCounters(total, idle);
            }
        }
        throw new IllegalArgumentException("无法读取 Linux CPU 统计");
    }

    public static Double cpuUsage(CpuCounters before, CpuCounters after) {
        if (before == null || after == null) {
            return null;
        }
        long totalDelta = after.total - before.total;
        long idleDelta = after.idle - before.idle;
        if (totalDelta <= 0L || idleDelta < 0L || idleDelta > totalDelta) {
            return null;
        }
        double value = (totalDelta - idleDelta) * 100.0d / totalDelta;
        return Math.round(value * 10.0d) / 10.0d;
    }

    public static MemoryUsage parseMemory(String content) {
        Map<String, Long> values = new HashMap<String, Long>();
        if (content != null) {
            for (String line : content.split("\\r?\\n")) {
                int separator = line.indexOf(':');
                if (separator <= 0) {
                    continue;
                }
                String[] raw = line.substring(separator + 1).trim().split("\\s+");
                if (raw.length == 0 || raw[0].isEmpty()) {
                    continue;
                }
                try {
                    values.put(line.substring(0, separator).trim(), Long.parseLong(raw[0]) * 1024L);
                } catch (NumberFormatException ignored) {
                    // A malformed optional line must not hide valid required values.
                }
            }
        }
        Long total = values.get("MemTotal");
        if (total == null || total <= 0L) {
            throw new IllegalArgumentException("无法读取 Linux 内存总量");
        }
        Long available = values.get("MemAvailable");
        if (available == null) {
            available = value(values, "MemFree") + value(values, "Buffers") + value(values, "Cached")
                    + value(values, "SReclaimable") - value(values, "Shmem");
        }
        available = Math.max(0L, Math.min(total, available));
        return new MemoryUsage(total, available);
    }

    private static long value(Map<String, Long> values, String key) {
        Long value = values.get(key);
        return value == null ? 0L : value;
    }

    public static final class CpuCounters {
        private final long total;
        private final long idle;

        private CpuCounters(long total, long idle) {
            this.total = total;
            this.idle = idle;
        }

        public long getTotal() { return total; }
        public long getIdle() { return idle; }
    }

    public static final class MemoryUsage {
        private final long totalBytes;
        private final long availableBytes;

        private MemoryUsage(long totalBytes, long availableBytes) {
            this.totalBytes = totalBytes;
            this.availableBytes = availableBytes;
        }

        public long getTotalBytes() { return totalBytes; }
        public long getAvailableBytes() { return availableBytes; }
    }
}
