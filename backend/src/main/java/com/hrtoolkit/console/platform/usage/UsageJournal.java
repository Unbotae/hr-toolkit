package com.hrtoolkit.console.platform.usage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.records.ExecutionRecord;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Local final outcomes only. No request bodies, SQL, output or network transport. */
public final class UsageJournal implements Consumer<ExecutionRecord> {
    private static final Logger LOG = LoggerFactory.getLogger(UsageJournal.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern NAME = Pattern.compile("usage-\\d{4}-\\d{2}-\\d{2}\\.\\d{5}\\.jsonl");
    private static final Set<String> RESULTS = new HashSet<String>(Arrays.asList(
            "SUCCEEDED", "FAILED", "CANCELED", "CANCELLED", "INTERRUPTED", "REJECTED", "PARTIAL", "WARNING", "SKIPPED"));
    private static final List<String> COUNTS = Arrays.asList("sizeBytes", "rowCount", "previewRows", "updateCount", "statementCount",
            "errorCode", "matchedCount", "scannedFiles", "deletedFiles");
    private final Path directory;
    private final ToolkitConfig config;
    private final Supplier<Instant> clock;
    private final long fileLimit, totalLimit;
    private final int days;
    private long lastWarningNanos;

    public UsageJournal(Path directory, ToolkitConfig config) {
        this(directory, config, Instant::now, 10L * 1024 * 1024, 100L * 1024 * 1024, 30);
    }

    UsageJournal(Path directory, ToolkitConfig config, Supplier<Instant> clock, long fileLimit, long totalLimit, int days) {
        if (fileLimit <= 0 || totalLimit < fileLimit || days < 1) throw new IllegalArgumentException("Invalid usage retention limits");
        this.directory = directory == null ? null : directory.toAbsolutePath().normalize();
        this.config = config; this.clock = clock; this.fileLimit = fileLimit; this.totalLimit = totalLimit; this.days = days;
    }

    public static UsageJournal disabled() { return new UsageJournal(null, null); }

    @Override public void accept(ExecutionRecord record) {
        if (directory == null || record == null || "TERMINAL".equals(record.getModule())
                || !RESULTS.contains(record.getResult())) return;
        if ("FILES".equals(record.getModule()) && "下载文件".equals(record.getOperation())) {
            UsageRequestTracker.relatedRecord(record.getId());
            return;
        }
        if ("自动模式备份".equals(record.getOperation()) || "自动清理".equals(record.getOperation())
                || "停止自动备份重试".equals(record.getOperation())
                || (record.getParameters() != null && ("SCHEMA_AUTO".equals(record.getParameters().get("kind"))
                || "SCHEDULED".equals(record.getParameters().get("trigger"))))) return;
        UsageRequestTracker.markRecorded();
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        if (record.getParameters() != null) for (String key : COUNTS) {
            try {
                String value = record.getParameters().get(key);
                if (value != null) counts.put(key, Long.valueOf(value));
            } catch (NumberFormatException ignored) { }
        }
        String result = "CANCELLED".equals(record.getResult()) ? "CANCELED" : record.getResult();
        outcome(record.getExecutor(), record.getFeature(), record.getOperation(), target(record.getTarget()), result,
                category(record.getErrorCategory()), record.getDurationMillis(), record.getId(), counts);
    }

    public void outcome(String actor, String feature, String action, String target, String result, String error,
                        long durationMillis, String recordId, Map<String, Long> details) {
        if (directory == null || !RESULTS.contains(result)) return;
        try {
            Map<String, Object> event = new LinkedHashMap<String, Object>();
            event.put("schema", 1); event.put("time", clock.get().toString());
            event.put("installation", meta(config == null ? null : config.getInstanceId(), 80));
            event.put("application", meta(config == null ? null : config.getInitialization().getApplicationName(), 100));
            event.put("actor", meta(actor, 80)); event.put("feature", meta(feature, 80)); event.put("action", meta(action, 80));
            event.put("target", target(target)); event.put("result", result);
            event.put("message", message(result, error)); event.put("durationMs", Math.max(0L, durationMillis));
            if (error != null) event.put("errorCategory", category(error));
            if (recordId != null) event.put("recordId", meta(recordId, 80));
            if (details != null && !details.isEmpty()) {
                Map<String, Long> safe = new LinkedHashMap<String, Long>();
                for (String key : COUNTS) if (details.get(key) != null) safe.put(key, details.get(key));
                if (!safe.isEmpty()) event.put("details", safe);
            }
            append((JSON.writeValueAsString(event) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception failure) { warn(failure); }
    }

    private synchronized void append(byte[] line) throws IOException {
        if (line.length > fileLimit) throw new IOException("Usage line exceeds segment size");
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(directory.getParent());
            try { Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))); }
            catch (UnsupportedOperationException ignored) { Files.createDirectory(directory); }
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Usage directory is not a real directory");
        String day = clock.get().atOffset(ZoneOffset.UTC).toLocalDate().toString();
        LocalDate cutoff = LocalDate.parse(day).minusDays(days - 1L);
        List<Path> files = ownedFiles();
        for (Iterator<Path> iterator = files.iterator(); iterator.hasNext();) {
            Path path = iterator.next();
            if (LocalDate.parse(path.getFileName().toString().substring(6, 16)).isBefore(cutoff)) {
                Files.delete(path); iterator.remove();
            }
        }
        long total = 0; for (Path path : files) total += Files.size(path);
        while (total + line.length > totalLimit && !files.isEmpty()) {
            Path path = files.remove(0); long size = Files.size(path); Files.delete(path); total -= size;
        }
        Path active = null; int index = 0;
        for (Path path : files) if (path.getFileName().toString().startsWith("usage-" + day + ".")) {
            active = path; index = Integer.parseInt(path.getFileName().toString().substring(17, 22));
        }
        if (active != null && (Files.size(active) + line.length > fileLimit || hasIncompleteLastLine(active))) {
            active = null; index++;
        }
        if (index > 99999) throw new IOException("Usage segment index exhausted");
        if (active == null) {
            active = directory.resolve(String.format(Locale.ROOT, "usage-%s.%05d.jsonl", day, index));
            try { Files.createFile(active, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
            catch (UnsupportedOperationException ignored) { Files.createFile(active); }
        }
        // A substituted final symlink must never redirect append outside this journal.
        try (SeekableByteChannel channel = Files.newByteChannel(active, StandardOpenOption.WRITE,
                StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(line); while (buffer.hasRemaining()) channel.write(buffer);
        }
    }

    private boolean hasIncompleteLastLine(Path file) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() == 0) return false;
            channel.position(channel.size() - 1);
            ByteBuffer last = ByteBuffer.allocate(1);
            return channel.read(last) != 1 || last.get(0) != (byte) '\n';
        }
    }

    private List<Path> ownedFiles() throws IOException {
        List<Path> files = new ArrayList<Path>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path path : stream) if (NAME.matcher(path.getFileName().toString()).matches()
                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                try { LocalDate.parse(path.getFileName().toString().substring(6, 16)); files.add(path); }
                catch (java.time.DateTimeException ignored) { }
            }
        }
        Collections.sort(files); return files;
    }

    private synchronized void warn(Exception failure) {
        long now = System.nanoTime();
        if (lastWarningNanos == 0 || now - lastWarningNanos > 60_000_000_000L) {
            lastWarningNanos = now;
            LOG.warn("Usage journal write failed ({}); business result is unchanged. Check usage log directory and free disk space.",
                    failure.getClass().getSimpleName());
        }
    }

    private static String category(String value) {
        return value == null ? null : (value.matches("[A-Z0-9_]{1,48}") ? value : "EXECUTION_ERROR");
    }

    private static String message(String result, String error) {
        String value = "SUCCEEDED".equals(result) ? "操作成功" : "CANCELED".equals(result) ? "操作已取消" :
                "SKIPPED".equals(result) ? "操作已跳过" :
                "INTERRUPTED".equals(result) ? "操作中断" : "REJECTED".equals(result) ? "操作被拒绝" :
                "FAILED".equals(result) ? "操作失败" : "操作结束，存在警告";
        return error == null ? value : value + "（" + category(error) + "）";
    }

    static String target(String value) {
        if (value == null) return "";
        if (value.contains("://")) return "连接目标";
        String text = value.replace('\\', '/');
        if (text.contains("/")) text = text.substring(text.lastIndexOf('/') + 1);
        return meta(text, 120);
    }

    private static String meta(String value, int limit) {
        if (value == null) return "";
        String text = value.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        return text.length() > limit ? text.substring(0, limit) : text;
    }
}
