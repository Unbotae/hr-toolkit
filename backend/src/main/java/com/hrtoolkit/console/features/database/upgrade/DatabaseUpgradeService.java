package com.hrtoolkit.console.features.database.upgrade;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.records.ExecutionArtifact;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.IOException;
import java.io.BufferedWriter;
import java.io.UncheckedIOException;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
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
    private final Path dataDirectory, jobsDirectory, targetFile, temporaryFile, activeMarker, lastResult;
    private final UpdTabRuntime runtime;
    private final ExecutionRecordService records;
    private final Executor executor;
    private final Supplier<Instant> clock;
    private final boolean retainUncertainExecution;
    private volatile DatabaseUpgradeView.FileInfo file;
    private volatile MutableJob job;
    private volatile SavedJob savedJob;
    private volatile Upload upload;

    public DatabaseUpgradeService(ToolkitConfig config, Path workDirectory, UpdTabRuntime runtime,
                                  ExecutionRecordService records, Executor executor, Supplier<Instant> clock) {
        this(config, workDirectory, runtime, records, executor, clock, false);
    }

    public DatabaseUpgradeService(ToolkitConfig config, Path workDirectory, UpdTabRuntime runtime,
                                  ExecutionRecordService records, Executor executor, Supplier<Instant> clock,
                                  boolean retainUncertainExecution) {
        this.config = config; this.runtime = runtime; this.records = records; this.executor = executor; this.clock = clock;
        this.retainUncertainExecution = retainUncertainExecution;
        this.dataDirectory = workDirectory.resolve("database-upgrade").resolve("data");
        this.jobsDirectory = workDirectory.resolve("database-upgrade").resolve("jobs");
        this.targetFile = dataDirectory.resolve("UpdTabSql.db");
        this.temporaryFile = dataDirectory.resolve(".UpdTabSql.db.uploading");
        this.activeMarker = workDirectory.resolve("database-upgrade").resolve("active-job.json");
        this.lastResult = activeMarker.resolveSibling("last-job.json");
        try {
            Files.createDirectories(dataDirectory); Files.createDirectories(jobsDirectory);
            Files.deleteIfExists(temporaryFile);
            savedJob = readSavedJob();
        }
        catch (IOException exception) { throw new IllegalStateException("数据库升级工作目录创建失败", exception); }
        recoverInterruptedJob();
        if (Files.isRegularFile(targetFile)) inspectExisting();
    }

    public DatabaseUpgradeView view() {
        MutableJob current = job;
        DatabaseUpgradeView.DatabaseInfo database = current != null && !current.finalized && current.target != null
                ? current.target : databaseInfo();
        return new DatabaseUpgradeView(file == null ? emptyFile() : file,
                database, current != null ? current.snapshot(false)
                        : savedJob == null ? null : savedJob.view, clock.get().toString());
    }

    private DatabaseUpgradeView.DatabaseInfo databaseInfo() {
        ToolkitConfig.Initialization init = config.getInitialization();
        ToolkitConfig.Database database = init.getDatabase();
        String type = normalizedType();
        boolean verified = init.isDatabaseVerified() && !init.isRevalidationPending();
        String identity = JSON.valueToTree(Arrays.asList(type, database.getHost(), database.getPort(), database.getDatabase(),
                database.getUsername(), init.getApplicationConfigFingerprint())).toString();
        String revision = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
        return new DatabaseUpgradeView.DatabaseInfo(verified, type, text(database.getHost()), database.getPort(),
                text(database.getDatabase()), text(database.getUsername()), revision);
    }

    public synchronized DatabaseUpgradeView.Upload beginUpload(String name, long size, String executorName) {
        requireIdle();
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
        return completeUpload(id, () -> true);
    }

    public synchronized DatabaseUpgradeView completeUpload(String id, BooleanSupplier publishAllowed) {
        Upload current = requireUpload(id);
        if (current.uploaded != current.total) throw new IllegalArgumentException("文件尚未完整上传");
        try {
            UpdTabRuntime.Inspection inspection = runtime.inspect(temporaryFile);
            long size = Files.size(temporaryFile);
            String digest = sha256(temporaryFile);
            if (!publishAllowed.getAsBoolean()) throw new IllegalArgumentException("升级文件上传授权已收回，请重新上传");
            publish(temporaryFile, targetFile);
            file = new DatabaseUpgradeView.FileInfo(true, true, targetFile.getFileName().toString(), targetFile.toString(),
                    size, digest, clock.get().toString(), inspection.totalScripts(),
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
        requireIdle();
        try { Files.deleteIfExists(targetFile); }
        catch (IOException exception) { throw new IllegalArgumentException("升级文件移除失败：" + message(exception), exception); }
        file = null; return view();
    }

    public synchronized DatabaseUpgradeView start(String rawMode, String rawBegin, String rawEnd, String executorName) {
        return start(rawMode, rawBegin, rawEnd, executorName, null, null);
    }

    public synchronized DatabaseUpgradeView start(String rawMode, String rawBegin, String rawEnd,
                                                   String executorName, String intentId, String expectedRevision) {
        String mode = normalizeMode(rawMode); String begin = normalizeDate(rawBegin, "开始日期", false);
        String end = normalizeDate(rawEnd, "结束日期", true);
        if (isDateOnly(rawBegin) && isDateOnly(rawEnd) && LocalDate.parse(rawEnd.trim()).isBefore(LocalDate.parse(rawBegin.trim())))
            throw new IllegalArgumentException("结束日期不能早于开始日期");
        if (!begin.isEmpty() && !end.isEmpty() && LocalDateTime.parse(end, DATE_TIME).isBefore(LocalDateTime.parse(begin, DATE_TIME)))
            throw new IllegalArgumentException("结束日期不能早于开始日期");
        if (intentId != null) {
            if (!intentId.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
                throw new IllegalArgumentException("升级请求编号无效");
            }
            DatabaseUpgradeView.Job current = view().getJob();
            if (current != null && intentId.equals(current.getId())) {
                if (!mode.equals(current.getMode()) || !begin.equals(current.getBegin()) || !end.equals(current.getEnd())) {
                    throw new IllegalArgumentException("该升级请求的参数已变化，请先核查原任务");
                }
                return view();
            }
            if (Files.exists(jobsDirectory.resolve("upgrade-" + intentId))) {
                throw new IllegalArgumentException("该升级请求已经受理，请查看执行记录");
            }
        }
        DatabaseUpgradeView.DatabaseInfo admitted = databaseInfo();
        if (!admitted.isVerified()) throw new IllegalArgumentException("当前数据库连接尚未验证");
        if (intentId != null && !admitted.getBindingRevision().equals(expectedRevision)) {
            throw new IllegalArgumentException("数据库绑定已变化，请刷新并重新确认升级目标");
        }
        requireIdle();
        expireIdleUpload();
        if (upload != null) throw new IllegalArgumentException("请先完成或取消正在上传的升级文件");
        if (!Files.isRegularFile(targetFile) || file == null || !file.isValid()) throw new IllegalArgumentException("请先上传并检测 UpdTabSql.db");
        String id = intentId == null ? UUID.randomUUID().toString() : intentId;
        final MutableJob next = new MutableJob(id, mode, begin, end, executorName, clock.get(), jobsDirectory.resolve("upgrade-" + id));
        next.target = admitted;
        ToolkitConfig.Database database = JSON.convertValue(config.getInitialization().getDatabase(), ToolkitConfig.Database.class);
        String databaseType = normalizedType();
        String fileHash = file.getSha256();
        String signature = JSON.valueToTree(Arrays.asList(admitted.getBindingRevision(), fileHash, begin, end)).toString();
        String key = UUID.nameUUIDFromBytes(signature.getBytes(StandardCharsets.UTF_8)).toString();
        next.previewRecord = dataDirectory.resolve("preflight-" + key + ".json");
        if ("EXECUTE".equals(mode)) {
            boolean matched = Files.isRegularFile(next.previewRecord);
            next.stage("PREFLIGHT", matched ? "SUCCEEDED" : "SKIPPED", matched ? "同一数据库、文件和日期范围已通过预检" : "未单独预检", clock.get());
        }
        try { Files.createDirectory(next.directory); }
        catch (IOException exception) { throw new IllegalArgumentException("任务目录创建失败", exception); }
        try { writeActiveMarker(next, database, databaseType, fileHash); }
        catch (IOException exception) { throw new IllegalArgumentException("数据库升级任务状态保存失败", exception); }
        MutableJob previous = job;
        job = next;
        try { executor.execute(() -> run(next, database, databaseType, fileHash)); }
        catch (RejectedExecutionException closed) {
            job = previous;
            clearActiveMarker();
            throw new IllegalArgumentException("维护进程正在停止，数据库升级未开始");
        }
        return view();
    }

    public Path fullLog(String id) { return readable(jobDirectory(id).resolve("output.log"), "完整日志不存在"); }
    public Path failureLog(String id) { return readable(jobDirectory(id).resolve("DBUpdateLog.txt"), "失败清单不存在"); }

    private void run(MutableJob target, ToolkitConfig.Database database, String databaseType, String fileHash) {
        target.stage("FILE", "SUCCEEDED", "升级文件检查通过", clock.get());
        target.stage("DATABASE", "RUNNING", "正在连接当前应用数据库", clock.get());
        int exit = 127; Path failure = null;
        String runtimeError = null;
        Path output = target.directory.resolve("output.log");
        try (BufferedWriter log = Files.newBufferedWriter(output, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            UpdTabRuntime.RunRequest request = new UpdTabRuntime.RunRequest(targetFile, target.directory,
                    database, databaseType, target.begin, target.end,
                    "PREFLIGHT".equals(target.mode));
            UpdTabRuntime.RunResult result = runtime.run(request, raw -> {
                String line=com.hrtoolkit.console.features.database.DatabaseDiagnostics.mask(raw,database.getPassword());
                target.line(line, clock.get());
                try {
                    log.write(line);
                    log.newLine();
                    log.flush();
                } catch (IOException failureToWrite) {
                    throw new UncheckedIOException(failureToWrite);
                }
            });
            exit = result.getExitCode(); failure = result.getFailureLog();
            if (exit == 0) target.finish("SUCCEEDED", "PREFLIGHT".equals(target.mode) ? "脚本预检完成" : "数据库升级完成", null, clock.get());
            else if (retainUncertainExecution && "EXECUTE".equals(target.mode) && !target.runnerReportedSummary) {
                target.finish("INTERRUPTED", "执行结果需核查，请查看原始日志", "INTERRUPTED", clock.get());
            } else target.finish("FAILED", target.failed > 0 ? "存在执行失败的升级脚本" : "升级运行时执行失败",
                    target.failed > 0 ? "SCRIPT" : "TOOL", clock.get());
        } catch (Exception exception) {
            String safe=com.hrtoolkit.console.features.database.DatabaseDiagnostics.mask(message(exception),database.getPassword());
            runtimeError = "运行失败：" + safe;
            target.append(runtimeError);
            if (retainUncertainExecution && "EXECUTE".equals(target.mode)) {
                target.finish("INTERRUPTED", "执行结果需核查，请查看原始日志", "INTERRUPTED", clock.get());
            } else target.finish("FAILED", safe, "TOOL", clock.get());
        }
        try {
            if (runtimeError != null) Files.write(output, ("\n" + runtimeError + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            publishFailureLog(target.directory,failure,database.getPassword());
            saveResult(target, exit);
            Map<String,String> binding=lastBinding(database,databaseType,fileHash,target.executor);
            saveSharedResult(savedJob,binding);
            record(savedJob,binding);
            if ("PREFLIGHT".equals(target.mode) && "SUCCEEDED".equals(target.status)) writeState(target.previewRecord, target.id);
            if (!"INTERRUPTED".equals(target.status)) clearActiveMarker();
        } catch (IOException | RuntimeException failureToSave) {
            target.append("结果保存失败：" + message(failureToSave));
            target.finish("INTERRUPTED", "任务已结束，执行结果需核查", "INTERRUPTED", clock.get());
        } finally {
            target.finalized = true;
        }
    }

    static void publishFailureLog(Path directory, Path source, String password) throws IOException {
        Path nativeLog=directory.resolve(".native/DBUpdateLog.txt");
        if (source==null && Files.isRegularFile(nativeLog,java.nio.file.LinkOption.NOFOLLOW_LINKS)) source=nativeLog;
        if (source==null || !Files.isRegularFile(source,java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        Path result=directory.resolve("DBUpdateLog.txt");
        Path temporary=Files.createTempFile(directory,"failure-", ".tmp");
        boolean published=false;
        try {
            try (java.io.BufferedReader input=Files.newBufferedReader(source,StandardCharsets.UTF_8);
                 BufferedWriter output=Files.newBufferedWriter(temporary,StandardCharsets.UTF_8)) {
                for (String line; (line=input.readLine())!=null;) {
                    output.write(com.hrtoolkit.console.features.database.DatabaseDiagnostics.mask(line,password));
                    output.newLine();
                }
            }
            publish(temporary,result);
            published=true;
        } finally {
            Files.deleteIfExists(temporary);
            if (!published) Files.deleteIfExists(result);
            if (nativeLog.equals(source)) Files.deleteIfExists(nativeLog);
        }
    }

    private void recoverInterruptedJob() {
        if (!Files.isRegularFile(activeMarker)) return;
        try {
            Map<String, String> marker = JSON.readValue(activeMarker.toFile(), new TypeReference<Map<String, String>>() { });
            String id = text(marker.get("id"));
            Instant started = parseInstant(marker.get("startedAt"), clock.get());
            Instant finished = clock.get();
            String mode = text(marker.get("mode"));
            boolean requiresReview = retainUncertainExecution && !"PREFLIGHT".equals(mode);
            if (savedJob != null && savedJob.view.getId().equals(id)) {
                Files.deleteIfExists(savedJob.directory.resolve("runner-database.json"));
                saveSharedResult(savedJob, marker);
                record(savedJob, marker);
                if (!requiresReview || !"INTERRUPTED".equals(savedJob.view.getStatus())) clearActiveMarker();
                return;
            }
            String summary = "工作台进程退出，数据库升级任务未正常结束；系统未自动继续执行";
            Path directory = marker.get("directory") == null ? jobsDirectory.resolve("upgrade-interrupted")
                    : Paths.get(marker.get("directory")).toAbsolutePath().normalize();
            requireJobDirectory(directory);
            Files.createDirectories(directory);
            publishFailureLog(directory,null,config.getInitialization().getDatabase().getPassword());
            Files.deleteIfExists(directory.resolve("runner-database.json"));
            Path output = directory.resolve("output.log");
            Files.write(output, ("\n" + summary + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            MutableJob interrupted = new MutableJob(id, mode, text(marker.get("begin")), text(marker.get("end")),
                    text(marker.get("executor")), started, directory);
            interrupted.append(summary);
            interrupted.finish("INTERRUPTED", summary, "INTERRUPTED", finished);
            saveResult(interrupted, 127);
            saveSharedResult(savedJob,marker);
            record(savedJob, marker);
            if (!requiresReview) clearActiveMarker();
        } catch (Exception exception) {
            throw new IllegalStateException("数据库升级中断任务恢复失败", exception);
        }
    }

    private void writeActiveMarker(MutableJob value, ToolkitConfig.Database database, String databaseType,
                                   String fileHash) throws IOException {
        Map<String, String> marker = lastBinding(database, databaseType, fileHash, value.executor);
        marker.put("id", value.id); marker.put("mode", value.mode);
        marker.put("begin", value.begin); marker.put("end", value.end);
        marker.put("startedAt", value.startedAt.toString()); marker.put("directory", value.directory.toString());
        writeState(activeMarker, marker);
    }

    private SavedJob readSavedJob() throws IOException {
        if (!Files.isRegularFile(lastResult)) return null;
        JsonNode state = JSON.readTree(lastResult.toFile());
        if (state == null || !state.path("job").isObject()) throw new IOException("数据库升级结果文件无效");
        DatabaseUpgradeView.Job result = JSON.treeToValue(state.path("job"), DatabaseUpgradeView.Job.class);
        Path directory = jobsDirectory.resolve(state.path("directory").asText()).toAbsolutePath().normalize();
        requireJobDirectory(directory);
        return new SavedJob(result, directory, state.path("exitCode").asInt(127));
    }

    private void saveResult(MutableJob target, int exitCode) throws IOException {
        DatabaseUpgradeView.Job result = target.snapshot(true);
        ObjectNode state = JSON.createObjectNode().put("directory", target.directory.getFileName().toString())
                .put("exitCode", exitCode);
        state.set("job", JSON.valueToTree(result));
        writeState(lastResult, state);
        savedJob = new SavedJob(result, target.directory, exitCode);
    }

    private static void writeState(Path file, Object value) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        JSON.writeValue(temporary.toFile(), value);
        publish(temporary, file);
    }

    private void clearActiveMarker() {
        try { Files.deleteIfExists(activeMarker); }
        catch (IOException exception) { throw new IllegalStateException("数据库升级任务状态清理失败", exception); }
    }

    private static Instant parseInstant(String value, Instant fallback) {
        try { return Instant.parse(value); } catch (Exception ignored) { return fallback; }
    }

    private static Map<String, String> lastBinding(ToolkitConfig.Database database, String type, String hash, String actor) {
        Map<String, String> binding = new LinkedHashMap<>();
        binding.put("database", text(database.getDatabase())); binding.put("host", text(database.getHost()));
        binding.put("port", String.valueOf(database.getPort())); binding.put("username", text(database.getUsername()));
        binding.put("databaseType", type); binding.put("fileSha256", hash); binding.put("executor", actor);
        return binding;
    }

    private void saveSharedResult(SavedJob result, Map<String,String> binding) throws IOException {
        if (!"EXECUTE".equals(result.view.getMode())) return;
        String type=text(binding.get("databaseType")).toUpperCase(java.util.Locale.ROOT);
        String port=text(binding.get("port"));
        if (!port.matches("[0-9]{1,5}")) return;
        ObjectNode identity=JSON.createObjectNode().put("type",type).put("host",binding.get("host"))
                .put("port",Integer.parseInt(port)).put("database",binding.get("database"))
                .put("schema","MYSQL".equals(type)?binding.get("database"):binding.get("username"));
        ObjectNode shared=com.hrtoolkit.console.features.database.CenterDatabaseCoordinator.summary(JSON.valueToTree(result.view));
        shared.set("identity",identity);
        writeState(lastResult.resolveSibling("shared-result.json"),shared);
    }

    private void record(SavedJob result, Map<String, String> binding) throws IOException {
        DatabaseUpgradeView.Job value = result.view;
        Map<String, String> parameters = new LinkedHashMap<String, String>();
        parameters.put("mode", value.getMode()); parameters.put("begin", value.getBegin()); parameters.put("end", value.getEnd());
        parameters.put("databaseType", text(binding.get("databaseType"))); parameters.put("fileSha256", text(binding.get("fileSha256")));
        parameters.put("strategy", value.getStrategy()); parameters.put("exitCode", String.valueOf(result.exitCode));
        Map<String, String> target = new LinkedHashMap<String, String>();
        for (String key : Arrays.asList("host", "port", "database", "username")) target.put(key, text(binding.get(key)));
        List<ExecutionStep> timeline = new ArrayList<ExecutionStep>();
        for (DatabaseUpgradeView.Stage stage : value.getStages())
            timeline.add(new ExecutionStep(stage.getKey(), stage.getStatus(), stage.getUpdatedAt(), stage.getMessage()));
        List<ExecutionArtifact> artifacts = new ArrayList<ExecutionArtifact>();
        Path output = result.directory.resolve("output.log");
        artifacts.add(new ExecutionArtifact("完整日志", "LOG", output.toString(), size(output), Files.isRegularFile(output)));
        Path failures = result.directory.resolve("DBUpdateLog.txt");
        if (Files.isRegularFile(failures)) artifacts.add(new ExecutionArtifact("失败清单", "LOG", failures.toString(), size(failures), true));
        records.recordOnce(value.getId(), new ExecutionRecordInput("DATABASE", "数据库升级",
                "PREFLIGHT".equals(value.getMode()) ? "脚本预检" : "执行数据库升级",
                text(binding.get("database")), text(binding.get("executor")), value.getStatus(), value.getMessage(),
                value.getErrorCategory(), parameters, target, timeline,
                Files.isRegularFile(output) ? new String(Files.readAllBytes(output), StandardCharsets.UTF_8) : value.getLog(),
                Collections.<String>emptyList(), artifacts, Instant.parse(value.getStartedAt()), Instant.parse(value.getFinishedAt())));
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
    private void requireIdle() {
        MutableJob current = job;
        if (current != null && !current.finalized) throw new IllegalArgumentException("数据库升级任务正在执行");
        if (Files.exists(activeMarker)) throw new IllegalArgumentException("有数据库升级任务待核查，请查看执行记录");
    }

    private Path jobDirectory(String id) {
        MutableJob current = job;
        if (current != null && current.id.equals(id) && current.finalized) return current.directory;
        SavedJob previous = savedJob;
        if (previous != null && previous.view.getId().equals(id)) return previous.directory;
        throw new IllegalArgumentException("升级任务不存在或结果尚未保存");
    }

    private void requireJobDirectory(Path directory) throws IOException {
        if (!jobsDirectory.toAbsolutePath().normalize().equals(directory.getParent()) || Files.isSymbolicLink(directory)) {
            throw new IOException("数据库升级任务目录无效");
        }
    }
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

    private static final class SavedJob {
        private final DatabaseUpgradeView.Job view;
        private final Path directory;
        private final int exitCode;

        private SavedJob(DatabaseUpgradeView.Job view, Path directory, int exitCode) {
            this.view = view;
            this.directory = directory;
            this.exitCode = exitCode;
        }
    }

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
        private volatile boolean finalized;
        private DatabaseUpgradeView.DatabaseInfo target;
        private boolean runnerReportedSummary;
        private Path previewRecord;
        private volatile Instant finishedAt; private volatile int candidate, current, total, ok, skipped, failed;
        private MutableJob(String id, String mode, String begin, String end, String executor, Instant startedAt, Path directory) {
            this.id = id; this.mode = mode; this.begin = begin; this.end = end; this.executor = executor;
            this.startedAt = startedAt; this.directory = directory;
            this.strategy = "PREFLIGHT".equals(mode) ? "仅读取候选脚本，不写入数据库" : "继续执行后续脚本；安全忽略对象已存在错误";
            stage("FILE", "WAITING", "等待文件检查", startedAt); stage("DATABASE", "WAITING", "等待数据库连接", startedAt);
            stage("PARSE", "WAITING", "等待脚本解析", startedAt);
            stage("PREFLIGHT", "WAITING", "等待预检", startedAt); stage("EXECUTE", "WAITING", "等待正式升级", startedAt);
            stage("SUMMARY", "WAITING", "等待结果汇总", startedAt);
        }
        private synchronized void line(String line, Instant at) {
            append(line);
            if (line.startsWith("customerTag=")) {
                stage("DATABASE", "SUCCEEDED", "数据库连接完成", at);
                stage("PARSE", "RUNNING", "正在解析候选脚本", at);
            }
            Matcher candidateMatcher = CANDIDATE.matcher(line);
            if (candidateMatcher.find()) { candidate = Integer.parseInt(candidateMatcher.group(1)); total = candidate;
                stage("DATABASE", "SUCCEEDED", "数据库连接完成", at);
                stage("PARSE", "SUCCEEDED", "识别 " + candidate + " 条候选脚本", at);
                stage("PREFLIGHT".equals(mode) ? "PREFLIGHT" : "EXECUTE", "RUNNING", "PREFLIGHT".equals(mode) ? "正在预检脚本" : "正在逐条执行", at); return; }
            Matcher scriptMatcher = SCRIPT.matcher(line);
            if (scriptMatcher.find()) { current = Integer.parseInt(scriptMatcher.group(1)); total = Integer.parseInt(scriptMatcher.group(2)); currentScript = scriptMatcher.group(3).trim(); return; }
            if (line.trim().startsWith("failed:")) failures.add((currentScript.isEmpty() ? "未知脚本" : currentScript) + "：" + line.trim().substring(7).trim());
            Matcher done = DONE.matcher(line);
            if (done.find()) {
                ok = Integer.parseInt(done.group(1)); skipped = Integer.parseInt(done.group(2)); failed = Integer.parseInt(done.group(3));
                runnerReportedSummary = true;
            }
        }
        private synchronized void append(String line) { if (log.length() > 0) log.append('\n'); log.append(line == null ? "" : line); }
        private synchronized void stage(String key, String state, String text, Instant at) {
            for (int i = 0; i < stages.size(); i++) if (stages.get(i).getKey().equals(key)) { stages.set(i, new DatabaseUpgradeView.Stage(key, state, text, at.toString())); return; }
            stages.add(new DatabaseUpgradeView.Stage(key, state, text, at.toString()));
        }
        private synchronized void finish(String state, String text, String category, Instant at) {
            status = state; message = text; errorCategory = category; finishedAt = at;
            if (!"SUCCEEDED".equals(state)) {
                for (int index = 0; index < stages.size(); index++) {
                    DatabaseUpgradeView.Stage step = stages.get(index);
                    if ("RUNNING".equals(step.getStatus())) stage(step.getKey(), "FAILED", text, at);
                }
            }
            if ("PREFLIGHT".equals(mode)) {
                stage("PREFLIGHT", "SUCCEEDED".equals(state) ? "SUCCEEDED" : "FAILED", text, at);
                return;
            }
            stage("EXECUTE", "SUCCEEDED".equals(state) ? "SUCCEEDED" : "FAILED", text, at);
            stage("SUMMARY", "SUCCEEDED".equals(state) ? "SUCCEEDED" : "FAILED", text, at);
        }
        private synchronized List<DatabaseUpgradeView.Stage> stageSnapshot() { return new ArrayList<DatabaseUpgradeView.Stage>(stages); }
        private synchronized DatabaseUpgradeView.Job snapshot(boolean persisted) {
            boolean ready = persisted || finalized;
            return new DatabaseUpgradeView.Job(id, mode, ready ? status : "RUNNING",
                    !ready && finishedAt != null ? "正在保存执行结果" : message, begin, end, startedAt.toString(),
                    !ready || finishedAt == null ? null : finishedAt.toString(), currentScript, ready ? errorCategory : null,
                    tail(log.toString(), 240000), strategy, candidate, current, total, ok, skipped, failed,
                    new ArrayList<String>(failures), stageSnapshot(), ready && Files.isRegularFile(directory.resolve("output.log")),
                    ready && Files.isRegularFile(directory.resolve("DBUpdateLog.txt")));
        }
        private static String tail(String value, int limit) { return value.length() <= limit ? value : "[前段日志已截断]\n" + value.substring(value.length() - limit); }
    }
}
