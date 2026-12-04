package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.features.initialization.InitializationConnectionDiagnostics;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalRuntime;
import com.hrtoolkit.console.features.records.ExecutionArtifact;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.DayOfWeek;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

public final class DatabaseBackupService implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)(\\bUSERID\\s*=\\s*)'(?:'\"'\"'|[^'])*+'|(?i:(\\bUSERID\\s*=\\s*)[^\\s]+)");
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
            .withZone(ZoneId.systemDefault());
    private static final long SCHEDULE_RETRY_SECONDS = TimeUnit.MINUTES.toSeconds(5);
    private static final long SCHEDULE_TICK_WINDOW_SECONDS = TimeUnit.MINUTES.toSeconds(2);
    private final ToolkitConfig config;
    private final YamlConfigStore configStore;
    private final Path root, recordsFile, keyFile, automaticMarker, activeOperationMarker;
    private final DmBackupRuntime runtime;
    private final ExecutionRecordService executionRecords;
    private final NotificationService notifications;
    private final Executor executor;
    private final Supplier<Instant> clock;
    private final DatabaseTerminalRuntime databaseRuntime;
    private final ScheduledExecutorService scheduler;
    private final long retryDelayMillis;
    private final DmBackupCommandBuilder commands = new DmBackupCommandBuilder();
    private final List<StoredRecord> history = new CopyOnWriteArrayList<StoredRecord>();
    private volatile MutableJob active;
    private volatile boolean automaticRetryPending;
    private volatile boolean closed;
    private volatile long scheduleGeneration;

    public DatabaseBackupService(ToolkitConfig config, YamlConfigStore configStore, Path workDirectory,
                                 DmBackupRuntime runtime, ExecutionRecordService executionRecords,
                                 NotificationService notifications, Executor executor, Supplier<Instant> clock) {
        this(config, configStore, workDirectory, runtime, executionRecords, notifications, executor, clock, null);
    }

    public DatabaseBackupService(ToolkitConfig config, YamlConfigStore configStore, Path workDirectory,
                                 DmBackupRuntime runtime, ExecutionRecordService executionRecords,
                                 NotificationService notifications, Executor executor, Supplier<Instant> clock,
                                 DatabaseTerminalRuntime databaseRuntime) {
        this(config, configStore, workDirectory, runtime, executionRecords, notifications, executor, clock,
                databaseRuntime, TimeUnit.SECONDS.toMillis(SCHEDULE_RETRY_SECONDS));
    }

    DatabaseBackupService(ToolkitConfig config, YamlConfigStore configStore, Path workDirectory,
                          DmBackupRuntime runtime, ExecutionRecordService executionRecords,
                          NotificationService notifications, Executor executor, Supplier<Instant> clock,
                          DatabaseTerminalRuntime databaseRuntime, long retryDelayMillis) {
        this(config, configStore, workDirectory, runtime, executionRecords, notifications, executor,
                clock, databaseRuntime, retryDelayMillis, true);
    }

    public static DatabaseBackupService manualMaintenance(ToolkitConfig config, YamlConfigStore configStore, Path workDirectory,
                                                          DmBackupRuntime runtime, ExecutionRecordService executionRecords,
                                                          Executor executor, Supplier<Instant> clock,
                                                          DatabaseTerminalRuntime databaseRuntime) {
        return new DatabaseBackupService(config, configStore, workDirectory, runtime, executionRecords, null,
                executor, clock, databaseRuntime, 0L, false);
    }

    private DatabaseBackupService(ToolkitConfig config, YamlConfigStore configStore, Path workDirectory,
                                  DmBackupRuntime runtime, ExecutionRecordService executionRecords,
                                  NotificationService notifications, Executor executor, Supplier<Instant> clock,
                                  DatabaseTerminalRuntime databaseRuntime, long retryDelayMillis, boolean automatic) {
        this.config = config; this.configStore = configStore; this.runtime = runtime;
        this.executionRecords = executionRecords; this.notifications = notifications;
        this.executor = executor; this.clock = clock;
        this.databaseRuntime = databaseRuntime;
        this.retryDelayMillis = retryDelayMillis;
        this.root = workDirectory.resolve("database-backup");
        this.recordsFile = root.resolve("records.json");
        this.keyFile = root.resolve("secrets").resolve("database-backup.vault");
        this.automaticMarker = root.resolve("automatic-running.json");
        this.activeOperationMarker = root.resolve("active-operation.json");
        try {
            Files.createDirectories(root); Files.createDirectories(keyFile.getParent());
            history.addAll(readHistory(recordsFile));
        } catch (IOException exception) {
            throw new IllegalStateException("数据库备份工作目录初始化失败", exception);
        }
        this.scheduler = automatic ? Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "hr-toolkit-database-backup-schedule"); thread.setDaemon(true); return thread;
        }) : null;
        if (!automatic) return;
        recoverInterruptedOperation();
        recoverInterruptedAutomaticBackup();
        normalizeScheduleAfterStartup();
        scheduler.scheduleAtFixedRate(this::safeTick, 15L, 30L, TimeUnit.SECONDS);
    }

    public DatabaseBackupView view() {
        MutableJob current = active;
        return backupView(config, current != null && current.running() || automaticRetryPending
                        || scheduler == null && pendingOperation(),
                current == null ? null : current.view(), history, clock.get());
    }

    public static DatabaseBackupView historyView(ToolkitConfig config, Path workDirectory, Instant now) throws IOException {
        Path root = workDirectory.resolve("database-backup");
        boolean pending = Files.exists(root.resolve("active-operation.json"))
                || Files.exists(root.resolve("automatic-running.json"));
        return backupView(config, pending, null, readHistory(root.resolve("records.json")), now);
    }

    private static final int SCHEDULE_HISTORY_LIMIT = 1000;

    public static ScheduledHistory scheduledHistory(ToolkitConfig config, Path workDirectory) throws IOException {
        List<DatabaseBackupView.Record> records = new ArrayList<>();
        boolean limited = false;
        List<StoredRecord> history = readHistory(workDirectory.resolve("database-backup/records.json"));
        for (StoredRecord record : history) {
            if (!"SCHEMA_AUTO".equals(record.kind)) continue;
            if (records.size() == SCHEDULE_HISTORY_LIMIT) {
                limited = true;
                break;
            }
            records.add(new DatabaseBackupView.Record(record.id, record.kind, record.status, record.fileName, "", "",
                    record.sizeBytes, record.startedAt, record.finishedAt, record.message, "",
                    scheduledFileAvailable(config.getDatabaseBackup().getLocalDirectory(), record)));
        }
        boolean activeMarker = Files.exists(workDirectory.resolve("database-backup/automatic-running.json"), LinkOption.NOFOLLOW_LINKS);
        return new ScheduledHistory(records, limited, activeMarker);
    }

    public static ScheduledArtifact scheduledArtifact(ToolkitConfig config, Path workDirectory, String id, boolean log) throws IOException {
        if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw new IllegalArgumentException("自动备份执行编号无效");
        }
        StoredRecord record = requireRecord(readHistory(workDirectory.resolve("database-backup/records.json")), id);
        if (!"SCHEMA_AUTO".equals(record.kind)) throw new IllegalArgumentException("自动备份记录不存在");
        if (!log) {
            if (!scheduledFileAvailable(config.getDatabaseBackup().getLocalDirectory(), record)) {
                throw new IllegalArgumentException("自动备份文件不可用");
            }
            return new ScheduledArtifact(Paths.get(record.filePath).toRealPath(LinkOption.NOFOLLOW_LINKS), record.sizeBytes);
        }
        Path directory = workDirectory.resolve("database-backup/logs");
        if (blank(record.logPath) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("自动备份日志不可用");
        }
        Path file = Paths.get(record.logPath);
        if (!file.isAbsolute() || !directory.equals(file.normalize().getParent())
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(file)
                || !file.toRealPath().getParent().equals(directory.toRealPath())) {
            throw new IllegalArgumentException("自动备份日志不可用");
        }
        return new ScheduledArtifact(file.toRealPath(LinkOption.NOFOLLOW_LINKS), Files.size(file));
    }

    public static final class ScheduledArtifact {
        private final Path path;
        private final long size;

        ScheduledArtifact(Path path, long size) {
            this.path = path;
            this.size = size;
        }

        public Path getPath() { return path; }
        public long getSize() { return size; }
    }

    private static boolean scheduledFileAvailable(String outputDirectory, StoredRecord record) {
        if (!record.fileAvailable || !"SUCCEEDED".equals(record.status) || record.sizeBytes <= 0
                || blank(outputDirectory) || blank(record.filePath)) return false;
        try {
            Path output = Paths.get(outputDirectory).toAbsolutePath().normalize();
            Path file = Paths.get(record.filePath);
            return file.isAbsolute() && output.equals(file.normalize().getParent())
                    && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(file)
                    && file.toRealPath().getParent().equals(output.toRealPath())
                    && Files.size(file) == record.sizeBytes;
        } catch (IOException | java.nio.file.InvalidPathException invalid) {
            return false;
        }
    }

    public static final class ScheduledHistory {
        private final List<DatabaseBackupView.Record> records;
        private final boolean limited, activeMarker;

        public ScheduledHistory(List<DatabaseBackupView.Record> records, boolean limited, boolean activeMarker) {
            this.records = Collections.unmodifiableList(records);
            this.limited = limited;
            this.activeMarker = activeMarker;
        }

        public List<DatabaseBackupView.Record> getRecords() { return records; }
        public boolean isLimited() { return limited; }
        public boolean isActiveMarker() { return activeMarker; }
    }

    public static Path registeredArtifact(Path workDirectory, String id, boolean log) throws IOException {
        StoredRecord record = requireRecord(readHistory(workDirectory.resolve("database-backup/records.json")), id);
        String registered = log ? record.logPath : record.filePath;
        String error = log ? "备份日志不存在" : "备份文件不存在或已删除";
        if (blank(registered) || (!log && ("TABLE_RESTORE".equals(record.kind) || !record.fileAvailable || !"SUCCEEDED".equals(record.status)))) {
            throw new IllegalArgumentException(error);
        }
        Path file = Paths.get(registered);
        if (!file.isAbsolute() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(file)) {
            throw new IllegalArgumentException(error);
        }
        return file;
    }

    private static List<StoredRecord> readHistory(Path journal) throws IOException {
        try (InputStream input = Files.newInputStream(journal)) {
            return JSON.readValue(input, new TypeReference<List<StoredRecord>>() { });
        } catch (NoSuchFileException missing) {
            return Collections.emptyList();
        }
    }

    private static DatabaseBackupView backupView(ToolkitConfig config, boolean busy, DatabaseBackupView.Job job,
                                                 List<StoredRecord> history, Instant now) {
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup();
        boolean dm = text(config.getInitialization().getDatabaseType()).toLowerCase().contains("dm")
                || text(database.getType()).toLowerCase().contains("dm");
        String reason = !dm ? "数据库备份首版仅支持达梦数据库"
                : !config.getInitialization().isDatabaseVerified() ? "当前应用数据库尚未验证"
                : !backup.isVerified() ? "请先验证数据库服务器 SSH 和备份目录" : null;
        return new DatabaseBackupView(reason == null, backup.isVerified(), busy, reason,
                text(database.getDatabase()), text(database.getUsername()), text(database.getHost()), database.getPort(),
                text(database.getUsername()), settings(backup),
                job, recordViews(history), now.toString());
    }

    public synchronized DatabaseBackupView verify(VerificationInput input, String executorName) {
        requireDm();
        validateVerification(input);
        try {
            verifyConnection(input, runtime, keyFile, config.getDatabaseBackup(), clock);
            markBackupModule("PASSED", "数据库服务器 SSH 与备份目录已验证", null);
            configStore.save(config);
            recordSettings("验证数据库备份环境", "SUCCEEDED", "SSH、dexp 和备份目录验证通过", executorName);
            return view();
        } catch (Exception exception) {
            InitializationConnectionDiagnostics.Failure diagnostic = InitializationConnectionDiagnostics.backup(exception, input.getPassword(),
                    config.getInitialization().getDatabase().getPassword());
            markBackupModule("FAILED", diagnostic.getMessage(), diagnostic.getTechnicalDetail());
            throw diagnostic;
        }
    }

    public static void verifyConnection(VerificationInput input, DmBackupRuntime runtime, Path keyFile,
                                        ToolkitConfig.DatabaseBackup target, Supplier<Instant> clock) throws Exception {
        validateVerification(input);
        Path local = Paths.get(input.getLocalDirectory().trim()).toAbsolutePath().normalize();
        Files.createDirectories(local);
        if (!Files.isDirectory(local) || !Files.isWritable(local)) throw new IllegalArgumentException("本地备份目录不可写");
        DmBackupRuntime.Verification verification = runtime.verifyAndInstallKey(
                new DmBackupRuntime.VerificationRequest(input.getHost().trim(), input.getSshPort(),
                        input.getUsername().trim(), input.getPassword(), input.getInstallationDirectory(),
                        input.getDexpPath(), input.getDimpPath(), input.getRemoteDirectory().trim(), keyFile, local));
        String dexpPath = blank(verification.getDexpPath()) ? input.getDexpPath() : verification.getDexpPath();
        String dimpPath = blank(verification.getDimpPath()) ? input.getDimpPath() : verification.getDimpPath();
        if (blank(dexpPath) || blank(dimpPath)) throw new IllegalArgumentException("未发现可用的 dexp 或 dimp");
        target.setHost(input.getHost().trim()); target.setSshPort(input.getSshPort());
        target.setUsername(input.getUsername().trim());
        target.setInstallationDirectory(blank(input.getInstallationDirectory()) ? null : input.getInstallationDirectory().trim());
        target.setDexpPath(dexpPath.trim()); target.setDimpPath(dimpPath.trim());
        target.setRemoteDirectory(input.getRemoteDirectory().trim());
        target.setLocalDirectory(local.toString()); target.setPrivateKeyPath(keyFile.toString());
        target.setVerified(true); target.setVerifiedAt(clock.get().toString());
    }

    /**
     * Settings revalidation must be reflected in the initialization capability
     * gate. Otherwise a successful backup verification remains blocked by the
     * earlier initialization-time SKIPPED state.
     */
    private void markBackupModule(String status, String message, String detail) {
        if (!config.getInitialization().getModules().containsKey("BACKUP")) return;
        config.getInitialization().getModules().put("BACKUP",
                new ToolkitConfig.ModuleState(status, message, detail, clock.get().toString()));
        try {
            configStore.save(config);
        } catch (IOException ignored) {
            // The caller still reports the actual verification result; the
            // normal success path persists the complete configuration below.
        }
    }

    public synchronized DatabaseBackupView startSchemaBackup(SchemaBackupInput input, String executorName) {
        requireAvailable(); requireIdle();
        ToolkitConfig.Database database = taskDatabase(input);
        String schema = blank(input.getSchema()) ? text(database.getUsername()) : input.getSchema().trim();
        validateIdentifier(schema, "模式名");
        String remoteDirectory = blank(input.getRemoteDirectory())
                ? text(config.getDatabaseBackup().getRemoteDirectory()) : input.getRemoteDirectory().trim();
        String localDirectory = blank(input.getLocalDirectory())
                ? text(config.getDatabaseBackup().getLocalDirectory()) : input.getLocalDirectory().trim();
        validateTaskDirectories(remoteDirectory, localDirectory);
        String fileName = blank(input.getFileName()) ? null : dmpFileName(input.getFileName());
        return start("SCHEMA_MANUAL", schema, executorName, false,
                new BackupRunInput(database, fileName, remoteDirectory,
                        Paths.get(localDirectory).toAbsolutePath().normalize(), input.getFileVersion()));
    }

    public synchronized DatabaseBackupView startTableBackup(String table, String fileVersion, String executorName) {
        requireAvailable(); requireIdle();
        String qualified = qualifyTable(table); verifyTableExists(qualified);
        return start("TABLE_MANUAL", qualified, fileVersion, executorName, false);
    }

    /** The application-node cron launcher owns the work-directory lock for this entire invocation. */
    public synchronized DatabaseBackupView runApplicationNodeSchedule() throws IOException {
        ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup();
        ToolkitConfig.BackupSchedule schedule = backup.getSchedule();
        if (pendingOperation() || !schedule.isEnabled() || !backup.isVerified() || !automaticBindingAvailable()) return view();
        requireDm();
        Instant now = clock.get();
        Instant next = schedule.getNextRunAt() == null ? null : Instant.parse(schedule.getNextRunAt());
        Instant retry = schedule.getRetryAt() == null ? null : Instant.parse(schedule.getRetryAt());
        boolean retrying = retry != null && (next == null || now.isBefore(next));
        Instant due = retrying ? retry : next;
        if (due == null || !retrying && now.isAfter(due.plusSeconds(SCHEDULE_TICK_WINDOW_SECONDS))) {
            if (due != null) recordSettings("自动备份", "FAILED", "计划执行窗口已错过，已安排下一次备份", "system");
            clearScheduleRetry(schedule);
            if (!retrying || next == null) schedule.setNextRunAt(nextRun(now, schedule).toString());
            saveTickProgress(schedule);
            return view();
        }
        if (now.isBefore(due)) return view();

        ToolkitConfig.Database database = copyDatabase(config.getInitialization().getDatabase());
        String schema = text(database.getUsername());
        validateIdentifier(schema, "模式名");
        Path directory = Paths.get(text(backup.getLocalDirectory()));
        if (!directory.isAbsolute()) throw new IllegalArgumentException("应用节点备份目录应为绝对路径");
        directory = directory.normalize();
        MutableJob job = new MutableJob("SCHEMA_AUTO", schema, "system", now);
        String fileName = safe(schema).toLowerCase(java.util.Locale.ROOT) + "_" + FILE_TIME.format(now) + "_" + job.id + ".dmp";
        BackupRunInput input = new BackupRunInput(database, fileName, backup.getRemoteDirectory(),
                directory, schedule.getFileVersion());
        int attempt = retrying ? schedule.getFailedAttempts() + 1 : 1;
        writeAutomaticMarker(job, due, input);
        DmBackupRuntime.OperationLease lease;
        try {
            lease = runtime.acquireOperation(backup, database.getPort(), job.id);
        } catch (DmBackupRuntime.OperationBusyException busy) {
            Files.delete(automaticMarker);
            if (!retrying) schedule.setNextRunAt(nextRun(now, schedule).toString());
            schedule.setRetryAt(due.toString());
            saveTickProgress(schedule);
            return view();
        } catch (DmBackupRuntime.OperationNotAcquiredException unavailable) {
            Files.delete(automaticMarker);
            throw unavailable;
        } catch (Exception failure) {
            throw new IOException("数据库服务器备份占用无法确认", failure);
        }
        ToolkitConfig.BackupSchedule admitted = configStore.load().getDatabaseBackup().getSchedule();
        if (!admitted.isEnabled() || !java.util.Objects.equals(admitted.getPublicationId(),schedule.getPublicationId())) {
            try { lease.release(); }
            catch (Exception failure) { throw new IOException("数据库服务器备份占用未确认释放", failure); }
            Files.delete(automaticMarker);
            return view();
        }
        job.line("自动备份尝试 " + attempt + "/3");
        runBackup(job, input, false);
        if ("INTERRUPTED".equals(job.status)) return view();

        if (!retrying) schedule.setNextRunAt(nextRun(now, schedule).toString());
        if ("SUCCEEDED".equals(job.status)) {
            schedule.setLastRunAt(job.finishedAt.toString());
            clearScheduleRetry(schedule);
            try {
                applyRetention(schedule);
            } catch (IOException cleanupFailure) {
                recordSettings("清理自动备份", "FAILED", "自动备份已完成，清理旧文件失败", "system");
            }
        } else if (attempt < 3) {
            schedule.setFailedAttempts(attempt);
            schedule.setRetryAt(clock.get().plusSeconds(SCHEDULE_RETRY_SECONDS).toString());
        } else {
            clearScheduleRetry(schedule);
        }
        saveTickProgress(schedule);
        try {
            lease.release();
        } catch (Exception failure) {
            throw new IOException("数据库服务器备份占用未确认释放", failure);
        }
        Files.delete(automaticMarker);
        return view();
    }

    private void saveTickProgress(ToolkitConfig.BackupSchedule completed) throws IOException {
        ToolkitConfig current = configStore.load();
        ToolkitConfig.BackupSchedule plan = current.getDatabaseBackup().getSchedule();
        if (!plan.isEnabled() || !java.util.Objects.equals(plan.getPublicationId(), completed.getPublicationId())) return;
        plan.setNextRunAt(completed.getNextRunAt());
        plan.setRetryAt(completed.getRetryAt());
        plan.setLastRunAt(completed.getLastRunAt());
        plan.setFailedAttempts(completed.getFailedAttempts());
        configStore.save(current);
    }

    private static void clearScheduleRetry(ToolkitConfig.BackupSchedule schedule) {
        schedule.setRetryAt(null);
        schedule.setFailedAttempts(0);
    }

    public synchronized DatabaseBackupView saveSchedule(ScheduleInput input, String executorName) {
        if (scheduler == null) throw new IllegalArgumentException("自动备份由应用节点 cron 调度");
        requireAvailable();
        if (active != null && active.running()) throw new IllegalArgumentException("数据库备份任务执行中，暂不能修改自动备份设置");
        String cycle = validatedScheduleCycle(input);
        ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
        scheduleGeneration++;
        if (automaticRetryPending) {
            automaticRetryPending = false;
            clearAutomaticMarker();
        }
        configureSchedule(input, schedule, clock.get(), cycle);
        try { configStore.save(config); }
        catch (IOException exception) { throw new IllegalArgumentException("自动备份设置保存失败：" + message(exception), exception); }
        recordSettings("保存自动备份设置", "SUCCEEDED", input.enabled ? "自动备份已启用" : "自动备份已停用", executorName);
        return view();
    }

    public static ToolkitConfig.BackupSchedule prepareSchedule(ScheduleInput input, ToolkitConfig.BackupSchedule previous, Instant now) {
        ToolkitConfig.BackupSchedule result = new ToolkitConfig.BackupSchedule();
        result.setLastRunAt(previous.getLastRunAt());
        configureSchedule(input, result, now, validatedScheduleCycle(input));
        return result;
    }

    private static String validatedScheduleCycle(ScheduleInput input) {
        String cycle = text(input.cycle).trim().toUpperCase(java.util.Locale.ROOT);
        if (!"DAILY".equals(cycle) && !"THREE_DAYS".equals(cycle) && !"WEEKLY".equals(cycle))
            throw new IllegalArgumentException("自动备份周期无效");
        if (input.hour < 0 || input.hour > 23) throw new IllegalArgumentException("备份时间应为整点 0 至 23");
        if (input.weekday < 1 || input.weekday > 7) throw new IllegalArgumentException("每周备份日期无效");
        if (input.retentionCopies < 1 || input.retentionCopies > 365) throw new IllegalArgumentException("保留份数应为 1 至 365");
        if (input.retentionDays < 1 || input.retentionDays > 3650) throw new IllegalArgumentException("保留天数应为 1 至 3650");
        return cycle;
    }

    private static void configureSchedule(ScheduleInput input, ToolkitConfig.BackupSchedule schedule, Instant now, String cycle) {
        schedule.setEnabled(input.enabled); schedule.setCycle(cycle); schedule.setWeekday(input.weekday);
        schedule.setHour(input.hour); schedule.setRetentionCopies(input.retentionCopies);
        schedule.setRetentionDays(input.retentionDays); schedule.setFileVersion(text(input.fileVersion).trim());
        schedule.setNextRunAt(input.enabled ? nextRun(now, schedule).toString() : null);
    }

    public synchronized DatabaseBackupView restoreTable(String recordId, String executorName) {
        requireAvailable(); requireIdle();
        StoredRecord source = requireRecord(recordId);
        if (!"TABLE_MANUAL".equals(source.kind) || !"SUCCEEDED".equals(source.status) || !Files.isRegularFile(Paths.get(source.filePath)))
            throw new IllegalArgumentException("仅可还原成功的单表备份");
        requireRestoreTarget(source, config.getInitialization().getDatabase());
        String table = source.target;
        if (scheduler == null) {
            if (!source.fileAvailable || !Files.isRegularFile(Paths.get(source.filePath), LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("单表备份文件不存在或已删除");
            }
            table = qualifyTable(table);
            MutableJob job = new MutableJob("TABLE_RESTORE", table, executorName, clock.get());
            job.stage("PROTECTION", "WAITING", "等待执行还原前保护备份", clock.get());
            int databasePort = config.getInitialization().getDatabase().getPort();
            writeActiveOperationMarker(job, databasePort); active = job;
            executor.execute(() -> runMaintenanceOperation(job, databasePort, () -> runProtectedRestore(job, source)));
            return view();
        }
        // The protection backup must complete before the replace import is allowed to begin.
        start("TABLE_PROTECTION", table, "", executorName, true);
        if (active == null || !"SUCCEEDED".equals(active.status)) throw new IllegalStateException("还原前保护备份失败，已停止还原");
        MutableJob job = new MutableJob("TABLE_RESTORE", table, executorName, clock.get());
        writeActiveOperationMarker(job); active = job;
        executor.execute(() -> runRestore(job, source));
        return view();
    }

    public synchronized void deleteBackup(String id, String executorName) {
        if (scheduler == null) requireIdle();
        StoredRecord record = requireRecord(id);
        if (active != null && active.running()) throw new IllegalArgumentException("备份任务进行中，暂不能删除文件");
        if (!record.fileAvailable || "TABLE_RESTORE".equals(record.kind)) throw new IllegalArgumentException("备份文件不存在或已删除");
        try {
            Files.deleteIfExists(Paths.get(record.filePath));
            record.fileAvailable = false; persist();
            recordSettings("删除数据库备份文件", "SUCCEEDED", record.fileName, executorName);
        } catch (IOException exception) { throw new IllegalArgumentException("备份文件删除失败：" + message(exception), exception); }
    }

    public Path backupFile(String id) {
        StoredRecord record = requireRecord(id);
        if (!record.fileAvailable || "TABLE_RESTORE".equals(record.kind)) throw new IllegalArgumentException("备份文件不可用");
        return readable(record.filePath, "备份文件不存在");
    }
    public Path logFile(String id) {
        StoredRecord record = requireRecord(id); return readable(record.logPath, "备份日志不存在");
    }

    private DatabaseBackupView start(String kind, String target, String fileVersion, String executorName, boolean synchronous) {
        return start(kind, target, executorName, synchronous, defaultBackupInput(fileVersion));
    }

    private BackupRunInput defaultBackupInput(String fileVersion) {
        ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup();
        return new BackupRunInput(copyDatabase(config.getInitialization().getDatabase()), null,
                text(backup.getRemoteDirectory()), Paths.get(text(backup.getLocalDirectory())).toAbsolutePath().normalize(),
                fileVersion);
    }

    private DatabaseBackupView start(String kind, String target, String executorName, boolean synchronous,
                                     BackupRunInput input) {
        MutableJob job = new MutableJob(kind, target, executorName, clock.get());
        writeActiveOperationMarker(job, scheduler == null ? input.database.getPort() : null);
        active = job;
        Runnable task = scheduler == null
                ? () -> runMaintenanceOperation(job, input.database.getPort(), () -> runBackup(job, input, false))
                : () -> runBackup(job, input);
        if (synchronous) task.run(); else executor.execute(task);
        return view();
    }

    private void runMaintenanceOperation(MutableJob job, int databasePort, Runnable action) {
        DmBackupRuntime.OperationLease lease;
        try {
            lease = runtime.acquireOperation(config.getDatabaseBackup(), databasePort, job.id);
        } catch (Exception failure) {
            String state = failureStatus(failure);
            String summary = failure instanceof DmBackupRuntime.OperationBusyException
                    || failure instanceof DmBackupRuntime.OperationNotAcquiredException ? failure.getMessage()
                    : "INTERRUPTED".equals(state) ? "数据库服务器占用未确认，请核查后再继续"
                    : "无法连接数据库服务器确认备份占用";
            job.stage("PRECHECK", state, summary, clock.get());
            job.line(summary);
            job.finish(state, summary, clock.get());
            store(job, root.resolve("not-created-" + job.id + ".dmp"),
                    root.resolve("logs").resolve("not-created-" + job.id + ".log"), 0L);
            if (!"INTERRUPTED".equals(state)) clearActiveOperationMarker();
            return;
        }
        try {
            action.run();
            if ("INTERRUPTED".equals(job.status)) return;
            lease.release();
            clearActiveOperationMarker();
        } catch (Exception failure) {
            String summary = "数据库备份记录或占用释放无法确认，请核查后再继续";
            job.line(summary);
            job.finish("INTERRUPTED", summary, clock.get());
        }
    }

    private void runBackup(MutableJob job, String fileVersion) {
        runBackup(job, defaultBackupInput(fileVersion));
    }

    private void runBackup(MutableJob job, BackupRunInput input) {
        runBackup(job, input, true);
    }

    private void runBackup(MutableJob job, BackupRunInput input, boolean ownMarker) {
        ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup();
        ToolkitConfig.Database database = input.database;
        String stamp = FILE_TIME.format(job.startedAt);
        String base = safe(job.target).toLowerCase(java.util.Locale.ROOT) + "_" + stamp + "_" + job.id;
        job.databaseIdentity = databaseIdentity(database);
        if (scheduler == null && "TABLE_PROTECTION".equals(job.kind)) base += "_before_restore";
        String dmp = input.fileName == null ? base + ".dmp" : input.fileName;
        String log = base + ".log";
        Path output = "SCHEMA_AUTO".equals(job.kind) ? input.localDirectory : input.localDirectory.resolve(job.id);
        Path local = output.resolve(dmp).toAbsolutePath().normalize();
        String exportDirectory = scheduler == null
                ? remote(input.remoteDirectory, ".staging-" + job.id) : input.remoteDirectory;
        String remoteDmp = remote(exportDirectory, dmp), remoteLog = remote(exportDirectory, log);
        String tool = backup.getDexpPath();
        boolean table = job.kind.startsWith("TABLE");
        List<String> arguments = DmBackupCommandBuilder.exportArguments(tool, database, job.target, dmp,
                exportDirectory, log, input.fileVersion, table);
        job.password = database.getPassword();
        Path localLog = root.resolve("logs").resolve(log);
        long size = 0L;
        try {
            if (!table) {
                DmBackupCommandBuilder.addSupportedSchemaThreadLimits(arguments, runtime.dexpHelp(backup));
            }
            String command = DmBackupCommandBuilder.renderExport(arguments, true);
            job.command = command;
            job.stage("PRECHECK", "SUCCEEDED", "运行条件检查通过", clock.get());
            job.stage("EXPORT", "RUNNING", "正在远端导出", clock.get());
            DmBackupRuntime.RunResult result = runtime.execute(new DmBackupRuntime.BackupCommand(backup, command,
                    remoteDmp, remoteLog, DmBackupCommandBuilder.connectionInput(database)), local, job::line);
            if (result.getExitCode() != 0) throw new IllegalStateException("dexp 退出码 " + result.getExitCode());
            job.stage("EXPORT", "SUCCEEDED", "dexp 执行完成", clock.get());
            job.stage("TRANSFER", "SUCCEEDED", "备份文件已传回应用服务器", clock.get());
            size = Files.size(local);
            if (size <= 0L || result.getRemoteSize() > 0L && size != result.getRemoteSize())
                throw new IllegalStateException("备份文件大小校验失败");
            Files.createDirectories(localLog.getParent());
            Files.write(localLog, job.log.toString().getBytes(StandardCharsets.UTF_8));
            job.stage("VERIFY", "SUCCEEDED", "备份文件大小校验通过", clock.get());
            job.finish("SUCCEEDED", "数据库备份完成", clock.get());
        } catch (Exception exception) {
            String failure = job.redact(message(exception));
            job.line("执行失败：" + failure); job.finish(failureStatus(exception), failure, clock.get());
            try { Files.createDirectories(localLog.getParent()); Files.write(localLog, job.log.toString().getBytes(StandardCharsets.UTF_8)); }
            catch (IOException ignored) { }
            size = size(local);
        }
        job.password = null;
        store(job, local, localLog, size);
        if (ownMarker && !"SCHEMA_AUTO".equals(job.kind) && !"INTERRUPTED".equals(job.status)) clearActiveOperationMarker();
    }

    private void runProtectedRestore(MutableJob job, StoredRecord source) {
        try {
            requireRestoreTarget(source, config.getInitialization().getDatabase());
        } catch (IllegalArgumentException changed) {
            job.finish("FAILED", changed.getMessage(), clock.get());
            storeRestore(job, source);
            return;
        }
        MutableJob protection = new MutableJob("TABLE_PROTECTION", job.target, job.executor, clock.get());
        job.stage("PROTECTION", "RUNNING", "正在执行还原前保护备份", clock.get());
        try {
            runBackup(protection, defaultBackupInput(""), false);
        } catch (RuntimeException failure) {
            job.finish("INTERRUPTED", "还原前保护备份记录无法确认，请核查节点记录和远端文件", clock.get());
            return;
        }
        if (!"SUCCEEDED".equals(protection.status)) {
            String summary = "还原前保护备份未完成，请查看保护备份记录 " + protection.id;
            job.line(summary);
            job.finish(protection.status, summary, clock.get());
            storeRestore(job, source);
            return;
        }
        job.stage("PROTECTION", "SUCCEEDED", "保护备份完成，记录 " + protection.id, clock.get());
        runRestore(job, source);
    }

    private void runRestore(MutableJob job, StoredRecord source) {
        ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup(); ToolkitConfig.Database database = config.getInitialization().getDatabase();
        String logName = "restore_" + FILE_TIME.format(job.startedAt) + "_" + job.id + ".log";
        String restoreDirectory = remote(backup.getRemoteDirectory(), ".restore-" + job.id);
        String remoteDmp = remote(restoreDirectory, source.fileName);
        String remoteLog = remote(restoreDirectory, logName);
        String generated = commands.tableRestore(database, job.target, source.fileName, restoreDirectory, logName);
        String command = DmBackupCommandBuilder.shell(backup.getDimpPath()) + generated.substring("dimp".length());
        job.password = database.getPassword();
        job.command = command;
        job.stage("RESTORE", "RUNNING", "正在覆盖还原表", clock.get());
        try {
            requireRestoreTarget(source, database);
            DmBackupRuntime.RunResult result = runtime.restore(new DmBackupRuntime.RestoreCommand(backup, command,
                    Paths.get(source.filePath), remoteDmp, remoteLog, DmBackupCommandBuilder.connectionInput(database)), job::line);
            if (result.getExitCode() != 0) throw new IllegalStateException("dimp 退出码 " + result.getExitCode());
            job.stage("RESTORE", "SUCCEEDED", "表还原完成", clock.get()); job.finish("SUCCEEDED", "表还原完成", clock.get());
        } catch (Exception exception) {
            String failure = job.redact(message(exception));
            job.line("执行失败：" + failure);
            job.finish(failureStatus(exception), failure, clock.get());
        }
        job.password = null;
        storeRestore(job, source);
    }

    private void storeRestore(MutableJob job, StoredRecord source) {
        Path log = root.resolve("logs").resolve("restore_" + FILE_TIME.format(job.startedAt) + ".log");
        try { Files.createDirectories(log.getParent()); Files.write(log, job.log.toString().getBytes(StandardCharsets.UTF_8)); } catch (IOException ignored) { }
        store(job, Paths.get(source.filePath), log, size(Paths.get(source.filePath)));
        if (scheduler != null && !"INTERRUPTED".equals(job.status)) clearActiveOperationMarker();
    }

    private String failureStatus(Exception exception) {
        return scheduler == null && exception instanceof DmBackupRuntime.OperationUnconfirmedException
                ? "INTERRUPTED" : "FAILED";
    }

    private void recoverInterruptedOperation() {
        if (!Files.isRegularFile(activeOperationMarker)) return;
        try {
            Map<String, String> marker = JSON.readValue(activeOperationMarker.toFile(),
                    new TypeReference<Map<String, String>>() { });
            Instant finished = clock.get();
            Instant started = parseInstant(marker.get("startedAt"), finished);
            String id = blank(marker.get("id")) ? UUID.randomUUID().toString() : marker.get("id");
            String kind = blank(marker.get("kind")) ? "SCHEMA_MANUAL" : marker.get("kind");
            String target = text(marker.get("target"));
            String executorName = blank(marker.get("executor")) ? "system" : marker.get("executor");
            String summary = "工作台进程退出，数据库备份或还原任务未正常结束；系统未自动继续或回滚";
            Path log = root.resolve("logs").resolve("interrupted_" + id + ".log");
            Files.createDirectories(log.getParent());
            Files.write(log, summary.getBytes(StandardCharsets.UTF_8));

            StoredRecord record = new StoredRecord();
            record.id = id; record.kind = kind; record.status = "INTERRUPTED"; record.target = target;
            record.fileName = target.isEmpty() ? "未完成任务" : target + "（未完成）";
            record.filePath = ""; record.logPath = log.toString(); record.sizeBytes = 0L;
            record.startedAt = started.toString(); record.finishedAt = finished.toString();
            record.message = summary; record.command = ""; record.fileAvailable = false;
            history.add(0, record); persist();

            executionRecords.record(new ExecutionRecordInput("DATABASE", "数据库备份", label(kind), target,
                    executorName, "INTERRUPTED", summary, "INTERRUPTED",
                    Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap(),
                    Collections.singletonList(new ExecutionStep("任务恢复检查", "INTERRUPTED",
                            finished.toString(), summary)), summary, Collections.<String>emptyList(),
                    Collections.singletonList(new ExecutionArtifact("中断日志", "LOG", log.toString(),
                            size(log), true)), started, finished));
            notifications.publishWarning("DB_BACKUP_OPERATION_INTERRUPTED", "数据库备份", summary);
            Files.deleteIfExists(activeOperationMarker);
        } catch (Exception exception) {
            throw new IllegalStateException("数据库备份中断任务恢复失败", exception);
        }
    }

    private void writeActiveOperationMarker(MutableJob job) {
        writeActiveOperationMarker(job, null);
    }

    private void writeActiveOperationMarker(MutableJob job, Integer databasePort) {
        Map<String, String> marker = new LinkedHashMap<String, String>();
        marker.put("id", job.id); marker.put("kind", job.kind); marker.put("target", job.target);
        marker.put("executor", job.executor); marker.put("startedAt", job.startedAt.toString());
        if (databasePort != null) marker.put("databasePort", String.valueOf(databasePort));
        Path temporary = activeOperationMarker.resolveSibling(activeOperationMarker.getFileName() + ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), marker);
            try { Files.move(temporary, activeOperationMarker, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING); }
            catch (IOException exception) { Files.move(temporary, activeOperationMarker,
                    StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException exception) {
            try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            throw new IllegalArgumentException("数据库备份任务状态保存失败", exception);
        }
    }

    private void clearActiveOperationMarker() {
        try { Files.deleteIfExists(activeOperationMarker); }
        catch (IOException exception) { throw new IllegalStateException("数据库备份任务状态清理失败", exception); }
    }

    private void store(MutableJob job, Path file, Path log, long size) {
        StoredRecord record = new StoredRecord(); record.id = job.id; record.kind = job.kind; record.status = job.status;
        record.target = job.target; record.fileName = file.getFileName().toString(); record.filePath = file.toString();
        record.logPath = log.toString(); record.sizeBytes = size; record.startedAt = job.startedAt.toString();
        record.finishedAt = job.finishedAt == null ? null : job.finishedAt.toString(); record.message = job.message;
        record.command = job.command;
        record.databaseIdentity = job.databaseIdentity;
        boolean ownsFile = !"TABLE_RESTORE".equals(job.kind);
        record.fileAvailable = ownsFile && size > 0 && "SUCCEEDED".equals(job.status) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
        if (!ownsFile) { record.filePath = ""; record.sizeBytes = 0; }
        history.add(0, record); persist();
        List<ExecutionStep> steps = new ArrayList<ExecutionStep>();
        for (DatabaseBackupView.Stage stage : job.stages) steps.add(new ExecutionStep(stage.getLabel(), stage.getStatus(), stage.getUpdatedAt(), stage.getMessage()));
        List<ExecutionArtifact> artifacts = new ArrayList<ExecutionArtifact>();
        if (ownsFile) artifacts.add(new ExecutionArtifact("DMP 文件", "DATABASE_BACKUP", file.toString(), size, record.fileAvailable));
        artifacts.add(new ExecutionArtifact("导出日志", "LOG", log.toString(), size(log), Files.isRegularFile(log)));
        Map<String, String> parameters = new LinkedHashMap<String, String>(); parameters.put("kind", job.kind); parameters.put("command", job.command);
        executionRecords.record(new ExecutionRecordInput("DATABASE", "数据库备份", label(job.kind), job.target,
                job.executor, job.status, job.message, "FAILED".equals(job.status) ? "TOOL" : null,
                parameters, Collections.<String, String>emptyMap(), steps, job.log.toString(),
                Collections.<String>emptyList(), artifacts, job.startedAt, job.finishedAt));
    }

    private void recordSettings(String operation, String result, String summary, String executorName) {
        recordSettings(executionRecords, clock.get(), config.getDatabaseBackup().getHost(), operation, result, summary, executorName);
    }

    public static void recordSettings(ExecutionRecordService records, Instant now, String host,
                                      String operation, String result, String summary, String executorName) {
        records.record(new ExecutionRecordInput("SETTINGS", "数据库备份", operation,
                text(host), executorName, result, summary, null,
                Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap(),
                Collections.singletonList(new ExecutionStep(operation, result, now.toString(), summary)), summary,
                Collections.<String>emptyList(), Collections.<ExecutionArtifact>emptyList(), now, now));
    }

    private void verifyTableExists(String qualified) {
        String[] parts = qualified.split("\\."); validateIdentifier(parts[1], "表名");
        if (databaseRuntime == null) return;
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        String schema = parts[0].toUpperCase(java.util.Locale.ROOT);
        String table = parts[1].toUpperCase(java.util.Locale.ROOT);
        try (Connection connection = databaseRuntime.connect(database, database.getUsername(), database.getPassword())) {
            if (scheduler == null) {
                verifyVisibleDmTable(connection, schema, table, database.getUsername(), qualified);
            } else {
                try (ResultSet tables = connection.getMetaData().getTables(null, schema, table, new String[]{"TABLE"})) {
                    if (!tables.next()) throw new IllegalArgumentException("数据库中未找到表 " + qualified);
                }
            }
        } catch (IllegalArgumentException exception) { throw exception; }
        catch (java.sql.SQLException unavailable) {
            throw new TableLookupUnavailable("达梦未完成表查验，备份尚未开始。请检查数据库连接、资源及元数据读取权限（达梦错误码 "
                    + unavailable.getErrorCode() + "）");
        } catch (Exception unavailable) {
            throw new TableLookupUnavailable("无法连接达梦查验表，备份尚未开始。请核对当前数据库连接后重试");
        }
    }

    public static final class TableLookupUnavailable extends RuntimeException {
        public static final String CODE = "BACKUP_TABLE_LOOKUP_UNAVAILABLE";
        public TableLookupUnavailable(String message) { super(message); }
    }

    static void verifyVisibleDmTable(Connection connection, String schema, String table, String username,
                                            String qualified) throws java.sql.SQLException {
        boolean ownSchema = schema.equalsIgnoreCase(username);
        String query = ownSchema ? "SELECT 1 FROM DUAL WHERE OBJECT_ID(?, 'U') IS NOT NULL"
                : "SELECT 1 FROM ALL_TABLES WHERE TABLE_NAME=? AND OWNER=?";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setQueryTimeout(5);
            statement.setMaxRows(1);
            statement.setString(1, ownSchema ? schema + "." + table : table);
            if (!ownSchema) statement.setString(2, schema);
            try (ResultSet tables = statement.executeQuery()) {
                if (!tables.next()) throw new IllegalArgumentException("数据库中未找到表 " + qualified);
            }
        }
    }
    private String qualifyTable(String table) {
        String value = text(table).trim();
        if (value.indexOf('.') < 0) value = text(config.getInitialization().getDatabase().getUsername()) + "." + value;
        String[] parts = value.split("\\."); if (parts.length != 2) throw new IllegalArgumentException("表名应为 模式.表名");
        validateIdentifier(parts[0], "模式名"); validateIdentifier(parts[1], "表名"); return parts[0] + "." + parts[1];
    }
    private void requireAvailable() { requireDm(); if (!config.getInitialization().isDatabaseVerified()) throw new IllegalArgumentException("数据库连接尚未验证");
        if (!config.getDatabaseBackup().isVerified() || !Files.isRegularFile(Paths.get(text(config.getDatabaseBackup().getPrivateKeyPath()))))
            throw new IllegalArgumentException("数据库服务器 SSH 尚未验证"); }
    private void requireDm() { String type = text(config.getInitialization().getDatabaseType()) + " " + text(config.getInitialization().getDatabase().getType());
        if (!type.toLowerCase().contains("dm")) throw new IllegalArgumentException("数据库备份首版仅支持达梦数据库"); }
    private boolean pendingOperation() {
        return Files.exists(activeOperationMarker) || Files.exists(automaticMarker);
    }

    private void requireIdle() {
        if (active != null && active.running() || automaticRetryPending) {
            throw new IllegalArgumentException("已有数据库备份任务正在执行或等待重试");
        }
        if (scheduler == null && pendingOperation()) {
            throw new IllegalArgumentException("已有数据库备份任务待核查，请先核对数据库服务器的任务和文件");
        }
    }
    private StoredRecord requireRecord(String id) { return requireRecord(history, id); }

    private static StoredRecord requireRecord(List<StoredRecord> history, String id) {
        for (StoredRecord record : history) {
            if (id.equals(record.id)) return record;
        }
        throw new IllegalArgumentException("备份记录不存在");
    }
    private static void validateVerification(VerificationInput input) {
        if (blank(input.host) || blank(input.username) || blank(input.password)) throw new IllegalArgumentException("SSH 地址、用户名和密码不能为空");
        if (input.sshPort < 1 || input.sshPort > 65535) throw new IllegalArgumentException("SSH 端口无效");
        if (blank(input.remoteDirectory) || blank(input.localDirectory))
            throw new IllegalArgumentException("备份目录不能为空");
        if ((blank(input.dexpPath) || blank(input.dimpPath)) && blank(input.installationDirectory))
            throw new IllegalArgumentException("DM 安装目录不能为空");
    }
    private ToolkitConfig.Database taskDatabase(SchemaBackupInput input) {
        ToolkitConfig.Database database = copyDatabase(config.getInitialization().getDatabase());
        if (!blank(input.getDatabaseHost())) database.setHost(input.getDatabaseHost().trim());
        if (input.getDatabasePort() != null) database.setPort(input.getDatabasePort());
        if (!blank(input.getDatabaseUsername())) database.setUsername(input.getDatabaseUsername().trim());
        if (!blank(input.getDatabasePassword())) database.setPassword(input.getDatabasePassword());
        if (blank(database.getHost())) throw new IllegalArgumentException("数据库地址不能为空");
        if (database.getPort() < 1 || database.getPort() > 65535) throw new IllegalArgumentException("数据库端口无效");
        validateIdentifier(database.getUsername(), "数据库用户");
        if (blank(database.getPassword())) throw new IllegalArgumentException("数据库密码不能为空");
        return database;
    }
    private static ToolkitConfig.Database copyDatabase(ToolkitConfig.Database source) {
        ToolkitConfig.Database copy = new ToolkitConfig.Database();
        copy.setId(source.getId()); copy.setType(source.getType()); copy.setHost(source.getHost());
        copy.setPort(source.getPort()); copy.setDatabase(source.getDatabase()); copy.setUsername(source.getUsername());
        copy.setPassword(source.getPassword()); copy.setUrl(source.getUrl()); copy.setSourcePath(source.getSourcePath());
        return copy;
    }
    private static void validateTaskDirectories(String remoteDirectory, String localDirectory) {
        if (blank(remoteDirectory) || !remoteDirectory.startsWith("/"))
            throw new IllegalArgumentException("数据库服务器临时目录必须是绝对路径");
        if (blank(localDirectory) || !Paths.get(localDirectory).isAbsolute())
            throw new IllegalArgumentException("应用服务器保存目录必须是绝对路径");
        Path local = Paths.get(localDirectory).toAbsolutePath().normalize();
        try {
            Files.createDirectories(local);
            if (!Files.isDirectory(local) || !Files.isWritable(local))
                throw new IllegalArgumentException("应用服务器保存目录不可写");
        } catch (IOException exception) {
            throw new IllegalArgumentException("应用服务器保存目录不可用：" + message(exception), exception);
        }
    }
    private static String dmpFileName(String raw) {
        String value = text(raw).trim();
        if (!value.toLowerCase(java.util.Locale.ROOT).endsWith(".dmp")) value += ".dmp";
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,199}\\.dmp"))
            throw new IllegalArgumentException("DMP 文件名只能包含字母、数字、点、下划线和短横线");
        return value;
    }
    private static List<DatabaseBackupView.Record> recordViews(List<StoredRecord> history) { List<DatabaseBackupView.Record> result = new ArrayList<DatabaseBackupView.Record>();
        for (StoredRecord record : history) result.add(record.view()); return Collections.unmodifiableList(result); }
    private static DatabaseBackupView.Settings settings(ToolkitConfig.DatabaseBackup value) { ToolkitConfig.BackupSchedule s = value.getSchedule();
        return new DatabaseBackupView.Settings(value.isVerified(), text(value.getHost()), value.getSshPort(), text(value.getUsername()),
                text(value.getDexpPath()), text(value.getRemoteDirectory()), text(value.getLocalDirectory()), value.getVerifiedAt(), s.isEnabled(),
                text(s.getCycle()), s.getWeekday(), s.getHour(), s.getRetentionCopies(), s.getRetentionDays(), text(s.getFileVersion()), s.getNextRunAt(), s.getLastRunAt(),
                value.getSshHostFingerprint(), value.getSshHostKeyType(), text(value.getDimpPath())); }
    private void persist() {
        try {
            Path temp = recordsFile.resolveSibling(recordsFile.getFileName() + ".tmp");
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), history);
            try {
                Files.move(temp, recordsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, recordsFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("备份记录写入失败", exception);
        }
    }
    private static Path readable(String path, String error) { Path value = Paths.get(text(path)); if (!Files.isRegularFile(value) || !Files.isReadable(value)) throw new IllegalArgumentException(error); return value; }
    private static String remote(String directory, String file) { return text(directory).replaceAll("/+$", "") + "/" + file; }
    private static String safe(String value) { return text(value).replaceAll("[^A-Za-z0-9_.-]", "_"); }
    private static void validateIdentifier(String value, String label) { if (!text(value).matches("[A-Za-z_][A-Za-z0-9_$#]*")) throw new IllegalArgumentException(label + "格式无效"); }
    private static String label(String kind) { if (kind.contains("RESTORE")) return "单表还原"; if (kind.contains("TABLE")) return "单表备份"; return kind.contains("AUTO") ? "自动模式备份" : "手动模式备份"; }
    private static long size(Path path) { try { return Files.isRegularFile(path) ? Files.size(path) : 0L; } catch (IOException ignored) { return 0L; } }
    private static String message(Throwable throwable) { Throwable value = throwable; while (value.getCause() != null) value = value.getCause(); return value.getMessage() == null ? value.getClass().getSimpleName() : value.getMessage(); }
    private static Instant parseInstant(String value, Instant fallback) { try { return Instant.parse(value); } catch (Exception ignored) { return fallback; } }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String text(String value) { return value == null ? "" : value; }
    private void normalizeScheduleAfterStartup() {
        ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
        if (!schedule.isEnabled()) return;
        Instant now = clock.get();
        try {
            if (blank(schedule.getNextRunAt())) {
                schedule.setNextRunAt(nextRun(now, schedule).toString());
                configStore.save(config);
                return;
            }
            Instant configuredNextRun = Instant.parse(schedule.getNextRunAt());
            if (configuredNextRun.isAfter(now)) return;
            if (!configuredNextRun.isAfter(now)) {
                int missed = missedRuns(configuredNextRun, now, schedule);
                notifications.publishWarning("DB_BACKUP_MISSED", "数据库自动备份",
                        "工作台停机期间有 " + missed + " 次自动备份未执行，系统不会补跑");
            }
            schedule.setNextRunAt(nextRun(now, schedule).toString()); configStore.save(config);
        } catch (Exception exception) {
            schedule.setNextRunAt(nextRun(now, schedule).toString());
        }
    }
    private void safeTick() {
        try { tick(); }
        catch (Exception exception) {
            notifications.publishWarning("DB_BACKUP_SCHEDULER", "数据库自动备份",
                    "自动备份调度检查失败：" + message(exception));
        }
    }
    private void tick() {
        ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule();
        if (closed || !schedule.isEnabled() || !config.getDatabaseBackup().isVerified()
                || !automaticBindingAvailable()) return;
        Instant now = clock.get(); Instant due;
        try { due = blank(schedule.getNextRunAt()) ? now : Instant.parse(schedule.getNextRunAt()); }
        catch (RuntimeException exception) { due = now; }
        synchronized (this) {
            if (now.isBefore(due) || active != null && active.running() || automaticRetryPending) return;
            MutableJob job = new MutableJob("SCHEMA_AUTO", text(config.getInitialization().getDatabase().getUsername()), "system", now);
            job.bindingFingerprint = automaticBindingFingerprint();
            long generation = scheduleGeneration;
            try {
                writeAutomaticMarker(job, due);
                String previous = schedule.getNextRunAt();
                schedule.setNextRunAt(nextRun(now, schedule).toString());
                try { configStore.save(config); }
                catch (IOException exception) {
                    schedule.setNextRunAt(previous);
                    clearAutomaticMarker();
                    throw exception;
                }
            } catch (Exception exception) {
                notifications.publishWarning("DB_BACKUP_SCHEDULER", "数据库自动备份",
                        "自动备份任务准备失败，将在下次检查时重试：" + message(exception));
                return;
            }
            active = job; automaticRetryPending = true; scheduler.execute(() -> runAutomaticAttempt(job, 1, generation));
        }
    }
    private void runAutomaticAttempt(MutableJob job, int attempt, long generation) {
        if (closed) {
            automaticRetryPending = false;
            return;
        }
        if (generation != scheduleGeneration) return;
        if (!automaticBindingAvailable() || !java.util.Objects.equals(job.bindingFingerprint, automaticBindingFingerprint())) {
            String summary = "绑定配置已变化，已停止本次自动备份重试，请重新验证配置";
            job.line(summary); job.finish("FAILED", summary, clock.get());
            automaticRetryPending = false;
            clearAutomaticMarker(generation);
            notifications.publishWarning("DB_BACKUP_BINDING_CHANGED", "数据库自动备份", summary);
            recordSettings("停止自动备份重试", "FAILED", summary, "system");
            return;
        }
        if (!config.getDatabaseBackup().getSchedule().isEnabled()) {
            automaticRetryPending = false;
            clearAutomaticMarker(generation);
            return;
        }
        job.line("自动备份尝试 " + attempt + "/3"); runBackup(job, config.getDatabaseBackup().getSchedule().getFileVersion());
        if ("SUCCEEDED".equals(job.status)) {
            ToolkitConfig.BackupSchedule schedule = config.getDatabaseBackup().getSchedule(); schedule.setLastRunAt(clock.get().toString());
            try { applyRetention(schedule); configStore.save(config); } catch (Exception exception) {
                notifications.publishWarning("DB_BACKUP_RETENTION", "数据库自动备份", "备份成功，但历史文件清理失败：" + message(exception));
            }
            notifications.resolve("DB_BACKUP", "数据库自动备份已恢复成功");
            if (attempt > 1) {
                notifications.resolve("DB_BACKUP_RECOVERED", "上次重试提示已归档");
                notifications.publishReminder("DB_BACKUP_RECOVERED", "数据库自动备份",
                        "数据库自动备份第 " + attempt + " 次尝试成功，前次失败原因可查看执行记录");
            }
            clearAutomaticMarker(generation);
            automaticRetryPending = false;
            return;
        }
        if (attempt < 3) {
            job.message = "自动备份失败，等待第 " + (attempt + 1) + " 次尝试（共 3 次）";
            scheduler.schedule(() -> {
                if (closed) {
                    automaticRetryPending = false;
                    return;
                }
                if (generation != scheduleGeneration) return;
                if (!config.getDatabaseBackup().getSchedule().isEnabled()) {
                    automaticRetryPending = false;
                    clearAutomaticMarker(generation);
                    return;
                }
                MutableJob retry = new MutableJob("SCHEMA_AUTO", job.target, "system", clock.get());
                retry.bindingFingerprint = job.bindingFingerprint; active = retry;
                runAutomaticAttempt(retry, attempt + 1, generation);
            }, retryDelayMillis, TimeUnit.MILLISECONDS);
        } else {
            automaticRetryPending = false;
            clearAutomaticMarker(generation);
            notifications.publishWarning("DB_BACKUP", "数据库自动备份", "数据库自动备份连续三次失败，请查看执行记录");
        }
    }

    private boolean automaticBindingAvailable() {
        ToolkitConfig.Initialization binding = config.getInitialization();
        if (!"READY".equals(config.getInitializationState()) || binding.isRevalidationPending()
                || !binding.isDatabaseVerified()) return false;
        if (binding.getModules().isEmpty()) return true;
        for (String key : new String[]{"DATABASE", "BACKUP"}) {
            ToolkitConfig.ModuleState state = binding.getModules().get(key);
            if (state == null || !"PASSED".equals(state.getStatus())) return false;
        }
        return true;
    }

    private String automaticBindingFingerprint() {
        ToolkitConfig.Initialization binding = config.getInitialization();
        return text(binding.getApplicationConfigFingerprint()) + "\n" + text(binding.getDatabase().getUrl())
                + "\n" + text(binding.getDatabase().getUsername());
    }

    private void recoverInterruptedAutomaticBackup() {
        if (!Files.isRegularFile(automaticMarker)) return;
        String startedAt = "未知";
        try {
            Map<String, Object> marker = JSON.readValue(automaticMarker.toFile(), new TypeReference<Map<String, Object>>() { });
            Object value = marker.get("startedAt"); if (value != null) startedAt = String.valueOf(value);
        } catch (Exception ignored) { }
        String summary = "检测到上次自动备份未正常结束（开始时间：" + startedAt + "），请检查执行记录和数据库备份目录";
        notifications.publishWarning("DB_BACKUP_INTERRUPTED", "数据库自动备份", summary);
        Instant now = clock.get();
        executionRecords.record(new ExecutionRecordInput("DATABASE", "数据库备份", "自动模式备份",
                text(config.getInitialization().getDatabase().getUsername()), "system", "FAILED", summary, "INTERRUPTED",
                Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap(),
                Collections.singletonList(new ExecutionStep("自动备份恢复检查", "FAILED", now.toString(), summary)), summary,
                Collections.<String>emptyList(), Collections.<ExecutionArtifact>emptyList(), now, now));
        clearAutomaticMarker();
    }

    private void writeAutomaticMarker(MutableJob job, Instant dueAt) throws IOException {
        writeAutomaticMarker(job, dueAt, null);
    }

    private void writeAutomaticMarker(MutableJob job, Instant dueAt, BackupRunInput input) throws IOException {
        Map<String, String> marker = new LinkedHashMap<String, String>();
        marker.put("jobId", job.id); marker.put("schema", job.target);
        marker.put("dueAt", dueAt.toString()); marker.put("startedAt", job.startedAt.toString());
        if (input != null) {
            marker.put("databasePort", String.valueOf(input.database.getPort()));
            marker.put("stagingDirectory", input.remoteDirectory);
            marker.put("outputFile", input.localDirectory.resolve(input.fileName).toString());
        }
        Path temp = automaticMarker.resolveSibling(automaticMarker.getFileName() + ".tmp");
        JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), marker);
        try { Files.move(temp, automaticMarker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (IOException exception) { Files.move(temp, automaticMarker, StandardCopyOption.REPLACE_EXISTING); }
    }

    private void clearAutomaticMarker(long generation) {
        if (generation == scheduleGeneration) clearAutomaticMarker();
    }

    private void clearAutomaticMarker() {
        try { Files.deleteIfExists(automaticMarker); }
        catch (IOException exception) {
            notifications.publishWarning("DB_BACKUP_MARKER", "数据库自动备份",
                    "自动备份运行标记清理失败：" + message(exception));
        }
    }

    private static int missedRuns(Instant due, Instant now, ToolkitConfig.BackupSchedule schedule) {
        int count = 0;
        Instant cursor = due;
        while (!cursor.isAfter(now) && count < 10000) {
            count++;
            cursor = nextRun(cursor, schedule);
        }
        return Math.max(1, count);
    }
    private void applyRetention(ToolkitConfig.BackupSchedule schedule) throws IOException {
        List<StoredRecord> successful = new ArrayList<StoredRecord>();
        for (StoredRecord record : history) if ("SCHEMA_AUTO".equals(record.kind) && "SUCCEEDED".equals(record.status) && record.fileAvailable) successful.add(record);
        successful.sort(Comparator.comparing((StoredRecord value) -> value.finishedAt == null ? "" : value.finishedAt).reversed());
        Instant oldest = clock.get().minusSeconds(schedule.getRetentionDays() * 86400L);
        for (int index = 0; index < successful.size(); index++) {
            StoredRecord record = successful.get(index);
            boolean expired = record.finishedAt != null && Instant.parse(record.finishedAt).isBefore(oldest);
            if (index >= schedule.getRetentionCopies() || expired) {
                Files.deleteIfExists(Paths.get(record.filePath)); record.fileAvailable = false;
            }
        }
        persist();
    }
    private static Instant nextRun(Instant from, ToolkitConfig.BackupSchedule schedule) {
        ZonedDateTime now = from.atZone(ZoneId.systemDefault());
        ZonedDateTime candidate = now.withMinute(0).withSecond(0).withNano(0).withHour(schedule.getHour());
        if ("WEEKLY".equals(schedule.getCycle())) {
            int shift = (schedule.getWeekday() - candidate.getDayOfWeek().getValue() + 7) % 7;
            candidate = candidate.plusDays(shift); if (!candidate.isAfter(now)) candidate = candidate.plusWeeks(1);
        } else {
            if (!candidate.isAfter(now)) candidate = candidate.plusDays("THREE_DAYS".equals(schedule.getCycle()) ? 3 : 1);
        }
        return candidate.toInstant();
    }
    @Override public void close() {
        closed = true;
        automaticRetryPending = false;
        if (scheduler == null) return;
        scheduler.shutdownNow();
        if (executor instanceof ExecutorService) ((ExecutorService) executor).shutdownNow();
    }

    void runScheduledCheck() { if (scheduler != null) tick(); }

    static String databaseIdentity(ToolkitConfig.Database db) {
        return JSON.createArrayNode().add(text(db.getType()).toLowerCase(java.util.Locale.ROOT))
                .add(text(db.getHost()).trim().toLowerCase(java.util.Locale.ROOT)).add(db.getPort())
                .add(text(db.getDatabase())).add(text(db.getUsername())).toString();
    }

    private static void requireRestoreTarget(StoredRecord source, ToolkitConfig.Database database) {
        if (!databaseIdentity(database).equals(source.databaseIdentity)) {
            throw new IllegalArgumentException("备份来源与当前数据库绑定不一致或来源未知，请核对后重新备份");
        }
    }

    private static String redactCommand(String value) {
        return value == null ? null : CREDENTIAL.matcher(value).replaceAll("$1$2***");
    }

    public static final class VerificationInput {
        private final String host, username, password, installationDirectory, dexpPath, dimpPath, remoteDirectory, localDirectory; private final int sshPort;
        public VerificationInput(String host, int sshPort, String username, String password, String dexpPath, String dimpPath,
                                 String remoteDirectory, String localDirectory) { this.host=host; this.sshPort=sshPort; this.username=username; this.password=password;
            this.installationDirectory=null; this.dexpPath=dexpPath; this.dimpPath=dimpPath; this.remoteDirectory=remoteDirectory; this.localDirectory=localDirectory; }
        public VerificationInput(String host, int sshPort, String username, String password, String installationDirectory,
                                 String remoteDirectory, String localDirectory) { this.host=host; this.sshPort=sshPort; this.username=username; this.password=password;
            this.installationDirectory=installationDirectory; this.dexpPath=null; this.dimpPath=null; this.remoteDirectory=remoteDirectory; this.localDirectory=localDirectory; }
        public String getHost(){return host;} public int getSshPort(){return sshPort;} public String getUsername(){return username;}
        public String getPassword(){return password;} public String getDexpPath(){return dexpPath;} public String getDimpPath(){return dimpPath;}
        public String getInstallationDirectory(){return installationDirectory;}
        public String getRemoteDirectory(){return remoteDirectory;} public String getLocalDirectory(){return localDirectory;}
    }
    public static final class SchemaBackupInput {
        private final String databaseHost, databaseUsername, databasePassword, schema, fileName,
                localDirectory, remoteDirectory, fileVersion;
        private final Integer databasePort;
        public SchemaBackupInput(String schema, String fileName, String fileVersion) {
            this(null, null, null, null, schema, fileName, null, null, fileVersion);
        }
        public SchemaBackupInput(String databaseHost, Integer databasePort, String databaseUsername,
                                 String databasePassword, String schema, String fileName,
                                 String localDirectory, String remoteDirectory, String fileVersion) {
            this.databaseHost=databaseHost; this.databasePort=databasePort; this.databaseUsername=databaseUsername;
            this.databasePassword=databasePassword; this.schema=schema; this.fileName=fileName;
            this.localDirectory=localDirectory; this.remoteDirectory=remoteDirectory; this.fileVersion=fileVersion;
        }
        public String getDatabaseHost(){return databaseHost;} public Integer getDatabasePort(){return databasePort;}
        public String getDatabaseUsername(){return databaseUsername;} public String getDatabasePassword(){return databasePassword;}
        public String getSchema(){return schema;} public String getFileName(){return fileName;}
        public String getLocalDirectory(){return localDirectory;} public String getRemoteDirectory(){return remoteDirectory;}
        public String getFileVersion(){return fileVersion;}
    }
    private static final class BackupRunInput {
        private final ToolkitConfig.Database database;
        private final String fileName, remoteDirectory, fileVersion;
        private final Path localDirectory;
        private BackupRunInput(ToolkitConfig.Database database, String fileName, String remoteDirectory,
                               Path localDirectory, String fileVersion) {
            this.database=database; this.fileName=fileName; this.remoteDirectory=remoteDirectory;
            this.localDirectory=localDirectory; this.fileVersion=fileVersion;
        }
    }
    public static final class ScheduleInput {
        public boolean enabled; public String cycle; public int weekday, hour, retentionCopies, retentionDays; public String fileVersion;
        public String publicationId, previousPublicationId, targetId;
    }
    public static final class StoredRecord {
        public String id, kind, status, target, fileName, filePath, logPath, startedAt, finishedAt, message, command;
        public String databaseIdentity;
        public long sizeBytes; public boolean fileAvailable;
        public StoredRecord() { }
        DatabaseBackupView.Record view() { return new DatabaseBackupView.Record(id, kind, status, fileName, filePath, logPath,
                sizeBytes, startedAt, finishedAt, message, redactCommand(command), !"TABLE_RESTORE".equals(kind) && fileAvailable && size(Paths.get(filePath)) > 0); }
    }
    private static final class MutableJob {
        final String id = UUID.randomUUID().toString(), kind, target, executor; final Instant startedAt;
        final StringBuilder log = new StringBuilder(); final List<DatabaseBackupView.Stage> stages = new ArrayList<DatabaseBackupView.Stage>();
        String password, databaseIdentity;
        volatile String status="RUNNING", message="任务进行中", command="", bindingFingerprint; volatile Instant finishedAt;
        MutableJob(String kind,String target,String executor,Instant startedAt){this.kind=kind;this.target=target;this.executor=executor;this.startedAt=startedAt;
            stage("PRECHECK","WAITING","等待运行条件检查",startedAt);stage("EXPORT","WAITING","等待远端导出",startedAt);
            stage("TRANSFER","WAITING","等待文件传回",startedAt);stage("VERIFY","WAITING","等待文件校验",startedAt);}
        synchronized void stage(String key,String state,String message,Instant at){for(int i=0;i<stages.size();i++)if(stages.get(i).getKey().equals(key)){stages.set(i,new DatabaseBackupView.Stage(key,labelKey(key),state,message,at.toString()));return;}
            stages.add(new DatabaseBackupView.Stage(key,labelKey(key),state,message,at.toString()));}
        String redact(String value) {
            if (value == null) return null;
            String masked = blank(password) ? value : value.replace("/" + password + "@", "/***@")
                    .replace("password=" + password, "password=***");
            if (!blank(password)) {
                String escaped = DmBackupCommandBuilder.shell(password);
                masked = masked.replace(escaped.substring(1, escaped.length() - 1), "***").replace(password, "***");
            }
            return redactCommand(masked);
        }
        synchronized void line(String value){log.append(redact(value)).append(System.lineSeparator());}
        synchronized void finish(String state,String message,Instant at){
            for(int i=0;i<stages.size();i++){
                DatabaseBackupView.Stage stage=stages.get(i);
                if("RUNNING".equals(stage.getStatus()) && !"SUCCEEDED".equals(state))
                    stages.set(i,new DatabaseBackupView.Stage(stage.getKey(),stage.getLabel(),"FAILED",message,at.toString()));
                else if("WAITING".equals(stage.getStatus()))
                    stages.set(i,new DatabaseBackupView.Stage(stage.getKey(),stage.getLabel(),"SKIPPED","未执行",at.toString()));
            }
            this.status=state;this.message=message;this.finishedAt=at;
        }
        boolean running(){return "RUNNING".equals(status);}
        synchronized DatabaseBackupView.Job view(){
            int start=Math.max(0,log.length()-65536);
            if(start>0 && start<log.length() && Character.isLowSurrogate(log.charAt(start))) start++;
            return new DatabaseBackupView.Job(id,kind,status,message,startedAt.toString(),finishedAt==null?null:finishedAt.toString(),
                    new ArrayList<DatabaseBackupView.Stage>(stages),log.substring(start));
        }
        static String labelKey(String key){return "PROTECTION".equals(key)?"还原前保护备份":"PRECHECK".equals(key)?"运行条件":"EXPORT".equals(key)?"远端导出":"TRANSFER".equals(key)?"文件传回":"VERIFY".equals(key)?"结果校验":"RESTORE".equals(key)?"覆盖还原":key;}
    }
}
