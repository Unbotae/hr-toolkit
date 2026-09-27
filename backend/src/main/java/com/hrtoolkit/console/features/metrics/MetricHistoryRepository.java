package com.hrtoolkit.console.features.metrics;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class MetricHistoryRepository {
    private static final String PREFIX = "metrics-";
    private static final String SUFFIX = ".jsonl";
    private final Path directory;
    private final ZoneId zoneId;
    private final int retentionDays;
    private final ObjectMapper mapper = new ObjectMapper();

    public MetricHistoryRepository(Path directory) {
        this(directory, ZoneId.systemDefault(), 7);
    }

    MetricHistoryRepository(Path directory, ZoneId zoneId, int retentionDays) {
        if (retentionDays < 1) {
            throw new IllegalArgumentException("资源历史保留天数必须大于零");
        }
        this.directory = directory.toAbsolutePath().normalize();
        this.zoneId = zoneId;
        this.retentionDays = retentionDays;
    }

    public synchronized void append(ResourceSample sample) throws IOException {
        Files.createDirectories(directory);
        String line = mapper.writeValueAsString(sample) + System.lineSeparator();
        Files.write(fileFor(sample.getTimestamp()), line.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public synchronized List<ResourceSample> query(long fromInclusive, long toInclusive,
                                                   long bucketMillis) throws IOException {
        if (fromInclusive > toInclusive || bucketMillis < 0L) {
            throw new IllegalArgumentException("资源历史查询范围无效");
        }
        List<ResourceSample> samples = readRange(fromInclusive, toInclusive);
        if (bucketMillis == 0L) {
            return samples;
        }
        return aggregate(samples, bucketMillis, fromInclusive);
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

    private List<ResourceSample> readRange(long fromInclusive, long toInclusive) throws IOException {
        List<ResourceSample> samples = new ArrayList<ResourceSample>();
        LocalDate day = Instant.ofEpochMilli(fromInclusive).atZone(zoneId).toLocalDate();
        LocalDate last = Instant.ofEpochMilli(toInclusive).atZone(zoneId).toLocalDate();
        while (!day.isAfter(last)) {
            Path file = directory.resolve(PREFIX + day + SUFFIX);
            if (Files.isRegularFile(file)) {
                readFile(file, fromInclusive, toInclusive, samples);
            }
            day = day.plusDays(1L);
        }
        Collections.sort(samples, Comparator.comparingLong(ResourceSample::getTimestamp));
        return samples;
    }

    private void readFile(Path file, long fromInclusive, long toInclusive,
                          List<ResourceSample> samples) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                try {
                    ResourceSample sample = mapper.readValue(line, ResourceSample.class);
                    if (sample.getTimestamp() >= fromInclusive && sample.getTimestamp() <= toInclusive) {
                        samples.add(sample);
                    }
                } catch (Exception ignored) {
                    // A partial final line or one damaged sample must not hide the remaining history.
                }
            }
        }
    }

    private static List<ResourceSample> aggregate(List<ResourceSample> samples, long bucketMillis,
                                                  long rangeStartMillis) {
        Map<Long, Bucket> buckets = new LinkedHashMap<Long, Bucket>();
        for (ResourceSample sample : samples) {
            long timestamp = rangeStartMillis
                    + ((sample.getTimestamp() - rangeStartMillis) / bucketMillis) * bucketMillis;
            Bucket bucket = buckets.get(timestamp);
            if (bucket == null) {
                bucket = new Bucket(timestamp);
                buckets.put(timestamp, bucket);
            }
            bucket.add(sample);
        }
        List<ResourceSample> result = new ArrayList<ResourceSample>();
        for (Bucket bucket : buckets.values()) {
            result.add(bucket.toSample());
        }
        return result;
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

    private static final class Bucket {
        private final long timestamp;
        private double cpuTotal;
        private int cpuCount;
        private double memoryTotal;
        private int memoryCount;
        private Long memoryUsedBytes;
        private Long memoryTotalBytes;
        private String cpuError;
        private String memoryError;

        private Bucket(long timestamp) {
            this.timestamp = timestamp;
        }

        private void add(ResourceSample sample) {
            if (sample.getCpuPercent() != null) {
                cpuTotal += sample.getCpuPercent();
                cpuCount++;
                cpuError = null;
            } else if (cpuCount == 0) {
                cpuError = sample.getCpuError();
            }
            if (sample.getMemoryPercent() != null) {
                memoryTotal += sample.getMemoryPercent();
                memoryCount++;
                memoryUsedBytes = sample.getMemoryUsedBytes();
                memoryTotalBytes = sample.getMemoryTotalBytes();
                memoryError = null;
            } else if (memoryCount == 0) {
                memoryError = sample.getMemoryError();
            }
        }

        private ResourceSample toSample() {
            Double cpu = cpuCount == 0 ? null : rounded(cpuTotal / cpuCount);
            Double memory = memoryCount == 0 ? null : rounded(memoryTotal / memoryCount);
            return new ResourceSample(timestamp, cpu, memory, memoryUsedBytes, memoryTotalBytes,
                    cpuError, memoryError);
        }

        private static double rounded(double value) {
            return Math.round(value * 10.0d) / 10.0d;
        }
    }
}
