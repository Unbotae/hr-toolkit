package com.hrtoolkit.console.platform.http;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.components.ApplicationComponentsService;
import com.hrtoolkit.console.features.components.ComponentObservation;
import com.hrtoolkit.console.features.components.ComponentProbe;
import com.hrtoolkit.console.features.components.TomcatObservation;
import com.hrtoolkit.console.features.database.upgrade.DatabaseUpgradeService;
import com.hrtoolkit.console.features.database.upgrade.UpdTabRuntime;
import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalService;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.features.database.backup.DmBackupRuntime;
import com.hrtoolkit.console.features.host.HostProbe;
import com.hrtoolkit.console.features.host.HostEnvironmentService;
import com.hrtoolkit.console.features.host.HostEnvironmentSnapshot;
import com.hrtoolkit.console.features.host.HostSnapshot;
import com.hrtoolkit.console.features.initialization.ApplicationConfigDetector;
import com.hrtoolkit.console.features.initialization.InitializationDependencyVerifier;
import com.hrtoolkit.console.features.initialization.InitializationService;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.features.files.FileTransferService;
import com.hrtoolkit.console.features.logs.LogCenterService;
import com.hrtoolkit.console.features.logs.LogCleanupService;
import com.hrtoolkit.console.features.metrics.MetricHistoryRepository;
import com.hrtoolkit.console.features.metrics.ResourceMetricsService;
import com.hrtoolkit.console.features.metrics.ResourceSample;
import com.hrtoolkit.console.features.middleware.MiddlewareControlService;
import com.hrtoolkit.console.features.middleware.MiddlewareRuntime;
import com.hrtoolkit.console.features.notifications.JsonNotificationRepository;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.notifications.ResourceAlertObservation;
import com.hrtoolkit.console.features.notifications.ResourceAlertThresholds;
import com.hrtoolkit.console.platform.settings.PlatformSettingsService;
import com.hrtoolkit.console.features.packages.InterfacePackageRuntime;
import com.hrtoolkit.console.features.packages.PackageUpgradeService;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.features.terminal.TerminalProcess;
import com.hrtoolkit.console.features.terminal.TerminalService;
import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.SecondaryPasswordRecoveryService;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.capability.CapabilityService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.net.URL;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;

class ToolkitHttpServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ToolkitHttpServer server;
    private SecondaryUnlockService unlocks;
    private ToolkitConfig config;
    private NotificationService notifications;
    private String origin;
    @TempDir
    Path temporaryDirectory;

    @BeforeEach
    void startServer() throws Exception {
        config = ToolkitConfig.defaults();
        SecretHasher hasher = new SecretHasher();
        SecretHasher.HashedSecret secondaryPassword = hasher.hash("secondary-secret");
        config.getInitialization().getSecurity().setSecondaryPasswordSalt(secondaryPassword.getSalt());
        config.getInitialization().getSecurity().setSecondaryPasswordHash(secondaryPassword.getHash());
        config.getInitialization().getSecurity().setIterations(secondaryPassword.getIterations());
        SecretHasher.HashedSecret securityAnswer = hasher.hash("HR3");
        config.getInitialization().getSecurity().setSecurityQuestion("项目名称");
        config.getInitialization().getSecurity().setSecurityAnswerSalt(securityAnswer.getSalt());
        config.getInitialization().getSecurity().setSecurityAnswerHash(securityAnswer.getHash());
        Path workDirectory = temporaryDirectory.resolve("work");
        Files.createDirectories(workDirectory);
        YamlConfigStore configStore = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml"));
        configStore.save(config);
        SessionService sessions = new SessionService("admin", "secret", Duration.ofMinutes(30), Instant::now);
        unlocks = new SecondaryUnlockService(config.getInitialization().getSecurity(), hasher, Instant::now);
        SecondaryPasswordRecoveryService recovery = new SecondaryPasswordRecoveryService(
                config, configStore, hasher, unlocks, Instant::now);
        HostProbe hostProbe = () -> new HostSnapshot(
                "Rocky Linux", "8.10", "x86_64", "host-a", 8,
                16L * 1024 * 1024 * 1024, 9L * 1024 * 1024 * 1024,
                Collections.singletonList(new HostSnapshot.Disk("/dev/vda1", "/", 1000L, 400L))
        );
        InitializationService initialization = new InitializationService(
                config, configStore, workDirectory, new ApplicationConfigDetector(),
                new InitializationDependencyVerifier() {
                    @Override public void verifyDatabase(ToolkitConfig.Database database) { }
                    @Override public void verifyRedis(ToolkitConfig.Redis redis) { }
                }, new SecretHasher());
        CapabilityService capabilities = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"));
        long metricTime = Instant.parse("2026-09-24T10:00:00Z").toEpochMilli();
        ResourceMetricsService metrics = new ResourceMetricsService(
                () -> new ResourceSample(metricTime, 21.5d, 62.0d, 620L, 1000L, null, null),
                new MetricHistoryRepository(workDirectory.resolve("metrics")), hostProbe, config,
                () -> Instant.ofEpochMilli(metricTime));
        metrics.refresh();
        HostEnvironmentService hostEnvironment = new HostEnvironmentService(new HostEnvironmentService.Source() {
            @Override
            public HostEnvironmentSnapshot.SystemInfo system() {
                return new HostEnvironmentSnapshot.SystemInfo("host-a", "Rocky Linux", "8.10", "4.18.0",
                        "x86_64", Collections.singletonList("10.0.0.8"), "appuser", null);
            }

            @Override
            public HostEnvironmentSnapshot.HardwareInfo hardware() {
                return new HostEnvironmentSnapshot.HardwareInfo("Intel Xeon", 8, 16L * 1024 * 1024 * 1024,
                        Collections.singletonList(new HostEnvironmentSnapshot.DiskInfo("/dev/vda1", "/", 1000L, 400L)), null);
            }

            @Override
            public HostEnvironmentSnapshot.JavaInfo javaRuntime() {
                return new HostEnvironmentSnapshot.JavaInfo("1.8.0_412", "BiSheng", "/java", "OpenJDK VM", "-Xmx1g", null);
            }
        }, () -> Instant.parse("2026-09-26T08:30:00Z"));
        config.getInitialization().setApplicationName("HR3");
        config.getInitialization().setApplicationConfigPath("/app/hr3/config/application.yml");
        config.getInitialization().setMiddlewareType("TOMCAT");
        Path applicationLogs = Files.createDirectories(temporaryDirectory.resolve("application-logs/error"));
        Files.write(applicationLogs.resolve("longshine.error.log"),
                "first line\nsecond line\nthird line\n".getBytes(StandardCharsets.UTF_8));
        config.getInitialization().setLogDirectory(applicationLogs.getParent().toString());
        config.getInitialization().setRedisEnabled(true);
        Path tomcatHome = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path tomcatBin = Files.createDirectories(tomcatHome.resolve("bin"));
        Files.write(tomcatBin.resolve("startup.sh"), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        Files.write(tomcatBin.resolve("shutdown.sh"), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        tomcatBin.resolve("startup.sh").toFile().setExecutable(true);
        tomcatBin.resolve("shutdown.sh").toFile().setExecutable(true);
        Files.createDirectories(tomcatHome.resolve("logs"));
        Files.createDirectories(tomcatHome.resolve("work"));
        Files.createDirectories(tomcatHome.resolve("temp"));
        Path webapps = Files.createDirectories(tomcatHome.resolve("webapps"));
        Files.write(webapps.resolve("longshine.war"), "war".getBytes(StandardCharsets.UTF_8));
        config.getInitialization().getPaths().setTomcatHome(tomcatHome.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        config.getInitialization().getDatabase().setType("DM");
        config.getInitialization().getDatabase().setHost("127.0.0.1");
        config.getInitialization().getDatabase().setPort(5236);
        config.getInitialization().getDatabase().setDatabase("DM8");
        config.getInitialization().getDatabase().setUsername("HJDMDEMO");
        config.getInitialization().getDatabase().setPassword("db-secret-value");
        config.getInitialization().getRedis().setHost("127.0.0.1");
        config.getInitialization().getRedis().setPort(6381);
        config.getInitialization().getRedis().setPassword("redis-secret-value");
        ApplicationComponentsService components = new ApplicationComponentsService(config, new ComponentProbe() {
            @Override public ComponentObservation database(ToolkitConfig.Database database) {
                return ComponentObservation.available("DM V8.1");
            }
            @Override public ComponentObservation redis(ToolkitConfig.Redis redis) {
                return ComponentObservation.available("6.2.6");
            }
            @Override public TomcatObservation tomcat(String home) {
                return new TomcatObservation(8082, "RUNNING", null);
            }
        }, () -> Instant.parse("2026-09-26T10:00:00Z"));
        notifications = new NotificationService(
                new JsonNotificationRepository(workDirectory.resolve("notifications/events.json")),
                ResourceAlertThresholds.defaults(), () -> Instant.parse("2026-09-26T10:00:00Z"));
        LogCenterService logs = new LogCenterService(config);
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(workDirectory.resolve("records")));
        PlatformSettingsService platformSettings = new PlatformSettingsService(config, configStore, notifications,
                records, () -> Instant.parse("2026-09-26T10:00:00Z"));
        MiddlewareControlService middleware = new MiddlewareControlService(config, new MiddlewareRuntime() {
            @Override public TomcatStatus tomcatStatus(ToolkitConfig value) {
                return new TomcatStatus("RUNNING", 8082, "appuser", null);
            }
            @Override public RedisStatus redisStatus(ToolkitConfig.Redis value) {
                return new RedisStatus("RUNNING", null);
            }
            @Override public void operateTomcat(ToolkitConfig value, String action, OperationListener listener) {
                listener.onStage("TOMCAT", "SUCCEEDED", "Tomcat 已就绪");
                listener.onStage("APPLICATION", "SUCCEEDED", "HR 应用已响应");
                listener.onStage("FRONTEND", "SUCCEEDED", "前端资源已就绪");
                listener.onLog("Server startup in 100 ms");
            }
            @Override public void flushRedis(ToolkitConfig.Redis value) { }
        }, records, workDirectory.resolve("middleware"), Runnable::run, Instant::now);
        LogCleanupService logCleanup = new LogCleanupService(
                config, configStore, workDirectory, () -> Instant.parse("2026-09-26T10:00:00Z"), notifications,
                records);
        FileTransferService files = new FileTransferService(records, Instant::now);
        TerminalService terminal = new TerminalService((columns, rows) -> new TerminalProcess() {
            private final ByteArrayOutputStream input = new ByteArrayOutputStream();
            private boolean alive = true;
            @Override public InputStream output() { return new java.io.ByteArrayInputStream(new byte[0]); }
            @Override public OutputStream input() { return input; }
            @Override public void resize(int valueColumns, int valueRows) { }
            @Override public boolean isAlive() { return alive; }
            @Override public void close() { alive = false; }
        }, records, java.util.concurrent.Executors.newSingleThreadScheduledExecutor(), Instant::now, 600_000L);
        DatabaseUpgradeService databaseUpgrade = new DatabaseUpgradeService(config, workDirectory,
                new UpdTabRuntime() {
                    @Override public Inspection inspect(Path file) {
                        return new Inspection(Collections.singletonList(
                                new ScriptGroup("dm", 2, "2026-01-01 00:00:00", "2026-01-02 00:00:00")));
                    }
                    @Override public RunResult run(RunRequest request, LineListener listener) {
                        listener.onLine("candidate scripts=2");
                        listener.onLine("[1/2] Sql_ID=A01 create table A01");
                        listener.onLine("done. ok=2, skipped=0, failed=0");
                        return new RunResult(0, null);
                    }
                }, records, new Executor() { @Override public void execute(Runnable command) { command.run(); } }, Instant::now);
        DatabaseTerminalService databaseTerminal = new DatabaseTerminalService(config, (database, username, password) ->
                (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                        (proxy, method, args) -> {
                            if ("isClosed".equals(method.getName())) return false;
                            if ("getAutoCommit".equals(method.getName())) return true;
                            if (method.getReturnType() == boolean.class) return false;
                            if (method.getReturnType() == int.class) return 0;
                            return null;
                        }), records, Instant::now, workDirectory.resolve("database-terminal"));
        DatabaseBackupService databaseBackup = new DatabaseBackupService(config, configStore, workDirectory,
                new DmBackupRuntime() {
                    @Override public Verification verifyAndInstallKey(VerificationRequest request) throws Exception {
                        Files.createDirectories(request.getPrivateKeyPath().getParent());
                        Files.write(request.getPrivateKeyPath(), "key".getBytes(StandardCharsets.UTF_8));
                        return new Verification("Linux", "DM8");
                    }
                    @Override public RunResult execute(BackupCommand command, Path localTarget, LineListener listener) throws Exception {
                        Files.createDirectories(localTarget.getParent()); Files.write(localTarget, "dmp".getBytes(StandardCharsets.UTF_8));
                        listener.onLine("成功终止导出过程"); return new RunResult(0, 3L);
                    }
                    @Override public RunResult restore(RestoreCommand command, LineListener listener) { return new RunResult(0, 0L); }
                }, records, notifications, Runnable::run, Instant::now);
        PackageUpgradeService packageUpgrade = new PackageUpgradeService(config, workDirectory,
                new MiddlewareRuntime() {
                    @Override public TomcatStatus tomcatStatus(ToolkitConfig ignored) { return new TomcatStatus("STOPPED", 0, null, null); }
                    @Override public RedisStatus redisStatus(ToolkitConfig.Redis ignored) { return new RedisStatus("RUNNING", null); }
                    @Override public void operateTomcat(ToolkitConfig ignored, String action, OperationListener listener) { }
                    @Override public void flushRedis(ToolkitConfig.Redis ignored) { }
                }, new InterfacePackageRuntime() {
                    @Override public Status status(ToolkitConfig.InterfacePackage ignored) { return new Status(false, false, false, "未配置"); }
                    @Override public void stop(ToolkitConfig.InterfacePackage ignored, LineListener listener) { }
                    @Override public void start(ToolkitConfig.InterfacePackage ignored, Path directory, LineListener listener) { }
                }, records, Runnable::run, Instant::now);
        server = new ToolkitHttpServer(
                "127.0.0.1", 0, "/hr-toolkit", config, sessions, unlocks, recovery, hostProbe, initialization,
                capabilities, metrics, hostEnvironment, components, notifications, logs, logCleanup, records,
                middleware, files, terminal, databaseUpgrade, databaseTerminal, databaseBackup, packageUpgrade,
                platformSettings, null);
        int port = server.start();
        origin = "http://127.0.0.1:" + port + "/hr-toolkit";
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void exposesHealthAndBootstrapUnderConfiguredBasePath() throws Exception {
        Response health = request("GET", "/api/health", null, null, null);
        assertThat(health.status).isEqualTo(200);
        assertThat(health.json().get("status")).isEqualTo("UP");

        Response bootstrap = request("GET", "/api/bootstrap", null, null, null);
        assertThat(bootstrap.status).isEqualTo(200);
        assertThat(bootstrap.json().get("authenticated")).isEqualTo(false);
        assertThat(bootstrap.json().get("initializationState")).isEqualTo("UNINITIALIZED");
    }

    @Test
    void readsAndUpdatesPlatformThresholdAndRetentionSettingsBehindTheRiskGuard() throws Exception {
        config.setInitializationState("READY");
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");
        Response current = request("GET", "/api/settings/platform", null, cookie, null);
        assertThat(current.status).isEqualTo(200);
        assertThat(((Map<?, ?>) current.json().get("thresholds")).get("cpuReminder")).isEqualTo(80.0d);

        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        String token = (String) grant.json().get("unlockToken");
        Response thresholds = requestWithUnlockToken("PUT", "/api/settings/thresholds",
                "{\"cpuReminder\":70,\"cpuWarning\":90,\"memoryReminder\":75,\"memoryWarning\":92," +
                        "\"diskReminder\":78,\"diskWarning\":88}", cookie, csrf, token);
        assertThat(thresholds.status).isEqualTo(200);
        Response retention = requestWithUnlockToken("PUT", "/api/settings/retention",
                "{\"executionRecordDays\":90,\"notificationDays\":120}",
                cookie, csrf, token);
        assertThat(retention.status).isEqualTo(200);
        assertThat(((Map<?, ?>) retention.json().get("retention")).get("executionRecordDays")).isEqualTo(90);
    }

    @Test
    void exposesAuthenticatedCapabilityDecisionsWithoutConfigurationSecrets() throws Exception {
        config.setInitializationState("READY");
        config.getInitialization().setDatabaseVerified(true);
        config.getInitialization().getDatabase().setPassword("db-secret-value");
        config.getInitialization().getRedis().setPassword("redis-secret-value");

        assertThat(request("GET", "/api/capabilities", null, null, null).status).isEqualTo(401);

        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        Response capabilities = request("GET", "/api/capabilities", null, login.cookie(), null);

        assertThat(capabilities.status).isEqualTo(200);
        assertThat(capabilities.body).contains("db.update", "host.read", "DATABASE_SSH_NOT_VERIFIED");
        assertThat(capabilities.body).doesNotContain("db-secret-value", "redis-secret-value", "secondary-secret");
    }

    @Test
    void exposesAndMutatesNotificationsWithSessionAndCsrfProtection() throws Exception {
        notifications.evaluate(new ResourceAlertObservation(96.0d, 40.0d,
                Collections.<ResourceAlertObservation.Disk>emptyList()));
        assertThat(request("GET", "/api/notifications", null, null, null).status).isEqualTo(401);

        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        Response listed = request("GET", "/api/notifications", null, login.cookie(), null);
        assertThat(listed.status).isEqualTo(200);
        assertThat(listed.json().get("unreadCount")).isEqualTo(1);
        assertThat(listed.body).contains("CPU", "WARNING").doesNotContain("db-secret-value");

        assertThat(request("POST", "/api/notifications/read-all", "{}", login.cookie(), null).status)
                .isEqualTo(403);
        String csrf = String.valueOf(login.json().get("csrfToken"));
        Response read = request("POST", "/api/notifications/read-all", "{}", login.cookie(), csrf);
        assertThat(read.status).isEqualTo(200);
        assertThat(read.json().get("unreadCount")).isEqualTo(0);
    }

    @Test
    void exposesAuthenticatedResourceMetricsAndProtectsManualRefresh() throws Exception {
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        assertThat(request("GET", "/api/metrics?range=60s", null, null, null).status).isEqualTo(401);
        Response metrics = request("GET", "/api/metrics?range=60s", null, cookie, null);
        assertThat(metrics.status).isEqualTo(200);
        assertThat(metrics.body).contains("\"range\":\"60s\"", "\"cpuPercent\":21.5", "\"cpuCores\":8");

        assertThat(request("POST", "/api/metrics/refresh", "{}", cookie, null).status).isEqualTo(403);
        assertThat(request("POST", "/api/metrics/refresh", "{}", cookie, csrf).status).isEqualTo(200);
        assertThat(request("GET", "/api/metrics?range=auto", null, cookie, null).status).isEqualTo(400);
    }

    @Test
    void exposesAuthenticatedHostEnvironmentAndProtectsRefresh() throws Exception {
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        assertThat(request("GET", "/api/host/environment", null, null, null).status).isEqualTo(401);
        Response environment = request("GET", "/api/host/environment", null, cookie, null);
        assertThat(environment.status).isEqualTo(200);
        assertThat(environment.body).contains("\"hostname\":\"host-a\"", "\"architecture\":\"x86_64\"",
                "\"version\":\"1.8.0_412\"", "cat /etc/os-release");

        assertThat(request("POST", "/api/host/environment/refresh", "{}", cookie, null).status).isEqualTo(403);
        assertThat(request("POST", "/api/host/environment/refresh", "{}", cookie, csrf).status).isEqualTo(200);
    }

    @Test
    @SuppressWarnings("unchecked")
    void exposesBoundedLogReadsCustomValidationAndRecentTextDownload() throws Exception {
        assertThat(request("GET", "/api/logs/sources", null, null, null).status).isEqualTo(401);
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        Response sources = request("GET", "/api/logs/sources", null, cookie, null);
        assertThat(sources.status).isEqualTo(200);
        List<Map<String, Object>> sourceList = (List<Map<String, Object>>) sources.json().get("sources");
        assertThat(sourceList).hasSize(1);
        String sourceId = (String) sourceList.get(0).get("id");

        String encodedId = URLEncoder.encode(sourceId, "UTF-8");
        Response chunk = request("GET", "/api/logs/chunk?sourceId=" + encodedId + "&offset=-1", null, cookie, null);
        assertThat(chunk.status).isEqualTo(200);
        assertThat(chunk.body).contains("first line", "third line", "\"endOffset\"");

        Response recent = request("GET", "/api/logs/recent?sourceId=" + encodedId + "&lines=2", null, cookie, null);
        assertThat(recent.status).isEqualTo(200);
        assertThat(recent.contentType).startsWith("text/plain");
        assertThat(recent.body).isEqualTo("second line\nthird line\n");

        Path custom = temporaryDirectory.resolve("custom.log");
        Files.write(custom, "custom text".getBytes(StandardCharsets.UTF_8));
        String customBody = JSON.writeValueAsString(Collections.singletonMap("path", custom.toString()));
        assertThat(request("POST", "/api/logs/custom/validate", customBody, cookie, null).status).isEqualTo(403);
        Response validated = request("POST", "/api/logs/custom/validate", customBody, cookie, csrf);
        assertThat(validated.status).isEqualTo(200);
        assertThat(validated.body).contains("custom.log", "custom:");

        Path archived = temporaryDirectory.resolve("application-logs/error/longshine.error.2026-09-25.0.log");
        Files.write(archived, ("2026-09-25 10:00:00 INFO ready\n"
                + "2026-09-25 10:05:00 ERROR failed\n").getBytes(StandardCharsets.UTF_8));
        Response history = request("GET", "/api/logs/history/files", null, cookie, null);
        assertThat(history.status).isEqualTo(200);
        List<Map<String, Object>> historyFiles = (List<Map<String, Object>>) history.json().get("files");
        String historyId = (String) historyFiles.stream()
                .filter(item -> "longshine.error.2026-09-25.0.log".equals(item.get("fileName")))
                .findFirst().get().get("id");
        String encodedHistoryId = URLEncoder.encode(historyId, "UTF-8");

        Response historyChunk = request("GET", "/api/logs/history/chunk?fileId=" + encodedHistoryId
                + "&offset=0", null, cookie, null);
        assertThat(historyChunk.status).isEqualTo(200);
        assertThat(historyChunk.body).contains("ERROR failed", "\"nextOffset\"");
        Response match = request("GET", "/api/logs/history/find?fileId=" + encodedHistoryId
                + "&query=ERROR&fromOffset=0&direction=next", null, cookie, null);
        assertThat(match.status).isEqualTo(200);
        assertThat(match.body).contains("\"found\":true", "ERROR failed");
        Response historyDownload = request("GET", "/api/logs/history/download?fileId=" + encodedHistoryId,
                null, cookie, null);
        assertThat(historyDownload.status).isEqualTo(200);
        assertThat(historyDownload.body).contains("INFO ready", "ERROR failed");

        String searchBody = "{\"type\":\"error\",\"dateFrom\":\"2026-09-25\",\"dateTo\":\"2026-09-25\","
                + "\"keyword\":\"ERROR\",\"caseSensitive\":false,\"exact\":false}";
        assertThat(request("POST", "/api/logs/search", searchBody, cookie, null).status).isEqualTo(403);
        Response searchStarted = request("POST", "/api/logs/search", searchBody, cookie, csrf);
        assertThat(searchStarted.status).isEqualTo(200);
        String searchId = (String) searchStarted.json().get("id");
        Response searchView = null;
        for (int attempt = 0; attempt < 50; attempt++) {
            searchView = request("GET", "/api/logs/search/" + searchId, null, cookie, null);
            if (!searchView.body.contains("\"state\":\"RUNNING\"")) break;
            Thread.sleep(10L);
        }
        assertThat(searchView.status).isEqualTo(200);
        assertThat(searchView.body).contains("\"state\":\"COMPLETED\"", "ERROR failed",
                "longshine.error.2026-09-25.0.log", "\"lineNumber\":2");
    }

    @Test
    void exposesBoundApplicationComponentsWithoutReturningSecrets() throws Exception {
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        assertThat(request("GET", "/api/components", null, null, null).status).isEqualTo(401);
        Response components = request("GET", "/api/components", null, cookie, null);
        assertThat(components.status).isEqualTo(200);
        assertThat(components.body).contains("\"name\":\"HR3\"", "\"schema\":\"HJDMDEMO\"",
                "\"port\":8082", "DM V8.1", "6.2.6");
        assertThat(components.body).doesNotContain("db-secret-value", "redis-secret-value");

        assertThat(request("POST", "/api/components/refresh", "{}", cookie, null).status).isEqualTo(403);
        assertThat(request("POST", "/api/components/refresh", "{}", cookie, csrf).status).isEqualTo(200);
    }

    @Test
    void exposesMiddlewareStatusAndProtectsOperationsWithCapabilityAndUnlock() throws Exception {
        config.setInitializationState("READY");
        config.getInitialization().setRedisVerified(true);
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        assertThat(request("GET", "/api/middleware", null, null, null).status).isEqualTo(401);
        Response status = request("GET", "/api/middleware", null, cookie, null);
        assertThat(status.status).isEqualTo(200);
        assertThat(status.body).contains("\"status\":\"RUNNING\"", "\"port\":8082", "\"database\":0");
        assertThat(request("POST", "/api/middleware/tomcat/restart", "{}", cookie, csrf).status)
                .isEqualTo(403);

        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        String token = (String) grant.json().get("unlockToken");
        Response restarted = requestWithUnlockToken("POST", "/api/middleware/tomcat/restart", "{}",
                cookie, csrf, token);
        assertThat(restarted.status).isEqualTo(200);
        assertThat(restarted.body).contains("\"action\":\"RESTART\"", "\"status\":\"SUCCEEDED\"",
                "Server startup");

        Response flushed = requestWithUnlockToken("POST", "/api/middleware/redis/flush",
                "{\"confirmed\":true}", cookie, csrf, token);
        assertThat(flushed.status).isEqualTo(200);
        assertThat(flushed.body).contains("缓存清理成功");
        assertThat(request("GET", "/api/records?module=MIDDLEWARE", null, cookie, null).body)
                .contains("重启 Tomcat", "清理 Redis 缓存");
    }

    @Test
    void browsesPreviewsSearchesAndTransfersSingleFilesWithRiskGuards() throws Exception {
        Path uploadDirectory = Files.createDirectories(temporaryDirectory.resolve("uploads"));
        Files.write(uploadDirectory.resolve("readme.txt"), "hello 文件传输".getBytes(StandardCharsets.UTF_8));
        config.setInitializationState("READY");
        config.getInitialization().getPaths().setUploadDirectory(uploadDirectory.toString());
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);

        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");
        String encodedDirectory = URLEncoder.encode(uploadDirectory.toString(), "UTF-8");
        String encodedFile = URLEncoder.encode(uploadDirectory.resolve("readme.txt").toString(), "UTF-8");

        Response browse = request("GET", "/api/files?path=" + encodedDirectory, null, cookie, null);
        assertThat(browse.status).isEqualTo(200);
        assertThat(browse.body).contains("readme.txt");
        Response preview = request("GET", "/api/files/preview?path=" + encodedFile, null, cookie, null);
        assertThat(preview.status).isEqualTo(200);
        assertThat(preview.body).contains("hello 文件传输", "UTF-8");
        Response search = request("GET", "/api/files/search?path=" + encodedDirectory
                + "&query=read&recursive=true", null, cookie, null);
        assertThat(search.status).isEqualTo(200);
        assertThat(search.body).contains("readme.txt");

        Map<String, Object> renameBody = new java.util.LinkedHashMap<String, Object>();
        renameBody.put("path", uploadDirectory.resolve("readme.txt").toString());
        renameBody.put("newName", "renamed.txt");
        assertThat(request("POST", "/api/files/rename", JSON.writeValueAsString(renameBody), cookie, csrf).status)
                .isEqualTo(403);

        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        String token = (String) grant.json().get("unlockToken");
        Response renamed = requestWithUnlockToken("POST", "/api/files/rename",
                JSON.writeValueAsString(renameBody), cookie, csrf, token);
        assertThat(renamed.status).isEqualTo(200);
        assertThat(Files.exists(uploadDirectory.resolve("renamed.txt"))).isTrue();

        Map<String, Object> initBody = new java.util.LinkedHashMap<String, Object>();
        initBody.put("directory", uploadDirectory.toString());
        initBody.put("name", "uploaded.log");
        initBody.put("size", 11);
        initBody.put("overwrite", false);
        Response initialized = requestWithUnlockToken("POST", "/api/files/upload/init",
                JSON.writeValueAsString(initBody), cookie, csrf, token);
        assertThat(initialized.status).isEqualTo(200);
        String uploadId = (String) initialized.json().get("id");
        Response chunk = requestWithUnlockToken("POST", "/api/files/upload/" + uploadId + "/chunk?offset=0",
                "hello world", cookie, csrf, token);
        assertThat(chunk.status).isEqualTo(200);
        Response completed = requestWithUnlockToken("POST", "/api/files/upload/" + uploadId + "/complete",
                "{}", cookie, csrf, token);
        assertThat(completed.status).isEqualTo(200);
        assertThat(new String(Files.readAllBytes(uploadDirectory.resolve("uploaded.log")), StandardCharsets.UTF_8))
                .isEqualTo("hello world");

        String encodedDownload = URLEncoder.encode(uploadDirectory.resolve("uploaded.log").toString(), "UTF-8");
        Response download = requestWithUnlockToken("GET", "/api/files/download?path=" + encodedDownload,
                null, cookie, csrf, token);
        assertThat(download.status).isEqualTo(200);
        assertThat(download.body).isEqualTo("hello world");
    }

    @Test
    void issuesTerminalTicketsOnlyAfterRiskUnlock() throws Exception {
        config.setInitializationState("READY");
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie(); String csrf = (String) login.json().get("csrfToken");
        assertThat(request("POST", "/api/terminal/ticket", "{}", cookie, csrf).status).isEqualTo(403);
        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        Response ticket = requestWithUnlockToken("POST", "/api/terminal/ticket", "{}", cookie, csrf,
                (String) grant.json().get("unlockToken"));
        assertThat(ticket.status).isEqualTo(200);
        assertThat(ticket.body).contains("ticket", "expiresAt");
    }

    @Test
    void uploadsInspectsAndPreflightsDatabaseUpgradeBehindRiskUnlock() throws Exception {
        config.setInitializationState("READY");
        config.getInitialization().setDatabaseVerified(true);
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie(); String csrf = (String) login.json().get("csrfToken");

        assertThat(request("GET", "/api/database/upgrade", null, cookie, null).status).isEqualTo(200);
        assertThat(request("POST", "/api/database/upgrade/upload/init",
                "{\"name\":\"UpdTabSql.db\",\"size\":6}", cookie, csrf).status).isEqualTo(403);

        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        String token = (String) grant.json().get("unlockToken");
        Response initialized = requestWithUnlockToken("POST", "/api/database/upgrade/upload/init",
                "{\"name\":\"UpdTabSql.db\",\"size\":6}", cookie, csrf, token);
        String uploadId = (String) initialized.json().get("id");
        assertThat(requestWithUnlockToken("POST", "/api/database/upgrade/upload/" + uploadId + "/chunk?offset=0",
                "sqlite", cookie, csrf, token).status).isEqualTo(200);
        Response completed = requestWithUnlockToken("POST", "/api/database/upgrade/upload/" + uploadId + "/complete",
                "{}", cookie, csrf, token);
        assertThat(completed.body).contains("\"valid\":true", "\"scriptCount\":2", "\"type\":\"dm\"");

        Response started = requestWithUnlockToken("POST", "/api/database/upgrade/start",
                "{\"mode\":\"PREFLIGHT\",\"begin\":\"2026-01-01 00:00:00\",\"end\":null}",
                cookie, csrf, token);
        assertThat(started.body).contains("\"mode\":\"PREFLIGHT\"", "\"status\":\"SUCCEEDED\"",
                "\"candidateScripts\":2");
        String jobId = (String) ((Map<?, ?>) started.json().get("job")).get("id");
        Response log = request("GET", "/api/database/upgrade/jobs/" + jobId + "/log", null, cookie, null);
        assertThat(log.status).isEqualTo(200);
        assertThat(log.body).contains("candidate scripts=2", "done. ok=2");
    }

    @Test
    void isolatesDatabaseTerminalBehindCapabilityAndWindowUnlock() throws Exception {
        config.setInitializationState("READY"); config.getInitialization().setDatabaseVerified(true);
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie(); String csrf = (String) login.json().get("csrfToken");
        assertThat(request("GET", "/api/database/terminal", null, cookie, csrf).status).isEqualTo(403);

        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        String token = (String) grant.json().get("unlockToken");
        Response disconnected = requestWithUnlockToken("GET", "/api/database/terminal", null, cookie, csrf, token);
        assertThat(disconnected.body).contains("\"connected\":false");
        Response connected = requestWithUnlockToken("POST", "/api/database/terminal/connect",
                "{\"temporary\":false}", cookie, csrf, token);
        assertThat(connected.body).contains("\"connected\":true", "\"mode\":\"HJDMDEMO\"");
    }

    @Test
    void servesBundledFrontendAndFallsBackToIndexForClientRoutes() throws Exception {
        Response index = request("GET", "/", null, null, null);
        assertThat(index.status).isEqualTo(200);
        assertThat(index.contentType).startsWith("text/html");
        assertThat(index.body).contains("HR 运维工作台");
        assertThat(index.body).contains("<base href=\"/hr-toolkit/\"");
        assertThat(index.contentSecurityPolicy).contains("default-src 'self'", "frame-ancestors 'none'");
        assertThat(index.referrerPolicy).isEqualTo("no-referrer");
        assertThat(index.permissionsPolicy).contains("camera=()", "microphone=()", "geolocation=()");

        Response clientRoute = request("GET", "/resource-usage", null, null, null);
        assertThat(clientRoute.status).isEqualTo(200);
        assertThat(clientRoute.body).contains("<div id=\"root\"></div>");
    }

    @Test
    void marksTheSessionCookieSecureBehindAnHttpsReverseProxy() throws Exception {
        Response direct = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        assertThat(direct.setCookie).contains("HttpOnly", "SameSite=Lax").doesNotContain("Secure");

        Response proxied = requestWithForwardedProto("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", "https");
        assertThat(proxied.setCookie).contains("HttpOnly", "SameSite=Lax", "Secure");
    }

    @Test
    void logsInWithServerCookieAndReturnsProtectedHostSnapshot() throws Exception {
        Response rejected = request("POST", "/api/auth/login", "{\"username\":\"admin\",\"password\":\"bad\"}", null, null);
        assertThat(rejected.status).isEqualTo(401);

        Response login = request("POST", "/api/auth/login", "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        assertThat(login.status).isEqualTo(200);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");
        assertThat(cookie).startsWith("HR_TOOLKIT_SESSION=");
        assertThat(csrf).isNotBlank();

        Response snapshot = request("GET", "/api/init/host", null, cookie, null);
        assertThat(snapshot.status).isEqualTo(200);
        assertThat(snapshot.json().get("architecture")).isEqualTo("x86_64");
        assertThat(snapshot.json().get("cpuCores")).isEqualTo(8);

        Response blockedLogout = request("POST", "/api/auth/logout", "{}", cookie, null);
        assertThat(blockedLogout.status).isEqualTo(403);

        Response logout = request("POST", "/api/auth/logout", "{}", cookie, csrf);
        assertThat(logout.status).isEqualTo(204);
        assertThat(request("GET", "/api/init/host", null, cookie, null).status).isEqualTo(401);
    }

    @Test
    void persistsInitializationDraftAndNeverReturnsApplicationPasswords() throws Exception {
        Path logs = temporaryDirectory.resolve("logs");
        Files.createDirectories(logs);
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR3\n" +
                "spring.datasource.username: HR3\n" +
                "spring.datasource.password: hidden-secret\n" +
                "logging.file.path: " + logs.toString().replace("\\", "\\\\") + "\n")
                .getBytes(StandardCharsets.UTF_8));

        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        Response missingCsrf = request("PUT", "/api/init/project",
                "{\"applicationName\":\"HR3\",\"middlewareType\":\"TOMCAT\",\"databaseType\":\"DM\",\"redisEnabled\":false,\"interfaceEnabled\":false}",
                cookie, null);
        assertThat(missingCsrf.status).isEqualTo(403);

        Response project = request("PUT", "/api/init/project",
                "{\"applicationName\":\"HR3\",\"middlewareType\":\"TOMCAT\",\"databaseType\":\"DM\",\"redisEnabled\":false,\"interfaceEnabled\":false}",
                cookie, csrf);
        assertThat(project.status).isEqualTo(200);

        String detectBody = JSON.writeValueAsString(Collections.singletonMap("path", application.toString()));
        Response detection = request("POST", "/api/init/application/detect", detectBody, cookie, csrf);
        assertThat(detection.status).isEqualTo(200);
        assertThat(detection.body).contains("HR3").doesNotContain("hidden-secret");

        Response draft = request("GET", "/api/init/draft", null, cookie, null);
        assertThat(draft.status).isEqualTo(200);
        assertThat(draft.body).contains("selectedDatabaseId").doesNotContain("hidden-secret");
    }

    @Test
    void completesInitializationThroughProtectedApiWithoutReturningSecuritySecrets() throws Exception {
        Path logs = temporaryDirectory.resolve("logs");
        Files.createDirectories(logs);
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR3\n" +
                "spring.datasource.username: HR3\n" +
                "spring.datasource.password: db-secret\n" +
                "logging.file.path: " + logs.toString().replace("\\", "\\\\") + "\n")
                .getBytes(StandardCharsets.UTF_8));

        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");
        request("PUT", "/api/init/project",
                "{\"applicationName\":\"HR3\",\"middlewareType\":\"OTHER\",\"databaseType\":\"DM\",\"redisEnabled\":false,\"interfaceEnabled\":false}",
                cookie, csrf);
        request("POST", "/api/init/application/detect",
                JSON.writeValueAsString(Collections.singletonMap("path", application.toString())), cookie, csrf);

        Path work = temporaryDirectory.resolve("work");
        Map<String, String> paths = new java.util.LinkedHashMap<String, String>();
        paths.put("uploadDirectory", work.resolve("uploads").toString());
        paths.put("backupDirectory", work.resolve("backups").toString());
        paths.put("packageDirectory", work.resolve("packages").toString());
        paths.put("injectionDirectory", work.resolve("injected").toString());
        Map<String, Object> pathsWithReadOnlyState = new java.util.LinkedHashMap<String, Object>(paths);
        pathsWithReadOnlyState.put("workDirectoriesVerified", false);
        pathsWithReadOnlyState.put("tomcatVerified", false);
        Response pathResult = request("PUT", "/api/init/paths", JSON.writeValueAsString(pathsWithReadOnlyState), cookie, csrf);
        assertThat(pathResult.status).isEqualTo(200);

        String completion = "{\"secondaryPassword\":\"secondary-secret\"," +
                "\"secondaryPasswordConfirmation\":\"secondary-secret\"," +
                "\"securityQuestion\":\"项目名称\",\"securityAnswer\":\"HR3\"}";
        Response blocked = request("POST", "/api/init/complete", completion, cookie, null);
        assertThat(blocked.status).isEqualTo(403);

        Response completed = request("POST", "/api/init/complete", completion, cookie, csrf);
        assertThat(completed.status).isEqualTo(200);
        assertThat(completed.json().get("state")).isEqualTo("READY");
        assertThat(completed.body).doesNotContain("secondary-secret").doesNotContain("db-secret");

        Response bootstrap = request("GET", "/api/bootstrap", null, cookie, null);
        assertThat(bootstrap.json().get("initializationState")).isEqualTo("READY");
    }

    @Test
    void unlocksOnlyTheCurrentBrowserWindowAndSupportsActiveLock() throws Exception {
        config.setInitializationState("READY");
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        Response missingCsrf = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, null);
        assertThat(missingCsrf.status).isEqualTo(403);

        Response rejected = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"wrong\"}", cookie, csrf);
        assertThat(rejected.status).isEqualTo(401);
        assertThat(rejected.body).contains("二级密码错误");

        Response granted = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        assertThat(granted.status).isEqualTo(200);
        String unlockToken = (String) granted.json().get("unlockToken");
        assertThat(unlockToken).isNotBlank();

        assertThat(requestWithUnlockToken("GET", "/api/security/unlock?windowId=window-a",
                null, cookie, null, unlockToken).json().get("unlocked")).isEqualTo(true);
        assertThat(requestWithUnlockToken("GET", "/api/security/unlock?windowId=window-b",
                null, cookie, null, unlockToken).json().get("unlocked")).isEqualTo(false);

        Response locked = requestWithUnlockToken("POST", "/api/security/lock",
                "{\"windowId\":\"window-a\"}", cookie, csrf, unlockToken);
        assertThat(locked.status).isEqualTo(204);
        assertThat(requestWithUnlockToken("GET", "/api/security/unlock?windowId=window-a",
                null, cookie, null, unlockToken).json().get("unlocked")).isEqualTo(false);
    }

    @Test
    void blocksSecondaryUnlockUntilInitializationIsReady() throws Exception {
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        Response blocked = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}",
                login.cookie(), (String) login.json().get("csrfToken"));

        assertThat(blocked.status).isEqualTo(409);
        assertThat(blocked.body).contains("请先完成工作台初始化");
    }

    @Test
    void exposesTheRecoveryQuestionAndResetsTheSecondaryPassword() throws Exception {
        config.setInitializationState("READY");
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        Response question = request("GET", "/api/security/recovery-question", null, cookie, null);
        assertThat(question.status).isEqualTo(200);
        assertThat(question.json().get("question")).isEqualTo("项目名称");
        assertThat(question.body).doesNotContain("HR3");

        String resetBody = "{\"answer\":\"HR3\",\"newPassword\":\"new-secondary\"," +
                "\"confirmation\":\"new-secondary\"}";
        assertThat(request("POST", "/api/security/reset", resetBody, cookie, null).status).isEqualTo(403);
        assertThat(request("POST", "/api/security/reset",
                resetBody.replace("HR3", "wrong"), cookie, csrf).status).isEqualTo(401);
        assertThat(request("POST", "/api/security/reset", resetBody, cookie, csrf).status).isEqualTo(204);

        assertThat(request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf).status)
                .isEqualTo(401);
        assertThat(request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"new-secondary\"}", cookie, csrf).status)
                .isEqualTo(200);
    }

    @Test
    void previewsAndProtectsLogCleanupOperations() throws Exception {
        config.setInitializationState("READY");
        Path archive = java.nio.file.Paths.get(config.getInitialization().getLogDirectory())
                .resolve("error").resolve("longshine.error.2026-06-01.0.log");
        Files.write(archive, "old log".getBytes(StandardCharsets.UTF_8));
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");

        assertThat(request("GET", "/api/logs/cleanup", null, cookie, null).status).isEqualTo(200);
        Response preview = request("POST", "/api/logs/cleanup/app/preview",
                "{\"retentionDays\":60}", cookie, csrf);
        assertThat(preview.status).isEqualTo(200);
        assertThat(preview.body).contains("longshine.error.2026-06-01.0.log");

        Response locked = request("PUT", "/api/logs/cleanup/app/rule",
                "{\"enabled\":true,\"retentionDays\":60,\"dailyTime\":\"01:00\"}", cookie, csrf);
        assertThat(locked.status).isEqualTo(403);

        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        String token = (String) grant.json().get("unlockToken");
        assertThat(requestWithUnlockToken("PUT", "/api/logs/cleanup/app/rule",
                "{\"enabled\":true,\"retentionDays\":60,\"dailyTime\":\"01:00\"}",
                cookie, csrf, token).status).isEqualTo(200);
        assertThat(requestWithUnlockToken("POST", "/api/logs/cleanup/app/run",
                "{\"retentionDays\":60,\"confirmed\":false}", cookie, csrf, token).status).isEqualTo(400);
        assertThat(requestWithUnlockToken("POST", "/api/logs/cleanup/app/run",
                "{\"retentionDays\":60,\"confirmed\":true}", cookie, csrf, token).status).isEqualTo(200);
        assertThat(archive).doesNotExist();

        Response recordPage = request("GET", "/api/records?module=LOGS&result=SUCCEEDED", null, cookie, null);
        assertThat(recordPage.status).isEqualTo(200);
        assertThat(recordPage.body).contains("保存清理设置", "立即清理", "admin");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recordRows = (List<Map<String, Object>>) recordPage.json().get("records");
        String recordId = null;
        for (Map<String, Object> row : recordRows) {
            if ("立即清理".equals(row.get("operation"))) recordId = (String) row.get("id");
        }
        assertThat(recordId).isNotBlank();
        assertThat(request("GET", "/api/records/" + recordId, null, cookie, null).body)
                .contains("releasedBytes", "删除过期文件");
        Response export = request("GET", "/api/records/export?module=LOGS", null, cookie, null);
        assertThat(export.status).isEqualTo(200);
        assertThat(export.contentType).startsWith("text/csv");
    }

    private Response request(String method, String path, String body, String cookie, String csrf) throws Exception {
        return requestWithUnlockToken(method, path, body, cookie, csrf, null);
    }

    private Response requestWithForwardedProto(String method, String path, String body, String forwardedProto) throws Exception {
        return read(open(method, path, body, null, null, null, forwardedProto));
    }

    private Response requestWithUnlockToken(String method, String path, String body, String cookie,
                                            String csrf, String unlockToken) throws Exception {
        return read(open(method, path, body, cookie, csrf, unlockToken, null));
    }

    private HttpURLConnection open(String method, String path, String body, String cookie,
                                   String csrf, String unlockToken, String forwardedProto) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + path).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(3000);
        connection.setRequestProperty("Accept", "application/json");
        if (cookie != null) {
            connection.setRequestProperty("Cookie", cookie);
        }
        if (csrf != null) {
            connection.setRequestProperty("X-CSRF-Token", csrf);
        }
        if (unlockToken != null) {
            connection.setRequestProperty("X-Unlock-Token", unlockToken);
            connection.setRequestProperty("X-Browser-Window-Id", "window-a");
        }
        if (forwardedProto != null) {
            connection.setRequestProperty("X-Forwarded-Proto", forwardedProto);
        }
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            connection.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        }
        return connection;
    }

    private Response read(HttpURLConnection connection) throws Exception {
        int status = connection.getResponseCode();
        InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        String responseBody = stream == null ? "" : readAll(stream);
        return new Response(status, responseBody, connection.getHeaderField("Set-Cookie"),
                connection.getHeaderField("Content-Type"), connection.getHeaderField("Content-Security-Policy"),
                connection.getHeaderField("Referrer-Policy"), connection.getHeaderField("Permissions-Policy"));
    }

    private static String readAll(InputStream stream) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        int read;
        while ((read = stream.read(buffer)) >= 0) {
            output.write(buffer, 0, read);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class Response {
        private final int status;
        private final String body;
        private final String setCookie;
        private final String contentType;
        private final String contentSecurityPolicy;
        private final String referrerPolicy;
        private final String permissionsPolicy;

        private Response(int status, String body, String setCookie, String contentType,
                         String contentSecurityPolicy, String referrerPolicy, String permissionsPolicy) {
            this.status = status;
            this.body = body;
            this.setCookie = setCookie;
            this.contentType = contentType;
            this.contentSecurityPolicy = contentSecurityPolicy;
            this.referrerPolicy = referrerPolicy;
            this.permissionsPolicy = permissionsPolicy;
        }

        private Map<String, Object> json() throws Exception {
            return JSON.readValue(body, new TypeReference<Map<String, Object>>() { });
        }

        private String cookie() {
            return setCookie == null ? null : setCookie.split(";", 2)[0];
        }
    }
}
