package com.hrtoolkit.console.features.logs;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.usage.UsageJournal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class LogCenterService implements AutoCloseable {
    private static final int MAX_CHUNK_BYTES = 256 * 1024;
    private static final int MAX_RECENT_BYTES = 8 * 1024 * 1024;
    private static final Pattern ARCHIVE_NAME = Pattern.compile(".*\\.\\d{4}-\\d{2}-\\d{2}\\.\\d+\\.log$");
    private static final Pattern DATED_LOG_NAME = Pattern.compile(
            ".*[.-]\\d{4}-\\d{2}-\\d{2}(?:[._-]\\d+)?\\.(?:log|out|txt)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern APPLICATION_HISTORY_NAME = Pattern.compile(
            "^longshine\\.([^.]+?)(?:\\.(\\d{4}-\\d{2}-\\d{2})\\.(\\d+))?\\.log$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LOG_TIMESTAMP = Pattern.compile(
            "^(?:\\[[A-Za-z][A-Za-z0-9_-]* *\\]\\s+)?(\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:[.,:]\\d{3})?)");
    private static final int MAX_SEARCH_RESULTS = 500;
    private final ToolkitConfig config;
    private final UsageJournal usage;
    private final boolean allowExternalCustomSources;
    private final Map<String, LogSearchJob> searchJobs = new ConcurrentHashMap<String, LogSearchJob>();
    private final ExecutorService searchExecutor = Executors.newFixedThreadPool(2, new ThreadFactory() {
        private int sequence;
        @Override public synchronized Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "hr-log-search-" + (++sequence));
            thread.setDaemon(true);
            return thread;
        }
    });

    public LogCenterService(ToolkitConfig config) {
        this(config, UsageJournal.disabled());
    }

    public LogCenterService(ToolkitConfig config, UsageJournal usage) {
        this(config, usage, true);
    }

    public LogCenterService(ToolkitConfig config, UsageJournal usage, boolean allowExternalCustomSources) {
        this.config = config;
        this.usage = usage;
        this.allowExternalCustomSources = allowExternalCustomSources;
    }

    public List<LogSource> sources() {
        List<LogSource> result = new ArrayList<LogSource>();
        String configuredRoot = config.getInitialization().getLogDirectory();
        if (hasText(configuredRoot)) {
            Path root = Paths.get(configuredRoot).toAbsolutePath().normalize();
            if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(root)) {
                discoverApplicationSources(root, result);
            }
        }
        ToolkitConfig.Paths paths = config.getInitialization().getPaths();
        if ("TOMCAT".equalsIgnoreCase(config.getInitialization().getMiddlewareType())
                && paths != null && hasText(paths.getTomcatHome())) {
            Path catalina = Paths.get(paths.getTomcatHome()).toAbsolutePath().normalize()
                    .resolve("logs").resolve("catalina.out");
            if (isReadableRegularFile(catalina)) result.add(toSource(catalina, "Tomcat", "catalina.out", false));
        }
        Collections.sort(result, Comparator.comparingInt((LogSource source) -> groupOrder(source.getGroup()))
                .thenComparing(LogSource::getLabel));
        return result;
    }

    public LogSource validateCustom(Path requested) {
        if (requested == null || !requested.isAbsolute()) {
            throw new IllegalArgumentException("自定义日志必须填写绝对文件路径");
        }
        Path normalized = requested.normalize();
        if (!allowExternalCustomSources && !isManagedPath(normalized)) throw new IllegalArgumentException("自定义日志必须在该节点已验证的日志目录内");
        if (Files.isSymbolicLink(normalized)) throw new IllegalArgumentException("自定义日志不能是符号链接");
        if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("自定义日志必须是普通文件");
        }
        if (!Files.isReadable(normalized)) throw new IllegalArgumentException("当前用户没有日志读取权限");
        return toSource(normalized, "自定义", normalized.getFileName().toString(), true);
    }

    public LogChunk read(String sourceId, long requestedOffset) {
        return read(sourceId,requestedOffset,null);
    }

    public LogChunk read(String sourceId, long requestedOffset, String expectedFileKey) {
        Path file = resolveSource(sourceId);
        IOException lastFailure = null;
        for (int attempt = 0; attempt < 3; attempt++) try {
            java.nio.file.attribute.BasicFileAttributes attributes = Files.readAttributes(file,
                    java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            String key = fileKey(attributes);
            long size = attributes.size();
            boolean rotated = expectedFileKey != null && key != null && !expectedFileKey.equals(key);
            boolean reset = rotated || requestedOffset > size;
            long start = requestedOffset < 0 || reset ? Math.max(0L, size - MAX_CHUNK_BYTES) : requestedOffset;
            int amount = (int) Math.min((long) MAX_CHUNK_BYTES, Math.max(0L, size - start));
            byte[] bytes = new byte[amount];
            try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
                input.seek(start);
                input.readFully(bytes);
            }
            String afterKey = fileKey(Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS));
            if (key != null && !key.equals(afterKey)) continue;
            int contentEnd = completeUtf8Prefix(bytes);
            int contentStart = 0;
            if (start > 0 && (requestedOffset < 0 || reset)) {
                int newline = 0;
                while (newline < contentEnd && bytes[newline] != '\n') newline++;
                if (newline < contentEnd) contentStart = newline + 1;
                else while (contentStart < contentEnd && (bytes[contentStart] & 0xc0) == 0x80) contentStart++;
            }
            String content = new String(bytes, contentStart, contentEnd - contentStart, StandardCharsets.UTF_8);
            return new LogChunk(sourceId, file.getFileName().toString(), content, start + contentStart,
                    start + contentEnd, size, start > 0, reset,
                    rotated ? "日志已轮转，已从新文件末尾继续" : reset ? "文件已截断，已从新文件末尾继续" : null,key);
        } catch (IOException exception) {
            lastFailure = exception;
        }
        throw new IllegalArgumentException("日志读取失败："+(lastFailure == null ? "文件持续变化，请重试" : safeMessage(lastFailure)));
    }

    private static String fileKey(java.nio.file.attribute.BasicFileAttributes attributes) {
        return attributes.fileKey() == null ? null : Base64.getUrlEncoder().withoutPadding()
                .encodeToString(attributes.fileKey().toString().getBytes(StandardCharsets.UTF_8));
    }

    private static int completeUtf8Prefix(byte[] bytes) {
        if (bytes.length == 0) return 0;
        int first = bytes.length - 1;
        while (first >= 0 && (bytes[first] & 0xc0) == 0x80) first--;
        if (first < 0) return bytes.length;
        int lead = bytes[first] & 0xff;
        int length = lead >= 0xc2 && lead <= 0xdf ? 2 : lead >= 0xe0 && lead <= 0xef ? 3
                : lead >= 0xf0 && lead <= 0xf4 ? 4 : 1;
        return bytes.length - first < length ? first : bytes.length;
    }

    public byte[] recentLines(String sourceId, int lineCount) {
        if (lineCount < 1 || lineCount > 1000) throw new IllegalArgumentException("下载行数必须在1到1000之间");
        Path file = resolveSource(sourceId);
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            long length = input.length();
            long minimum = Math.max(0L, length - MAX_RECENT_BYTES);
            long start = minimum;
            int newlines = 0;
            for (long position = length - 1; position >= minimum; position--) {
                input.seek(position);
                if (input.read() == '\n' && ++newlines > lineCount) {
                    start = position + 1;
                    break;
                }
            }
            int bytesToRead = (int) (length - start);
            byte[] bytes = new byte[bytesToRead];
            input.seek(start);
            input.readFully(bytes);
            return bytes;
        } catch (IOException exception) {
            throw new IllegalArgumentException("日志下载失败：" + safeMessage(exception));
        }
    }

    public List<HistoryLogFile> historyFiles() {
        List<HistoryLogFile> result = new ArrayList<HistoryLogFile>();
        String configuredRoot = config.getInitialization().getLogDirectory();
        if (hasText(configuredRoot)) {
            Path root = Paths.get(configuredRoot).toAbsolutePath().normalize();
            if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(root)) {
                discoverHistoryDirectory(root, "应用日志", result, true);
            }
        }
        ToolkitConfig.Paths paths = config.getInitialization().getPaths();
        if ("TOMCAT".equalsIgnoreCase(config.getInitialization().getMiddlewareType())
                && paths != null && hasText(paths.getTomcatHome())) {
            Path logs = Paths.get(paths.getTomcatHome()).toAbsolutePath().normalize().resolve("logs");
            if (Files.isDirectory(logs, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(logs)) {
                discoverHistoryDirectory(logs, "Tomcat", result, false);
            }
        }
        if (!allowExternalCustomSources) includeManagedLiveFiles(result);
        Collections.sort(result, Comparator.comparingInt((HistoryLogFile file) -> groupOrder(file.getGroup()))
                .thenComparing(HistoryLogFile::getType)
                .thenComparing(HistoryLogFile::isCurrent, Comparator.reverseOrder())
                .thenComparing(HistoryLogFile::getLogDate, Comparator.nullsFirst(Comparator.reverseOrder()))
                .thenComparing(HistoryLogFile::getSegment, Comparator.nullsFirst(Comparator.reverseOrder())));
        return result;
    }

    // The node workbench must open every managed live search hit in the same historical viewer.
    private void includeManagedLiveFiles(List<HistoryLogFile> result) {
        Set<String> listed = new HashSet<String>();
        for (HistoryLogFile file : result) listed.add(file.getId());
        for (LogSource live : sources()) {
            if (!listed.add(live.getId())) continue;
            String label = live.getLabel();
            int separator = label.indexOf(" / ");
            String type = separator < 0 ? label : label.substring(0, separator);
            result.add(new HistoryLogFile(live.getId(), live.getGroup(), type, live.getFileName(), live.getPath(),
                    null, null, live.getSizeBytes(), live.getModifiedAt(), true));
        }
    }

    public HistoryLogChunk readHistory(String fileId, long requestedOffset) {
        Path file = resolveSource(fileId);
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            long size = input.length();
            long start = Math.max(0L, Math.min(requestedOffset, size));
            long startLineNumber = countLinesBefore(input, start) + 1L;
            input.seek(start);
            ByteArrayOutputStream output = new ByteArrayOutputStream(MAX_CHUNK_BYTES + 4096);
            while (input.getFilePointer() < size) {
                int value = input.read();
                if (value < 0) break;
                output.write(value);
                if (output.size() >= MAX_CHUNK_BYTES && value == '\n') break;
            }
            long next = input.getFilePointer();
            return new HistoryLogChunk(fileId, file.getFileName().toString(),
                    new String(output.toByteArray(), StandardCharsets.UTF_8), start, startLineNumber, next, size,
                    start > 0, next < size);
        } catch (IOException exception) {
            throw new IllegalArgumentException("历史日志读取失败：" + safeMessage(exception));
        }
    }

    private long countLinesBefore(RandomAccessFile input, long offset) throws IOException {
        input.seek(0L);
        long lines = 0L;
        byte[] buffer = new byte[8192];
        long remaining = offset;
        while (remaining > 0L) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) break;
            for (int index = 0; index < read; index++) {
                if (buffer[index] == '\n') lines++;
            }
            remaining -= read;
        }
        return lines;
    }

    public HistoryLogMatch findHistory(String fileId, String query, long fromOffset,
                                       boolean forward, boolean caseSensitive) {
        if (!hasText(query)) throw new IllegalArgumentException("请输入查找内容");
        Path file = resolveSource(fileId);
        String needle = caseSensitive ? query : query.toLowerCase(Locale.ROOT);
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            long limit = Math.max(0L, Math.min(fromOffset, input.length()));
            long lineNumber = 0L;
            HistoryLogMatch last = null;
            if (forward && limit > 0L) {
                input.seek(0L);
                while (input.getFilePointer() < limit && input.readLine() != null) lineNumber++;
            }
            input.seek(forward ? limit : 0L);
            while (input.getFilePointer() < input.length()) {
                long offset = input.getFilePointer();
                if (!forward && offset >= limit) break;
                String raw = input.readLine();
                if (raw == null) break;
                lineNumber++;
                String line = decodeRandomAccessLine(raw);
                String searchable = caseSensitive ? line : line.toLowerCase(Locale.ROOT);
                if (searchable.contains(needle)) {
                    HistoryLogMatch match = new HistoryLogMatch(true, offset, input.getFilePointer(), lineNumber, line);
                    if (forward) return match;
                    last = match;
                }
            }
            return last == null ? HistoryLogMatch.notFound() : last;
        } catch (IOException exception) {
            throw new IllegalArgumentException("历史日志查找失败：" + safeMessage(exception));
        }
    }

    public long findHistoryTime(String fileId, String target) {
        if (!hasText(target)) throw new IllegalArgumentException("请输入定位时间");
        String requestedTime = comparableTimestamp(target);
        Path file = resolveSource(fileId);
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            while (input.getFilePointer() < input.length()) {
                long offset = input.getFilePointer();
                String raw = input.readLine();
                if (raw == null) break;
                String line = decodeRandomAccessLine(raw);
                Matcher timestamp = LOG_TIMESTAMP.matcher(line);
                if (timestamp.find() && comparableTimestamp(timestamp.group(1)).compareTo(requestedTime) >= 0) {
                    return offset;
                }
            }
            return Math.max(0L, input.length() - 1L);
        } catch (IOException exception) {
            throw new IllegalArgumentException("日志时间定位失败：" + safeMessage(exception));
        }
    }

    private static String comparableTimestamp(String timestamp) {
        String value = timestamp.replace('T', ' ');
        if (value.length() > 19) {
            return value.substring(0, 19) + "." + value.substring(20);
        }
        return value;
    }

    public Path historyDownload(String fileId) {
        return resolveSource(fileId);
    }

    public LogSearchView startSearch(LogSearchRequest request) {
        return startSearch(request, "");
    }

    public LogSearchView startSearch(LogSearchRequest request, String actor) {
        validateSearchRequest(request);
        List<HistoryLogFile> candidates = searchCandidates(request);
        String id = UUID.randomUUID().toString();
        LogSearchJob job = new LogSearchJob(id, candidates.size(), actor, request.getType());
        searchJobs.put(id, job);
        trimSearchJobs();
        searchExecutor.submit(() -> runSearch(job, request, candidates));
        return job.view();
    }

    public LogSearchView searchView(String id) {
        LogSearchJob job = searchJobs.get(id);
        if (job == null) throw new IllegalArgumentException("日志检索任务不存在");
        return job.view();
    }

    public LogSearchView stopSearch(String id) {
        LogSearchJob job = searchJobs.get(id);
        if (job == null) throw new IllegalArgumentException("日志检索任务不存在");
        job.stop();
        return job.view();
    }

    private void runSearch(LogSearchJob job, LogSearchRequest request, List<HistoryLogFile> candidates) {
        try {
            for (HistoryLogFile candidate : candidates) {
                if (job.cancelled) {
                    job.finish("STOPPED", null);
                    return;
                }
                scanSearchFile(job, request, candidate);
                job.scannedFiles++;
                if (job.truncated) break;
            }
            job.finish(job.cancelled ? "STOPPED" : "COMPLETED", null);
        } catch (Exception exception) {
            job.finish("FAILED", safeMessage(exception));
        } finally {
            finishUsage(job);
        }
    }

    private void finishUsage(LogSearchJob job) {
        if (!job.usageWritten.compareAndSet(false, true)) return;
        Map<String, Long> counts = new java.util.LinkedHashMap<String, Long>();
        counts.put("matchedCount", (long) job.view().getMatches().size());
        counts.put("scannedFiles", (long) job.scannedFiles);
        String result = job.interrupted ? "INTERRUPTED" : "COMPLETED".equals(job.state) ? "SUCCEEDED" :
                "STOPPED".equals(job.state) ? "CANCELED" : "FAILED";
        usage.outcome(job.actor, "日志中心", "检索日志", job.type, result,
                "FAILED".equals(result) ? "LOG_SEARCH" : null,
                System.currentTimeMillis() - job.startedAt, null, counts);
    }

    private void scanSearchFile(LogSearchJob job, LogSearchRequest request, HistoryLogFile candidate)
            throws IOException {
        Path file = resolveSource(candidate.getId());
        String keyword = request.isCaseSensitive() ? request.getKeyword() : request.getKeyword().toLowerCase(Locale.ROOT);
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(), "r")) {
            String previous = null;
            long lineNumber = 0L;
            while (input.getFilePointer() < input.length()) {
                if (job.cancelled) return;
                long offset = input.getFilePointer();
                String raw = input.readLine();
                if (raw == null) break;
                lineNumber++;
                String line = decodeRandomAccessLine(raw);
                String searchable = request.isCaseSensitive() ? line : line.toLowerCase(Locale.ROOT);
                boolean matches = request.isExact() ? searchable.trim().equals(keyword) : searchable.contains(keyword);
                if (matches) {
                    long afterPosition = input.getFilePointer();
                    String nextRaw = input.readLine();
                    String after = nextRaw == null ? null : decodeRandomAccessLine(nextRaw);
                    input.seek(afterPosition);
                    Matcher timestamp = LOG_TIMESTAMP.matcher(line);
                    job.add(new LogSearchHit(candidate.getId(), candidate.getFileName(),
                            candidate.getLogDate(), candidate.getSegment(), lineNumber, offset,
                            timestamp.find() ? timestamp.group(1) : null, limitLine(line),
                            limitLine(previous), limitLine(after)));
                    if (job.truncated) return;
                }
                previous = line;
            }
        }
    }

    private List<HistoryLogFile> searchCandidates(LogSearchRequest request) {
        LocalDate from = LocalDate.parse(request.getDateFrom());
        LocalDate to = LocalDate.parse(request.getDateTo());
        LocalDate today = LocalDate.now();
        List<HistoryLogFile> result = new ArrayList<HistoryLogFile>();
        for (HistoryLogFile file : historyFiles()) {
            if (!file.getType().equals(request.getType())) continue;
            LocalDate date = file.getLogDate() == null ? today : LocalDate.parse(file.getLogDate());
            if (!date.isBefore(from) && !date.isAfter(to)) result.add(file);
        }
        Collections.sort(result, Comparator
                .comparing((HistoryLogFile file) -> file.getLogDate() == null ? today.toString() : file.getLogDate())
                .thenComparing(file -> file.getSegment() == null ? Integer.MAX_VALUE : file.getSegment()));
        return result;
    }

    private void validateSearchRequest(LogSearchRequest request) {
        if (request == null || !hasText(request.getType())) throw new IllegalArgumentException("请选择日志类型");
        if (!hasText(request.getDateFrom()) || !hasText(request.getDateTo())) {
            throw new IllegalArgumentException("请选择检索日期范围");
        }
        LocalDate from;
        LocalDate to;
        try {
            from = LocalDate.parse(request.getDateFrom());
            to = LocalDate.parse(request.getDateTo());
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("日志检索日期格式无效");
        }
        if (from.isAfter(to)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (to.toEpochDay() - from.toEpochDay() > 366L) throw new IllegalArgumentException("单次检索范围不能超过366天");
        if (!hasText(request.getKeyword())) throw new IllegalArgumentException("请输入检索关键字");
        if (request.getKeyword().length() > 200) throw new IllegalArgumentException("检索关键字不能超过200个字符");
        boolean typeExists = false;
        for (HistoryLogFile file : historyFiles()) {
            if (file.getType().equals(request.getType())) {
                typeExists = true;
                break;
            }
        }
        if (!typeExists) throw new IllegalArgumentException("所选日志类型不存在");
    }

    private void trimSearchJobs() {
        if (searchJobs.size() <= 20) return;
        String oldestId = null;
        long oldest = Long.MAX_VALUE;
        for (LogSearchJob job : searchJobs.values()) {
            if (job.finishedAt != null && job.startedAt < oldest) {
                oldest = job.startedAt;
                oldestId = job.id;
            }
        }
        if (oldestId != null) searchJobs.remove(oldestId);
    }

    private void discoverApplicationSources(Path root, List<LogSource> result) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                if (isDruidLog(entry)) continue;
                if (Files.isSymbolicLink(entry)) continue;
                if (isReadableRegularFile(entry) && isCurrentLog(entry)) {
                    result.add(toSource(entry, "应用日志", entry.getFileName().toString(), false));
                } else if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    List<Path> current = new ArrayList<Path>();
                    List<Path> dated = new ArrayList<Path>();
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(entry)) {
                        for (Path file : files) {
                            if (isDruidLog(file) || !isReadableRegularFile(file) || !isCurrentLog(file)) continue;
                            if (DATED_LOG_NAME.matcher(file.getFileName().toString()).matches()) dated.add(file);
                            else current.add(file);
                        }
                    }
                    if (current.isEmpty() && !dated.isEmpty()) {
                        current.add(Collections.max(dated,
                                Comparator.comparing(path -> path.getFileName().toString())));
                    }
                    Collections.sort(current, Comparator.comparing(path -> path.getFileName().toString()));
                    for (Path file : current) {
                        String label = entry.getFileName().toString();
                        if (current.size() > 1) label += " / " + file.getFileName().toString();
                        result.add(toSource(file, "应用日志", label, false));
                    }
                }
            }
        } catch (IOException ignored) {
            // An unreadable child must not hide other available log sources.
        }
    }

    private void discoverHistoryDirectory(Path root, String group, List<HistoryLogFile> result,
                                          boolean nestedDirectories) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                if ("应用日志".equals(group) && isDruidLog(entry)) continue;
                if (Files.isSymbolicLink(entry)) continue;
                if (isReadableRegularFile(entry)) {
                    addHistoryFile(entry, group, root.getFileName().toString(), result);
                } else if (nestedDirectories && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(entry)) {
                        for (Path file : files) {
                            if (!isDruidLog(file) && isReadableRegularFile(file)) {
                                addHistoryFile(file, group, entry.getFileName().toString(), result);
                            }
                        }
                    } catch (IOException ignored) {
                        // Keep readable log categories available when one directory cannot be listed.
                    }
                }
            }
        } catch (IOException ignored) {
            // An unreadable log root is represented by an empty list.
        }
    }

    private void addHistoryFile(Path file, String group, String fallbackType, List<HistoryLogFile> result) {
        String name = file.getFileName().toString();
        Matcher matcher = APPLICATION_HISTORY_NAME.matcher(name);
        String type;
        String date = null;
        Integer segment = null;
        boolean current;
        if (matcher.matches()) {
            type = matcher.group(1);
            date = matcher.group(2);
            segment = matcher.group(3) == null ? null : Integer.valueOf(matcher.group(3));
            current = date == null;
        } else if ("Tomcat".equals(group) && name.toLowerCase(Locale.ROOT).startsWith("catalina.")
                && (name.endsWith(".out") || name.endsWith(".log"))) {
            type = "tomcat";
            current = "catalina.out".equalsIgnoreCase(name);
            if (name.matches("catalina\\.\\d{4}-\\d{2}-\\d{2}\\.log")) {
                try { date = LocalDate.parse(name.substring(9, 19)).toString(); }
                catch (java.time.format.DateTimeParseException ignored) { return; }
            }
        } else {
            return;
        }
        try {
            LogSource source = toSource(file, group, fallbackType, false);
            result.add(new HistoryLogFile(source.getId(), group, type, name, source.getPath(), date,
                    segment, source.getSizeBytes(), source.getModifiedAt(), current));
        } catch (RuntimeException ignored) {
            // A file that changes during discovery must not hide the remaining history.
        }
    }

    private static boolean isDruidLog(Path path) {
        String name = path.getFileName().toString();
        if ("druid".equalsIgnoreCase(name) || "druid.log".equalsIgnoreCase(name)) return true;
        Matcher matcher = APPLICATION_HISTORY_NAME.matcher(name);
        return matcher.matches() && "druid".equalsIgnoreCase(matcher.group(1));
    }

    private Path resolveSource(String sourceId) {
        if (!hasText(sourceId) || (!sourceId.startsWith("managed:") && !sourceId.startsWith("custom:"))) {
            throw new IllegalArgumentException("日志来源无效");
        }
        boolean custom = sourceId.startsWith("custom:");
        String encoded = sourceId.substring(sourceId.indexOf(':') + 1);
        final Path decoded;
        try {
            decoded = Paths.get(new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8))
                    .toAbsolutePath().normalize();
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("日志来源无效");
        }
        if (custom) {
            validateCustom(decoded);
            return decoded;
        }
        if (!isManagedPath(decoded)) throw new IllegalArgumentException("日志文件不在已验证目录中");
        if (!isReadableRegularFile(decoded)) throw new IllegalArgumentException("日志文件不存在或不可读");
        return decoded;
    }

    private boolean isManagedPath(Path file) {
        List<Path> roots = new ArrayList<Path>();
        String logRoot = config.getInitialization().getLogDirectory();
        if (hasText(logRoot)) roots.add(Paths.get(logRoot).toAbsolutePath().normalize());
        ToolkitConfig.Paths paths = config.getInitialization().getPaths();
        if ("TOMCAT".equalsIgnoreCase(config.getInitialization().getMiddlewareType())
                && paths != null && hasText(paths.getTomcatHome())) {
            roots.add(Paths.get(paths.getTomcatHome()).toAbsolutePath().normalize().resolve("logs"));
        }
        try {
            Path realFile = file.toRealPath();
            for (Path root : roots) {
                if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) && realFile.startsWith(root.toRealPath())) return true;
            }
        } catch (IOException ignored) {
            return false;
        }
        return false;
    }

    private LogSource toSource(Path file, String group, String label, boolean custom) {
        try {
            Path normalized = file.toAbsolutePath().normalize();
            String encoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(normalized.toString().getBytes(StandardCharsets.UTF_8));
            return new LogSource((custom ? "custom:" : "managed:") + encoded, group, label,
                    normalized.toString(), normalized.getFileName().toString(), Files.size(normalized),
                    Files.getLastModifiedTime(normalized).toMillis(), custom);
        } catch (IOException exception) {
            throw new IllegalArgumentException("日志文件状态读取失败：" + safeMessage(exception));
        }
    }

    private static boolean isCurrentLog(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return (name.endsWith(".log") || name.endsWith(".out") || name.endsWith(".txt"))
                && !ARCHIVE_NAME.matcher(name).matches();
    }

    private static boolean isReadableRegularFile(Path file) {
        return !Files.isSymbolicLink(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(file);
    }

    private static boolean hasText(String value) { return value != null && !value.trim().isEmpty(); }
    private static String decodeRandomAccessLine(String value) {
        return new String(value.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }
    private static String limitLine(String value) {
        if (value == null || value.length() <= 4000) return value;
        return value.substring(0, 4000) + "...";
    }
    private static int groupOrder(String group) {
        if ("应用日志".equals(group)) return 0;
        if ("Tomcat".equals(group)) return 1;
        return 2;
    }
    private static String safeMessage(Exception exception) {
        return exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
    }

    @Override
    public void close() {
        for (LogSearchJob job : searchJobs.values()) if (job.finishedAt == null) {
            job.interrupted = true; job.stop();
        }
        searchExecutor.shutdownNow();
        for (LogSearchJob job : searchJobs.values()) if (job.finishedAt == null) {
            job.finish("STOPPED", null); finishUsage(job);
        }
    }

    private static final class LogSearchJob {
        private final String id;
        private final String actor, type;
        private final java.util.concurrent.atomic.AtomicBoolean usageWritten = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile boolean interrupted;
        private final int totalFiles;
        private final long startedAt = System.currentTimeMillis();
        private final List<LogSearchHit> matches = new ArrayList<LogSearchHit>();
        private volatile String state = "RUNNING";
        private volatile int scannedFiles;
        private volatile boolean truncated;
        private volatile boolean cancelled;
        private volatile String error;
        private volatile Long finishedAt;

        private LogSearchJob(String id, int totalFiles, String actor, String type) {
            this.id = id;
            this.totalFiles = totalFiles;
            this.actor = actor; this.type = type;
        }

        private synchronized void add(LogSearchHit hit) {
            if (matches.size() >= MAX_SEARCH_RESULTS) {
                truncated = true;
                return;
            }
            matches.add(hit);
            if (matches.size() >= MAX_SEARCH_RESULTS) truncated = true;
        }

        private void stop() {
            if ("RUNNING".equals(state)) {
                cancelled = true;
                state = "STOPPING";
            }
        }

        private void finish(String finalState, String failure) {
            state = finalState;
            error = failure;
            finishedAt = System.currentTimeMillis();
        }

        private synchronized LogSearchView view() {
            return new LogSearchView(id, state, scannedFiles, totalFiles,
                    new ArrayList<LogSearchHit>(matches), truncated, error, startedAt, finishedAt);
        }
    }
}
