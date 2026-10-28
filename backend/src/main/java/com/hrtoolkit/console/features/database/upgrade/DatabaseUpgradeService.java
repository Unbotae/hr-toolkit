package com.hrtoolkit.console.features.database.upgrade;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.records.ExecutionArtifact;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DatabaseUpgradeService implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final long MAX_FILE_BYTES = 250L * 1024L * 1024L;
    private static final Duration UPLOAD_IDLE_TIMEOUT = Duration.ofMinutes(10L);
    private static final DateTimeFormatter DATE_TIME = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).toFormatter();
    private static final Pattern CANDIDATE = Pattern.compile("candidate scripts=(\\d+)");
    private static final Pattern SCRIPT = Pattern.compile("\\[(\\d+)/(\\d+)]\\s+Sql_ID=\\S+\\s+(.*)");
    private static final Pattern DONE = Pattern.compile("done\\. ok=(\\d+), skipped=(\\d+), failed=(\\d+)");
    private final ToolkitConfig config;
    private final Path dataDirectory, jobsDirectory, targetFile, temporaryFile, activeMarker;
    private final UpdTabRuntime runtime;
    private final ExecutionRecordService records;
    private final Executor executor;
    private final Supplier<Instant> clock;
    private volatile DatabaseUpgradeView.FileInfo file;
    private volatile MutableJob job;
    private volatile Upload upload;

    public DatabaseUpgradeService(ToolkitConfig config, Path workDirectory, UpdTabRuntime runtime,
                                  ExecutionRecordService records, Executor executor, Supplier<Instant> clock) {
        this.config = config; this.runtime = runtime; this.records = records; this.executor = executor; this.clock = clock;
        this.dataDirectory = workDirectory.resolve("database-upgrade").resolve("data");
        this.jobsDirectory = workDirectory.resolve("database-upgrade").resolve("jobs");
        this.targetFile = dataDirectory.resolve("UpdTabSql.db");
        this.temporaryFile = dataDirectory.resolve(".UpdTabSql.db.uploading");
        this.activeMarker = workDirectory.resolve("database-upgrade").resolve("active-job.json");
        try { Files.createDirectories(dataDirectory); Files.createDirectories(jobsDirectory); }
        catch (IOException exception) { throw new IllegalStateException("数据库升级工作目录创建失败", exception); }
        recoverInterruptedJob();
        if (Files.isRegularFile(targetFile)) inspectExisting();
    }

    public DatabaseUpgradeView view() {
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        return new DatabaseUpgradeView(file == null ? emptyFile() : file,
                new DatabaseUpgradeView.DatabaseInfo(config.getInitialization().isDatabaseVerified(),
                        normalizedType(), text(database.getHost()), database.getPort(), text(database.getDatabase()),
                        text(database.getUsername())), job == null ? null : job.snapshot(), clock.get().toString());
    }

    public synchronized DatabaseUpgradeView.Upload beginUpload(String name, long size, String executorName) {
        if (job != null && "RUNNING".equals(job.status)) throw new IllegalArgumentException("数据库升级任务正在执行");
        if (!"UpdTabSql.db".equalsIgnoreCase(text(name).trim())) throw new IllegalArgumentException("请选择 UpdTabSql.db 文件");
        if (size <= 0L || size > MAX_FILE_BYTES) throw new IllegalArgumentException("文件为空或超过 250 MB");
        expireIdleUpload();
        if (upload != null) throw new IllegalArgumentException("已有文件正在上传");
        try { Files.deleteIfExists(temporaryFile); Files.createFile(temporaryFile); }
        catch (IOException exception) { throw new IllegalArgumentException("上传临时文件创建失败：" + message(exception), exception); }
        upload = new Upload(UUID.randomUUID().toString(), size, executorName, clock.get());
        return upload.view("UPLOADING", "等待上传");
    }

    public synchronized DatabaseUpgradeView.Upload appendUpload(String id, long offset, byte[] bytes) {
        Upload current = requireUpload(id);
        if (offset != current.uploaded) throw new IllegalArgumentException("上传分片偏移不连续");
        if (bytes == null || bytes.length == 0) { current.updatedAt = clock.get(); return current.view("UPLOADING", "上传中"); }
        if (current.uploaded + bytes.length > current.total) { abortUpload(); throw new IllegalArgumentException("上传内容超过声明大小"); }
        try (FileChannel channel = FileChannel.open(temporaryFile, StandardOpenOption.WRITE)) {
            channel.position(offset); ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            current.uploaded += bytes.length;
            current.updatedAt = clock.get();
            return current.view("UPLOADING", "上传中");
        } catch (IOException exception) {
            abortUpload(); throw new IllegalArgumentException("上传写入失败：" + message(exception), exception);
        }
    }

    public synchronized DatabaseUpgradeView completeUpload(String id) {
        Upload current = requireUpload(id);
        if (current.uploaded != current.total) throw new IllegalArgumentException("文件尚未完整上传");
        try {
            UpdTabRuntime.Inspection inspection = runtime.inspect(temporaryFile);
            publish(temporaryFile, targetFile);
            file = new DatabaseUpgradeView.FileInfo(true, true, targetFile.getFileName().toString(), targetFile.toString(),
                    Files.size(targetFile), sha256(targetFile), clock.get().toString(), inspection.totalScripts(),
                    inspection.minDate(), inspection.maxDate(), inspection.getGroups(), null);
            upload = null;
            return view();
        } catch (Exception exception) {
            abortUpload();
            throw new IllegalArgumentException("升级文件检测失败：" + message(exception), exception);
        }
    }

    public synchronized DatabaseUpgradeView.Upload cancelUpload(String id) {
        Upload current = requireUpload(id); abortUpload(); return current.view("CANCELED", "上传已取消");
    }

    public synchronized DatabaseUpgradeView removeFile() {
        if (job != null && "RUNNING".equals(job.status)) throw new IllegalArgumentException("数据库升级任务正在执行");
        try { Files.deleteIfExists(targetFile); }
        catch (IOException exception) { throw new IllegalArgumentException("升级文件移除失败：" + message(exception), exception); }
        file = null; return view();
    }

    public synchronized DatabaseUpgradeView start(String rawMode, String rawBegin, String rawEnd, String executorName) {
        String mode = normalizeMode(rawMode); String begin = normalizeDate(rawBegin, "开始日期", false);
        String end = normalizeDate(rawEnd, "结束日期", true);
        if (isDateOnly(rawBegin) && isDateOnly(rawEnd) && LocalDate.parse(rawEnd.trim()).isBefore(LocalDate.parse(rawBegin.trim())))
            throw new IllegalArgumentException("结束日期不能早于开始日期");
        if (!begin.isEmpty() && !end.isEmpty() && LocalDateTime.parse(end, DATE_TIME).isBefore(LocalDateTime.parse(begin, DATE_TIME)))
            throw new IllegalArgumentException("结束日期不能早于开始日期");
        if (!config.getInitialization().isDatabaseVerified()) throw new IllegalArgumentException("当前数据库连接尚未验证");
        if (!Files.isRegularFile(targetFile) || file == null || !file.isValid()) throw new IllegalArgumentException("请先上传并检测 UpdTabSql.db");
        if (job != null && "RUNNING".equals(job.status)) throw new IllegalArgumentException("已有数据库升级任务正在执行");
        final MutableJob next = new MutableJob(UUID.randomUUID().toString(), mode, begin, end, executorName, clock.get(),
                jobsDirectory.resolve("upgrade-" + System.currentTimeMillis()));
        try { Files.createDirectories(next.directory); }
        catch (IOException exception) { throw new IllegalArgumentException("任务目录创建失败", exception); }
        try { writeActiveMarker(next); }
        catch (IOException exception) { throw new IllegalArgumentException("数据库升级任务状态保存失败", exception); }
        job = next; executor.execute(() -> run(next)); return view();
    }

    public Path fullLog(String id) { MutableJob value = requireJob(id); return readable(value.directory.resolve("output.log"), "完整日志不存在"); }
    public Path failureLog(String id) { MutableJob value = requireJob(id); return readable(value.directory.resolve("DBUpdateLog.txt"), "失败清单不存在"); }

    private void run(MutableJob target) {
        target.stage("FILE", "SUCCEEDED", "升级文件检查通过", clock.get());
        target.stage("DATABASE", "RUNNING", "正在连接当前应用数据库", clock.get());
        int exit = 127; Path failure = null;
        try {
            UpdTabRuntime.RunRequest request = new UpdTabRuntime.RunRequest(targetFile, target.directory,
                    config.getInitialization().getDatabase(), normalizedType(), target.begin, target.end,
                    "PREFLIGHT".equals(target.mode));
            UpdTabRuntime.RunResult result = runtime.run(request, line -> target.line(line, clock.get()));
            exit = result.getExitCode(); failure = result.getFailureLog();
            target.stage("DATABASE", "SUCCEEDED", "数据库连接完成", clock.get());
            if (exit == 0) target.finish("SUCCEEDED", "PREFLIGHT".equals(target.mode) ? "脚本预检完成" : "数据库升级完成", null, clock.get());
            else target.finish("FAILED", target.failed > 0 ? "存在执行失败的升级脚本" : "升级运行时执行失败",
                    target.failed > 0 ? "SCRIPT" : "TOOL", clock.get());
        } catch (Exception exception) {
            target.append("运行失败：" + message(exception));
            target.finish("FAILED", message(exception), "TOOL", clock.get());
        }
        try {
            Files.write(target.directory.resolve("output.log"), target.completeLog().getBytes(StandardCharsets.UTF_8));
            if (failure != null && Files.isRegularFile(failure) && !failure.equals(target.directory.resolve("DBUpdateLog.txt")))
                Files.copy(failure, target.directory.resolve("DBUpdateLog.txt"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException exception) { target.append("日志保存失败：" + message(exception)); }
        record(target, exit);
        clearActiveMarker();
    }

    private void recoverInterruptedJob() {
        if (!Files.isRegularFile(activeMarker)) return;
        try {
            Map<String, String> marker = JSON.readValue(activeMarker.toFile(), new TypeReference<Map<String, String>>() { });
            Instant started = parseInstant(marker.get("startedAt"), clock.get());
            Instant finished = clock.get();
            String mode = text(marker.get("mode"));
            String operation = "PREFLIGHT".equals(mode) ? "脚本预检" : "执行数据库升级";
            String summary = "工作台进程退出，数据库升级任务未正常结束；系统未自动继续执行";
            Path directory = marker.get("directory") == null ? jobsDirectory : Paths.get(marker.get("directory"));
            Files.createDirectories(directory);
            Path output = directory.resolve("output.log");
            Files.write(output, summary.getBytes(StandardCharsets.UTF_8));
            List<ExecutionArtifact> artifacts = Collections.singletonList(
                    new ExecutionArtifact("完整日志", "LOG", output.toString(), size(output), true));
            records.record(new ExecutionRecordInput("DATABASE", "数据库升级", operation,
                    text(config.getInitialization().getDatabase().getDatabase()), text(marker.get("executor")),
                    "INTERRUPTED", summary, "INTERRUPTED", Collections.<String, String>emptyMap(),
                    Collections.<String, String>emptyMap(), Collections.singletonList(
                    new ExecutionStep("任务恢复检查", "INTERRUPTED", finished.toString(), summary)), summary,
                    Collections.<String>emptyList(), artifacts, started, finished));
            Files.deleteIfExists(activeMarker);
        } catch (Exception exception) {
            throw new IllegalStateException("数据库升级中断任务恢复失败", exception);
        }
    }

    private void writeActiveMarker(MutableJob value) throws IOException {
        Map<String, String> marker = new LinkedHashMap<String, String>();
        marker.put("id", value.id); marker.put("mode", value.mode); marker.put("executor", value.executor);
        marker.put("startedAt", value.startedAt.toString()); marker.put("directory", value.directory.toString());
        Path temporary = activeMarker.resolveSibling(activeMarker.getFileName() + ".tmp");
        JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), marker);
        try { Files.move(temporary, activeMarker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (IOException exception) { Files.move(temporary, activeMarker, StandardCopyOption.REPLACE_EXISTING); }
    }

    private void clearActiveMarker() {
        try { Files.deleteIfExists(activeMarker); }
        catch (IOException exception) { throw new IllegalStateException("数据库升级任务状态清理失败", exception); }
    }

    private static Instant parseInstant(String value, Instant fallback) {
        try { return Instant.parse(value); } catch (Exception ignored) { return fallback; }
    }

    private void record(MutableJob value, int exitCode) {
        Map<String, String> parameters = new LinkedHashMap<String, String>();
        parameters.put("mode", value.mode); parameters.put("begin", value.begin); parameters.put("end", value.end);
        parameters.put("databaseType", normalizedType()); parameters.put("fileSha256", file.getSha256());
        parameters.put("strategy", value.strategy); parameters.put("exitCode", String.valueOf(exitCode));
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        Map<String, String> target = new LinkedHashMap<String, String>();
        target.put("host", text(database.getHost())); target.put("port", String.valueOf(database.getPort()));
        target.put("database", text(database.getDatabase())); target.put("username", text(database.getUsername()));
        List<ExecutionStep> timeline = new ArrayList<ExecutionStep>();
        for (DatabaseUpgradeView.Stage stage : value.stageSnapshot())
            timeline.add(new ExecutionStep(stage.getKey(), stage.getStatus(), stage.getUpdatedAt(), stage.getMessage()));
        List<ExecutionArtifact> artifacts = new ArrayList<ExecutionArtifact>();
        Path output = value.directory.resolve("output.log");
        artifacts.add(new ExecutionArtifact("完整日志", "LOG", output.toString(), size(output), Files.isRegularFile(output)));
        Path failures = value.directory.resolve("DBUpdateLog.txt");
        if (Files.isRegularFile(failures)) artifacts.add(new ExecutionArtifact("失败清单", "LOG", failures.toString(), size(failures), true));
        records.record(new ExecutionRecordInput("DATABASE", "数据库升级",
                "PREFLIGHT".equals(value.mode) ? "脚本预检" : "执行数据库升级",
                text(database.getDatabase()), value.executor, value.status, value.message, value.errorCategory,
                parameters, target, timeline, value.completeLog(), Collections.<String>emptyList(), artifacts,
                value.startedAt, value.finishedAt));
    }

    private void inspectExisting() {
        try {
            UpdTabRuntime.Inspection inspection = runtime.inspect(targetFile);
            file = new DatabaseUpgradeView.FileInfo(true, true, targetFile.getFileName().toString(), targetFile.toString(),
                    Files.size(targetFile), sha256(targetFile), Files.getLastModifiedTime(targetFile).toInstant().toString(),
                    inspection.totalScripts(), inspection.minDate(), inspection.maxDate(), inspection.getGroups(), null);
        } catch (Exception exception) {
            file = new DatabaseUpgradeView.FileInfo(true, false, targetFile.getFileName().toString(), targetFile.toString(),
                    size(targetFile), "", null, 0, null, null, Collections.<UpdTabRuntime.ScriptGroup>emptyList(), message(exception));
        }
    }

    private DatabaseUpgradeView.FileInfo emptyFile() {
        return new DatabaseUpgradeView.FileInfo(false, false, "UpdTabSql.db", targetFile.toString(), 0L, "", null,
                0, null, null, Collections.<UpdTabRuntime.ScriptGroup>emptyList(), null);
    }
    private String normalizedType() {
        String value = text(config.getInitialization().getDatabaseType());
        if (value.isEmpty()) value = text(config.getInitialization().getDatabase().getType());
        return value.toLowerCase().contains("mysql") ? "mysql" : "dm";
    }
    private static String normalizeMode(String value) {
        String mode = text(value).trim().toUpperCase();
        if (!"PREFLIGHT".equals(mode) && !"EXECUTE".equals(mode)) throw new IllegalArgumentException("升级模式无效");
        return mode;
    }
    private static boolean isDateOnly(String value) { return text(value).trim().matches("\\d{4}-\\d{2}-\\d{2}"); }
    private static String normalizeDate(String value, String label, boolean end) {
        String text = DatabaseUpgradeService.text(value).trim(); if (text.isEmpty()) return "";
        try {
            if (isDateOnly(text)) {
                LocalDate date = LocalDate.parse(text);
                // The native runner excludes its lower bound and includes its upper bound.
                return (end ? date.atTime(LocalTime.MAX) : date.atStartOfDay().minusNanos(1)).format(DATE_TIME);
            }
            return LocalDateTime.parse(text, DATE_TIME).format(DATE_TIME);
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException(label + "格式应为 yyyy-MM-dd 或 yyyy-MM-dd HH:mm:ss");
        }
    }
    private Upload requireUpload(String id) { if (upload == null || !upload.id.equals(id)) throw new IllegalArgumentException("上传会话不存在"); return upload; }
    private MutableJob requireJob(String id) { MutableJob value = job; if (value == null || !value.id.equals(id)) throw new IllegalArgumentException("升级任务不存在"); return value; }
    private void abortUpload() { upload = null; try { Files.deleteIfExists(temporaryFile); } catch (IOException ignored) { } }
    private void expireIdleUpload() {
        Upload current = upload;
        if (current != null && Duration.between(current.updatedAt, clock.get()).compareTo(UPLOAD_IDLE_TIMEOUT) > 0) abortUpload();
    }

    @Override
    public synchronized void close() {
        abortUpload();
        if (executor instanceof ExecutorService) ((ExecutorService) executor).shutdownNow();
    }
    private static void publish(Path source, Path target) throws IOException {
        try { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException exception) { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING); }
    }
    private static Path readable(Path path, String error) { if (!Files.isRegularFile(path) || !Files.isReadable(path)) throw new IllegalArgumentException(error); return path; }
    private static long size(Path path) { try { return Files.isRegularFile(path) ? Files.size(path) : 0L; } catch (IOException ignored) { return 0L; } }
    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(path)) { byte[] buffer = new byte[8192]; int read; while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read); }
        StringBuilder value = new StringBuilder(); for (byte part : digest.digest()) value.append(String.format("%02x", part & 0xff)); return value.toString();
    }
    private static String message(Throwable throwable) { Throwable value = throwable; while (value.getCause() != null) value = value.getCause(); return value.getMessage() == null ? value.getClass().getSimpleName() : value.getMessage(); }
    private static String text(String value) { return value == null ? "" : value; }

    private static final class Upload {
        private final String id, executor; private final long total; private long uploaded; private final Instant startedAt;
        private Instant updatedAt;
        private Upload(String id, long total, String executor, Instant startedAt) {
            this.id = id; this.total = total; this.executor = executor; this.startedAt = startedAt; this.updatedAt = startedAt;
        }
        private DatabaseUpgradeView.Upload view(String state, String message) { return new DatabaseUpgradeView.Upload(id, state, message, uploaded, total); }
    }

    private static final class MutableJob {
        private final String id, mode, begin, end, executor; private final Path directory; private final Instant startedAt;
        private final String strategy;
        private final StringBuilder log = new StringBuilder(); private final List<String> failures = new ArrayList<String>();
        private final List<DatabaseUpgradeView.Stage> stages = new ArrayList<DatabaseUpgradeView.Stage>();
        private volatile String status = "RUNNING", message = "任务进行中", errorCategory, currentScript = "";
        private volatile Instant finishedAt; private volatile int candidate, current, total, ok, skipped, failed;
        private MutableJob(String id, String mode, String begin, String end, String executor, Instant startedAt, Path directory) {
            this.id = id; this.mode = mode; this.begin = begin; this.end = end; this.executor = executor;
            this.startedAt = startedAt; this.directory = directory;
            this.strategy = "PREFLIGHT".equals(mode) ? "仅读取候选脚本，不写入数据库" : "继续执行后续脚本；安全忽略对象已存在错误";
            stage("FILE", "WAITING", "等待文件检查", startedAt); stage("DATABASE", "WAITING", "等待数据库连接", startedAt);
            stage("PARSE", "WAITING", "等待脚本解析", startedAt); stage("EXECUTE", "WAITING", "等待执行", startedAt);
            stage("SUMMARY", "WAITING", "等待结果汇总", startedAt);
        }
        private synchronized void line(String line, Instant at) {
            append(line); Matcher candidateMatcher = CANDIDATE.matcher(line);
            if (candidateMatcher.find()) { candidate = Integer.parseInt(candidateMatcher.group(1)); total = candidate;
                stage("PARSE", "SUCCEEDED", "识别 " + candidate + " 条候选脚本", at);
                stage("EXECUTE", "RUNNING", "PREFLIGHT".equals(mode) ? "正在预检脚本" : "正在逐条执行", at); return; }
            Matcher scriptMatcher = SCRIPT.matcher(line);
            if (scriptMatcher.find()) { current = Integer.parseInt(scriptMatcher.group(1)); total = Integer.parseInt(scriptMatcher.group(2)); currentScript = scriptMatcher.group(3).trim(); return; }
            if (line.trim().startsWith("failed:")) failures.add((currentScript.isEmpty() ? "未知脚本" : currentScript) + "：" + line.trim().substring(7).trim());
            Matcher done = DONE.matcher(line);
            if (done.find()) { ok = Integer.parseInt(done.group(1)); skipped = Integer.parseInt(done.group(2)); failed = Integer.parseInt(done.group(3)); }
        }
        private synchronized void append(String line) { if (log.length() > 0) log.append('\n'); log.append(line == null ? "" : line); }
        private synchronized void stage(String key, String state, String text, Instant at) {
            for (int i = 0; i < stages.size(); i++) if (stages.get(i).getKey().equals(key)) { stages.set(i, new DatabaseUpgradeView.Stage(key, state, text, at.toString())); return; }
            stages.add(new DatabaseUpgradeView.Stage(key, state, text, at.toString()));
        }
        private synchronized void finish(String state, String text, String category, Instant at) {
            status = state; message = text; errorCategory = category; finishedAt = at;
            stage("EXECUTE", "SUCCEEDED".equals(state) ? "SUCCEEDED" : "FAILED", text, at);
            stage("SUMMARY", "SUCCEEDED".equals(state) ? "SUCCEEDED" : "FAILED", text, at);
        }
        private synchronized String completeLog() { return log.toString(); }
        private synchronized List<DatabaseUpgradeView.Stage> stageSnapshot() { return new ArrayList<DatabaseUpgradeView.Stage>(stages); }
        private synchronized DatabaseUpgradeView.Job snapshot() {
            return new DatabaseUpgradeView.Job(id, mode, status, message, begin, end, startedAt.toString(),
                    finishedAt == null ? null : finishedAt.toString(), currentScript, errorCategory,
                    tail(log.toString(), 240000), strategy, candidate, current, total, ok, skipped, failed,
                    new ArrayList<String>(failures), stageSnapshot(), Files.isRegularFile(directory.resolve("output.log")),
                    Files.isRegularFile(directory.resolve("DBUpdateLog.txt")));
        }
        private static String tail(String value, int limit) { return value.length() <= limit ? value : "[前段日志已截断]\n" + value.substring(value.length() - limit); }
    }
}
