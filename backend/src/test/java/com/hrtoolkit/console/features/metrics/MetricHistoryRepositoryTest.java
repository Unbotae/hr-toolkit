package com.hrtoolkit.console.features.metrics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MetricHistoryRepositoryTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void appendsDailyJsonLinesAndReloadsOnlyTheExactRange() throws Exception {
        MetricHistoryRepository repository = new MetricHistoryRepository(temporaryDirectory, ZoneId.of("UTC"), 7);
        repository.append(sample("2026-09-23T23:59:59Z", 10.0d, 40.0d));
        repository.append(sample("2026-09-24T00:00:00Z", 20.0d, 50.0d));
        repository.append(sample("2026-09-24T00:00:05Z", 30.0d, 60.0d));

        List<ResourceSample> loaded = new MetricHistoryRepository(temporaryDirectory, ZoneId.of("UTC"), 7)
                .query(Instant.parse("2026-09-24T00:00:00Z").toEpochMilli(),
                        Instant.parse("2026-09-24T00:00:05Z").toEpochMilli(), 0L);

        assertThat(loaded).extracting(ResourceSample::getCpuPercent).containsExactly(20.0d, 30.0d);
        assertThat(Files.readAllLines(temporaryDirectory.resolve("metrics-2026-09-24.jsonl"), StandardCharsets.UTF_8))
                .hasSize(2);
    }

    @Test
    void aggregatesValuesIntoStableBuckets() throws Exception {
        MetricHistoryRepository repository = new MetricHistoryRepository(temporaryDirectory, ZoneId.of("UTC"), 7);
        repository.append(sample("2026-09-24T10:00:05Z", 10.0d, 40.0d));
        repository.append(sample("2026-09-24T10:00:25Z", 30.0d, 60.0d));
        repository.append(sample("2026-09-24T10:01:05Z", 50.0d, 80.0d));

        List<ResourceSample> loaded = repository.query(
                Instant.parse("2026-09-24T10:00:00Z").toEpochMilli(),
                Instant.parse("2026-09-24T10:02:00Z").toEpochMilli(), 60_000L);

        assertThat(loaded).hasSize(2);
        assertThat(loaded.get(0).getTimestamp()).isEqualTo(Instant.parse("2026-09-24T10:00:00Z").toEpochMilli());
        assertThat(loaded.get(0).getCpuPercent()).isEqualTo(20.0d);
        assertThat(loaded.get(0).getMemoryPercent()).isEqualTo(50.0d);
        assertThat(loaded.get(1).getCpuPercent()).isEqualTo(50.0d);
    }

    @Test
    void keepsAggregatedPointsInsideANonAlignedRequestedWindow() throws Exception {
        MetricHistoryRepository repository = new MetricHistoryRepository(temporaryDirectory, ZoneId.of("UTC"), 7);
        repository.append(sample("2026-09-24T10:03:10Z", 10.0d, 40.0d));
        repository.append(sample("2026-09-24T10:04:10Z", 20.0d, 50.0d));

        long start = Instant.parse("2026-09-24T10:03:05Z").toEpochMilli();
        List<ResourceSample> loaded = repository.query(start,
                Instant.parse("2026-09-24T10:05:05Z").toEpochMilli(), 60_000L);

        assertThat(loaded).extracting(ResourceSample::getTimestamp)
                .containsExactly(start, start + 60_000L);
    }

    @Test
    void skipsCorruptLinesWithoutLosingOtherHistory() throws Exception {
        MetricHistoryRepository repository = new MetricHistoryRepository(temporaryDirectory, ZoneId.of("UTC"), 7);
        repository.append(sample("2026-09-24T10:00:00Z", 10.0d, 40.0d));
        Files.write(temporaryDirectory.resolve("metrics-2026-09-24.jsonl"),
                "not-json\n".getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        repository.append(sample("2026-09-24T10:00:05Z", 20.0d, 50.0d));

        assertThat(repository.query(
                Instant.parse("2026-09-24T09:59:00Z").toEpochMilli(),
                Instant.parse("2026-09-24T10:01:00Z").toEpochMilli(), 0L)).hasSize(2);
    }

    @Test
    void removesDailyFilesOutsideTheSevenDayWindow() throws Exception {
        MetricHistoryRepository repository = new MetricHistoryRepository(temporaryDirectory, ZoneId.of("UTC"), 7);
        Files.write(temporaryDirectory.resolve("metrics-2026-09-17.jsonl"), new byte[] { 1 });
        Files.write(temporaryDirectory.resolve("metrics-2026-09-18.jsonl"), new byte[] { 1 });
        Files.write(temporaryDirectory.resolve("unrelated.txt"), new byte[] { 1 });

        repository.cleanup(Instant.parse("2026-09-24T12:00:00Z").toEpochMilli());

        assertThat(temporaryDirectory.resolve("metrics-2026-09-17.jsonl")).doesNotExist();
        assertThat(temporaryDirectory.resolve("metrics-2026-09-18.jsonl")).exists();
        assertThat(temporaryDirectory.resolve("unrelated.txt")).exists();
    }

    @Test
    void mapsPublicRangeNamesToFixedWindowsAndBuckets() {
        assertThat(MetricRange.parse("10m").getDurationMillis()).isEqualTo(600_000L);
        assertThat(MetricRange.parse("10m").getBucketMillis()).isZero();
        assertThat(MetricRange.parse("60s").getDurationMillis()).isEqualTo(60_000L);
        assertThat(MetricRange.parse("1h").getBucketMillis()).isEqualTo(60_000L);
        assertThat(MetricRange.parse("24h").getBucketMillis()).isEqualTo(300_000L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> MetricRange.parse("auto"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ResourceSample sample(String timestamp, double cpu, double memory) {
        return new ResourceSample(Instant.parse(timestamp).toEpochMilli(), cpu, memory,
                600L, 1000L, null, null);
    }
}
