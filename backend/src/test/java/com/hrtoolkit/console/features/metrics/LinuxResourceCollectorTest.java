package com.hrtoolkit.console.features.metrics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class LinuxResourceCollectorTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void warmsUpCpuThenCollectsCpuAndMemoryWithoutExternalCommands() throws Exception {
        Path stat = temporaryDirectory.resolve("stat");
        Path meminfo = temporaryDirectory.resolve("meminfo");
        Files.write(stat, "cpu  100 0 50 850 0 0 0 0\n".getBytes(StandardCharsets.UTF_8));
        Files.write(meminfo, "MemTotal: 1024 kB\nMemAvailable: 256 kB\n".getBytes(StandardCharsets.UTF_8));
        LinuxResourceCollector collector = new LinuxResourceCollector(stat, meminfo,
                () -> Instant.parse("2026-09-24T10:00:00Z"));

        ResourceSample warmup = collector.collect();
        Files.write(stat, "cpu  130 0 70 900 0 0 0 0\n".getBytes(StandardCharsets.UTF_8));
        ResourceSample sample = collector.collect();

        assertThat(warmup.getCpuPercent()).isNull();
        assertThat(sample.getCpuPercent()).isEqualTo(50.0d);
        assertThat(sample.getMemoryPercent()).isEqualTo(75.0d);
        assertThat(sample.getMemoryTotalBytes()).isEqualTo(1024L * 1024);
        assertThat(sample.getMemoryUsedBytes()).isEqualTo(768L * 1024);
        assertThat(sample.getTimestamp()).isEqualTo(Instant.parse("2026-09-24T10:00:00Z").toEpochMilli());
    }

    @Test
    void isolatesCpuAndMemoryReadFailures() throws Exception {
        Path stat = temporaryDirectory.resolve("missing-stat");
        Path meminfo = temporaryDirectory.resolve("meminfo");
        Files.write(meminfo, "MemTotal: 1024 kB\nMemAvailable: 512 kB\n".getBytes(StandardCharsets.UTF_8));

        ResourceSample sample = new LinuxResourceCollector(stat, meminfo, Instant::now).collect();

        assertThat(sample.getCpuError()).isNotBlank();
        assertThat(sample.getMemoryPercent()).isEqualTo(50.0d);
        assertThat(sample.getMemoryError()).isNull();
    }
}
