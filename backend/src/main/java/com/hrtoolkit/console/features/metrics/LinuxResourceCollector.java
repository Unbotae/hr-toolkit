package com.hrtoolkit.console.features.metrics;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.function.Supplier;

public final class LinuxResourceCollector implements ResourceCollector {
    private final Path statPath;
    private final Path memInfoPath;
    private final Supplier<Instant> clock;
    private LinuxMetricParser.CpuCounters previousCpu;

    public LinuxResourceCollector() {
        this(Paths.get("/proc/stat"), Paths.get("/proc/meminfo"), Instant::now);
    }

    LinuxResourceCollector(Path statPath, Path memInfoPath, Supplier<Instant> clock) {
        this.statPath = statPath;
        this.memInfoPath = memInfoPath;
        this.clock = clock;
    }

    @Override
    public synchronized ResourceSample collect() {
        long timestamp = clock.get().toEpochMilli();
        Double cpuPercent = null;
        String cpuError = null;
        try {
            LinuxMetricParser.CpuCounters current = LinuxMetricParser.parseCpu(read(statPath));
            cpuPercent = LinuxMetricParser.cpuUsage(previousCpu, current);
            previousCpu = current;
        } catch (Exception exception) {
            cpuError = "CPU 数据读取失败";
        }

        Double memoryPercent = null;
        Long memoryUsedBytes = null;
        Long memoryTotalBytes = null;
        String memoryError = null;
        try {
            LinuxMetricParser.MemoryUsage memory = LinuxMetricParser.parseMemory(read(memInfoPath));
            memoryTotalBytes = memory.getTotalBytes();
            memoryUsedBytes = memoryTotalBytes - memory.getAvailableBytes();
            memoryPercent = Math.round(memoryUsedBytes * 1000.0d / memoryTotalBytes) / 10.0d;
        } catch (Exception exception) {
            memoryError = "内存数据读取失败";
        }
        return new ResourceSample(timestamp, cpuPercent, memoryPercent, memoryUsedBytes,
                memoryTotalBytes, cpuError, memoryError);
    }

    private static String read(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
