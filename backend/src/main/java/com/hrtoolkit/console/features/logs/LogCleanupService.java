package com.hrtoolkit.console.features.logs;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class LogCleanupService implements AutoCloseable {
    private static final Pattern DATE_IN_NAME = Pattern.compile("(20\\d{2}-\\d{2}-\\d{2})");
    private static final Pattern APPLICATION_CURRENT = Pattern.compile("longshine\\.[^.]+\\.log", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ToolkitConfig config;
    private final YamlConfigStore configStore;
    private final Path stateFile;
    private final Path activeMarker;
    private final Supplier<Instant> clock;
    private final NotificationService notifications;
    private final ExecutionRecordService records;
    private final Predicate<String> scheduledAllowed;
    private final List<LogCleanupRun> recentRuns = new ArrayList<LogCleanupRun>();
    private ScheduledExecutorService scheduler;

    public LogCleanupService(ToolkitConfig config, YamlConfigStore configStore, Path workDir,
                             Supplier<Instant> clock, NotificationService notifications) {
        this(config, configStore, workDir, clock, notifications, null);
    }

    public LogCleanupService(ToolkitConfig config, YamlConfigStore configStore, Path workDir,
                             Supplier<Instant> clock, NotificationService notifications,
                             ExecutionRecordService records) {
        this(config, configStore, workDir, clock, notifications, records, scope -> true);
    }

    public LogCleanupService(ToolkitConfig config, YamlConfigStore configStore, Path workDir,
                             Supplier<Instant> clock, NotificationService notifications,
                             ExecutionRecordService records, Predicate<String> scheduledAllowed) {
        this(config,configStore,workDir,clock,notifications,records,scheduledAllowed,true);
    }

    public static LogCleanupService snapshot(ToolkitConfig config, Path work, Predicate<String> allowed) {
        return new LogCleanupService(config,null,work,Instant::now,null,null,allowed,false);
    }

    private LogCleanupService(ToolkitConfig config, YamlConfigStore configStore, Path workDir, Supplier<Instant> clock,
                              NotificationService notifications, ExecutionRecordService records, Predicate<String> scheduledAllowed, boolean recover) {
        this.config = config;
        this.configStore = configStore;
        this.stateFile = workDir.toAbsolutePath().normalize().resolve("log-cleanup").resolve("runs.json");
        this.activeMarker = stateFile.resolveSibling("active-run.json");
        this.clock = clock;
        this.notifications = notifications;
        this.records = records;
        this.scheduledAllowed = java.util.Objects.requireNonNull(scheduledAllowed, "scheduledAllowed");
        loadRuns();
        if (recover) recoverInterruptedRun();
    }

    public synchronized LogCleanupPreview preview(String scope, int retentionDays) {
        validateRetention(retentionDays);
        Path root = root(scope);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(root)) {
            throw new IllegalArgumentException("日志清理目录不存在或不可读");
        }
        LocalDate cutoff = LocalDateTime.ofInstant(clock.get(), ZoneId.systemDefault()).toLocalDate()
                .minusDays(retentionDays);
        List<LogCleanupFile> candidates = new ArrayList<LogCleanupFile>();
        int scanned = 0;
        int skipped = 0;
        long bytes = 0L;
        try (Stream<Path> stream = Files.walk(root, "app".equals(scope) ? 2 : 1)) {
            for (Path file : (Iterable<Path>) stream::iterator) {
                if (file.equals(root)) continue;
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    skipped++;
                    continue;
                }
                scanned++;
                if (!eligibleArchive(scope, root, file)) {
                    skipped++;
                    continue;
                }
                LocalDate effective = effectiveDate(file);
                if (effective != null && effective.isBefore(cutoff)) {
                    long size = Files.size(file);
                    candidates.add(new LogCleanupFile(file.getFileName().toString(), file.toString(), size,
                            effective.toString()));
                    bytes += size;
                } else {
                    skipped++;
                }
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("日志清理范围读取失败：" + safeMessage(exception));
        }
        Collections.sort(candidates, Comparator.comparing(LogCleanupFile::getEffectiveDate)
                .thenComparing(LogCleanupFile::getPath));
        return new LogCleanupPreview(scope, root.toString(), scanned, skipped, bytes, candidates);
    }

    public synchronized LogCleanupRun runNow(String scope, int retentionDays, String trigger) {
        return runNow(scope, retentionDays, trigger,
                "SCHEDULED".equals(trigger) ? "system" : "unknown");
    }

    public synchronized LogCleanupRun runNow(String scope, int retentionDays, String trigger, String executor) {
        if ("SCHEDULED".equals(trigger) && !scheduledRunAllowed(scope)) return null;
        Instant started = clock.get();
        LogCleanupPreview preview;
        try {
            preview = preview(scope, retentionDays);
        } catch (RuntimeException exception) {
            auditFailure(scope, retentionDays, trigger, executor, started, exception);
            throw exception;
        }
        if ("SCHEDULED".equals(trigger) && !scheduledRunAllowed(scope)) return null;
        String runId = UUID.randomUUID().toString();
        writeActiveMarker(runId, scope, retentionDays, trigger, executor, started);
        int deleted = 0;
        int failed = 0;
        long released = 0L;
        String firstError = null;
        for (LogCleanupFile candidate : preview.getCandidates()) {
            try {
                Path file = Paths.get(candidate.getPath()).toAbsolutePath().normalize();
                Path root = root(scope);
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || !file.toRealPath().equals(file) || !eligibleArchive(scope, root, file)
                        || Files.size(file) != candidate.getSizeBytes()
                        || !candidate.getEffectiveDate().equals(String.valueOf(effectiveDate(file)))) {
                    throw new IOException("候选文件已变化或离开清理目录");
                }
                Files.delete(file);
                deleted++;
                released += candidate.getSizeBytes();
            } catch (IOException | RuntimeException exception) {
                failed++;
                if (firstError == null) firstError = safeMessage(exception);
            }
        }
        Instant finished = clock.get();
        LogCleanupRun run = new LogCleanupRun(runId, scope,
                trigger == null ? "MANUAL" : trigger, failed == 0 ? "SUCCEEDED" : "FAILED",
                started.toString(), finished.toString(), preview.getScannedFiles(), deleted,
                preview.getSkippedFiles(), failed, released, firstError);
        recentRuns.add(0, run);
        while (recentRuns.size() > 100) recentRuns.remove(recentRuns.size() - 1);
        persistRuns();
        if (failed > 0 && notifications != null) {
            notifications.publishWarning("LOG_CLEANUP:" + scope,
                    "日志清理", ("app".equals(scope) ? "应用日志" : "Tomcat 日志") + "清理失败");
        }
        audit(run, retentionDays, executor, preview.getRoot());
        clearActiveMarker();
        return run;
    }

    private void recoverInterruptedRun() {
        if (!Files.isRegularFile(activeMarker)) return;
        try {
            java.util.Map<String, String> marker = JSON.readValue(activeMarker.toFile(),
                    new TypeReference<java.util.Map<String, String>>() { });
            String id = text(marker.get("id"), UUID.randomUUID().toString());
            String scope = text(marker.get("scope"), "app");
            String trigger = text(marker.get("trigger"), "MANUAL");
            String executor = text(marker.get("executor"), "system");
            int retentionDays = integer(marker.get("retentionDays"), 60);
            Instant finished = clock.get();
            Instant started = instant(marker.get("startedAt"), finished);
            String summary = "工作台进程退出，日志清理未正常结束；部分候选文件可能已被清理";
            LogCleanupRun run = new LogCleanupRun(id, scope, trigger, "INTERRUPTED",
                    started.toString(), finished.toString(), 0, 0, 0, 1, 0L, summary);
            recentRuns.add(0, run);
            while (recentRuns.size() > 100) recentRuns.remove(recentRuns.size() - 1);
            persistRuns();
            if (records != null) {
                java.util.Map<String, String> parameters = new java.util.LinkedHashMap<String, String>();
                parameters.put("retentionDays", String.valueOf(retentionDays));
                records.record(new ExecutionRecordInput("LOGS", "日志清理",
                        "SCHEDULED".equals(trigger) ? "自动清理" : "立即清理",
                        "app".equals(scope) ? "应用日志" : "Tomcat 日志", executor,
                        "INTERRUPTED", summary, "INTERRUPTED", parameters,
                        java.util.Collections.<String, String>emptyMap(),
                        java.util.Collections.singletonList(new ExecutionStep("任务恢复检查", "INTERRUPTED",
                                finished.toString(), summary)), summary, java.util.Collections.<String>emptyList(),
                        java.util.Collections.<com.hrtoolkit.console.features.records.ExecutionArtifact>emptyList(),
                        started, finished));
            }
            if (notifications != null) notifications.publishWarning("LOG_CLEANUP_INTERRUPTED:" + scope,
                    "日志清理", summary);
            Files.deleteIfExists(activeMarker);
        } catch (Exception exception) {
            throw new IllegalStateException("日志清理中断任务恢复失败", exception);
        }
    }

    private void writeActiveMarker(String id, String scope, int retentionDays, String trigger,
                                   String executor, Instant started) {
        java.util.Map<String, String> marker = new java.util.LinkedHashMap<String, String>();
        marker.put("id", id); marker.put("scope", scope); marker.put("retentionDays", String.valueOf(retentionDays));
        marker.put("trigger", trigger == null ? "MANUAL" : trigger);
        marker.put("executor", executor == null ? "unknown" : executor);
        marker.put("startedAt", started.toString());
        Path temporary = activeMarker.resolveSibling(activeMarker.getFileName() + ".tmp");
        try {
            Files.createDirectories(activeMarker.getParent());
            JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), marker);
            try { Files.move(temporary, activeMarker, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING); }
            catch (IOException exception) { Files.move(temporary, activeMarker, StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException exception) {
            try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            throw new IllegalArgumentException("日志清理任务状态保存失败", exception);
        }
    }

    private void clearActiveMarker() {
        try { Files.deleteIfExists(activeMarker); }
        catch (IOException exception) { throw new IllegalStateException("日志清理任务状态清理失败", exception); }
    }

    public synchronized LogCleanupView saveRule(String scope, LogCleanupRule rule) {
        if (rule == null) throw new IllegalArgumentException("清理规则不能为空");
        validateRetention(rule.getRetentionDays());
        parseTime(rule.getDailyTime());
        if (rule.isEnabled()) root(scope);
        ToolkitConfig.CleanupRule target = configRule(scope);
        target.setEnabled(rule.isEnabled());
        target.setRetentionDays(rule.getRetentionDays());
        target.setDailyTime(rule.getDailyTime());
        try {
            configStore.save(config);
        } catch (IOException exception) {
            throw new IllegalArgumentException("日志清理设置保存失败：" + safeMessage(exception));
        }
        return view();
    }

    public synchronized LogCleanupView saveRuleAndRecord(String scope, LogCleanupRule body, String operator, ExecutionRecordService audit) {
        java.time.Instant started = java.time.Instant.now();
        LogCleanupView saved = saveRule(scope, body);
        java.util.Map<String, String> parameters = new java.util.LinkedHashMap<String, String>();
        parameters.put("enabled", String.valueOf(body.isEnabled()));
        parameters.put("retentionDays", String.valueOf(body.getRetentionDays()));
        parameters.put("dailyTime", body.getDailyTime());
        audit.record(new ExecutionRecordInput("LOGS", "日志清理", "保存清理设置",
                "app".equals(scope) ? "应用日志" : "Tomcat 日志", operator,
                "SUCCEEDED", body.isEnabled() ? "自动清理已开启" : "自动清理已关闭", null,
                parameters, Collections.<String, String>emptyMap(),
                Collections.singletonList(new ExecutionStep("保存设置", "SUCCEEDED",
                java.time.Instant.now().toString(), "配置已写入")),
                "scope=" + scope + "\nenabled=" + body.isEnabled() + "\nretentionDays="
                + body.getRetentionDays() + "\ndailyTime=" + body.getDailyTime() + "\n",
                Collections.<String>emptyList(),
                Collections.<com.hrtoolkit.console.features.records.ExecutionArtifact>emptyList(),
                started, java.time.Instant.now()));
        return saved;
    }

    public synchronized LogCleanupRun runScheduledScope(String scope) {
        if (!isDue(scope)) return null;
        runDue(scope,configRule(scope));
        return recentRuns.isEmpty() ? null : recentRuns.get(0);
    }

    public synchronized LogCleanupView view() {
        return new LogCleanupView(toRule(config.getLogCleanup().getApplication()),
                toRule(config.getLogCleanup().getTomcat()), rootText("app"), rootText("tomcat"),
                nextRun(config.getLogCleanup().getApplication()), nextRun(config.getLogCleanup().getTomcat()),
                new ArrayList<LogCleanupRun>(recentRuns));
    }

    public synchronized void start() {
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "hr-toolkit-log-cleanup");
                thread.setDaemon(true);
                return thread;
            }
        });
        scheduler.scheduleAtFixedRate(new Runnable() {
            @Override public void run() {
                try { runDueTasks(); }
                catch (RuntimeException ignored) { }
            }
        }, 5L, 30L, TimeUnit.SECONDS);
    }

    public synchronized void runDueTasks() {
        runDue("app", config.getLogCleanup().getApplication());
        runDue("tomcat", config.getLogCleanup().getTomcat());
    }

    private void runDue(String scope, ToolkitConfig.CleanupRule rule) {
        if (!isDue(scope)) return;
        try {
            runNow(scope, rule.getRetentionDays(), "SCHEDULED");
        } catch (RuntimeException exception) {
            Instant instant = clock.get();
            LogCleanupRun run = new LogCleanupRun(UUID.randomUUID().toString(), scope, "SCHEDULED", "FAILED",
                    instant.toString(), instant.toString(), 0, 0, 0, 1, 0L, safeMessage(exception));
            recentRuns.add(0, run);
            persistRuns();
            if (notifications != null) {
                notifications.publishWarning("LOG_CLEANUP:" + scope, "日志清理",
                        ("app".equals(scope) ? "应用日志" : "Tomcat 日志") + "清理失败");
            }
        }
    }

    public synchronized boolean isDue(String scope) {
        ToolkitConfig.CleanupRule rule = configRule(scope);
        if (!scheduledRunAllowed(scope)) return false;
        LocalDateTime now = LocalDateTime.ofInstant(clock.get(), ZoneId.systemDefault());
        if (now.toLocalTime().isBefore(parseTime(rule.getDailyTime()))) return false;
        for (LogCleanupRun run : recentRuns) {
            if (scope.equals(run.getScope()) && "SCHEDULED".equals(run.getTrigger())) {
                return !LocalDateTime.ofInstant(Instant.parse(run.getStartedAt()), ZoneId.systemDefault()).toLocalDate().equals(now.toLocalDate());
            }
        }
        return true;
    }

    private boolean scheduledRunAllowed(String scope) {
        ToolkitConfig.Initialization binding = config.getInitialization();
        if (!configRule(scope).isEnabled() || !"READY".equals(config.getInitializationState())
                || binding.isRevalidationPending()) return false;
        String module;
        if ("app".equals(scope)) module = "LOGS";
        else if ("tomcat".equals(scope) && "TOMCAT".equalsIgnoreCase(binding.getMiddlewareType())) {
            module = "MIDDLEWARE";
        } else return false;
        if (!binding.getModules().isEmpty()) {
            ToolkitConfig.ModuleState state = binding.getModules().get(module);
            if (state == null || !"PASSED".equals(state.getStatus())) return false;
        }
        try { return scheduledAllowed.test(scope); }
        catch (RuntimeException exception) { return false; }
    }

    private ToolkitConfig.CleanupRule configRule(String scope) {
        if ("app".equals(scope)) return config.getLogCleanup().getApplication();
        if ("tomcat".equals(scope)) return config.getLogCleanup().getTomcat();
        throw new IllegalArgumentException("日志清理类型无效");
    }

    private Path root(String scope) {
        String value;
        if ("app".equals(scope)) {
            value = config.getInitialization().getLogDirectory();
        } else if ("tomcat".equals(scope)) {
            if (!"TOMCAT".equalsIgnoreCase(config.getInitialization().getMiddlewareType())) {
                throw new IllegalArgumentException("当前环境不是 Tomcat");
            }
            value = config.getInitialization().getPaths().getTomcatHome();
            if (value != null) value = Paths.get(value).resolve("logs").toString();
        } else {
            throw new IllegalArgumentException("日志清理类型无效");
        }
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("日志清理目录未配置");
        Path directory = Paths.get(value).normalize();
        Path work = stateFile.getParent().getParent();
        if (!directory.isAbsolute() || directory.getNameCount() < 2
                || directory.startsWith(work) || work.startsWith(directory)
                || directory.toString().equals("/var/log") || directory.toString().startsWith("/etc/")
                || directory.toString().startsWith("/proc/") || directory.toString().startsWith("/sys/")) {
            throw new IllegalArgumentException("请配置独立的应用日志目录，不能清理系统目录或工具箱工作目录");
        }
        try {
            if (Files.exists(directory) && !directory.toRealPath().equals(directory)) {
                throw new IllegalArgumentException("日志清理目录不能经过符号链接");
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("无法确认日志清理目录");
        }
        return directory;
    }

    private String rootText(String scope) {
        try { return root(scope).toString(); }
        catch (IllegalArgumentException exception) { return null; }
    }

    private LocalDate effectiveDate(Path file) throws IOException {
        Matcher matcher = DATE_IN_NAME.matcher(file.getFileName().toString());
        if (matcher.find()) {
            try { return LocalDate.parse(matcher.group(1)); }
            catch (DateTimeParseException ignored) { }
        }
        return LocalDateTime.ofInstant(Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant(),
                ZoneId.systemDefault()).toLocalDate();
    }

    private static final Pattern CATEGORY = Pattern.compile(
            "error|info|api|druid|sql|sqlerror|performance|metrics|debug|warn|trace", Pattern.CASE_INSENSITIVE);
    private static final Pattern APP_ARCHIVE = Pattern.compile(
            "[\\p{L}\\d_][\\p{L}\\d_.-]*[.-]20\\d\\d-\\d\\d-\\d\\d(?:[._-]\\d+)?\\.log(?:\\.gz|\\.zip)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TOMCAT_ARCHIVE = Pattern.compile(
            "(?:(?:catalina|localhost|manager|host-manager|archive)\\.20\\d\\d-\\d\\d-\\d\\d\\.log"
                    + "|localhost_access_log\\.20\\d\\d-\\d\\d-\\d\\d\\.txt"
                    + "|catalina\\.out[.-]20\\d\\d-\\d\\d-\\d\\d)(?:\\.gz)?", Pattern.CASE_INSENSITIVE);

    private boolean eligibleArchive(String scope, Path root, Path file) {
        if (!file.startsWith(root)) return false;
        String name = file.getFileName().toString();
        if (isActive(scope, name)) return false;
        Path relative = root.relativize(file);
        if ("tomcat".equals(scope)) return relative.getNameCount() == 1 && TOMCAT_ARCHIVE.matcher(name).matches();
        if (relative.getNameCount() == 1) return APP_ARCHIVE.matcher(name).matches();
        if (relative.getNameCount() != 2) return false;
        String category = relative.getName(0).toString();
        return CATEGORY.matcher(category).matches()
                && (APP_ARCHIVE.matcher(name).matches() || name.equalsIgnoreCase(category + "-rolled.gz"));
    }

    private boolean isActive(String scope, String fileName) {
        if ("app".equals(scope)) return APPLICATION_CURRENT.matcher(fileName).matches()
                || fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".log") && !DATE_IN_NAME.matcher(fileName).find();
        String lower = fileName.toLowerCase(java.util.Locale.ROOT);
        return "catalina.out".equals(lower) || "catalina.log".equals(lower)
                || "localhost.log".equals(lower) || "manager.log".equals(lower)
                || "host-manager.log".equals(lower) || "localhost_access_log.txt".equals(lower);
    }

    private String nextRun(ToolkitConfig.CleanupRule rule) {
        if (!rule.isEnabled()) return null;
        LocalDateTime now = LocalDateTime.ofInstant(clock.get(), ZoneId.systemDefault());
        LocalDateTime next = LocalDateTime.of(now.toLocalDate(), parseTime(rule.getDailyTime()));
        if (!next.isAfter(now)) next = next.plusDays(1);
        return next.atZone(ZoneId.systemDefault()).toInstant().toString();
    }

    private static LogCleanupRule toRule(ToolkitConfig.CleanupRule rule) {
        return new LogCleanupRule(rule.isEnabled(), rule.getRetentionDays(), rule.getDailyTime());
    }

    private static LocalTime parseTime(String value) {
        try { return LocalTime.parse(value, TIME); }
        catch (RuntimeException exception) { throw new IllegalArgumentException("每日执行时间无效"); }
    }

    private static void validateRetention(int days) {
        if (days < 1 || days > 3650) throw new IllegalArgumentException("保留天数必须在1到3650之间");
    }

    private void loadRuns() {
        if (!Files.exists(stateFile)) return;
        try {
            recentRuns.addAll(JSON.readValue(stateFile.toFile(), new TypeReference<List<LogCleanupRun>>() { }));
        } catch (IOException ignored) {
            recentRuns.clear();
        }
    }

    private void persistRuns() {
        try {
            Files.createDirectories(stateFile.getParent());
            Path temporary = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
            JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), recentRuns);
            try { Files.move(temporary, stateFile, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING); }
            catch (IOException exception) { Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException ignored) {
            // The cleanup result is still returned even if its history cannot be persisted.
        }
    }

    private static String safeMessage(Exception exception) {
        return exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
    }
    private static String text(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }
    private static int integer(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (Exception ignored) { return fallback; }
    }
    private static Instant instant(String value, Instant fallback) {
        try { return Instant.parse(value); } catch (Exception ignored) { return fallback; }
    }

    private void audit(LogCleanupRun run, int retentionDays, String executor, String root) {
        if (records == null) return;
        java.util.Map<String, String> parameters = new java.util.LinkedHashMap<String, String>();
        parameters.put("retentionDays", String.valueOf(retentionDays));
        java.util.Map<String, String> target = new java.util.LinkedHashMap<String, String>();
        target.put("root", root);
        java.util.List<ExecutionStep> steps = new java.util.ArrayList<ExecutionStep>();
        steps.add(new ExecutionStep("扫描归档日志", "SUCCEEDED", run.getStartedAt(),
                "扫描 " + run.getScannedFiles() + " 个文件"));
        steps.add(new ExecutionStep("删除过期文件", run.getFailedFiles() == 0 ? "SUCCEEDED" : "FAILED",
                run.getFinishedAt(), "删除 " + run.getDeletedFiles() + " 个，失败 " + run.getFailedFiles() + " 个"));
        String summary = "删除 " + run.getDeletedFiles() + " 个文件，释放 " + run.getReleasedBytes() + " bytes";
        String log = "scope=" + run.getScope() + "\nscanned=" + run.getScannedFiles() + "\ndeleted="
                + run.getDeletedFiles() + "\nskipped=" + run.getSkippedFiles() + "\nfailed="
                + run.getFailedFiles() + "\nreleasedBytes=" + run.getReleasedBytes()
                + (run.getError() == null ? "" : "\nerror=" + run.getError()) + "\n";
        records.record(new ExecutionRecordInput("LOGS", "日志清理",
                "SCHEDULED".equals(run.getTrigger()) ? "自动清理" : "立即清理",
                "app".equals(run.getScope()) ? "应用日志" : "Tomcat 日志", executor,
                run.getStatus(), summary, run.getFailedFiles() == 0 ? null : "TARGET", parameters, target,
                steps, log, java.util.Collections.<String>emptyList(),
                java.util.Collections.<com.hrtoolkit.console.features.records.ExecutionArtifact>emptyList(),
                Instant.parse(run.getStartedAt()), Instant.parse(run.getFinishedAt())));
    }

    private void auditFailure(String scope, int retentionDays, String trigger, String executor,
                              Instant started, RuntimeException exception) {
        if (records == null) return;
        Instant finished = clock.get();
        java.util.Map<String, String> parameters = new java.util.LinkedHashMap<String, String>();
        parameters.put("retentionDays", String.valueOf(retentionDays));
        records.record(new ExecutionRecordInput("LOGS", "日志清理",
                "SCHEDULED".equals(trigger) ? "自动清理" : "立即清理",
                "app".equals(scope) ? "应用日志" : "Tomcat 日志", executor, "FAILED",
                safeMessage(exception), "VALIDATION", parameters,
                java.util.Collections.<String, String>emptyMap(),
                java.util.Collections.singletonList(new ExecutionStep("读取清理范围", "FAILED",
                        finished.toString(), safeMessage(exception))), safeMessage(exception),
                java.util.Collections.<String>emptyList(),
                java.util.Collections.<com.hrtoolkit.console.features.records.ExecutionArtifact>emptyList(),
                started, finished));
    }

    @Override public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }
}
