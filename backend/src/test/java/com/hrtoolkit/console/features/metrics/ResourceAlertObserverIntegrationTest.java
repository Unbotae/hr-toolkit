package com.hrtoolkit.console.features.metrics;

import com.hrtoolkit.console.features.host.HostProbe;
import com.hrtoolkit.console.features.host.HostSnapshot;
import com.hrtoolkit.console.features.notifications.ResourceAlertObservation;
import com.hrtoolkit.console.features.notifications.ResourceAlertObserver;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ResourceAlertObserverIntegrationTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void publishesOneMinuteCpuAverageCurrentMemoryAndEveryDisk() throws Exception {
        long now = Instant.parse("2026-09-26T10:00:00Z").toEpochMilli();
        MetricHistoryRepository history = new MetricHistoryRepository(temporaryDirectory.resolve("metrics"), ZoneId.of("UTC"), 7);
        history.append(sample(now - 50_000L, 70.0d, 40.0d));
        history.append(sample(now - 20_000L, 90.0d, 50.0d));
        AtomicReference<ResourceAlertObservation> received = new AtomicReference<ResourceAlertObservation>();
        ResourceAlertObserver observer = received::set;
        HostProbe host = () -> new HostSnapshot("Linux", "1", "x86_64", "host", 4, 1000L, 500L,
                Arrays.asList(new HostSnapshot.Disk("/dev/vda1", "/", 1000L, 100L),
                        new HostSnapshot.Disk("/dev/vdb1", "/data", 2000L, 300L)));
        ResourceMetricsService service = new ResourceMetricsService(
                () -> sample(now, 80.0d, 96.0d), history, null, host, ToolkitConfig.defaults(),
                () -> Instant.ofEpochMilli(now), observer);

        service.refresh();

        assertThat(received.get().getCpuOneMinuteAverage()).isEqualTo(80.0d);
        assertThat(received.get().getMemoryPercent()).isEqualTo(96.0d);
        assertThat(received.get().getDisks()).hasSize(2);
        assertThat(received.get().getDisks().get(0).getUsedPercent()).isEqualTo(90.0d);
    }

    private static ResourceSample sample(long timestamp, double cpu, double memory) {
        return new ResourceSample(timestamp, cpu, memory, 600L, 1000L, null, null);
    }
}
