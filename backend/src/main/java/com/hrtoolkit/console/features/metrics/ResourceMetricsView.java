package com.hrtoolkit.console.features.metrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ResourceMetricsView {
    private final String range;
    private final long startAt;
    private final long endAt;
    private final long gapThresholdMillis;
    private final int cpuCores;
    private final ResourceSample current;
    private final List<Point> cpuSeries;
    private final List<Point> memorySeries;
    private final List<Disk> disks;
    private final String selectedDiskId;
    private final String diskError;
    private final LogUsage logUsage;
    private final List<Point> logSeries;
    private final String historyError;

    public ResourceMetricsView(String range, long startAt, long endAt, long gapThresholdMillis,
                               int cpuCores, ResourceSample current, List<Point> cpuSeries,
                               List<Point> memorySeries, List<Disk> disks, String selectedDiskId,
                               String diskError, LogUsage logUsage, List<Point> logSeries, String historyError) {
        this.range = range;
        this.startAt = startAt;
        this.endAt = endAt;
        this.gapThresholdMillis = gapThresholdMillis;
        this.cpuCores = cpuCores;
        this.current = current;
        this.cpuSeries = immutable(cpuSeries);
        this.memorySeries = immutable(memorySeries);
        this.disks = immutable(disks);
        this.selectedDiskId = selectedDiskId;
        this.diskError = diskError;
        this.logUsage = logUsage;
        this.logSeries = immutable(logSeries);
        this.historyError = historyError;
    }

    private static <T> List<T> immutable(List<T> source) {
        return Collections.unmodifiableList(new ArrayList<T>(source));
    }

    public String getRange() { return range; }
    public long getStartAt() { return startAt; }
    public long getEndAt() { return endAt; }
    public long getGapThresholdMillis() { return gapThresholdMillis; }
    public int getCpuCores() { return cpuCores; }
    public ResourceSample getCurrent() { return current; }
    public List<Point> getCpuSeries() { return cpuSeries; }
    public List<Point> getMemorySeries() { return memorySeries; }
    public List<Disk> getDisks() { return disks; }
    public String getSelectedDiskId() { return selectedDiskId; }
    public String getDiskError() { return diskError; }
    public LogUsage getLogUsage() { return logUsage; }
    public List<Point> getLogSeries() { return logSeries; }
    public String getHistoryError() { return historyError; }

    public static final class Point {
        private final long timestamp;
        private final double value;

        public Point(long timestamp, double value) {
            this.timestamp = timestamp;
            this.value = value;
        }

        public long getTimestamp() { return timestamp; }
        public double getValue() { return value; }
    }

    public static final class Disk {
        private final String id;
        private final String device;
        private final String mountPoint;
        private final long totalBytes;
        private final long usedBytes;
        private final long usableBytes;
        private final double usedPercent;

        public Disk(String device, String mountPoint, long totalBytes, long usableBytes) {
            this.id = device + "@" + mountPoint;
            this.device = device;
            this.mountPoint = mountPoint;
            this.totalBytes = totalBytes;
            this.usedBytes = Math.max(0L, totalBytes - usableBytes);
            this.usableBytes = usableBytes;
            this.usedPercent = totalBytes <= 0L ? 0.0d : Math.round(usedBytes * 1000.0d / totalBytes) / 10.0d;
        }

        public String getId() { return id; }
        public String getDevice() { return device; }
        public String getMountPoint() { return mountPoint; }
        public long getTotalBytes() { return totalBytes; }
        public long getUsedBytes() { return usedBytes; }
        public long getUsableBytes() { return usableBytes; }
        public double getUsedPercent() { return usedPercent; }
    }

    public static final class LogUsage {
        private final Long bytes;
        private final Long sampledAt;
        private final String error;

        public LogUsage(Long bytes, Long sampledAt, String error) {
            this.bytes = bytes;
            this.sampledAt = sampledAt;
            this.error = error;
        }

        public Long getBytes() { return bytes; }
        public Long getSampledAt() { return sampledAt; }
        public String getError() { return error; }
    }
}
