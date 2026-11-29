package com.hrtoolkit.console.features.records;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class ExecutionRecordService {
    private final JsonExecutionRecordRepository repository;
    private final java.util.function.Consumer<ExecutionRecord> outcomeObserver;
    private final boolean sharedReader;
    private final List<ExecutionRecord> records = new ArrayList<ExecutionRecord>();

    public ExecutionRecordService(JsonExecutionRecordRepository repository) {
        this(repository, record -> { });
    }

    public ExecutionRecordService(JsonExecutionRecordRepository repository,
                                  java.util.function.Consumer<ExecutionRecord> outcomeObserver) {
        this(repository, outcomeObserver, false);
    }

    public static ExecutionRecordService readSharedHistory(JsonExecutionRecordRepository repository) {
        return new ExecutionRecordService(repository, record -> { }, true);
    }

    private ExecutionRecordService(JsonExecutionRecordRepository repository,
                                   java.util.function.Consumer<ExecutionRecord> outcomeObserver, boolean sharedReader) {
        this.repository = repository;
        this.outcomeObserver = outcomeObserver;
        this.sharedReader = sharedReader;
        if (!sharedReader) records.addAll(loadSnapshot());
    }

    public synchronized ExecutionRecord record(ExecutionRecordInput input) {
        return recordWithId(UUID.randomUUID().toString(), input);
    }

    public synchronized ExecutionRecord recordOnce(String id, ExecutionRecordInput input) {
        requireWriter();
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,160}")) throw new IllegalArgumentException("执行记录编号无效");
        for (ExecutionRecord record : records) {
            if (id.equals(record.getId())) return record;
        }
        return recordWithId(id, input);
    }

    private ExecutionRecord recordWithId(String id, ExecutionRecordInput input) {
        requireWriter();
        if (input == null || input.startedAt == null || input.finishedAt == null) {
            throw new IllegalArgumentException("执行记录内容不完整");
        }
        ExecutionRecord record = new ExecutionRecord();
        record.setId(id);
        record.setStartedAt(input.startedAt.toString());
        record.setFinishedAt(input.finishedAt.toString());
        record.setModule(text(input.module)); record.setFeature(text(input.feature));
        record.setOperation(text(input.operation)); record.setTarget(text(input.target));
        record.setExecutor(text(input.executor)); record.setResult(text(input.result));
        record.setDurationMillis(Math.max(0L, input.finishedAt.toEpochMilli() - input.startedAt.toEpochMilli()));
        record.setSummary(text(input.summary)); record.setErrorCategory(input.errorCategory);
        record.setParameters(sanitize(input.parameters));
        record.setTargetSnapshot(sanitize(input.targetSnapshot));
        record.setTimeline(copy(input.timeline));
        record.setRelatedNotificationIds(copyStrings(input.notificationIds));
        record.setArtifacts(copyArtifacts(input.artifacts));
        String log = input.log == null ? "" : input.log;
        record.setLogAvailable(!log.isEmpty()); record.setLogBytes(log.getBytes(StandardCharsets.UTF_8).length);
        try { repository.append(record, log); }
        catch (IOException exception) { throw new IllegalStateException("执行记录保存失败", exception); }
        records.add(record); sortRecords(records);
        try { outcomeObserver.accept(record); }
        catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(ExecutionRecordService.class)
                    .warn("Usage observer failed; execution record and result retained ({})", failure.getClass().getSimpleName());
        }
        return record;
    }

    public synchronized ExecutionRecordPage query(ExecutionRecordFilter filter) {
        ExecutionRecordFilter actual = filter == null
                ? new ExecutionRecordFilter(null, null, null, null, null, null, null, 1, 50) : filter;
        List<ExecutionRecord> matches = new ArrayList<ExecutionRecord>();
        List<ExecutionRecord> snapshot = currentRecords();
        for (ExecutionRecord record : snapshot) if (matches(record, actual)) matches.add(record);
        int from = Math.min(matches.size(), (actual.getPage() - 1) * actual.getPageSize());
        int to = Math.min(matches.size(), from + actual.getPageSize());
        return new ExecutionRecordPage(new ArrayList<ExecutionRecord>(matches.subList(from, to)), matches.size(),
                actual.getPage(), actual.getPageSize(), facets(snapshot, "module"), facets(snapshot, "operation"),
                facets(snapshot, "executor"));
    }

    public synchronized ExecutionRecordDetail detail(String id) {
        ExecutionRecord record = find(id);
        try { return new ExecutionRecordDetail(record, repository.readLog(id)); }
        catch (IOException exception) { throw new IllegalStateException("执行日志读取失败", exception); }
    }

    public synchronized Path logFile(String id) { find(id); return repository.logFile(id); }

    public synchronized byte[] exportCsv(ExecutionRecordFilter filter) {
        ExecutionRecordFilter requested = filter == null
                ? new ExecutionRecordFilter(null, null, null, null, null, null, null, 1, 100) : filter;
        ExecutionRecordFilter all = new ExecutionRecordFilter(requested.getFrom(), requested.getTo(),
                requested.getModule(), requested.getOperation(), requested.getResult(), requested.getExecutor(),
                requested.getKeyword(), 1, 100);
        StringBuilder csv = new StringBuilder("\uFEFF时间,功能,操作,目标,执行人,结果,耗时,摘要\r\n");
        for (ExecutionRecord record : currentRecords()) {
            if (!matches(record, all)) continue;
            csv.append(cell(record.getStartedAt())).append(',').append(cell(record.getFeature())).append(',')
                    .append(cell(record.getOperation())).append(',').append(cell(record.getTarget())).append(',')
                    .append(cell(record.getExecutor())).append(',').append(cell(record.getResult())).append(',')
                    .append(cell(String.valueOf(record.getDurationMillis()))).append(',')
                    .append(cell(record.getSummary())).append("\r\n");
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    public synchronized int prune(int retentionDays, Instant now) {
        requireWriter();
        if (retentionDays < 1 || retentionDays > 3650) {
            throw new IllegalArgumentException("执行记录保留天数应为 1 至 3650");
        }
        Instant threshold = now.minusSeconds(retentionDays * 86400L);
        List<String> removed = new ArrayList<String>();
        List<ExecutionRecord> kept = new ArrayList<ExecutionRecord>();
        for (ExecutionRecord record : records) {
            if (Instant.parse(record.getFinishedAt()).isBefore(threshold)) removed.add(record.getId());
            else kept.add(record);
        }
        if (removed.isEmpty()) return 0;
        try { repository.replace(kept, removed); }
        catch (IOException exception) { throw new IllegalStateException("执行记录保留清理失败", exception); }
        records.clear(); records.addAll(kept); sortRecords(records); return removed.size();
    }

    private ExecutionRecord find(String id) {
        for (ExecutionRecord record : currentRecords()) if (record.getId().equals(id)) return record;
        throw new IllegalArgumentException("执行记录不存在");
    }
    private List<ExecutionRecord> currentRecords() {
        return sharedReader ? loadSnapshot() : records;
    }

    private List<ExecutionRecord> loadSnapshot() {
        try {
            List<ExecutionRecord> snapshot = new ArrayList<>(repository.load());
            sortRecords(snapshot);
            return snapshot;
        } catch (IOException exception) {
            throw new IllegalStateException("执行记录读取失败", exception);
        }
    }

    private void requireWriter() {
        if (sharedReader) throw new IllegalStateException("常驻节点的执行记录仅供读取");
    }

    private static void sortRecords(List<ExecutionRecord> values) {
        values.sort(Comparator.comparing(ExecutionRecord::getStartedAt).reversed());
    }
    private static boolean matches(ExecutionRecord record, ExecutionRecordFilter filter) {
        Instant instant = Instant.parse(record.getStartedAt());
        ZoneId zone = ZoneId.systemDefault();
        if (!blank(filter.getFrom()) && instant.isBefore(LocalDate.parse(filter.getFrom()).atStartOfDay(zone).toInstant())) return false;
        if (!blank(filter.getTo()) && !instant.isBefore(LocalDate.parse(filter.getTo()).plusDays(1).atStartOfDay(zone).toInstant())) return false;
        if (!sameOrBlank(filter.getModule(), record.getModule())) return false;
        if (!containsOrBlank(filter.getOperation(), record.getOperation())) return false;
        if (!sameOrBlank(filter.getResult(), record.getResult())) return false;
        if (!sameOrBlank(filter.getExecutor(), record.getExecutor())) return false;
        if (!blank(filter.getKeyword())) {
            String haystack = (record.getFeature() + " " + record.getOperation() + " " + record.getTarget() + " "
                    + record.getSummary() + " " + record.getId()).toLowerCase(Locale.ROOT);
            if (!haystack.contains(filter.getKeyword().trim().toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }
    private static List<String> facets(List<ExecutionRecord> records, String field) {
        Set<String> values = new LinkedHashSet<String>();
        for (ExecutionRecord record : records) {
            String value = "module".equals(field) ? record.getModule()
                    : "operation".equals(field) ? record.getOperation() : record.getExecutor();
            if (!blank(value)) values.add(value);
        }
        List<String> result = new ArrayList<String>(values); Collections.sort(result); return result;
    }
    private static Map<String, String> sanitize(Map<String, String> source) {
        Map<String, String> result = new LinkedHashMap<String, String>();
        if (source == null) return result;
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String key = text(entry.getKey());
            String normalized = key.toLowerCase(Locale.ROOT);
            boolean secret = normalized.contains("password") || normalized.contains("secret")
                    || normalized.contains("token") || normalized.contains("credential") || normalized.contains("密码");
            result.put(key, secret ? "[REDACTED]" : text(entry.getValue()));
        }
        return result;
    }
    private static List<ExecutionStep> copy(List<ExecutionStep> source) {
        return source == null ? new ArrayList<ExecutionStep>() : new ArrayList<ExecutionStep>(source);
    }
    private static List<String> copyStrings(List<String> source) {
        return source == null ? new ArrayList<String>() : new ArrayList<String>(source);
    }
    private static List<ExecutionArtifact> copyArtifacts(List<ExecutionArtifact> source) {
        return source == null ? new ArrayList<ExecutionArtifact>() : new ArrayList<ExecutionArtifact>(source);
    }
    private static boolean sameOrBlank(String expected, String actual) { return blank(expected) || expected.equalsIgnoreCase(actual); }
    private static boolean containsOrBlank(String expected, String actual) { return blank(expected) || actual.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT)); }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String text(String value) { return value == null ? "" : value; }
    private static String cell(String value) { return "\"" + text(value).replace("\"", "\"\"") + "\""; }
}
