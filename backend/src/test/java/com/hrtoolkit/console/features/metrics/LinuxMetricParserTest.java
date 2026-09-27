package com.hrtoolkit.console.features.metrics;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LinuxMetricParserTest {
    @Test
    void parsesAggregateCpuCountersWithoutDoubleCountingGuestTime() {
        LinuxMetricParser.CpuCounters counters = LinuxMetricParser.parseCpu(
                "cpu  100 20 30 400 10 5 6 7 80 2\ncpu0 1 2 3 4 5 6 7 8 9 10\n");

        assertThat(counters.getTotal()).isEqualTo(578L);
        assertThat(counters.getIdle()).isEqualTo(410L);
    }

    @Test
    void calculatesCpuUsageBetweenTwoSnapshots() {
        LinuxMetricParser.CpuCounters before = LinuxMetricParser.parseCpu("cpu  100 0 50 850 0 0 0 0\n");
        LinuxMetricParser.CpuCounters after = LinuxMetricParser.parseCpu("cpu  130 0 70 900 0 0 0 0\n");

        assertThat(LinuxMetricParser.cpuUsage(before, after)).isEqualTo(50.0d);
        assertThat(LinuxMetricParser.cpuUsage(after, before)).isNull();
    }

    @Test
    void parsesMemoryAndFallsBackWhenMemAvailableIsMissing() {
        LinuxMetricParser.MemoryUsage direct = LinuxMetricParser.parseMemory(
                "MemTotal: 16384 kB\nMemAvailable: 4096 kB\n");
        LinuxMetricParser.MemoryUsage fallback = LinuxMetricParser.parseMemory(
                "MemTotal: 16384 kB\nMemFree: 1024 kB\nBuffers: 512 kB\nCached: 2048 kB\nSReclaimable: 256 kB\nShmem: 128 kB\n");

        assertThat(direct.getTotalBytes()).isEqualTo(16L * 1024 * 1024);
        assertThat(direct.getAvailableBytes()).isEqualTo(4L * 1024 * 1024);
        assertThat(fallback.getAvailableBytes()).isEqualTo((1024L + 512 + 2048 + 256 - 128) * 1024);
    }

    @Test
    void rejectsMissingOrInvalidRequiredValues() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LinuxMetricParser.parseCpu("cpu0 1 2 3 4\n"))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LinuxMetricParser.parseMemory("MemFree: 10 kB\n"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
