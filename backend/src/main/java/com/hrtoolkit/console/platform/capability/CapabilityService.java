package com.hrtoolkit.console.platform.capability;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.features.initialization.ConfigurationDriftService;
import com.hrtoolkit.console.features.initialization.RedisBinding;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public final class CapabilityService {
    private final ToolkitConfig config;
    private final Path configPath;
    private final ConfigurationDriftService drift;

    public CapabilityService(ToolkitConfig config, Path configPath) {
        this(config, configPath, null);
    }

    public CapabilityService(ToolkitConfig config, Path configPath, ConfigurationDriftService drift) {
        this.config = config;
        this.configPath = configPath.toAbsolutePath().normalize();
        this.drift = drift;
    }

    public Map<String, CapabilityDecision> snapshot() {
        Map<String, CapabilityDecision> decisions = new LinkedHashMap<String, CapabilityDecision>();
        for (CapabilityKey key : CapabilityKey.values()) {
            CapabilityDecision decision = decision(key);
            decisions.put(decision.getKey(), decision);
        }
        return Collections.unmodifiableMap(decisions);
    }

    public CapabilityDecision decision(CapabilityKey key) {
        if (!"READY".equals(config.getInitializationState())) {
            return unavailable(key, "INITIALIZATION_REQUIRED", "请先完成工作台初始化", "initialization");
        }

        ToolkitConfig.Initialization initialization = config.getInitialization();
        if (initialization.isRevalidationPending() && key != CapabilityKey.SETTINGS_WRITE
                && key != CapabilityKey.HOST_READ && key != CapabilityKey.METRICS_READ
                && key != CapabilityKey.LOGS_READ) {
            return unavailable(key, "CONFIGURATION_CONFIRMATION_REQUIRED", "配置重新绑定后尚未确认，请在设置中完成验证", "application.config");
        }
        if (!initialization.getModules().isEmpty()) {
            for (String module : requiredModules(key)) {
                ToolkitConfig.ModuleState state = initialization.getModules().get(module);
                if (state == null || !"PASSED".equals(state.getStatus())) {
                    return unavailable(key, "MODULE_NOT_VERIFIED", state != null && !blank(state.getMessage())
                            ? state.getMessage() : "对应模块未验证，请在设置中验证",
                            "initialization." + module.toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        ToolkitConfig.Paths paths = initialization.getPaths();
        CapabilityDecision driftDecision = driftDecision(key);
        if (driftDecision != null) return driftDecision;
        switch (key) {
            case HOST_READ:
            case METRICS_READ:
                return available(key, "host");
            case LOGS_READ:
                return readableDirectory(initialization.getLogDirectory())
                        ? available(key, "application.logs")
                        : unavailable(key, "LOG_DIRECTORY_UNAVAILABLE", "应用日志目录未验证或当前不可读", "application.logs");
            case LOGS_CLEANUP_APP:
                return writableDirectory(initialization.getLogDirectory())
                        ? available(key, "application.logs")
                        : unavailable(key, "LOG_DIRECTORY_NOT_WRITABLE", "应用日志目录未验证或当前不可写", "application.logs");
            case LOGS_CLEANUP_TOMCAT:
                if (!tomcatAvailable(initialization)) {
                    return tomcatDecision(key, initialization);
                }
                return writableDirectory(Paths.get(initialization.getPaths().getTomcatHome())
                        .resolve("logs").toString())
                        ? available(key, "middleware.tomcat", "middleware.tomcat.logs")
                        : unavailable(key, "TOMCAT_LOG_DIRECTORY_NOT_WRITABLE",
                                "Tomcat 日志目录不存在或当前不可写",
                                "middleware.tomcat", "middleware.tomcat.logs");
            case TOMCAT_CONTROL:
                return tomcatDecision(key, initialization);
            case REDIS_FLUSHDB:
                if (!initialization.isRedisEnabled()) {
                    return unavailable(key, "REDIS_NOT_CONFIGURED", "当前应用未配置 Redis", "redis");
                }
                try {
                    RedisBinding.requireRedisFlushTarget(initialization);
                    return available(key, "redis");
                } catch (IllegalArgumentException failure) {
                    return unavailable(key, "REDIS_NOT_VERIFIED", failure.getMessage(), "redis");
                }
            case DB_UPDATE:
            case DB_TERMINAL:
                return initialization.isDatabaseVerified()
                        ? available(key, "database")
                        : unavailable(key, "DATABASE_NOT_VERIFIED", "数据库连接尚未验证", "database");
            case DB_BACKUP_MODE:
            case DB_BACKUP_SCHEDULE:
            case DB_BACKUP_TABLE:
            case DB_RESTORE_TABLE:
                return databaseBackupDecision(key, initialization);
            case PACKAGE_FRONTEND:
                if (!com.hrtoolkit.console.features.packages.PackageHistory.isFrontendTarget(paths.getFrontendDirectory()))
                    return unavailable(key, "FRONTEND_PATH_NOT_VERIFIED", "前端部署目录末级必须为 webapp，请核对节点绑定", "paths.frontend", "paths.work");
                return paths.isWorkDirectoriesVerified() && writableDirectory(paths.getFrontendDirectory())
                        ? available(key, "paths.frontend", "paths.work")
                        : unavailable(key, "FRONTEND_PATH_NOT_VERIFIED", "前端部署目录尚未验证",
                                "paths.frontend", "paths.work");
            case PACKAGE_WAR:
                return tomcatDecision(key, initialization);
            case PACKAGE_INTERFACE:
                ToolkitConfig.InterfacePackage interfacePackage = initialization.getInterfacePackage();
                if (!initialization.isInterfaceEnabled()) {
                    return unavailable(key, "INTERFACE_PACKAGE_DISABLED", "当前项目未启用接口包",
                            "interface", "paths.work");
                }
                if (!interfacePackage.isVerified() || blank(interfacePackage.getJarPath())
                        || blank(interfacePackage.getConfigPath()) || blank(interfacePackage.getStartCommand())) {
                    return unavailable(key, "INTERFACE_PACKAGE_NOT_VERIFIED", "接口包运行配置尚未验证",
                            "interface", "paths.work");
                }
                return writableParent(interfacePackage.getJarPath()) && readableFile(interfacePackage.getConfigPath())
                        ? available(key, "interface", "paths.work")
                        : unavailable(key, "INTERFACE_PACKAGE_PATH_UNAVAILABLE", "接口包或配置文件路径当前不可用",
                                "interface", "paths.work");
            case PACKAGE_INJECT:
                return paths.isWorkDirectoriesVerified() && writableDirectory(paths.getInjectionDirectory())
                        && readableFile(initialization.getApplicationConfigPath())
                        ? available(key, "paths.injection", "paths.work")
                        : unavailable(key, "INJECTION_PATH_NOT_VERIFIED", "WAR 注入目录或应用配置文件当前不可用",
                                "paths.injection", "paths.work", "application.config");
            case FILE_BROWSE:
                return readableDirectory(configPath.getParent() == null ? null : configPath.getParent().toString())
                        ? available(key, "runtime.user")
                        : unavailable(key, "RUNTIME_DIRECTORY_NOT_READABLE", "工作台运行目录当前不可读", "runtime.user");
            case FILE_WRITE:
                return paths.isWorkDirectoriesVerified() && writableDirectory(paths.getUploadDirectory())
                        ? available(key, "paths.upload", "runtime.user")
                        : unavailable(key, "UPLOAD_PATH_NOT_VERIFIED", "文件上传目录尚未验证", "paths.upload");
            case SHELL_OPEN:
                return terminalDecision(key);
            case SETTINGS_WRITE:
                return writableTarget(configPath)
                        ? available(key, "toolkit.config")
                        : unavailable(key, "TOOLKIT_CONFIG_NOT_WRITABLE", "工作台配置文件当前不可写", "toolkit.config");
            default:
                throw new IllegalArgumentException("未知能力: " + key);
        }
    }

    private CapabilityDecision driftDecision(CapabilityKey key) {
        if (drift == null) return null;
        String component = null;
        switch (key) {
            case DB_UPDATE:
            case DB_TERMINAL:
            case DB_BACKUP_MODE:
            case DB_BACKUP_SCHEDULE:
            case DB_BACKUP_TABLE:
            case DB_RESTORE_TABLE:
                component = "DATABASE"; break;
            case REDIS_FLUSHDB:
                component = "REDIS"; break;
            case LOGS_READ:
            case LOGS_CLEANUP_APP:
                component = "LOGS"; break;
            default:
                break;
        }
        return component != null && drift.isAffected(component)
                ? unavailable(key, "CONFIG_DRIFT_DETECTED", componentLabel(component) + "配置已变化，请在设置中重新验证",
                "application.config", component.toLowerCase(java.util.Locale.ROOT))
                : null;
    }

    private static String moduleFor(CapabilityKey key) {
        switch (key) {
            case DB_UPDATE: case DB_TERMINAL: return "DATABASE";
            case REDIS_FLUSHDB: return "REDIS";
            case LOGS_READ: case LOGS_CLEANUP_APP: return "LOGS";
            case LOGS_CLEANUP_TOMCAT: case TOMCAT_CONTROL: return "MIDDLEWARE";
            case PACKAGE_FRONTEND: return "FRONTEND";
            case PACKAGE_WAR: return "WAR";
            case PACKAGE_INTERFACE: return "INTERFACE";
            case PACKAGE_INJECT: return "INJECTION";
            case FILE_BROWSE: case FILE_WRITE: return "FILES";
            case SHELL_OPEN: return "TERMINAL";
            case DB_BACKUP_MODE: case DB_BACKUP_TABLE: case DB_BACKUP_SCHEDULE: case DB_RESTORE_TABLE: return "BACKUP";
            default: return null;
        }
    }

    private static List<String> requiredModules(CapabilityKey key) {
        switch (key) {
            case LOGS_CLEANUP_TOMCAT: return Arrays.asList("MIDDLEWARE", "LOGS");
            case PACKAGE_FRONTEND: return Arrays.asList("WORKSPACE", "FRONTEND");
            case PACKAGE_WAR: return Arrays.asList("MIDDLEWARE", "WAR");
            case PACKAGE_INTERFACE: return Arrays.asList("WORKSPACE", "INTERFACE");
            case PACKAGE_INJECT: return Arrays.asList("WORKSPACE", "INJECTION");
            case FILE_WRITE: return Arrays.asList("WORKSPACE", "FILES");
            case DB_BACKUP_MODE:
            case DB_BACKUP_SCHEDULE:
            case DB_BACKUP_TABLE:
            case DB_RESTORE_TABLE: return Arrays.asList("DATABASE", "BACKUP");
            default:
                String module = moduleFor(key);
                return module == null ? Collections.<String>emptyList() : Collections.singletonList(module);
        }
    }

    private static String componentLabel(String component) {
        if ("DATABASE".equals(component)) return "数据库";
        if ("REDIS".equals(component)) return "Redis";
        return "应用日志";
    }

    private CapabilityDecision terminalDecision(CapabilityKey key) {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT);
        boolean operatingSystem = os.contains("linux") || os.contains("windows");
        boolean architecture = arch.contains("amd64") || arch.contains("x86_64") || arch.contains("aarch64")
                || arch.contains("arm64") || os.contains("windows");
        Path runtime = configPath.toAbsolutePath().normalize().getParent();
        if (operatingSystem && architecture && runtime != null && Files.isWritable(runtime)) {
            return available(key, "shell.runtime", "runtime.user");
        }
        return unavailable(key, "SHELL_RUNTIME_UNSUPPORTED", "当前系统或工作台运行目录不支持命令行终端",
                "shell.runtime", "runtime.user");
    }

    private CapabilityDecision databaseBackupDecision(CapabilityKey key, ToolkitConfig.Initialization initialization) {
        String type = (initialization.getDatabaseType() == null ? "" : initialization.getDatabaseType()) + " "
                + (initialization.getDatabase().getType() == null ? "" : initialization.getDatabase().getType());
        if (type.toLowerCase(java.util.Locale.ROOT).contains("mysql")) {
            return unavailable(key, "DATABASE_BACKUP_DM_ONLY", "数据库备份首版仅支持达梦数据库", "database");
        }
        ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup();
        if (!backup.isVerified() || blank(backup.getPrivateKeyPath())) {
            return unavailable(key, "DATABASE_SSH_NOT_VERIFIED", "未验证数据库服务器 SSH 与备份目录",
                    "database", "database.ssh", "database.backup");
        }
        if (!initialization.isDatabaseVerified()) {
            return unavailable(key, "DATABASE_NOT_VERIFIED", "数据库连接尚未验证", "database");
        }
        try {
            Path keyPath = Paths.get(backup.getPrivateKeyPath()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(keyPath) || !Files.isReadable(keyPath) || !writableDirectory(backup.getLocalDirectory())) {
                return unavailable(key, "DATABASE_BACKUP_PATH_UNAVAILABLE", "备份专用密钥或本地保存目录当前不可用",
                        "database", "database.ssh", "database.backup");
            }
        } catch (RuntimeException exception) {
            return unavailable(key, "DATABASE_BACKUP_PATH_UNAVAILABLE", "备份专用密钥或本地保存目录当前不可用",
                    "database", "database.ssh", "database.backup");
        }
        return available(key, "database", "database.ssh", "database.backup");
    }

    public void requireAvailable(CapabilityKey key) {
        CapabilityDecision decision = decision(key);
        if (!decision.isAvailable()) {
            throw new CapabilityUnavailableException(decision);
        }
    }

    private CapabilityDecision tomcatDecision(CapabilityKey key, ToolkitConfig.Initialization initialization) {
        if (!"TOMCAT".equalsIgnoreCase(initialization.getMiddlewareType())) {
            return unavailable(key, "MIDDLEWARE_NOT_TOMCAT", "此功能仅 Tomcat 环境可用", "middleware.tomcat");
        }
        if (!tomcatAvailable(initialization)) {
            return unavailable(key, "TOMCAT_NOT_VERIFIED", "Tomcat 安装目录尚未验证", "middleware.tomcat");
        }
        if (!tomcatRuntimeControllable(initialization.getPaths().getTomcatHome())) {
            return unavailable(key, "TOMCAT_RUNTIME_PERMISSION_DENIED",
                    "当前用户无法完整读写 Tomcat 运行目录或执行启停脚本",
                    "middleware.tomcat", "runtime.user");
        }
        return available(key, "middleware.tomcat", "runtime.user");
    }

    private boolean tomcatAvailable(ToolkitConfig.Initialization initialization) {
        return "TOMCAT".equalsIgnoreCase(initialization.getMiddlewareType())
                && initialization.getPaths().isTomcatVerified()
                && readableDirectory(initialization.getPaths().getTomcatHome());
    }

    public static boolean tomcatRuntimeControllable(String value) {
        if (blank(value)) return false;
        try {
            Path home = Paths.get(value).toAbsolutePath().normalize();
            Path bin = home.resolve("bin");
            if (!Files.isExecutable(bin.resolve("startup.sh")) || !Files.isExecutable(bin.resolve("shutdown.sh"))) {
                return false;
            }
            if (!writableTree(home.resolve("logs")) || !writableTree(home.resolve("work"))
                    || !writableTree(home.resolve("temp")) || !writableDirectory(home.resolve("webapps").toString())) {
                return false;
            }
            Path application = home.resolve("webapps").resolve("longshine");
            Path archive = home.resolve("webapps").resolve("longshine.war");
            return (Files.isRegularFile(archive) && Files.isReadable(archive))
                    || (Files.isDirectory(application) && readableTree(application));
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean writableTree(Path root) {
        if (!Files.isDirectory(root) || !Files.isReadable(root) || !Files.isWritable(root)) return false;
        try (Stream<Path> entries = Files.walk(root)) {
            return entries.allMatch(path -> Files.isReadable(path) && Files.isWritable(path));
        } catch (Exception exception) {
            return false;
        }
    }

    private static boolean readableTree(Path root) {
        try (Stream<Path> entries = Files.walk(root)) {
            return entries.allMatch(Files::isReadable);
        } catch (Exception exception) {
            return false;
        }
    }

    private CapabilityDecision available(CapabilityKey key, String... dependencies) {
        return CapabilityDecision.available(key, config.getInitialization().getVerifiedAt(), Arrays.asList(dependencies));
    }

    private CapabilityDecision unavailable(CapabilityKey key, String code, String reason, String... dependencies) {
        return CapabilityDecision.unavailable(key, code, reason, config.getInitialization().getVerifiedAt(),
                Arrays.asList(dependencies));
    }

    private static boolean readableDirectory(String value) {
        if (blank(value)) {
            return false;
        }
        try {
            Path path = Paths.get(value).toAbsolutePath().normalize();
            return Files.isDirectory(path) && Files.isReadable(path);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean writableDirectory(String value) {
        if (blank(value)) {
            return false;
        }
        try {
            Path path = Paths.get(value).toAbsolutePath().normalize();
            return Files.isDirectory(path) && Files.isWritable(path);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean writableTarget(Path path) {
        if (Files.exists(path)) {
            return Files.isRegularFile(path) && Files.isWritable(path);
        }
        Path parent = path.getParent();
        return parent != null && Files.isDirectory(parent) && Files.isWritable(parent);
    }

    private static boolean readableFile(String value) {
        if (blank(value)) return false;
        try {
            Path path = Paths.get(value).toAbsolutePath().normalize();
            return Files.isRegularFile(path) && Files.isReadable(path);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean writableParent(String value) {
        if (blank(value)) return false;
        try {
            Path path = Paths.get(value).toAbsolutePath().normalize();
            if (Files.exists(path)) return Files.isRegularFile(path) && Files.isWritable(path);
            Path parent = path.getParent();
            return parent != null && Files.isDirectory(parent) && Files.isWritable(parent);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean blank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
