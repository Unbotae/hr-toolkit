package com.hrtoolkit.console.features.host;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class HostEnvironmentSnapshot {
    private final String collectedAt;
    private final SystemInfo system;
    private final HardwareInfo hardware;
    private final JavaInfo javaRuntime;
    private final List<CommandReference> commands;

    public HostEnvironmentSnapshot(String collectedAt, SystemInfo system, HardwareInfo hardware,
                                   JavaInfo javaRuntime, List<CommandReference> commands) {
        this.collectedAt = collectedAt;
        this.system = system;
        this.hardware = hardware;
        this.javaRuntime = javaRuntime;
        this.commands = immutable(commands);
    }

    public String getCollectedAt() { return collectedAt; }
    public SystemInfo getSystem() { return system; }
    public HardwareInfo getHardware() { return hardware; }
    public JavaInfo getJavaRuntime() { return javaRuntime; }
    public List<CommandReference> getCommands() { return commands; }

    private static <T> List<T> immutable(List<T> values) {
        return Collections.unmodifiableList(new ArrayList<T>(values == null ? Collections.<T>emptyList() : values));
    }

    public static final class SystemInfo {
        private final String hostname;
        private final String operatingSystem;
        private final String operatingSystemVersion;
        private final String kernelVersion;
        private final String architecture;
        private final List<String> ipAddresses;
        private final String currentUser;
        private final String error;

        public SystemInfo(String hostname, String operatingSystem, String operatingSystemVersion,
                          String kernelVersion, String architecture, List<String> ipAddresses,
                          String currentUser, String error) {
            this.hostname = hostname;
            this.operatingSystem = operatingSystem;
            this.operatingSystemVersion = operatingSystemVersion;
            this.kernelVersion = kernelVersion;
            this.architecture = architecture;
            this.ipAddresses = immutable(ipAddresses);
            this.currentUser = currentUser;
            this.error = error;
        }

        public String getHostname() { return hostname; }
        public String getOperatingSystem() { return operatingSystem; }
        public String getOperatingSystemVersion() { return operatingSystemVersion; }
        public String getKernelVersion() { return kernelVersion; }
        public String getArchitecture() { return architecture; }
        public List<String> getIpAddresses() { return ipAddresses; }
        public String getCurrentUser() { return currentUser; }
        public String getError() { return error; }
    }

    public static final class HardwareInfo {
        private final String cpuModel;
        private final int cpuCores;
        private final long memoryTotalBytes;
        private final List<DiskInfo> disks;
        private final String error;

        public HardwareInfo(String cpuModel, int cpuCores, long memoryTotalBytes,
                            List<DiskInfo> disks, String error) {
            this.cpuModel = cpuModel;
            this.cpuCores = cpuCores;
            this.memoryTotalBytes = memoryTotalBytes;
            this.disks = immutable(disks);
            this.error = error;
        }

        public String getCpuModel() { return cpuModel; }
        public int getCpuCores() { return cpuCores; }
        public long getMemoryTotalBytes() { return memoryTotalBytes; }
        public List<DiskInfo> getDisks() { return disks; }
        public String getError() { return error; }
    }

    public static final class DiskInfo {
        private final String device;
        private final String mountPoint;
        private final long totalBytes;
        private final long usableBytes;

        public DiskInfo(String device, String mountPoint, long totalBytes, long usableBytes) {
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

    public static final class JavaInfo {
        private final String version;
        private final String vendor;
        private final String home;
        private final String virtualMachine;
        private final String inputArguments;
        private final String error;

        public JavaInfo(String version, String vendor, String home, String virtualMachine,
                        String inputArguments, String error) {
            this.version = version;
            this.vendor = vendor;
            this.home = home;
            this.virtualMachine = virtualMachine;
            this.inputArguments = inputArguments;
            this.error = error;
        }

        public String getVersion() { return version; }
        public String getVendor() { return vendor; }
        public String getHome() { return home; }
        public String getVirtualMachine() { return virtualMachine; }
        public String getInputArguments() { return inputArguments; }
        public String getError() { return error; }
    }

    public static final class CommandReference {
        private final String comment;
        private final String command;

        public CommandReference(String comment, String command) {
            this.comment = comment;
            this.command = command;
        }

        public String getComment() { return comment; }
        public String getCommand() { return command; }
    }
}
