package com.hrtoolkit.console.features.metrics;

import com.hrtoolkit.console.features.host.HostProbe;
import com.hrtoolkit.console.features.host.HostSnapshot;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class ResourceMetricsServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void returnsStrictRangeCurrentValuesDisksAndTheLogMount() throws Exception {
        long now = Instant.parse("2026-09-24T10:00:00Z").toEpochMilli();
        MetricHistoryRepository history = new MetricHistoryRepository(temporaryDirectory.resolve("metrics"), ZoneId.of("UTC"), 7);
        history.append(sample(now - 70_000L, 5.0d, 40.0d));
        history.append(sample(now - 30_000L, 15.0d, 50.0d));
        history.append(sample(now - 5_000L, 25.0d, 60.0d));
        Path logs = Files.createDirectories(temporaryDirectory.resolve("app/logs"));
        Files.write(logs.resolve("error.log"), new byte[128]);
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().setLogDirectory(logs.toString());
        HostProbe host = () -> new HostSnapshot("Linux", "1", "x86_64", "host", 8,
                16_000L, 4_000L, Arrays.asList(
                new HostSnapshot.Disk("/dev/root", "/", 1000L, 400L),
                new HostSnapshot.Disk("/dev/data", temporaryDirectory.toString(), 2000L, 500L)));
        ResourceMetricsService service = new ResourceMetricsService(
                () -> sample(now, 30.0d, 65.0d), history, host, config, () -> Instant.ofEpochMilli(now));

        service.refresh();
        service.refreshLogUsage();
        ResourceMetricsView view = service.view(MetricRange.SIXTY_SECONDS);

        assertThat(view.getStartAt()).isEqualTo(now - 60_000L);
        assertThat(view.getEndAt()).isEqualTo(now);
        assertThat(view.getCpuSeries()).hasSize(3);
        assertThat(view.getCpuSeries().get(0).getTimestamp()).isEqualTo(now - 30_000L);
        assertThat(view.getCurrent().getCpuPercent()).isEqualTo(30.0d);
        assertThat(view.getCpuCores()).isEqualTo(8);
        assertThat(view.getDisks()).hasSize(2);
        assertThat(view.getSelectedDiskId()).isEqualTo("/dev/data@" + temporaryDirectory);
        assertThat(view.getLogUsage().getBytes()).isEqualTo(128L);
    }

    @Test
    void preservesSuccessfulMetricsWhenAnotherCollectorPartFails() throws Exception {
        long now = Instant.parse("2026-09-24T10:00:00Z").toEpochMilli();
        MetricHistoryRepository history = new MetricHistoryRepository(temporaryDirectory.resolve("metrics"), ZoneId.of("UTC"), 7);
        ResourceSample partial = new ResourceSample(now, null, 55.0d, 550L, 1000L,
                "CPU 数据读取失败", null);
        HostProbe failedHost = () -> { throw new IllegalStateException("disk unavailable"); };
        ResourceMetricsService service = new ResourceMetricsService(
                () -> partial, history, failedHost, ToolkitConfig.defaults(), () -> Instant.ofEpochMilli(now));

        service.refresh();
        ResourceMetricsView view = service.view(MetricRange.SIXTY_SECONDS);

        assertThat(view.getCurrent().getCpuError()).isEqualTo("CPU 数据读取失败");
        assertThat(view.getCurrent().getMemoryPercent()).isEqualTo(55.0d);
        assertThat(view.getDisks()).isEmpty();
        assertThat(view.getDiskError()).isEqualTo("磁盘数据读取失败");
    }

    @Test
    void refreshWritesOneSampleAndRetentionCleanupRuns() throws Exception {
        long now = Instant.parse("2026-09-24T10:00:00Z").toEpochMilli();
        Path metrics = temporaryDirectory.resolve("metrics");
        Files.createDirectories(metrics);
        Files.write(metrics.resolve("metrics-2026-09-01.jsonl"), new byte[] { 1 });
        MetricHistoryRepository history = new MetricHistoryRepository(metrics, ZoneId.of("UTC"), 7);
        AtomicInteger collections = new AtomicInteger();
        ResourceMetricsService service = new ResourceMetricsService(
                () -> { collections.incrementAndGet(); return sample(now, 10.0d, 20.0d); },
                history, emptyHost(), ToolkitConfig.defaults(), () -> Instant.ofEpochMilli(now));

        service.refresh();

        assertThat(collections).hasValue(1);
        assertThat(history.query(now, now, 0L)).hasSize(1);
        assertThat(metrics.resolve("metrics-2026-09-01.jsonl")).doesNotExist();
    }

    @Test
    void exposesPersistedDailyLogUsageAfterRestart() throws Exception {
        long now = Instant.parse("2026-09-24T10:00:00Z").toEpochMilli();
        Path logs = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Files.write(logs.resolve("info.log"), new byte[512]);
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().setLogDirectory(logs.toString());
        Path metrics = temporaryDirectory.resolve("metrics");
        ResourceMetricsService first = new ResourceMetricsService(
                () -> sample(now, 10.0d, 20.0d),
                new MetricHistoryRepository(metrics, ZoneId.of("UTC"), 7),
                new LogUsageHistoryRepository(metrics.resolve("logs"), ZoneId.of("UTC"), 90),
                emptyHost(), config, () -> Instant.ofEpochMilli(now));
        first.refreshLogUsage();

        ResourceMetricsService restarted = new ResourceMetricsService(
                () -> sample(now, 10.0d, 20.0d),
                new MetricHistoryRepository(metrics, ZoneId.of("UTC"), 7),
                new LogUsageHistoryRepository(metrics.resolve("logs"), ZoneId.of("UTC"), 90),
                emptyHost(), config, () -> Instant.ofEpochMilli(now));
        ResourceMetricsView view = restarted.view(MetricRange.TWENTY_FOUR_HOURS);

        assertThat(view.getLogSeries()).hasSize(1);
        assertThat(view.getLogSeries().get(0).getValue()).isEqualTo(512.0d);
    }

    @Test
    void keepsCurrentLogUsageWhenHistoryPersistenceFails() throws Exception {
        long now = Instant.parse("2026-09-24T10:00:00Z").toEpochMilli();
        Path logs = Files.createDirectories(temporaryDirectory.resolve("logs-current"));
        Files.write(logs.resolve("error.log"), new byte[256]);
        Path invalidHistoryDirectory = temporaryDirectory.resolve("history-as-file");
        Files.write(invalidHistoryDirectory, new byte[] { 1 });
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().setLogDirectory(logs.toString());
        ResourceMetricsService service = new ResourceMetricsService(
                () -> sample(now, 10.0d, 20.0d),
                new MetricHistoryRepository(temporaryDirectory.resolve("metrics"), ZoneId.of("UTC"), 7),
                new LogUsageHistoryRepository(invalidHistoryDirectory, ZoneId.of("UTC"), 90),
                emptyHost(), config, () -> Instant.ofEpochMilli(now));

        service.refreshLogUsage();

        assertThat(service.view(MetricRange.SIXTY_SECONDS).getLogUsage().getBytes()).isEqualTo(256L);
        assertThat(service.view(MetricRange.SIXTY_SECONDS).getLogUsage().getError()).isNull();
    }

    @Test
    void periodicResourceSamplingDoesNotReprobeDisks() throws Exception {
        long now = Instant.parse("2026-09-24T10:00:00Z").toEpochMilli();
        AtomicInteger hostProbes = new AtomicInteger();
        HostProbe host = () -> {
            hostProbes.incrementAndGet();
            return new HostSnapshot("Linux", "1", "x86_64", "host", 4,
                    1000L, 500L, Collections.<HostSnapshot.Disk>emptyList());
        };
        ResourceMetricsService service = new ResourceMetricsService(
                () -> sample(now, 10.0d, 20.0d),
                new MetricHistoryRepository(temporaryDirectory.resolve("metrics-periodic"), ZoneId.of("UTC"), 7),
                host, ToolkitConfig.defaults(), () -> Instant.ofEpochMilli(now));

        service.refresh();
        service.sampleResource();

        assertThat(hostProbes).hasValue(1);
    }

    private static HostProbe emptyHost() {
        return () -> new HostSnapshot("Linux", "1", "x86_64", "host", 4,
                1000L, 500L, Collections.<HostSnapshot.Disk>emptyList());
    }

    private static ResourceSample sample(long timestamp, double cpu, double memory) {
        return new ResourceSample(timestamp, cpu, memory, 600L, 1000L, null, null);
    }
}
