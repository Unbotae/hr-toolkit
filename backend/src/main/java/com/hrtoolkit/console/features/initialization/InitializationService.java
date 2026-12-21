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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Arrays;

public final class InitializationService {
    public interface BindingChangeCheck { void verify(ApplicationConfigDetection detected) throws IOException; }
    private BindingChangeCheck bindingChangeCheck = detection -> {};
    public void onRebind(BindingChangeCheck check) { this.bindingChangeCheck = check; }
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

    /** Binds the workbench to the one effective application.yml before any module is tested. */
    public synchronized InitializationBindingResult bindApplication(String applicationName, String middlewareType,
                                                            String databaseType, boolean interfaceEnabled,
                                                            Path path) throws IOException {
        InitializationProject project = new InitializationProject(applicationName, middlewareType,
                databaseType, true, interfaceEnabled);
        validateProject(project);
        validateBindingPath(middlewareType, path);
        ApplicationConfigDetection detection = detector.detect(path);
        List<ApplicationConfigDetection.DatabaseCandidate> candidates = matchingCandidates(detection, databaseType);
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("配置中未识别到所选数据库连接");
        }
        if ("READY".equals(config.getInitializationState())) bindingChangeCheck.verify(detection);
        saveProject(project);
        ToolkitConfig.Initialization draft = config.getInitialization();
        draft.setApplicationConfigPath(path.toAbsolutePath().normalize().toString());
        draft.setApplicationConfigFingerprint(detection.getConfigFingerprint());
        draft.setLogDirectory(detection.getLogDirectory());
        draft.setLogSourcePath(detection.getLogSourcePath());
        draft.setBindingVerified(false);
        if (candidates.size() == 1) saveDatabase(candidates.get(0));
        else draft.setDatabase(new ToolkitConfig.Database());
        if (detection.getRedis() != null) saveRedis(detection.getRedis());
        else draft.setRedis(new ToolkitConfig.Redis());
        resetModules();
        markInitialDraft();
        store.save(config);
        if (candidates.size() == 1) draft.setBindingVerified(true);
        store.save(config);
        return new InitializationBindingResult(toView(), detection);
    }

    public synchronized InitializationView skipModule(String rawKey) throws IOException {
        InitializationModuleKey key = moduleKey(rawKey);
        if (!config.getInitialization().isBindingVerified()) throw new IllegalArgumentException("请先绑定 application.yml");
        setModule(key, "SKIPPED", "已跳过此模块", "该模块不会启用相关功能");
        store.save(config);
        return toView();
    }

    public synchronized InitializationView verifyModule(String rawKey, InitializationModuleRequest request) throws IOException {
        return verifyModule(rawKey, request, null);
    }

    public synchronized InitializationView verifyModule(String rawKey, InitializationModuleRequest request,
                                                         Runnable backupVerification) throws IOException {
        InitializationModuleKey key = moduleKey(rawKey);
        ToolkitConfig.Initialization draft = config.getInitialization();
        if (!draft.isBindingVerified()) throw new IllegalArgumentException("请先绑定 application.yml");
        if ("READY".equals(config.getInitializationState()) && moduleInputChanged(key, request)) {
            draft.setRevalidationPending(true);
        }
        try {
            switch (key) {
                case WORKSPACE:
                    validateWorkspace(request == null ? null : request.getPaths());
                    passModule(key, "工作目录已通过读写校验");
                    break;
                case DATABASE:
                    dependencyVerifier.verifyDatabase(draft.getDatabase());
                    draft.setDatabaseVerified(true);
                    passModule(key, "数据库连接已验证");
                    break;
                case REDIS:
                    dependencyVerifier.verifyRedis(RedisBinding.requireRedisTarget(draft));
                    draft.setRedisVerified(true);
                    passModule(key, "Redis 连接已验证");
                    break;
                case LOGS:
                    String logDirectory = request != null && request.getPaths() != null
                            && request.getPaths().getApplicationLogDirectory() != null
                            ? request.getPaths().getApplicationLogDirectory() : draft.getLogDirectory();
                    if (notBlank(logDirectory) && !Paths.get(logDirectory).isAbsolute()) {
                        throw new IllegalArgumentException("应用日志目录必须使用绝对路径");
                    }
                    String logEvidence = verifyApplicationLogs(logDirectory);
                    draft.setLogDirectory(Paths.get(logDirectory).normalize().toString());
                    updateVerifiedLogSource(draft);
                    passModule(key, logEvidence);
                    break;
                case MIDDLEWARE:
                    verifyMiddleware(request);
                    passModule(key, "中间件配置已验证");
                    break;
                case FRONTEND:
                    verifyOptionalWritable(request == null ? null : request.getPaths(), "前端部署目录");
                    passModule(key, "前端部署目录已验证");
                    break;
                case WAR:
                    if (!"TOMCAT".equalsIgnoreCase(draft.getMiddlewareType())) {
                        skipModuleInternal(key, "当前中间件不提供工作台自动升级");
                    } else {
                        verifyTomcat(draft.getPaths().getTomcatHome());
                        passModule(key, "Tomcat WAR 部署目录已验证");
                    }
                    break;
                case INTERFACE:
                    if (request != null && request.getInterfacePackage() != null) {
                        draft.setInterfaceEnabled(request.getInterfacePackage().isEnabled());
                        if (request.getInterfacePackage().isEnabled()) verifyInterface(request.getInterfacePackage());
                        else skipModuleInternal(key, "项目未启用接口包");
                    } else if (!draft.isInterfaceEnabled()) skipModuleInternal(key, "项目未启用接口包");
                    else verifyInterface(draft.getInterfacePackage());
                    break;
                case INJECTION:
                    verifyInjection(request == null ? null : request.getPaths());
                    passModule(key, "WAR 注入目录和配置文件已验证");
                    break;
                case FILES:
                    String uploadDirectory = request != null && request.getPaths() != null
                            && request.getPaths().getUploadDirectory() != null
                            ? request.getPaths().getUploadDirectory() : draft.getPaths().getUploadDirectory();
                    verifyWritable(uploadDirectory, "文件传输目录");
                    draft.getPaths().setUploadDirectory(Paths.get(uploadDirectory).toAbsolutePath().normalize().toString());
                    passModule(key, "文件传输目录已验证");
                    break;
                case TERMINAL:
                    verifyTerminal();
                    passModule(key, "命令行终端运行环境已验证");
                    break;
                case BACKUP:
                    if (!"DM".equalsIgnoreCase(draft.getDatabaseType()))
                        throw new IllegalArgumentException("当前数据库类型不支持达梦备份");
                    if (!draft.isDatabaseVerified()) throw new IllegalArgumentException("请先通过数据库连接验证");
                    if (backupVerification == null) throw new IllegalArgumentException("请填写数据库服务器 SSH 和备份目录");
                    backupVerification.run();
                    passModule(key, "数据库服务器 SSH、原生导出工具及备份目录已验证");
                    break;
                default:
                    throw new IllegalArgumentException("未知初始化模块");
            }
        } catch (IOException | RuntimeException exception) {
            if (exception instanceof InitializationConnectionDiagnostics.Failure) {
                InitializationConnectionDiagnostics.Failure diagnostic = (InitializationConnectionDiagnostics.Failure) exception;
                setModule(key, "FAILED", diagnostic.getMessage(), diagnostic.getTechnicalDetail());
            } else failModule(key, safeMessage(exception));
        }
        store.save(config);
        return toView();
    }

    public synchronized InitializationView completeModules(InitializationCompletion completion,
                                                            boolean acceptUnavailable) throws IOException {
        if ("READY".equals(config.getInitializationState())) throw new IllegalArgumentException("初始化已完成，请通过设置确认验证结果");
        ToolkitConfig.Initialization draft = config.getInitialization();
        if (!draft.isBindingVerified()) throw new IllegalArgumentException("请先绑定 application.yml");
        for (InitializationModuleKey key : InitializationModuleKey.values()) {
            ToolkitConfig.ModuleState state = draft.getModules().get(key.name());
            if (state == null || "UNVERIFIED".equals(state.getStatus())) {
                throw new IllegalArgumentException("请先验证或跳过“" + moduleLabel(key) + "”");
            }
        }
        if (!acceptUnavailable && draft.getModules().values().stream()
                .anyMatch(state -> "FAILED".equals(state.getStatus()) || "SKIPPED".equals(state.getStatus()))) {
            throw new IllegalArgumentException("仍有未启用模块，请确认后继续");
        }
        validateCompletion(completion);
        verifyBindingUnchanged();
        saveSecurity(completion);
        draft.setRevalidationPending(false);
        config.setInitializationState("READY");
        draft.setVerifiedAt(Instant.now().toString());
        store.save(config);
        return toView();
    }

    public synchronized InitializationView completeModulesIfConfigured(InitializationCompletion completion) throws IOException {
        return config.getInitialization().getModules().isEmpty()
                ? complete(completion) : completeModules(completion, completion != null && completion.isAcceptUnavailable());
    }

    /**
     * Settings revalidation changes module availability without recreating the
     * secondary password. The initial wizard is the only place that creates it.
     */
    public synchronized InitializationView confirmModules(boolean acceptUnavailable) throws IOException {
        ToolkitConfig.Initialization draft = config.getInitialization();
        if (!draft.isBindingVerified()) throw new IllegalArgumentException("请先绑定 application.yml");
        for (InitializationModuleKey key : InitializationModuleKey.values()) {
            ToolkitConfig.ModuleState state = draft.getModules().get(key.name());
            if (state == null || "UNVERIFIED".equals(state.getStatus())) {
                throw new IllegalArgumentException("请先验证或跳过“" + moduleLabel(key) + "”");
            }
        }
        if (!acceptUnavailable && draft.getModules().values().stream()
                .anyMatch(state -> "FAILED".equals(state.getStatus()) || "SKIPPED".equals(state.getStatus()))) {
            throw new IllegalArgumentException("仍有未启用模块，请确认后继续");
        }
        verifyBindingUnchanged();
        boolean pending = draft.isRevalidationPending();
        String verifiedAt = draft.getVerifiedAt();
        String state = config.getInitializationState();
        draft.setRevalidationPending(false);
        draft.setVerifiedAt(Instant.now().toString());
        config.setInitializationState("READY");
        try { store.save(config); }
        catch (IOException exception) {
            draft.setRevalidationPending(pending);
            draft.setVerifiedAt(verifiedAt);
            config.setInitializationState(state);
            throw exception;
        }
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
        markInitialDraft();
        store.save(config);
        return toView();
    }

    private static void validateBindingPath(String type, Path path) {
        if ("TOMCAT".equalsIgnoreCase(type) && path != null) {
            com.hrtoolkit.console.features.middleware.TomcatConfigPath.check(path.toAbsolutePath().normalize().toString());
        }
    }

    public synchronized ApplicationConfigDetection detectApplication(Path path) throws IOException {
        ensureProjectSaved();
        validateBindingPath(config.getInitialization().getMiddlewareType(), path);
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
        markInitialDraft();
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
                if (!draft.getModules().isEmpty()) draft.setBindingVerified(true);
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
        if (paths.getTomcatStartupTimeoutSeconds() != null && (paths.getTomcatStartupTimeoutSeconds() < 60
                || paths.getTomcatStartupTimeoutSeconds() > 3600)) {
            throw new IllegalArgumentException("应用启动等待时间应为 60 至 3600 秒");
        }
        String applicationLogDirectory = notBlank(paths.getApplicationLogDirectory())
                ? paths.getApplicationLogDirectory() : config.getInitialization().getLogDirectory();
        verifyApplicationLogs(applicationLogDirectory);
        verifyWritable(paths.getUploadDirectory(), "文件上传目录");
        verifyWritable(paths.getBackupDirectory(), "数据库备份目录");
        verifyWritable(paths.getPackageDirectory(), "升级包目录");
        verifyWritable(paths.getInjectionDirectory(), "WAR 注入目录");
        if (notBlank(paths.getFrontendDirectory())) {
            verifyFrontendName(paths.getFrontendDirectory());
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
        updateVerifiedLogSource(config.getInitialization());
        target.setWorkDirectoriesVerified(true);
        target.setTomcatVerified(tomcat);
        clearVerification();
        store.save(config);
        return toView();
    }

    public synchronized InitializationView complete(InitializationCompletion completion) throws IOException {
        if ("READY".equals(config.getInitializationState())) throw new IllegalArgumentException("初始化已完成，请通过设置确认验证结果");
        if (!config.getInitialization().getModules().isEmpty()) {
            return completeModules(completion, true);
        }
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
        ApplicationLogDirectoryVerifier.verify(logDirectory.toString(), current.getLogName());

        dependencyVerifier.verifyDatabase(draft.getDatabase());
        if (draft.isRedisEnabled()) {
            dependencyVerifier.verifyRedis(RedisBinding.requireRedisTarget(draft));
        }

        saveSecurity(completion);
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

    private void saveSecurity(InitializationCompletion completion) {
        SecretHasher.HashedSecret password = secretHasher.hash(completion.getSecondaryPassword());
        SecretHasher.HashedSecret answer = secretHasher.hash(completion.getSecurityAnswer().trim());
        ToolkitConfig.Security security = config.getInitialization().getSecurity();
        security.setSecondaryPasswordSalt(password.getSalt());
        security.setSecondaryPasswordHash(password.getHash());
        security.setIterations(password.getIterations());
        security.setSecurityQuestion(completion.getSecurityQuestion().trim());
        security.setSecurityAnswerSalt(answer.getSalt());
        security.setSecurityAnswerHash(answer.getHash());
    }

    private void validateWorkspace(InitializationPaths paths) throws IOException {
        if (paths != null) copyWorkPaths(paths, config.getInitialization().getPaths());
        InitializationPaths values = pathsFrom(config.getInitialization().getPaths());
        InitializationPaths defaults = defaultPaths();
        if (!notBlank(values.getUploadDirectory())) values.setUploadDirectory(defaults.getUploadDirectory());
        if (!notBlank(values.getBackupDirectory())) values.setBackupDirectory(defaults.getBackupDirectory());
        if (!notBlank(values.getPackageDirectory())) values.setPackageDirectory(defaults.getPackageDirectory());
        if (!notBlank(values.getInjectionDirectory())) values.setInjectionDirectory(defaults.getInjectionDirectory());
        verifyWritable(values.getUploadDirectory(), "文件上传目录");
        verifyWritable(values.getBackupDirectory(), "数据库备份目录");
        verifyWritable(values.getPackageDirectory(), "升级包目录");
        verifyWritable(values.getInjectionDirectory(), "WAR 注入目录");
        copyWorkPaths(values, config.getInitialization().getPaths());
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
    }

    private static void verifyFrontendName(String value) {
        if (!com.hrtoolkit.console.features.packages.PackageHistory.isFrontendTarget(value))
            throw new IllegalArgumentException("前端部署目录末级必须为 webapp，请核对节点绑定");
    }

    private void verifyOptionalWritable(InitializationPaths paths, String label) throws IOException {
        String value = paths == null ? config.getInitialization().getPaths().getFrontendDirectory() : paths.getFrontendDirectory();
        if (!notBlank(value)) throw new IllegalArgumentException(label + "未填写");
        verifyFrontendName(value);
        verifyWritable(value, label);
        config.getInitialization().getPaths().setFrontendDirectory(value);
    }

    private void verifyMiddleware(InitializationModuleRequest request) {
        String type = request != null && notBlank(request.getMiddlewareType())
                ? request.getMiddlewareType() : config.getInitialization().getMiddlewareType();
        config.getInitialization().setMiddlewareType(normalize(type));
        if ("TOMCAT".equalsIgnoreCase(type)) {
            String home = request != null && request.getPaths() != null ? request.getPaths().getTomcatHome()
                    : config.getInitialization().getPaths().getTomcatHome();
            Integer requestedTimeout = request != null && request.getPaths() != null
                    ? request.getPaths().getTomcatStartupTimeoutSeconds() : null;
            int timeout = requestedTimeout == null ? config.getInitialization().getPaths().getTomcatStartupTimeoutSeconds()
                    : requestedTimeout;
            if (timeout < 60 || timeout > 3600) throw new IllegalArgumentException("应用启动等待时间应为 60 至 3600 秒");
            verifyTomcat(home);
            config.getInitialization().getPaths().setTomcatHome(home);
            config.getInitialization().getPaths().setTomcatStartupTimeoutSeconds(timeout);
            config.getInitialization().getPaths().setTomcatVerified(true);
        }
    }

    private void updateVerifiedLogSource(ToolkitConfig.Initialization draft) {
        String source = null;
        if (!notBlank(draft.getApplicationConfigPath())) return;
        try {
            ApplicationConfigDetection detection = detector.detect(Paths.get(draft.getApplicationConfigPath()));
            if (notBlank(detection.getLogDirectory()) && Paths.get(detection.getLogDirectory()).toAbsolutePath().normalize()
                    .equals(Paths.get(draft.getLogDirectory()).toAbsolutePath().normalize())) {
                source = detection.getLogSourcePath();
            }
        } catch (RuntimeException ignored) {
            // A verified manual log directory remains usable when the application YAML is unavailable.
        }
        draft.setLogSourcePath(source);
    }

    private void verifyInterface(ToolkitConfig.InterfacePackage value) {
        if (value == null || !notBlank(value.getJarPath()) || !notBlank(value.getConfigPath())
                || !notBlank(value.getStartCommand())) throw new IllegalArgumentException("接口包路径、配置文件和启动语句不能为空");
        if (!Files.isRegularFile(Paths.get(value.getJarPath())) || !Files.isReadable(Paths.get(value.getJarPath())))
            throw new IllegalArgumentException("接口包不可读取");
        if (!Files.isRegularFile(Paths.get(value.getConfigPath())) || !Files.isReadable(Paths.get(value.getConfigPath())))
            throw new IllegalArgumentException("接口配置文件不可读取");
        if (value.getPort() == null || value.getPort() < 1 || value.getPort() > 65535)
            throw new IllegalArgumentException("请填写有效的接口监听端口");
        config.getInitialization().setInterfacePackage(verifiedInterface(value));
        passModule(InitializationModuleKey.INTERFACE, "接口包配置已验证");
    }

    public synchronized ToolkitConfig.InterfacePackage saveNodeInterfaceSettings(InitializationModuleRequest.InterfaceInput input) throws IOException {
        ToolkitConfig.Initialization initialization = config.getInitialization();
        if (!"READY".equals(config.getInitializationState()) || !initialization.isBindingVerified()) {
            throw new IllegalArgumentException("请先完成项目绑定");
        }
        ToolkitConfig.InterfacePackage previous = initialization.getInterfacePackage();
        boolean previousEnabled = initialization.isInterfaceEnabled();
        ToolkitConfig.ModuleState previousModule = initialization.getModules().get("INTERFACE");
        ToolkitConfig.InterfacePackage next = verifiedInterface(input);
        if (input.isEnabled()) {
            Path jar = input.getJarPath() == null ? null : Paths.get(input.getJarPath());
            Path application = input.getConfigPath() == null ? null : Paths.get(input.getConfigPath());
            if (jar == null || !jar.isAbsolute() || jar.getParent() == null || !Files.isDirectory(jar.getParent())
                    || !Files.isWritable(jar.getParent())) {
                throw new IllegalArgumentException("接口包所在目录不存在或当前不可写");
            }
            if (application == null || !application.isAbsolute() || !Files.isRegularFile(application)
                    || !Files.isReadable(application)) throw new IllegalArgumentException("接口配置文件不可读取");
            if (input.getPort() == null || input.getPort() < 1 || input.getPort() > 65535)
                throw new IllegalArgumentException("请填写有效的接口监听端口");
            if (input.getStartupTimeoutSeconds() < 30 || input.getStartupTimeoutSeconds() > 1800)
                throw new IllegalArgumentException("接口启动等待时间应为 30 至 1800 秒");
            com.hrtoolkit.console.features.packages.LinuxInterfacePackageRuntime.validateNodeStartup(next);
        } else {
            next = verifiedInterface(previous);
            next.setVerified(false);
        }
        initialization.setInterfacePackage(next);
        initialization.setInterfaceEnabled(input.isEnabled());
        initialization.getModules().put("INTERFACE", new ToolkitConfig.ModuleState(input.isEnabled() ? "PASSED" : "SKIPPED",
                input.isEnabled() ? "接口包配置已验证" : "接口包功能已关闭", "", Instant.now().toString()));
        try {
            store.save(config);
        } catch (IOException | RuntimeException failure) {
            initialization.setInterfacePackage(previous);
            initialization.setInterfaceEnabled(previousEnabled);
            if (previousModule == null) initialization.getModules().remove("INTERFACE");
            else initialization.getModules().put("INTERFACE", previousModule);
            throw failure;
        }
        return next;
    }

    private static ToolkitConfig.InterfacePackage verifiedInterface(ToolkitConfig.InterfacePackage input) {
        ToolkitConfig.InterfacePackage copy = new ToolkitConfig.InterfacePackage();
        copy.setJarPath(input.getJarPath());
        copy.setConfigPath(input.getConfigPath());
        copy.setStartCommand(input.getStartCommand());
        copy.setPort(input.getPort());
        copy.setHealthUrl(input.getHealthUrl());
        copy.setStartupTimeoutSeconds(input.getStartupTimeoutSeconds());
        copy.setVerified(true);
        return copy;
    }

    private void verifyInjection(InitializationPaths paths) throws IOException {
        String value = paths == null ? config.getInitialization().getPaths().getInjectionDirectory() : paths.getInjectionDirectory();
        verifyWritable(value, "WAR 注入目录");
        if (!notBlank(config.getInitialization().getApplicationConfigPath()))
            throw new IllegalArgumentException("应用配置文件不可读取");
        if (!Files.isReadable(Paths.get(config.getInitialization().getApplicationConfigPath())))
            throw new IllegalArgumentException("应用配置文件不可读取");
        config.getInitialization().getPaths().setInjectionDirectory(value);
    }

    private void verifyTerminal() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!(os.contains("linux") || os.contains("windows"))) throw new IllegalArgumentException("当前系统不支持命令行终端");
        Path parent = workDirectory.getParent();
        if (parent == null || !Files.isDirectory(parent) || !Files.isReadable(parent)) throw new IllegalArgumentException("工作台运行目录不可读取");
        try { TerminalAvailabilityProbe.verify(workDirectory); }
        catch (Exception exception) { throw new IllegalArgumentException("终端实际启动校验失败"); }
    }

    private void resetModules() {
        config.getInitialization().getModules().clear();
        for (InitializationModuleKey key : InitializationModuleKey.values()) {
            config.getInitialization().getModules().put(key.name(), new ToolkitConfig.ModuleState());
        }
    }

    private void passModule(InitializationModuleKey key, String message) { setModule(key, "PASSED", message, null); }
    private void failModule(InitializationModuleKey key, String message) { setModule(key, "FAILED", message, message); }
    private void skipModuleInternal(InitializationModuleKey key, String message) { setModule(key, "SKIPPED", message, null); }
    private void setModule(InitializationModuleKey key, String status, String message, String detail) {
        config.getInitialization().getModules().put(key.name(), new ToolkitConfig.ModuleState(status, message, detail, Instant.now().toString()));
    }

    private static InitializationModuleKey moduleKey(String rawKey) {
        try { return InitializationModuleKey.valueOf(rawKey == null ? "" : rawKey.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException ex) { throw new IllegalArgumentException("模块编号无效"); }
    }
    private static String moduleLabel(InitializationModuleKey key) {
        switch (key) {
            case WORKSPACE: return "工作目录"; case DATABASE: return "数据库"; case REDIS: return "Redis";
            case LOGS: return "应用日志"; case MIDDLEWARE: return "中间件"; case FRONTEND: return "前端包";
            case WAR: return "WAR 包"; case INTERFACE: return "接口包"; case INJECTION: return "WAR 注入";
            case FILES: return "文件传输"; case TERMINAL: return "命令行终端"; default: return "数据库备份";
        }
    }
    private static String safeMessage(Exception exception) {
        String message = exception.getMessage();
        if (message == null || message.trim().isEmpty()) return "验证失败";
        return message.replaceAll("(?i)(password|passwd|pwd)=?[^ ,;]+", "$1=***");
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

    private static List<ApplicationConfigDetection.DatabaseCandidate> matchingCandidates(
            ApplicationConfigDetection detection, String databaseType) {
        List<ApplicationConfigDetection.DatabaseCandidate> matching =
                new ArrayList<ApplicationConfigDetection.DatabaseCandidate>();
        for (ApplicationConfigDetection.DatabaseCandidate candidate : detection.getDatabases()) {
            if (databaseType != null && databaseType.equalsIgnoreCase(candidate.getType())) matching.add(candidate);
        }
        return matching;
    }

    private void saveRedis(ApplicationConfigDetection.RedisCandidate candidate) {
        config.getInitialization().setRedis(candidate.toConfig());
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

    private String verifyApplicationLogs(String directory) throws IOException {
        ApplicationConfigDetection detected = detector.detect(Paths.get(config.getInitialization().getApplicationConfigPath()));
        return ApplicationLogDirectoryVerifier.verify(directory, detected.getLogName());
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
        if ("READY".equals(config.getInitializationState())) {
            draft.setRevalidationPending(true);
            if (!draft.getModules().isEmpty()) resetModules();
        }
    }

    private void verifyBindingUnchanged() throws IOException {
        ToolkitConfig.Initialization draft = config.getInitialization();
        ApplicationConfigDetection current = detector.detect(Paths.get(draft.getApplicationConfigPath()));
        if (!current.getConfigFingerprint().equals(draft.getApplicationConfigFingerprint())) {
            throw new IllegalArgumentException("application.yml 在识别后发生变化，请重新绑定");
        }
    }

    private void markInitialDraft() {
        // Rebinding an initialized installation resets module gates, not its login/security lifecycle.
        if (!"READY".equals(config.getInitializationState())) config.setInitializationState("DRAFT");
    }

    private boolean moduleInputChanged(InitializationModuleKey key, InitializationModuleRequest request) {
        if (request == null) return false;
        ToolkitConfig.Initialization draft = config.getInitialization();
        ToolkitConfig.Paths current = draft.getPaths();
        InitializationPaths paths = request.getPaths();
        switch (key) {
            case WORKSPACE:
                return paths != null && (changed(paths.getUploadDirectory(), current.getUploadDirectory())
                        || changed(paths.getBackupDirectory(), current.getBackupDirectory())
                        || changed(paths.getPackageDirectory(), current.getPackageDirectory())
                        || changed(paths.getInjectionDirectory(), current.getInjectionDirectory()));
            case LOGS: return paths != null && changed(paths.getApplicationLogDirectory(), draft.getLogDirectory());
            case MIDDLEWARE:
                return changed(request.getMiddlewareType(), draft.getMiddlewareType())
                        || paths != null && changed(paths.getTomcatHome(), current.getTomcatHome());
            case FRONTEND: return paths != null && changed(paths.getFrontendDirectory(), current.getFrontendDirectory());
            case INJECTION: return paths != null && changed(paths.getInjectionDirectory(), current.getInjectionDirectory());
            case FILES: return paths != null && changed(paths.getUploadDirectory(), current.getUploadDirectory());
            case INTERFACE:
                InitializationModuleRequest.InterfaceInput value = request.getInterfacePackage();
                ToolkitConfig.InterfacePackage old = draft.getInterfacePackage();
                return value != null && (value.isEnabled() != draft.isInterfaceEnabled()
                        || changed(value.getJarPath(), old.getJarPath()) || changed(value.getConfigPath(), old.getConfigPath())
                        || changed(value.getStartCommand(), old.getStartCommand()) || changed(value.getHealthUrl(), old.getHealthUrl())
                        || !java.util.Objects.equals(value.getPort(), old.getPort())
                        || value.getStartupTimeoutSeconds() != old.getStartupTimeoutSeconds());
            default: return false;
        }
    }

    private static boolean changed(String submitted, String existing) {
        return submitted != null && !submitted.trim().equals(existing == null ? "" : existing.trim());
    }

    private static void copyWorkPaths(InitializationPaths source, ToolkitConfig.Paths target) {
        if (source.getUploadDirectory() != null) target.setUploadDirectory(source.getUploadDirectory());
        if (source.getBackupDirectory() != null) target.setBackupDirectory(source.getBackupDirectory());
        if (source.getPackageDirectory() != null) target.setPackageDirectory(source.getPackageDirectory());
        if (source.getInjectionDirectory() != null) target.setInjectionDirectory(source.getInjectionDirectory());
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
        String displayedLogDirectory = draft.getLogDirectory();
        if (!notBlank(displayedLogDirectory) && draft.isBindingVerified()
                && "DRAFT".equals(config.getInitializationState()) && notBlank(draft.getApplicationConfigPath())) {
            try {
                ApplicationConfigDetection detected = detector.detect(Paths.get(draft.getApplicationConfigPath()));
                if (detected.getConfigFingerprint().equals(draft.getApplicationConfigFingerprint())) {
                    displayedLogDirectory = detected.getLogDirectory();
                }
            } catch (IllegalArgumentException ignored) {
                // A read-only draft suggestion must not change targets or block opening settings.
            }
        }
        InitializationProject project = new InitializationProject(
                draft.getApplicationName(), draft.getMiddlewareType(), draft.getDatabaseType(),
                draft.isRedisEnabled(), draft.isInterfaceEnabled());
        ToolkitConfig.Database database = draft.getDatabase();
        ToolkitConfig.Redis redis = draft.getRedis();
        InitializationView.ApplicationConfigView application = new InitializationView.ApplicationConfigView(
                draft.getApplicationConfigPath(), draft.getApplicationConfigFingerprint(), database.getId(),
                database.getType(), database.getHost(), database.getPort(), database.getDatabase(), database.getUsername(),
                redis.getHost(), redis.getPort(), redis.getDatabase(), notBlank(redis.getPassword()), displayedLogDirectory);
        ToolkitConfig.Paths savedPaths = draft.getPaths();
        InitializationPaths paths = pathsFrom(savedPaths);
        paths.setApplicationLogDirectory(draft.getLogDirectory());
        if (!notBlank(paths.getUploadDirectory())) {
            InitializationPaths defaults = defaultPaths();
            paths.setUploadDirectory(defaults.getUploadDirectory());
            if (!notBlank(paths.getBackupDirectory())) paths.setBackupDirectory(defaults.getBackupDirectory());
            if (!notBlank(paths.getPackageDirectory())) paths.setPackageDirectory(defaults.getPackageDirectory());
            if (!notBlank(paths.getInjectionDirectory())) paths.setInjectionDirectory(defaults.getInjectionDirectory());
        }
        java.util.List<InitializationModuleView> moduleViews = new ArrayList<InitializationModuleView>();
        for (InitializationModuleKey key : InitializationModuleKey.values()) {
            ToolkitConfig.ModuleState state = draft.getModules().get(key.name());
            if (state == null) state = new ToolkitConfig.ModuleState();
            moduleViews.add(new InitializationModuleView(key.name(), moduleLabel(key), state.getStatus(),
                    state.getMessage(), state.getDetail(), state.getVerifiedAt(), moduleFeatures(key)));
        }
        return new InitializationView(config.getInitializationState(), project, application,
                new InitializationView.PathsView(paths, savedPaths.isWorkDirectoriesVerified(), savedPaths.isTomcatVerified()),
                draft.isBindingVerified(), moduleViews, new InitializationView.InterfacePackageView(draft.getInterfacePackage()),
                new InitializationView.BackupView(config.getDatabaseBackup()));
    }

    private static String[] moduleFeatures(InitializationModuleKey key) {
        switch (key) {
            case DATABASE: return new String[] {"数据库升级", "数据库终端"};
            case REDIS: return new String[] {"清理缓存"};
            case LOGS: return new String[] {"日志查看", "日志清理"};
            case MIDDLEWARE: return new String[] {"Tomcat 控制"};
            case FRONTEND: return new String[] {"前端包升级"};
            case WAR: return new String[] {"Tomcat WAR 升级"};
            case INTERFACE: return new String[] {"接口包升级"};
            case INJECTION: return new String[] {"WAR 配置注入"};
            case FILES: return new String[] {"文件传输"};
            case TERMINAL: return new String[] {"命令行终端"};
            case BACKUP: return new String[] {"数据库备份"};
            default: return new String[0];
        }
    }

    private static InitializationPaths pathsFrom(ToolkitConfig.Paths source) {
        InitializationPaths paths = new InitializationPaths();
        paths.setTomcatHome(source.getTomcatHome());
        paths.setTomcatStartupTimeoutSeconds(source.getTomcatStartupTimeoutSeconds());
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
        if (source.getTomcatStartupTimeoutSeconds() != null)
            target.setTomcatStartupTimeoutSeconds(source.getTomcatStartupTimeoutSeconds());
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
