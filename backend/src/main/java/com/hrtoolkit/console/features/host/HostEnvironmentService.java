package com.hrtoolkit.console.features.host;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.function.Supplier;

public final class HostEnvironmentService {
    public interface Source {
        HostEnvironmentSnapshot.SystemInfo system() throws Exception;
        HostEnvironmentSnapshot.HardwareInfo hardware() throws Exception;
        HostEnvironmentSnapshot.JavaInfo javaRuntime() throws Exception;
    }

    private final Source source;
    private final Supplier<Instant> clock;

    public HostEnvironmentService() {
        this(new LocalSource(new LocalHostProbe()), Instant::now);
    }

    public HostEnvironmentService(Source source, Supplier<Instant> clock) {
        this.source = source;
        this.clock = clock;
    }

    public HostEnvironmentSnapshot collect() {
        return new HostEnvironmentSnapshot(
                clock.get().toString(),
                collectSystem(),
                collectHardware(),
                collectJava(),
                commands()
        );
    }

    private HostEnvironmentSnapshot.SystemInfo collectSystem() {
        try {
            return source.system();
        } catch (Exception exception) {
            return new HostEnvironmentSnapshot.SystemInfo(null, null, null, null, null,
                    Collections.<String>emptyList(), null, "系统信息读取失败：" + message(exception));
        }
    }

    private HostEnvironmentSnapshot.HardwareInfo collectHardware() {
        try {
            return source.hardware();
        } catch (Exception exception) {
            return new HostEnvironmentSnapshot.HardwareInfo(null, 0, 0L,
                    Collections.<HostEnvironmentSnapshot.DiskInfo>emptyList(),
                    "硬件信息读取失败：" + message(exception));
        }
    }

    private HostEnvironmentSnapshot.JavaInfo collectJava() {
        try {
            return source.javaRuntime();
        } catch (Exception exception) {
            return new HostEnvironmentSnapshot.JavaInfo(null, null, null, null, null,
                    "Java 信息读取失败：" + message(exception));
        }
    }

    private static String message(Exception exception) {
        String value = exception.getMessage();
        return value == null || value.trim().isEmpty() ? exception.getClass().getSimpleName() : value;
    }

    private static List<HostEnvironmentSnapshot.CommandReference> commands() {
        List<HostEnvironmentSnapshot.CommandReference> commands = new ArrayList<HostEnvironmentSnapshot.CommandReference>();
        commands.add(command("# 查看操作系统信息", "cat /etc/os-release"));
        commands.add(command("# 查看内核、主机类型和架构", "uname -srmo"));
        commands.add(command("# 查看主机名", "hostname"));
        commands.add(command("# 查看本机 IP 地址", "hostname -I"));
        commands.add(command("# 查看当前运行用户", "id -un"));
        commands.add(command("# 查看处理器型号和核心", "lscpu"));
        commands.add(command("# 查看内存容量", "free -h"));
        commands.add(command("# 查看真实磁盘和挂载点", "df -hT"));
        commands.add(command("# 查看 Java 运行版本", "java -version"));
        commands.add(command("# 查看当前 Java 可执行文件", "readlink -f \"$(command -v java)\""));
        return commands;
    }

    private static HostEnvironmentSnapshot.CommandReference command(String comment, String command) {
        return new HostEnvironmentSnapshot.CommandReference(comment, command);
    }

    private static final class LocalSource implements Source {
        private final HostProbe hostProbe;

        private LocalSource(HostProbe hostProbe) {
            this.hostProbe = hostProbe;
        }

        @Override
        public HostEnvironmentSnapshot.SystemInfo system() throws Exception {
            HostSnapshot host = hostProbe.probe();
            return new HostEnvironmentSnapshot.SystemInfo(
                    host.getHostname(),
                    host.getOperatingSystem(),
                    host.getOperatingSystemVersion(),
                    readTrimmed(Paths.get("/proc/sys/kernel/osrelease"), System.getProperty("os.version", "unknown")),
                    host.getArchitecture(),
                    ipAddresses(),
                    System.getProperty("user.name", "unknown"),
                    null
            );
        }

        @Override
        public HostEnvironmentSnapshot.HardwareInfo hardware() throws Exception {
            HostSnapshot host = hostProbe.probe();
            List<HostEnvironmentSnapshot.DiskInfo> disks = new ArrayList<HostEnvironmentSnapshot.DiskInfo>();
            for (HostSnapshot.Disk disk : host.getDisks()) {
                disks.add(new HostEnvironmentSnapshot.DiskInfo(
                        disk.getDevice(), disk.getMountPoint(), disk.getTotalBytes(), disk.getUsableBytes()));
            }
            String cpuModel = LinuxSystemParser.parseCpuModel(readTrimmed(Paths.get("/proc/cpuinfo"), ""));
            if (cpuModel == null) {
                cpuModel = host.getArchitecture();
            }
            return new HostEnvironmentSnapshot.HardwareInfo(
                    cpuModel, host.getCpuCores(), host.getMemoryTotalBytes(), disks, null);
        }

        @Override
        public HostEnvironmentSnapshot.JavaInfo javaRuntime() {
            List<String> arguments = ManagementFactory.getRuntimeMXBean().getInputArguments();
            return new HostEnvironmentSnapshot.JavaInfo(
                    System.getProperty("java.version", "unknown"),
                    System.getProperty("java.vendor", "unknown"),
                    System.getProperty("java.home", "unknown"),
                    System.getProperty("java.vm.name", "unknown"),
                    join(arguments),
                    null
            );
        }

        private static String readTrimmed(Path path, String fallback) throws IOException {
            if (!Files.isRegularFile(path)) {
                return fallback;
            }
            return new String(Files.readAllBytes(path), StandardCharsets.UTF_8).trim();
        }

        private static List<String> ipAddresses() throws Exception {
            List<String> addresses = new ArrayList<String>();
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback() || network.isVirtual()) {
                    continue;
                }
                Enumeration<InetAddress> values = network.getInetAddresses();
                while (values.hasMoreElements()) {
                    InetAddress address = values.nextElement();
                    if (!address.isLoopbackAddress() && !address.isLinkLocalAddress()) {
                        addresses.add(address.getHostAddress());
                    }
                }
            }
            Collections.sort(addresses, Comparator.comparing(value -> value.contains(":") ? "1" + value : "0" + value));
            return addresses;
        }

        private static String join(List<String> values) {
            StringBuilder builder = new StringBuilder();
            for (String value : values) {
                if (builder.length() > 0) {
                    builder.append(' ');
                }
                builder.append(value);
            }
            return builder.toString();
        }
    }
}
