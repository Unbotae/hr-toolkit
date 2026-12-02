package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public final class ConfigurationDriftService implements AutoCloseable {
    private final ToolkitConfig config;
    private final YamlConfigStore store;
    private final ApplicationConfigDetector detector;
    private final InitializationDependencyVerifier verifier;
    private final NotificationService notifications;
    private final Supplier<Instant> clock;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "hr-toolkit-config-drift");
        thread.setDaemon(true); return thread;
    });
    public interface DatabaseChangeListener { boolean stopPlan() throws IOException; }
    private DatabaseChangeListener databaseChanged = () -> false;
    public synchronized void onDatabaseChanged(DatabaseChangeListener listener) { databaseChanged = listener; }
    private volatile ConfigurationDriftView latest;

    public ConfigurationDriftService(ToolkitConfig config, YamlConfigStore store,
                                     ApplicationConfigDetector detector,
                                     InitializationDependencyVerifier verifier,
                                     NotificationService notifications, Supplier<Instant> clock) {
        this.config = config; this.store = store; this.detector = detector;
        this.verifier = verifier; this.notifications = notifications; this.clock = clock;
        this.latest = unchecked("尚未检查");
    }

    public synchronized ConfigurationDriftView view() { return latest; }

    public synchronized ConfigurationDriftView checkNow() {
        String path = config.getInitialization().getApplicationConfigPath();
        if (!"READY".equals(config.getInitializationState()) || blank(path)) {
            latest = unchecked("初始化尚未完成"); return latest;
        }
        try {
            ApplicationConfigDetection detection = detector.detect(Paths.get(path));
            List<ConfigurationDriftView.Component> components = compare(detection);
            latest = new ConfigurationDriftView(overall(components), clock.get().toString(), path, components);
            publish(components);
            if (components.stream().anyMatch(c -> "DATABASE".equals(c.getKey()) && "CHANGED".equals(c.getStatus()))) {
                try { stopChangedPlan(); }
                catch (IOException failure) { notifications.publishWarningOnce("DB_BACKUP_STOP_FAILED", "自动备份", "停用旧数据库备份计划失败，请检查应用节点"); }
            }
        } catch (RuntimeException exception) {
            List<ConfigurationDriftView.Component> components = new ArrayList<ConfigurationDriftView.Component>();
            components.add(component("DATABASE", "数据库", "UNAVAILABLE", "application.yml 无法读取或解析", databaseSummary(config.getInitialization().getDatabase()), "-"));
            if (config.getInitialization().isRedisEnabled()) components.add(component("REDIS", "Redis", "UNAVAILABLE", "application.yml 无法读取或解析", redisSummary(config.getInitialization().getRedis()), "-"));
            components.add(manualLogComponentOrUnavailable("application.yml 无法读取或解析"));
            latest = new ConfigurationDriftView("UNAVAILABLE", clock.get().toString(), path, components);
            publish(components);
        }
        return latest;
    }

    private void stopChangedPlan() throws IOException {
        if (databaseChanged.stopPlan()) notifications.publishWarningOnce("DB_BACKUP_STOPPED","自动备份","数据库绑定已变化，旧自动备份计划已停止。请重新验证备份环境并启用计划。");
    }

    public synchronized void beforeRebind(ApplicationConfigDetection proposed) throws IOException {
        if (!"READY".equals(config.getInitializationState())) return;
        boolean same;
        try { same = sameDatabase(config.getInitialization().getDatabase(), proposed); }
        catch (IllegalArgumentException ambiguous) { same = false; }
        if (!same) stopChangedPlan();
    }

    public synchronized ConfigurationDriftView revalidate() throws IOException {
        return revalidate(null);
    }

    public synchronized ConfigurationDriftView revalidate(String component) throws IOException {
        boolean dbSelected = component == null || "DATABASE".equals(component);
        boolean redisSelected = component == null || "REDIS".equals(component);
        boolean logsSelected = component == null || "LOGS".equals(component);
        if (!dbSelected && !redisSelected && !logsSelected) throw new IllegalArgumentException("未知的配置项目");
        String rawPath = config.getInitialization().getApplicationConfigPath();
        ApplicationConfigDetection detection = detector.detect(Paths.get(rawPath));
        ApplicationConfigDetection.DatabaseCandidate databaseCandidate = dbSelected ? selectDatabase(detection) : null;
        if (dbSelected && !databaseEqual(config.getInitialization().getDatabase(),databaseCandidate)) stopChangedPlan();
        ToolkitConfig.Database database = dbSelected ? database(databaseCandidate) : null;
        ToolkitConfig.Redis redis = detection.getRedis() == null ? new ToolkitConfig.Redis() : redis(detection.getRedis());
        ToolkitConfig.Initialization initialization = config.getInitialization();
        boolean manualLogs = blank(initialization.getLogSourcePath());
        String logDirectory = manualLogs ? initialization.getLogDirectory() : detection.getLogDirectory();
        Path logs = null;
        if (logsSelected) {
            if (blank(logDirectory)) throw new IllegalArgumentException("应用日志目录未配置");
            logs = Paths.get(logDirectory).toAbsolutePath().normalize();
            ApplicationLogDirectoryVerifier.verify(logs.toString(), detection.getLogName());
        }
        if (dbSelected) verifier.verifyDatabase(database);
        if (redisSelected && initialization.isRedisEnabled()) {
            if (detection.getRedis() == null) throw new IllegalArgumentException("配置中未识别到 Redis 连接");
            verifier.verifyRedis(redis);
        }

        if (dbSelected) { initialization.setDatabase(database); initialization.setDatabaseVerified(true); }
        if (redisSelected) {
            initialization.setRedis(redis);
            initialization.setRedisVerified(!initialization.isRedisEnabled() || detection.getRedis() != null);
        }
        if (logsSelected) {
            initialization.setLogDirectory(logs.toString());
            if (!manualLogs) initialization.setLogSourcePath(detection.getLogSourcePath());
        }
        initialization.setApplicationConfigFingerprint(detection.getConfigFingerprint());
        initialization.setVerifiedAt(clock.get().toString());
        store.save(config);
        return checkNow();
    }

    public boolean isAffected(String key) {
        ConfigurationDriftView.Component component = latest.component(key);
        return component != null && !"MATCHED".equals(component.getStatus())
                && !"NOT_APPLICABLE".equals(component.getStatus());
    }

    public void start() {
        scheduler.scheduleWithFixedDelay(() -> {
            try { checkNow(); } catch (RuntimeException ignored) { }
        }, 5L, 300L, TimeUnit.SECONDS);
    }

    @Override public void close() { scheduler.shutdownNow(); }

    private List<ConfigurationDriftView.Component> compare(ApplicationConfigDetection detection) {
        List<ConfigurationDriftView.Component> result = new ArrayList<ConfigurationDriftView.Component>();
        ToolkitConfig.Initialization initialization = config.getInitialization();
        try {
            ApplicationConfigDetection.DatabaseCandidate current = selectDatabase(detection);
            ToolkitConfig.Database saved = initialization.getDatabase();
            boolean same = databaseEqual(saved, current);
            result.add(component("DATABASE", "数据库", same ? "MATCHED" : "CHANGED",
                    same ? "与已验证配置一致" : "数据库连接配置已变化",
                    databaseSummary(saved), databaseSummary(current)));
        } catch (IllegalArgumentException exception) {
            result.add(component("DATABASE", "数据库", "UNAVAILABLE", exception.getMessage(),
                    databaseSummary(initialization.getDatabase()), "-"));
        }
        if (!initialization.isRedisEnabled()) {
            result.add(component("REDIS", "Redis", "NOT_APPLICABLE", "当前项目未启用 Redis", "-", "-"));
        } else if (detection.getRedis() == null) {
            result.add(component("REDIS", "Redis", "UNAVAILABLE", "配置中未识别到 Redis 连接",
                    redisSummary(initialization.getRedis()), "-"));
        } else {
            boolean same = redisEqual(initialization.getRedis(), detection.getRedis());
            result.add(component("REDIS", "Redis", same ? "MATCHED" : "CHANGED",
                    same ? "与已验证配置一致" : "Redis 连接配置已变化",
                    redisSummary(initialization.getRedis()), redisSummary(detection.getRedis())));
        }
        if (blank(initialization.getLogSourcePath())) {
            result.add(manualLogComponentOrUnavailable("应用日志目录不可读取"));
        } else {
            boolean logsSame = normalizePath(initialization.getLogDirectory()).equals(normalizePath(detection.getLogDirectory()));
            result.add(component("LOGS", "应用日志", logsSame ? "MATCHED" : "CHANGED",
                    logsSame ? "与已验证配置一致" : "应用日志目录已变化",
                    text(initialization.getLogDirectory()), text(detection.getLogDirectory())));
        }
        return result;
    }

    private ConfigurationDriftView.Component manualLogComponentOrUnavailable(String unavailableMessage) {
        String configured = config.getInitialization().getLogDirectory();
        boolean readable = false;
        if (!blank(configured)) {
            try {
                Path path = Paths.get(configured).toAbsolutePath().normalize();
                readable = Files.isDirectory(path) && Files.isReadable(path);
                configured = path.toString();
            } catch (RuntimeException ignored) {
                readable = false;
            }
        }
        return component("LOGS", "应用日志", readable ? "MATCHED" : "UNAVAILABLE",
                readable ? "人工配置目录可读取" : unavailableMessage,
                text(configured), readable ? text(configured) : "-");
    }

    private ApplicationConfigDetection.DatabaseCandidate selectDatabase(ApplicationConfigDetection detection) {
        return selectDatabase(config.getInitialization().getDatabase(), detection);
    }

    public static boolean sameDatabase(ToolkitConfig.Database saved, ApplicationConfigDetection detection) {
        return databaseEqual(saved, selectDatabase(saved, detection));
    }

    private static ApplicationConfigDetection.DatabaseCandidate selectDatabase(ToolkitConfig.Database saved, ApplicationConfigDetection detection) {
        List<ApplicationConfigDetection.DatabaseCandidate> matches = new ArrayList<ApplicationConfigDetection.DatabaseCandidate>();
        for (ApplicationConfigDetection.DatabaseCandidate candidate : detection.getDatabases()) {
            if (!eq(candidate.getType(), saved.getType())) continue;
            if (!blank(saved.getSourcePath()) && eq(candidate.getSourcePath(), saved.getSourcePath())) return candidate;
            matches.add(candidate);
        }
        if (matches.size() == 1) return matches.get(0);
        if (matches.isEmpty()) throw new IllegalArgumentException("配置中未识别到当前数据库连接");
        throw new IllegalArgumentException("配置中存在多个同类型数据库连接，无法确认当前连接");
    }

    private void publish(List<ConfigurationDriftView.Component> components) {
        for (ConfigurationDriftView.Component value : components) {
            String key = "CONFIG_DRIFT:" + value.getKey();
            if ("MATCHED".equals(value.getStatus()) || "NOT_APPLICABLE".equals(value.getStatus())) {
                notifications.resolve(key, value.getLabel() + "配置已恢复一致");
            } else if ("UNAVAILABLE".equals(value.getStatus())) {
                notifications.publishWarningOnce(key, value.getLabel() + "配置", value.getMessage());
            } else {
                notifications.publishReminder(key, value.getLabel() + "配置", value.getMessage());
            }
        }
    }

    private ConfigurationDriftView unchecked(String message) {
        List<ConfigurationDriftView.Component> values = new ArrayList<ConfigurationDriftView.Component>();
        values.add(component("DATABASE", "数据库", "UNCHECKED", message, "-", "-"));
        values.add(component("REDIS", "Redis", "UNCHECKED", message, "-", "-"));
        values.add(component("LOGS", "应用日志", "UNCHECKED", message, "-", "-"));
        return new ConfigurationDriftView("UNCHECKED", null,
                config.getInitialization().getApplicationConfigPath(), values);
    }

    private static String overall(List<ConfigurationDriftView.Component> components) {
        boolean changed = false;
        for (ConfigurationDriftView.Component value : components) {
            if ("UNAVAILABLE".equals(value.getStatus())) return "UNAVAILABLE";
            if ("CHANGED".equals(value.getStatus())) changed = true;
        }
        return changed ? "CHANGED" : "MATCHED";
    }

    private static ConfigurationDriftView.Component component(String key, String label, String status,
                                                               String message, String saved, String current) {
        return new ConfigurationDriftView.Component(key, label, status, message, saved, current);
    }

    public static boolean sameSavedDatabase(ToolkitConfig.Database saved, ToolkitConfig.Database current) {
        return eq(saved.getType(),current.getType()) && eq(saved.getHost(),current.getHost())
                && saved.getPort()==current.getPort() && java.util.Objects.equals(saved.getDatabase(),current.getDatabase())
                && java.util.Objects.equals(saved.getUsername(),current.getUsername()) && java.util.Objects.equals(saved.getPassword(),current.getPassword())
                && java.util.Objects.equals(saved.getUrl(),current.getUrl());
    }
    private static boolean databaseEqual(ToolkitConfig.Database saved, ApplicationConfigDetection.DatabaseCandidate current) {
        return eq(saved.getType(), current.getType()) && eq(saved.getHost(), current.getHost())
                && saved.getPort() == current.getPort() && eq(saved.getDatabase(), current.getDatabase())
                && java.util.Objects.equals(saved.getUsername(), current.getUsername()) && java.util.Objects.equals(saved.getPassword(), current.password())
                && java.util.Objects.equals(saved.getUrl(), current.getUrl());
    }
    private static boolean redisEqual(ToolkitConfig.Redis saved, ApplicationConfigDetection.RedisCandidate current) {
        return eq(saved.getHost(), current.getHost()) && saved.getPort() == current.getPort()
                && saved.getDatabase() == current.getDatabase() && java.util.Objects.equals(saved.getPassword(), current.password());
    }
    private static ToolkitConfig.Database database(ApplicationConfigDetection.DatabaseCandidate value) {
        ToolkitConfig.Database result = new ToolkitConfig.Database();
        result.setId(value.getId()); result.setType(value.getType()); result.setHost(value.getHost());
        result.setPort(value.getPort()); result.setDatabase(value.getDatabase()); result.setUsername(value.getUsername());
        result.setPassword(value.password()); result.setUrl(value.getUrl()); result.setSourcePath(value.getSourcePath()); return result;
    }
    private static ToolkitConfig.Redis redis(ApplicationConfigDetection.RedisCandidate value) {
        ToolkitConfig.Redis result = new ToolkitConfig.Redis(); result.setHost(value.getHost()); result.setPort(value.getPort());
        result.setDatabase(value.getDatabase()); result.setPassword(value.password()); result.setSourcePath(value.getSourcePath()); return result;
    }
    private static String databaseSummary(ToolkitConfig.Database value) { return text(value.getType()) + " · " + text(value.getHost()) + ":" + value.getPort() + " / " + text(value.getDatabase()) + " / " + text(value.getUsername()); }
    private static String databaseSummary(ApplicationConfigDetection.DatabaseCandidate value) { return value.getType() + " · " + value.getHost() + ":" + value.getPort() + " / " + value.getDatabase() + " / " + value.getUsername(); }
    private static String redisSummary(ToolkitConfig.Redis value) { return text(value.getHost()) + ":" + value.getPort() + " / DB " + value.getDatabase(); }
    private static String redisSummary(ApplicationConfigDetection.RedisCandidate value) { return text(value.getHost()) + ":" + value.getPort() + " / DB " + value.getDatabase(); }
    private static String normalizePath(String value) { if (blank(value)) return ""; try { return Paths.get(value).toAbsolutePath().normalize().toString(); } catch (RuntimeException exception) { return value.trim(); } }
    private static boolean eq(String left, String right) { return text(left).equalsIgnoreCase(text(right)); }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String text(String value) { return value == null ? "" : value.trim(); }
}
