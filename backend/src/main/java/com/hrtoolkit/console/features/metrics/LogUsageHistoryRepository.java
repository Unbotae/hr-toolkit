package com.hrtoolkit.console.features.metrics;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class LogUsageHistoryRepository {
    private static final String PREFIX = "log-usage-";
    private static final String SUFFIX = ".json";
    private final Path directory;
    private final ZoneId zoneId;
    private final int retentionDays;
    private final ObjectMapper mapper = new ObjectMapper();

    public LogUsageHistoryRepository(Path directory) {
        this(directory, ZoneId.systemDefault(), 90);
    }

    LogUsageHistoryRepository(Path directory, ZoneId zoneId, int retentionDays) {
        if (retentionDays < 1) {
            throw new IllegalArgumentException("日志占用历史保留天数必须大于零");
        }
        this.directory = directory.toAbsolutePath().normalize();
        this.zoneId = zoneId;
        this.retentionDays = retentionDays;
    }

    public synchronized void save(long timestamp, long bytes) throws IOException {
        Files.createDirectories(directory);
        Path target = fileFor(timestamp);
        Path temporary = directory.resolve(target.getFileName().toString() + ".tmp");
        Files.write(temporary, mapper.writeValueAsBytes(new Entry(timestamp, bytes)));
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public synchronized List<Entry> query() throws IOException {
        Files.createDirectories(directory);
        List<Entry> entries = new ArrayList<Entry>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, PREFIX + "*" + SUFFIX)) {
            for (Path file : files) {
                try {
                    entries.add(mapper.readValue(file.toFile(), Entry.class));
                } catch (Exception ignored) {
                    // One interrupted or damaged daily snapshot must not hide the remaining history.
                }
            }
        }
        Collections.sort(entries, Comparator.comparingLong(Entry::getTimestamp));
        return entries;
    }

    public synchronized void cleanup(long nowMillis) throws IOException {
        Files.createDirectories(directory);
        LocalDate oldest = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
                .minusDays(retentionDays - 1L);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, PREFIX + "*" + SUFFIX)) {
            for (Path file : files) {
                LocalDate date = dateFromFile(file);
                if (date != null && date.isBefore(oldest)) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private Path fileFor(long timestamp) {
        LocalDate date = Instant.ofEpochMilli(timestamp).atZone(zoneId).toLocalDate();
        return directory.resolve(PREFIX + date + SUFFIX);
    }

    private static LocalDate dateFromFile(Path file) {
        String name = file.getFileName().toString();
        if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) {
            return null;
        }
        try {
            return LocalDate.parse(name.substring(PREFIX.length(), name.length() - SUFFIX.length()));
        } catch (DateTimeParseException exception) {
            return null;
        }
    }

    public static final class Entry {
        private final long timestamp;
        private final long bytes;

        @JsonCreator
        public Entry(@JsonProperty("timestamp") long timestamp, @JsonProperty("bytes") long bytes) {
            this.timestamp = timestamp;
            this.bytes = bytes;
        }

        public long getTimestamp() { return timestamp; }
        public long getBytes() { return bytes; }
    }
}
