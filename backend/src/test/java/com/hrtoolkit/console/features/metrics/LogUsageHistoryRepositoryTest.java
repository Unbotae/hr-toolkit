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

class LogUsageHistoryRepositoryTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void replacesTheCurrentDayAndReloadsDailyHistory() throws Exception {
        LogUsageHistoryRepository repository = new LogUsageHistoryRepository(
                temporaryDirectory, ZoneId.of("UTC"), 90);
        long firstDay = Instant.parse("2026-09-23T10:00:00Z").toEpochMilli();
        long secondDayMorning = Instant.parse("2026-09-24T08:00:00Z").toEpochMilli();
        long secondDayEvening = Instant.parse("2026-09-24T18:00:00Z").toEpochMilli();

        repository.save(firstDay, 100L);
        repository.save(secondDayMorning, 200L);
        repository.save(secondDayEvening, 260L);

        List<LogUsageHistoryRepository.Entry> entries = repository.query();
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).getBytes()).isEqualTo(100L);
        assertThat(entries.get(1).getTimestamp()).isEqualTo(secondDayEvening);
        assertThat(entries.get(1).getBytes()).isEqualTo(260L);
    }

    @Test
    void ignoresCorruptFilesAndRemovesExpiredDays() throws Exception {
        LogUsageHistoryRepository repository = new LogUsageHistoryRepository(
                temporaryDirectory, ZoneId.of("UTC"), 90);
        Files.write(temporaryDirectory.resolve("log-usage-2026-09-20.json"),
                "not-json".getBytes(StandardCharsets.UTF_8));
        repository.save(Instant.parse("2026-06-01T10:00:00Z").toEpochMilli(), 10L);
        long now = Instant.parse("2026-09-24T10:00:00Z").toEpochMilli();
        repository.save(now, 500L);

        repository.cleanup(now);

        assertThat(repository.query()).extracting(LogUsageHistoryRepository.Entry::getBytes)
                .containsExactly(500L);
        assertThat(temporaryDirectory.resolve("log-usage-2026-06-01.json")).doesNotExist();
    }
}
