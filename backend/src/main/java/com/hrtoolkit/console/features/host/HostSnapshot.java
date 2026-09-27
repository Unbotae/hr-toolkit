package com.hrtoolkit.console.features.host;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class HostSnapshot {
    private final String operatingSystem;
    private final String operatingSystemVersion;
    private final String architecture;
    private final String hostname;
    private final int cpuCores;
    private final long memoryTotalBytes;
    private final long memoryAvailableBytes;
    private final List<Disk> disks;

    public HostSnapshot(String operatingSystem, String operatingSystemVersion, String architecture,
                        String hostname, int cpuCores, long memoryTotalBytes, long memoryAvailableBytes,
                        List<Disk> disks) {
        this.operatingSystem = operatingSystem;
        this.operatingSystemVersion = operatingSystemVersion;
        this.architecture = architecture;
        this.hostname = hostname;
        this.cpuCores = cpuCores;
        this.memoryTotalBytes = memoryTotalBytes;
        this.memoryAvailableBytes = memoryAvailableBytes;
        this.disks = Collections.unmodifiableList(new ArrayList<Disk>(disks));
    }

    public String getOperatingSystem() { return operatingSystem; }
    public String getOperatingSystemVersion() { return operatingSystemVersion; }
    public String getArchitecture() { return architecture; }
    public String getHostname() { return hostname; }
    public int getCpuCores() { return cpuCores; }
    public long getMemoryTotalBytes() { return memoryTotalBytes; }
    public long getMemoryAvailableBytes() { return memoryAvailableBytes; }
    public List<Disk> getDisks() { return disks; }

    public static final class Disk {
        private final String device;
        private final String mountPoint;
        private final long totalBytes;
        private final long usableBytes;

        public Disk(String device, String mountPoint, long totalBytes, long usableBytes) {
            this.device = device;
            this.mountPoint = mountPoint;
            this.totalBytes = totalBytes;
            this.usableBytes = usableBytes;
        }

        public String getDevice() { return device; }
        public String getMountPoint() { return mountPoint; }
        public long getTotalBytes() { return totalBytes; }
        public long getUsableBytes() { return usableBytes; }
    }
}
