package com.hrtoolkit.console.features.notifications;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ResourceAlertObservation {
    private final Double cpuOneMinuteAverage;
    private final Double memoryPercent;
    private final List<Disk> disks;

    public ResourceAlertObservation(Double cpuOneMinuteAverage, Double memoryPercent, List<Disk> disks) {
        this.cpuOneMinuteAverage = cpuOneMinuteAverage;
        this.memoryPercent = memoryPercent;
        this.disks = disks == null ? Collections.<Disk>emptyList()
                : Collections.unmodifiableList(new ArrayList<Disk>(disks));
    }

    public Double getCpuOneMinuteAverage() { return cpuOneMinuteAverage; }
    public Double getMemoryPercent() { return memoryPercent; }
    public List<Disk> getDisks() { return disks; }

    public static final class Disk {
        private final String id;
        private final String device;
        private final String mountPoint;
        private final double usedPercent;

        public Disk(String id, String device, String mountPoint, double usedPercent) {
            this.id = id;
            this.device = device;
            this.mountPoint = mountPoint;
            this.usedPercent = usedPercent;
        }

        public String getId() { return id; }
        public String getDevice() { return device; }
        public String getMountPoint() { return mountPoint; }
        public double getUsedPercent() { return usedPercent; }
    }
}
