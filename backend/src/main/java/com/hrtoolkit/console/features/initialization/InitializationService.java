package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class InitializationService {
    private final ToolkitConfig config;
    private final YamlConfigStore store;
    private final Path workDirectory;
    private final ApplicationConfigDetector detector;
    private final InitializationDependencyVerifier dependencyVerifier;
    private final SecretHasher secretHasher;

    public InitializationService(ToolkitConfig config, YamlConfigStore store, Path workDirectory,
                                 ApplicationConfigDetector detector) {
        this(config, store, workDirectory, detector,
                new RuntimeInitializationDependencyVerifier(workDirectory), new SecretHasher());
    }

    public InitializationService(ToolkitConfig config, YamlConfigStore store, Path workDirectory,
                                 ApplicationConfigDetector detector,
                                 InitializationDependencyVerifier dependencyVerifier,
                                 SecretHasher secretHasher) {
        this.config = config;
        this.store = store;
        this.workDirectory = workDirectory.toAbsolutePath().normalize();
        this.detector = detector;
        this.dependencyVerifier = dependencyVerifier;
        this.secretHasher = secretHasher;
    }

    public synchronized InitializationView view() {
        return toView();
    }

    public synchronized InitializationView saveProject(InitializationProject project) throws IOException {
        validateProject(project);
        ToolkitConfig.Initialization draft = config.getInitialization();
        draft.setApplicationName(project.getApplicationName().trim());
        draft.setMiddlewareType(normalize(project.getMiddlewareType()));
        draft.setDatabaseType(normalize(project.getDatabaseType()));
        draft.setRedisEnabled(project.isRedisEnabled());
        draft.setInterfaceEnabled(project.isInterfaceEnabled());
        clearVerification();
        config.setInitializationState("DRAFT");
        store.save(config);
        return toView();
    }

    public synchronized ApplicationConfigDetection detectApplication(Path path) throws IOException {
        ensureProjectSaved();
        ApplicationConfigDetection detection = detector.detect(path);
        String expectedType = config.getInitialization().getDatabaseType();
        List<ApplicationConfigDetection.DatabaseCandidate> matching =
                new ArrayList<ApplicationConfigDetection.DatabaseCandidate>();
        for (ApplicationConfigDetection.DatabaseCandidate candidate : detection.getDatabases()) {
            if (expectedType.equalsIgnoreCase(candidate.getType())) {
                matching.add(candidate);
            }
        }
        if (matching.isEmpty()) {
            String label = "MYSQL".equals(expectedType) ? "MySQL" : "达梦";
            throw new IllegalArgumentException("配置中未识别到" + label + "数据库连接");
        }
        if (config.getInitialization().isRedisEnabled() && detection.getRedis() == null) {
            throw new IllegalArgumentException("配置中未识别到 Redis 连接");
        }
        ToolkitConfig.Initialization draft = config.getInitialization();
        draft.setApplicationConfigPath(path.toAbsolutePath().normalize().toString());
        draft.setApplicationConfigFingerprint(detection.getConfigFingerprint());
        draft.setLogDirectory(detection.getLogDirectory());
        draft.setLogSourcePath(detection.getLogSourcePath());
        if (matching.size() == 1) {
            saveDatabase(matching.get(0));
        } else {
            draft.setDatabase(new ToolkitConfig.Database());
        }
        if (detection.getRedis() != null) {
            saveRedis(detection.getRedis());
        } else {
            draft.setRedis(new ToolkitConfig.Redis());
        }
        clearVerification();
        config.setInitializationState("DRAFT");
        store.save(config);
        return detection;
    }

    public synchronized InitializationView selectDatabase(String candidateId) throws IOException {
        ToolkitConfig.Initialization draft = config.getInitialization();
        if (draft.getApplicationConfigPath() == null) {
            throw new IllegalArgumentException("请先检测 application.yml");
        }
        ApplicationConfigDetection detection = detector.detect(Paths.get(draft.getApplicationConfigPath()));
        for (ApplicationConfigDetection.DatabaseCandidate candidate : detection.getDatabases()) {
            if (candidate.getId().equals(candidateId)
                    && draft.getDatabaseType().equalsIgnoreCase(candidate.getType())) {
                saveDatabase(candidate);
                clearVerification();
                store.save(config);
                return toView();
            }
        }
        throw new IllegalArgumentException("所选数据库配置不存在");
    }

    public synchronized InitializationView saveAndValidatePaths(InitializationPaths paths) throws IOException {
        ensureApplicationDetected();
        if (paths == null) {
            throw new IllegalArgumentException("目录配置不能为空");
        }
        String applicationLogDirectory = notBlank(paths.getApplicationLogDirectory())
                ? paths.getApplicationLogDirectory() : config.getInitialization().getLogDirectory();
        verifyReadableDirectory(applicationLogDirectory, "应用日志目录");
        verifyWritable(paths.getUploadDirectory(), "文件上传目录");
        verifyWritable(paths.getBackupDirectory(), "数据库备份目录");
        verifyWritable(paths.getPackageDirectory(), "升级包目录");
        verifyWritable(paths.getInjectionDirectory(), "WAR 注入目录");
        if (notBlank(paths.getFrontendDirectory())) {
            verifyWritable(paths.getFrontendDirectory(), "前端部署目录");
        }
        boolean tomcat = "TOMCAT".equals(config.getInitialization().getMiddlewareType());
        if (tomcat) {
            verifyTomcat(paths.getTomcatHome());
        }
        if (notBlank(paths.getNginxReferencePath())
                && !Files.exists(Paths.get(paths.getNginxReferencePath()).toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("Nginx 参考路径不存在");
        }
        ToolkitConfig.Paths target = config.getInitialization().getPaths();
        copyPaths(paths, target);
        config.getInitialization().setLogDirectory(
                Paths.get(applicationLogDirectory).toAbsolutePath().normalize().toString());
        target.setWorkDirectoriesVerified(true);
        target.setTomcatVerified(tomcat);
        clearVerification();
        store.save(config);
        return toView();
    }

    public synchronized InitializationView complete(InitializationCompletion completion) throws IOException {
        ensureApplicationDetected();
        validateCompletion(completion);
        ToolkitConfig.Initialization draft = config.getInitialization();
        ToolkitConfig.Paths paths = draft.getPaths();
        if (!paths.isWorkDirectoriesVerified()) {
            throw new IllegalArgumentException("请先完成工作目录校验");
        }
        if ("TOMCAT".equals(draft.getMiddlewareType()) && !paths.isTomcatVerified()) {
            throw new IllegalArgumentException("请先完成 Tomcat 目录校验");
        }

        ApplicationConfigDetection current = detector.detect(Paths.get(draft.getApplicationConfigPath()));
        if (!draft.getApplicationConfigFingerprint().equals(current.getConfigFingerprint())) {
            throw new IllegalArgumentException("application.yml 在识别后发生变化，请重新识别");
        }
        Path logDirectory = Paths.get(draft.getLogDirectory()).toAbsolutePath().normalize();
        if (!Files.isDirectory(logDirectory) || !Files.isReadable(logDirectory)) {
            throw new IllegalArgumentException("应用日志目录不可读取，请重新识别");
        }

        dependencyVerifier.verifyDatabase(draft.getDatabase());
        if (draft.isRedisEnabled()) {
            dependencyVerifier.verifyRedis(draft.getRedis());
        }

        SecretHasher.HashedSecret password = secretHasher.hash(completion.getSecondaryPassword());
        SecretHasher.HashedSecret answer = secretHasher.hash(completion.getSecurityAnswer().trim());
        ToolkitConfig.Security security = draft.getSecurity();
        security.setSecondaryPasswordSalt(password.getSalt());
        security.setSecondaryPasswordHash(password.getHash());
        security.setIterations(password.getIterations());
        security.setSecurityQuestion(completion.getSecurityQuestion().trim());
        security.setSecurityAnswerSalt(answer.getSalt());
        security.setSecurityAnswerHash(answer.getHash());
        draft.setDatabaseVerified(true);
        draft.setRedisVerified(true);
        draft.setVerifiedAt(Instant.now().toString());
        config.setInitializationState("READY");
        store.save(config);
        return toView();
    }

    public InitializationPaths defaultPaths() {
        return InitializationPaths.defaults(workDirectory);
    }

    private void saveDatabase(ApplicationConfigDetection.DatabaseCandidate candidate) {
        ToolkitConfig.Database database = new ToolkitConfig.Database();
        database.setId(candidate.getId());
        database.setType(candidate.getType());
        database.setHost(candidate.getHost());
        database.setPort(candidate.getPort());
        database.setDatabase(candidate.getDatabase());
        database.setUsername(candidate.getUsername());
        database.setPassword(candidate.password());
        database.setUrl(candidate.getUrl());
        database.setSourcePath(candidate.getSourcePath());
        config.getInitialization().setDatabase(database);
    }

    private void saveRedis(ApplicationConfigDetection.RedisCandidate candidate) {
        ToolkitConfig.Redis redis = new ToolkitConfig.Redis();
        redis.setHost(candidate.getHost());
        redis.setPort(candidate.getPort());
        redis.setDatabase(candidate.getDatabase());
        redis.setPassword(candidate.password());
        redis.setSourcePath(candidate.getSourcePath());
        config.getInitialization().setRedis(redis);
    }

    private void verifyWritable(String rawPath, String label) throws IOException {
        if (!notBlank(rawPath)) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        Path directory = Paths.get(rawPath).toAbsolutePath().normalize();
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory) || !Files.isReadable(directory) || !Files.isWritable(directory)) {
            throw new IllegalArgumentException(label + "不可读写");
        }
        Path marker = directory.resolve(".hr-toolkit-verify-" + UUID.randomUUID().toString() + ".tmp");
        try {
            byte[] value = "hr-toolkit".getBytes(StandardCharsets.UTF_8);
            Files.write(marker, value);
            if (!java.util.Arrays.equals(value, Files.readAllBytes(marker))) {
                throw new IllegalArgumentException(label + "读写校验失败");
            }
        } finally {
            Files.deleteIfExists(marker);
        }
    }

    private static void verifyReadableDirectory(String rawPath, String label) {
        if (!notBlank(rawPath)) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        Path directory = Paths.get(rawPath).toAbsolutePath().normalize();
        if (!Files.isDirectory(directory) || !Files.isReadable(directory)) {
            throw new IllegalArgumentException(label + "不存在或不可读取");
        }
    }

    private static void verifyTomcat(String rawPath) {
        if (!notBlank(rawPath)) {
            throw new IllegalArgumentException("Tomcat 安装目录不能为空");
        }
        Path home = Paths.get(rawPath).toAbsolutePath().normalize();
        Path startup = home.resolve("bin").resolve("startup.sh");
        Path shutdown = home.resolve("bin").resolve("shutdown.sh");
        if (!Files.isDirectory(home) || !Files.isRegularFile(startup) || !Files.isRegularFile(shutdown)
                || !Files.isReadable(startup) || !Files.isReadable(shutdown)) {
            throw new IllegalArgumentException("Tomcat 目录中未找到可读取的启动和停止脚本");
        }
    }

    private static void validateProject(InitializationProject project) {
        if (project == null || !notBlank(project.getApplicationName())) {
            throw new IllegalArgumentException("应用名称不能为空");
        }
        String middleware = normalize(project.getMiddlewareType());
        if (!("TOMCAT".equals(middleware) || "TONGWEB".equals(middleware)
                || "BES".equals(middleware) || "OTHER".equals(middleware))) {
            throw new IllegalArgumentException("中间件类型无效");
        }
        String database = normalize(project.getDatabaseType());
        if (!("DM".equals(database) || "MYSQL".equals(database))) {
            throw new IllegalArgumentException("数据库类型无效");
        }
    }

    private static void validateCompletion(InitializationCompletion completion) {
        if (completion == null || !notBlank(completion.getSecondaryPassword())) {
            throw new IllegalArgumentException("二级密码不能为空");
        }
        if (completion.getSecondaryPassword().length() < 8) {
            throw new IllegalArgumentException("二级密码至少需要 8 位");
        }
        if (!completion.getSecondaryPassword().equals(completion.getSecondaryPasswordConfirmation())) {
            throw new IllegalArgumentException("两次输入的二级密码不一致");
        }
        if (!notBlank(completion.getSecurityQuestion())) {
            throw new IllegalArgumentException("安全问题不能为空");
        }
        if (!notBlank(completion.getSecurityAnswer()) || completion.getSecurityAnswer().trim().length() < 2) {
            throw new IllegalArgumentException("安全问题答案至少需要 2 个字符");
        }
    }

    private void clearVerification() {
        ToolkitConfig.Initialization draft = config.getInitialization();
        draft.setDatabaseVerified(false);
        draft.setRedisVerified(false);
        draft.setVerifiedAt(null);
    }

    private void ensureProjectSaved() {
        if (!notBlank(config.getInitialization().getApplicationName())) {
            throw new IllegalArgumentException("请先保存项目配置");
        }
    }

    private void ensureApplicationDetected() {
        if (!notBlank(config.getInitialization().getApplicationConfigPath())
                || !notBlank(config.getInitialization().getDatabase().getId())) {
            throw new IllegalArgumentException("请先完成应用配置识别并选择数据库");
        }
    }

    private InitializationView toView() {
        ToolkitConfig.Initialization draft = config.getInitialization();
        InitializationProject project = new InitializationProject(
                draft.getApplicationName(), draft.getMiddlewareType(), draft.getDatabaseType(),
                draft.isRedisEnabled(), draft.isInterfaceEnabled());
        ToolkitConfig.Database database = draft.getDatabase();
        ToolkitConfig.Redis redis = draft.getRedis();
        InitializationView.ApplicationConfigView application = new InitializationView.ApplicationConfigView(
                draft.getApplicationConfigPath(), draft.getApplicationConfigFingerprint(), database.getId(),
                database.getType(), database.getHost(), database.getPort(), database.getDatabase(), database.getUsername(),
                redis.getHost(), redis.getPort(), redis.getDatabase(), notBlank(redis.getPassword()), draft.getLogDirectory());
        ToolkitConfig.Paths savedPaths = draft.getPaths();
        InitializationPaths paths = pathsFrom(savedPaths);
        paths.setApplicationLogDirectory(draft.getLogDirectory());
        if (!notBlank(paths.getUploadDirectory())) {
            InitializationPaths defaults = defaultPaths();
            defaults.setApplicationLogDirectory(draft.getLogDirectory());
            paths = defaults;
        }
        return new InitializationView(config.getInitializationState(), project, application,
                new InitializationView.PathsView(paths, savedPaths.isWorkDirectoriesVerified(), savedPaths.isTomcatVerified()));
    }

    private static InitializationPaths pathsFrom(ToolkitConfig.Paths source) {
        InitializationPaths paths = new InitializationPaths();
        paths.setTomcatHome(source.getTomcatHome());
        paths.setFrontendDirectory(source.getFrontendDirectory());
        paths.setUploadDirectory(source.getUploadDirectory());
        paths.setBackupDirectory(source.getBackupDirectory());
        paths.setPackageDirectory(source.getPackageDirectory());
        paths.setInjectionDirectory(source.getInjectionDirectory());
        paths.setNginxReferencePath(source.getNginxReferencePath());
        return paths;
    }

    private static void copyPaths(InitializationPaths source, ToolkitConfig.Paths target) {
        target.setTomcatHome(source.getTomcatHome());
        target.setFrontendDirectory(source.getFrontendDirectory());
        target.setUploadDirectory(source.getUploadDirectory());
        target.setBackupDirectory(source.getBackupDirectory());
        target.setPackageDirectory(source.getPackageDirectory());
        target.setInjectionDirectory(source.getInjectionDirectory());
        target.setNginxReferencePath(source.getNginxReferencePath());
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
