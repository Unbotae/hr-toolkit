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
import com.hrtoolkit.console.features.initialization.ConfigurationDriftService;
import com.hrtoolkit.console.features.initialization.InitializationDependencyVerifier;
import com.hrtoolkit.console.features.initialization.InitializationModuleKey;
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
import com.hrtoolkit.console.platform.usage.UsageJournal;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.features.terminal.TerminalProcess;
import com.hrtoolkit.console.features.terminal.TerminalService;
import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.SecondaryPasswordRecoveryService;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.auth.LoginPasswordRecoveryService;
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
import java.net.Socket;
import java.net.ServerSocket;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class ToolkitHttpServerTest {
    @Test
    void recoversLoginPasswordWithoutLoginAndInvalidatesOldSessions() throws Exception {
        config.setInitializationState("READY");
        Response loggedIn = request("POST", "/api/auth/login", "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        Response question = request("POST", "/api/auth/recovery/question", "{\"username\":\"admin\"}", null, null);
        assertThat(question.status).isEqualTo(200);
        assertThat(question.body).contains("项目名称").doesNotContain("HR3");
        Response denied = request("POST", "/api/auth/recovery/verify", "{\"username\":\"admin\",\"answer\":\"wrong\"}", null, null);
        assertThat(denied.status).isEqualTo(401);
        Response verified = request("POST", "/api/auth/recovery/verify", "{\"username\":\"admin\",\"answer\":\"HR3\"}", null, null);
        assertThat(verified.status).isEqualTo(200);
        String token = new ObjectMapper().readTree(verified.body).path("resetToken").asText();
        assertThat(token).isNotBlank();
        String body = "{\"username\":\"admin\",\"resetToken\":\"" + token + "\",\"newPassword\":\"replacement-secret\",\"confirmation\":\"replacement-secret\"}";
        assertThat(request("POST", "/api/auth/recovery/reset", body, null, null).status).isEqualTo(204);
        assertThat(request("GET", "/api/bootstrap", null, loggedIn.cookie(), null).json().get("authenticated")).isEqualTo(false);
        assertThat(request("POST", "/api/auth/recovery/reset", body, null, null).status).isEqualTo(401);
        assertThat(request("POST", "/api/auth/login", "{\"username\":\"admin\",\"password\":\"secret\"}", null, null).status).isEqualTo(401);
        assertThat(request("POST", "/api/auth/login", "{\"username\":\"admin\",\"password\":\"replacement-secret\"}", null, null).status).isEqualTo(200);
        assertThat(new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml")).load().getLogin().getPassword()).isEqualTo("replacement-secret");
    }

    @Test
    void loginRecoveryRequiresInitializationAndLimitsAnswerAttemptsWithoutCookies() throws Exception {
        assertThat(request("POST", "/api/auth/recovery/question", "{\"username\":\"admin\"}", null, null).status).isEqualTo(409);
        config.setInitializationState("READY");
        assertThat(request("POST", "/api/auth/recovery/reset", "{\"username\":\"admin\",\"resetToken\":\"fake\",\"newPassword\":\"replacement-secret\",\"confirmation\":\"replacement-secret\"}", null, null).status).isEqualTo(401);
        for (int attempt = 0; attempt < 4; attempt++) {
            assertThat(request("POST", "/api/auth/recovery/verify", "{\"username\":\"admin\",\"answer\":\"wrong\"}", null, null).status).isEqualTo(401);
        }
        assertThat(request("POST", "/api/auth/recovery/verify", "{\"username\":\"admin\",\"answer\":\"wrong\"}", null, null).status).isEqualTo(429);
        assertThat(request("POST", "/api/auth/recovery/verify", "{\"username\":\"admin\",\"answer\":\"HR3\"}", null, null).status).isEqualTo(429);
    }
    private static final ObjectMapper JSON = new ObjectMapper();

    private ToolkitHttpServer server;
    private SecondaryUnlockService unlocks;
    private ToolkitConfig config;
    private NotificationService notifications;
    private String origin;
    private DmBackupRuntime.VerificationRequest backupVerificationRequest;
    private final SqlFixture sqlFixture = new SqlFixture();
    private String clonedInstanceId;
    private int requestedPort;
    private boolean includeConfigurationDrift;
    @TempDir
    Path temporaryDirectory;

    @Test
    void usageTrackingKeepsMalformedUriValidationInsideExistingErrorHandling() throws Exception {
        try(Socket socket=new Socket("127.0.0.1",new URL(origin).getPort())){
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(("GET /hr-toolkit/api/files/%GG HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            assertThat(readAll(socket.getInputStream())).startsWith("HTTP/1.1 400").contains("VALIDATION_ERROR");
        }
        assertThat(usageEvents()).isEmpty();
    }

    @Test
    void usageDoesNotConfuseSuccessfulHttpResponseWithFailedModuleVerification() throws Exception {
        config.setInitializationState("DRAFT");config.getInitialization().setBindingVerified(true);
        Response login=request("POST","/api/auth/login","{\"username\":\"admin\",\"password\":\"secret\"}",null,null);
        String csrf=(String)login.json().get("csrfToken");
        Response verified=request("POST","/api/init/modules/MIDDLEWARE/verify",
                "{\"paths\":{\"tomcatHome\":\"/missing-usage-fixture\"}}",login.cookie(),csrf);
        assertThat(verified.status).isEqualTo(200);
        assertThat(config.getInitialization().getModules().get("MIDDLEWARE").getStatus()).isEqualTo("FAILED");
        for(int i=0;i<100&&usageEvents().isEmpty();i++)Thread.sleep(10);
        assertThat(usageEvents()).hasSize(1);
        assertThat(usageEvents().get(0).get("result")).isEqualTo("FAILED");
    }

    @Test
    void journalsActualSqlOutcomesOnceAcrossAsyncWorkersWithoutSqlOrResultContents() throws Exception {
        String[] auth = terminalAuth();
        assertThat(terminalRequest(auth, "/execute", "{\"sql\":\"SELECT 'private-profile-value' FROM HR_TOOLKIT_TEST\",\"pageSize\":50}").status).isEqualTo(200);
        assertThat(terminalRequest(auth, "/execute", "{\"sql\":\"FAIL_RUNTIME\",\"pageSize\":50}").status).isEqualTo(200);
        for (int i=0;i<3;i++) requestWithUnlockToken("GET", "/api/database/terminal", null, auth[0],auth[1],auth[2]);
        String text = usageText();
        assertThat(text).doesNotContain("SELECT", "private-profile-value", "fixture-runtime-secret", "db-secret-value", "secondary-secret");
        List<Map<String,Object>> events = usageEvents();
        List<Map<String,Object>> sql = events.stream().filter(e -> "执行 SQL".equals(e.get("action")))
                .collect(java.util.stream.Collectors.toList());
        assertThat(sql).hasSize(2);
        assertThat(sql).extracting(e -> e.get("result")).containsExactly("SUCCEEDED", "FAILED");
        assertThat(sql).allSatisfy(e -> assertThat(e.get("recordId")).isNotNull());
    }

    @Test
    void journalsCompletedLogSearchButNotPollingOrPrivateSearchTerms() throws Exception {
        Response login=request("POST","/api/auth/login","{\"username\":\"admin\",\"password\":\"secret\"}",null,null);
        String csrf=(String)login.json().get("csrfToken");
        Path log=temporaryDirectory.resolve("application-logs/error/longshine.error.2026-10-15.0.log");
        Files.write(log,"private-search-name\n".getBytes(StandardCharsets.UTF_8));
        Response started=request("POST","/api/logs/search","{\"type\":\"error\",\"dateFrom\":\"2026-10-15\",\"dateTo\":\"2026-10-16\",\"keyword\":\"private-search-name\"}",login.cookie(),csrf);
        assertThat(started.status).isEqualTo(200);
        String id=JSON.readTree(started.body).path("id").asText();
        for(int i=0;i<80;i++){
            request("GET","/api/logs/search/"+id,null,login.cookie(),null);
            if(usageText().contains("检索日志"))break;
            Thread.sleep(20);
        }
        for(int i=0;i<3;i++)request("GET","/api/logs/search/"+id,null,login.cookie(),null);
        assertThat(usageEvents()).hasSize(1);
        assertThat(usageText()).contains("SUCCEEDED","matchedCount").doesNotContain("private-search-name");
    }

    private String usageText() throws Exception {
        Path dir=temporaryDirectory.resolve("usage");if(!Files.isDirectory(dir))return "";
        StringBuilder text=new StringBuilder();
        try(java.util.stream.Stream<Path> files=Files.list(dir)){
            for(Path file:files.sorted().collect(java.util.stream.Collectors.toList()))
                if(file.toString().endsWith(".jsonl"))text.append(new String(Files.readAllBytes(file),StandardCharsets.UTF_8));
        }
        return text.toString();
    }
    private List<Map<String,Object>> usageEvents() throws Exception {
        List<Map<String,Object>> events=new java.util.ArrayList<Map<String,Object>>();
        for(String line:usageText().split("\n"))if(!line.isEmpty())events.add(JSON.readValue(line,new TypeReference<Map<String,Object>>(){}));
        return events;
    }

    @Test
    void usesDistinctCookiesForIndependentConsoleInstallations() throws Exception {
        Response first = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String firstName = first.cookie().split("=", 2)[0];
        server.close();
        startServer();
        Response second = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        assertThat(second.cookie().split("=", 2)[0]).isNotEqualTo(firstName);
    }

    @Test
    void firstRunBackupModuleUsesNativeVerificationAndRetainsFailuresWithoutRequiringSecondaryUnlock() throws Exception {
        config.setInitializationState("DRAFT");
        config.getInitialization().setBindingVerified(true);
        config.getInitialization().setDatabaseType("DM");
        config.getInitialization().setDatabaseVerified(true);
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String csrf = (String) login.json().get("csrfToken");
        Map<String, Object> input = new java.util.LinkedHashMap<String, Object>();
        input.put("host", "10.0.0.8"); input.put("sshPort", 2222); input.put("username", "dmdba");
        input.put("password", "fixture-rejected"); input.put("installationDirectory", "/dm");
        input.put("remoteDirectory", "/remote"); input.put("localDirectory", temporaryDirectory.resolve("first-backups").toString());
        Response failed = request("POST", "/api/init/modules/BACKUP/verify",
                JSON.writeValueAsString(java.util.Collections.singletonMap("backup", input)), login.cookie(), csrf);
        assertThat(failed.status).isEqualTo(200);
        assertThat(config.getInitialization().getModules().get("BACKUP").getStatus()).isEqualTo("FAILED");
        assertThat(backupVerificationRequest).isNotNull();
        input.put("password", "fixture-only");
        Response passed = request("POST", "/api/init/modules/BACKUP/verify",
                JSON.writeValueAsString(java.util.Collections.singletonMap("backup", input)), login.cookie(), csrf);
        assertThat(passed.status).isEqualTo(200);
        assertThat(config.getInitialization().getModules().get("BACKUP").getStatus()).isEqualTo("PASSED");
        assertThat(config.getDatabaseBackup().isVerified()).isTrue();
        assertThat(config.getDatabaseBackup().getDexpPath()).isEqualTo("/dm/bin/dexp");
        assertThat(config.getDatabaseBackup().getDimpPath()).isEqualTo("/dm/bin/dimp");
        assertThat(backupVerificationRequest.getPort()).isEqualTo(2222);
        assertThat(config.getInitializationState()).isEqualTo("DRAFT");
        assertThat(passed.body).doesNotContain("fixture-only", "fixture-rejected");
    }

    @Test
    void forwardsTheDmInstallationDirectoryForNativeToolDiscovery() throws Exception {
        config.setInitializationState("READY");
        config.getInitialization().setDatabaseType("DM");
        config.getInitialization().setDatabaseVerified(true);
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String csrf = (String) login.json().get("csrfToken");
        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", login.cookie(), csrf);
        Map<String, Object> input = new java.util.LinkedHashMap<String, Object>();
        input.put("host", "10.0.0.8"); input.put("sshPort", 22); input.put("username", "dmdba");
        input.put("password", "fixture-only"); input.put("installationDirectory", "/dm");
        input.put("remoteDirectory", "/remote"); input.put("localDirectory", temporaryDirectory.resolve("backups").toString());
        Response result = requestWithUnlockToken("POST", "/api/database/backup/verify", JSON.writeValueAsString(input),
                login.cookie(), csrf, (String) grant.json().get("unlockToken"));
        assertThat(result.status).isEqualTo(200);
        assertThat(backupVerificationRequest.getInstallationDirectory()).isEqualTo("/dm");
        assertThat(result.body).contains("/dm/bin/dexp");
        assertThat(config.getDatabaseBackup().getDimpPath()).isEqualTo("/dm/bin/dimp");
    }

    @Test
    void initializedInstallationCannotUseFirstRunEndpointsToBypassSecondaryUnlock() throws Exception {
        config.setInitializationState("READY");
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie();
        String csrf = (String) login.json().get("csrfToken");
        for (String route : new String[]{"/api/init/bind", "/api/init/modules/DATABASE/verify", "/api/init/modules/BACKUP/verify",
                "/api/init/modules/DATABASE/skip", "/api/init/modules/complete", "/api/init/application/detect",
                "/api/init/application/select", "/api/init/complete"}) {
            assertThat(request("POST", route, "{}", cookie, csrf).status).as(route).isEqualTo(403);
        }
        for (String route : new String[]{"/api/init/project", "/api/init/paths"}) {
            assertThat(request("PUT", route, "{}", cookie, csrf).status).as(route).isEqualTo(403);
        }
        assertThat(config.getInitializationState()).isEqualTo("READY");
    }

    @BeforeEach
    void startServer() throws Exception {
        config = ToolkitConfig.defaults();
        if (clonedInstanceId != null) config.setInstanceId(clonedInstanceId);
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
        ConfigurationDriftService configurationDrift = includeConfigurationDrift
                ? new ConfigurationDriftService(config, configStore, new ApplicationConfigDetector(),
                    new InitializationDependencyVerifier() {
                        @Override public void verifyDatabase(ToolkitConfig.Database database) { }
                        @Override public void verifyRedis(ToolkitConfig.Redis redis) { }
                    }, notifications, Instant::now) : null;
        if (configurationDrift != null) {
            capabilities = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"), configurationDrift);
        }
        UsageJournal usage = new UsageJournal(temporaryDirectory.resolve("usage"), config);
        LogCenterService logs = new LogCenterService(config, usage);
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(workDirectory.resolve("records")), usage);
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
        FileTransferService files = new FileTransferService(records, Instant::now, workDirectory);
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
        DatabaseTerminalService databaseTerminal = new DatabaseTerminalService(config,
                (database, username, password) -> sqlFixture.connection(), records, Instant::now,
                workDirectory.resolve("database-terminal"));
        DatabaseBackupService databaseBackup = new DatabaseBackupService(config, configStore, workDirectory,
                new DmBackupRuntime() {
                    @Override public Verification verifyAndInstallKey(VerificationRequest request) throws Exception {
                        backupVerificationRequest = request;
                        if ("fixture-rejected".equals(request.getPassword())) throw new IllegalArgumentException("SSH authentication failed");
                        Files.createDirectories(request.getPrivateKeyPath().getParent());
                        Files.write(request.getPrivateKeyPath(), "key".getBytes(StandardCharsets.UTF_8));
                        return new Verification("Linux", "DM8", request.getInstallationDirectory() == null ? request.getDexpPath() : request.getInstallationDirectory() + "/bin/dexp",
                                request.getInstallationDirectory() == null ? request.getDimpPath() : request.getInstallationDirectory() + "/bin/dimp");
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
                "127.0.0.1", requestedPort, "/hr-toolkit", config, sessions, unlocks, recovery, hostProbe, initialization,
                capabilities, metrics, hostEnvironment, components, notifications, logs, logCleanup, records,
                middleware, files, terminal, databaseUpgrade, databaseTerminal, databaseBackup, packageUpgrade,
                platformSettings, configurationDrift, 1, 1);
        server.setUsageJournal(usage);
        server.setLoginPasswordRecovery(new LoginPasswordRecoveryService(config, configStore, hasher, sessions, unlocks, Instant::now));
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
    void clonedIdentityUsesActualPortAndFixedPortRestartKeepsCookieName() throws Exception {
        Response first = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String firstName = first.cookie().split("=", 2)[0];
        int firstPort = new URL(origin).getPort();
        clonedInstanceId = config.getInstanceId();
        int otherPort;
        try (ServerSocket reservation = new ServerSocket(0)) { otherPort = reservation.getLocalPort(); }
        server.close(); requestedPort = otherPort; startServer();
        Response clone = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cloneName = clone.cookie().split("=", 2)[0];
        assertThat(otherPort).isNotEqualTo(firstPort);
        assertThat(cloneName).isNotEqualTo(firstName).endsWith("_" + otherPort);
        server.close(); startServer();
        Response restarted = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        assertThat(restarted.cookie().split("=", 2)[0]).isEqualTo(cloneName);
    }

    @Test
    void singleEventLoopServesStatusAndCancelWhileSqlIsBlocked() throws Exception {
        String[] auth = terminalAuth();
        SqlBlock block = sqlFixture.block("UPDATE HR_TOOLKIT_TEST SET X=1");
        ExecutorService requests = Executors.newSingleThreadExecutor();
        try {
            Future<Response> execution = requests.submit(() -> terminalRequest(auth, "/execute",
                    "{\"sql\":\"UPDATE HR_TOOLKIT_TEST SET X=1\",\"pageSize\":50}"));
            assertThat(block.started.await(3, TimeUnit.SECONDS)).isTrue();
            Response status = requestWithUnlockToken("GET", "/api/database/terminal", null, auth[0], auth[1], auth[2]);
            assertThat(status.status).isEqualTo(200);
            assertThat(status.body).contains("\"executing\":true");
            assertThat(request("GET", "/api/health", null, null, null).status).isEqualTo(200);
            assertThat(terminalRequest(auth, "/cancel", "{}").status).isEqualTo(200);
            Response result = execution.get(3, TimeUnit.SECONDS);
            assertThat(result.status).isEqualTo(200);
            assertThat(result.body).contains("\"status\":\"FAILED\"", "\"canceled\":true");
            assertThat(block.thread).doesNotContain("nioEventLoop");
        } finally { block.release.countDown(); requests.shutdownNow(); }
    }

    @Test
    void resultPageAcceptsAnOptionalSizeWithoutExecutingSqlAgainAndKeepsLegacyCalls() throws Exception {
        sqlFixture.queryRows = 124;
        String[] auth = terminalAuth();
        Response executed = terminalRequest(auth, "/execute", "{\"sql\":\"SELECT ID FROM HR_TOOLKIT_TEST\",\"pageSize\":50}");
        assertThat(executed.status).isEqualTo(200);
        String id = JSON.readTree(executed.body).path("result").path("id").asText();
        String path = "/api/database/terminal/results/" + id;
        assertThat(requestWithUnlockToken("GET", path + "?page=2", null, auth[0], auth[1], auth[2]).status).isEqualTo(200);
        Response third = requestWithUnlockToken("GET", path + "?page=3", null, auth[0], auth[1], auth[2]);
        assertThat(JSON.readTree(third.body).path("result").path("rows").size()).isEqualTo(24);

        Response resized = requestWithUnlockToken("GET", path + "?page=1&pageSize=100", null, auth[0], auth[1], auth[2]);
        assertThat(resized.status).isEqualTo(200);
        com.fasterxml.jackson.databind.JsonNode result = JSON.readTree(resized.body).path("result");
        assertThat(result.path("pageSize").asInt()).isEqualTo(100);
        assertThat(result.path("rows").size()).isEqualTo(100);
        assertThat(result.path("id").asText()).isEqualTo(id);
        for (String size : new String[]{"0", "51", "", "null", "abc", "2147483648"}) {
            Response invalid = requestWithUnlockToken("GET", path + "?page=1&pageSize=" + size,
                    null, auth[0], auth[1], auth[2]);
            assertThat(invalid.status).as(size).isEqualTo(400);
        }
        Response legacy = requestWithUnlockToken("GET", path + "?page=2", null, auth[0], auth[1], auth[2]);
        assertThat(legacy.status).isEqualTo(200);
        assertThat(JSON.readTree(legacy.body).path("result").path("pageSize").asInt()).isEqualTo(100);
        assertThat(JSON.readTree(legacy.body).path("result").path("rows").size()).isEqualTo(24);
        assertThat(sqlFixture.executions).hasValue(1);
    }

    @Test
    void boundedSqlPoolRejectsWithoutRunningOnEventLoopAndMapsWorkerExceptions() throws Exception {
        String[] first = terminalAuth(), second = terminalAuth();
        SqlBlock block = sqlFixture.block("UPDATE HR_TOOLKIT_TEST SET X=2");
        ExecutorService requests = Executors.newSingleThreadExecutor();
        try {
            Future<Response> execution = requests.submit(() -> terminalRequest(first, "/execute",
                    "{\"sql\":\"UPDATE HR_TOOLKIT_TEST SET X=2\",\"pageSize\":50}"));
            assertThat(block.started.await(3, TimeUnit.SECONDS)).isTrue();
            Response busy = terminalRequest(second, "/execute", "{\"sql\":\"UPDATE HR_TOOLKIT_TEST SET X=3\",\"pageSize\":50}");
            assertThat(busy.status).isEqualTo(503);
            assertThat(sqlFixture.executions.get()).isEqualTo(1);
            assertThat(terminalRequest(first, "/disconnect", "{}").status).isEqualTo(400);
            assertThat(terminalRequest(first, "/cancel", "{}").status).isEqualTo(200);
            assertThat(execution.get(3, TimeUnit.SECONDS).status).isEqualTo(200);
        } finally { block.release.countDown(); requests.shutdownNow(); }
        // A fresh connection also proves that the rejected task was not queued for later execution.
        String[] next = terminalAuth();
        Response badInput = terminalRequest(next, "/execute", "{\"sql\":\"\",\"pageSize\":50}");
        assertThat(badInput.status).isEqualTo(400);
        Response failure = terminalRequest(next, "/execute", "{\"sql\":\"FAIL_RUNTIME\",\"pageSize\":50}");
        assertThat(failure.status).isEqualTo(200);
        assertThat(failure.body).contains("\"status\":\"FAILED\"", "fixture-runtime-secret");
        assertThat(sqlFixture.executions.get()).isEqualTo(2);
    }

    @Test
    void sqlAuditWriteFailureMapsToInternalErrorWithoutFalsifyingDriverResult() throws Exception {
        String[] auth = terminalAuth();
        Path failure = Files.createDirectories(temporaryDirectory.resolve("work/records/records.json.tmp"));
        try {
            Response result = terminalRequest(auth, "/execute", "{\"sql\":\"UPDATE HR_TOOLKIT_TEST SET X=7\",\"pageSize\":50}");
            assertThat(result.status).isEqualTo(500);
            assertThat(result.body).contains("INTERNAL_ERROR").doesNotContain(temporaryDirectory.toString());
            try (java.util.stream.Stream<Path> markers = Files.list(temporaryDirectory.resolve("work/database-terminal/active-sql"))) {
                assertThat(markers.count()).isEqualTo(1L);
            }
        } finally { Files.delete(failure); }
    }

    @Test
    void databaseRelationsRequiresWindowUnlockBeforeReadingMetadata() throws Exception {
        String[] auth=terminalAuth();
        assertThat(request("GET","/api/database/relations?query=A01",null,auth[0],auth[1]).status).isEqualTo(403);
    }

    @Test void databaseRelationsKeepsMetadataOffEventLoopsAndHidesConnectionSecrets() throws Exception {
        String[] auth=terminalAuth();config.getInitialization().getDatabase().setType("dm");
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        server.setDatabaseRelations(new com.hrtoolkit.console.features.database.relations.DatabaseRelationsService(config,(db,user,password)->{
            entered.countDown();release.await();throw new java.sql.SQLException("password=private");
        }));
        ExecutorService requests=Executors.newSingleThreadExecutor();
        try {
            Future<Response> inspection=requests.submit(()->requestWithUnlockToken("GET","/api/database/relations?query=A01",null,auth[0],auth[1],auth[2]));
            assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(request("GET","/api/health",null,null,null).status).isEqualTo(200);
            release.countDown();Response failed=inspection.get(3,TimeUnit.SECONDS);
            assertThat(failed.status).isEqualTo(400);assertThat(failed.body).doesNotContain("password=private");
        }finally{release.countDown();requests.shutdownNow();}
    }

    @Test void databaseRelationsRejectsUnboundedOrMalformedQueryOptions() throws Exception {
        String[] auth=terminalAuth();config.getInitialization().getDatabase().setType("dm");
        server.setDatabaseRelations(new com.hrtoolkit.console.features.database.relations.DatabaseRelationsService(config,(db,user,password)->{throw new AssertionError("Must not connect");}));
        for(String option:new String[]{"depth=0","depth=4","depth=invalid","refresh=invalid","candidates=invalid","analysis=invalid","analysis=update&depth=7","analysis=update&depth=0"})
            assertThat(requestWithUnlockToken("GET","/api/database/relations?"+option,null,auth[0],auth[1],auth[2]).status).as(option).isEqualTo(400);
    }

    @Test void relationContextChecksDoNotCreateOperationRecordsOrConnectToDatabase() throws Exception {
        String[] auth=terminalAuth();config.getInitialization().getDatabase().setType("dm");
        server.setDatabaseRelations(new com.hrtoolkit.console.features.database.relations.DatabaseRelationsService(config,(db,user,password)->{throw new AssertionError("Context check must not connect");}));
        for(int i=0;i<3;i++) {
            Response response=requestWithUnlockToken("GET","/api/database/relations?query=",null,auth[0],auth[1],auth[2]);
            assertThat(response.status).isEqualTo(200);
            assertThat(response.json()).containsEntry("databaseType","DM");
        }
        config.getInitialization().getDatabase().setType("mysql");
        Response mysql=requestWithUnlockToken("GET","/api/database/relations?query=",null,auth[0],auth[1],auth[2]);
        assertThat(mysql.status).isEqualTo(200);
        assertThat(mysql.json()).containsEntry("databaseType","MYSQL");
        Response impact=requestWithUnlockToken("GET","/api/database/relations?query=&analysis=update&depth=6",null,auth[0],auth[1],auth[2]);
        assertThat(impact.status).isEqualTo(200);assertThat(impact.json()).containsEntry("analysis","update");
        assertThat(usageEvents()).noneMatch(event -> "数据库关系".equals(event.get("feature")));
    }

    @Test
    void sqlObserverKeepsSlowConnectionsOffHttpEventLoopsAndRequiresUnlock() throws Exception {
        String[] auth=terminalAuth();config.getInitialization().getDatabase().setType("dm");
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> workerName=new java.util.concurrent.atomic.AtomicReference<String>();
        server.setSqlDebug(new com.hrtoolkit.console.features.database.debug.SqlDebugService(config,(db,user,password)->{
            workerName.set(Thread.currentThread().getName());entered.countDown();release.await();throw new java.sql.SQLException("password=private");
        }));
        assertThat(request("GET","/api/database/debug",null,auth[0],auth[1]).status).isEqualTo(403);
        ExecutorService requests=Executors.newSingleThreadExecutor();
        try {
            Future<Response> observation=requests.submit(()->requestWithUnlockToken("POST","/api/database/debug","{\"action\":\"start\"}",auth[0],auth[1],auth[2]));
            assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(request("GET","/api/health",null,null,null).status).isEqualTo(200);
            assertThat(workerName.get()).startsWith("hr-toolkit-sql-observer");release.countDown();
            Response failed=observation.get(3,TimeUnit.SECONDS);assertThat(failed.status).isEqualTo(400);assertThat(failed.body).doesNotContain("password=private");
        }finally{release.countDown();requests.shutdownNow();}
    }

    @Test
    void pipelinedResponseWaitsForExecuteAndChannelDisconnectDoesNotCancelSql() throws Exception {
        String[] auth = terminalAuth();
        SqlBlock block = sqlFixture.block("UPDATE HR_TOOLKIT_TEST SET X=4");
        try (Socket socket = new Socket("127.0.0.1", new URL(origin).getPort())) {
            socket.setSoTimeout(3000);
            String body = "{\"sql\":\"UPDATE HR_TOOLKIT_TEST SET X=4\",\"pageSize\":50}";
            String pipeline = "POST /hr-toolkit/api/database/terminal/execute HTTP/1.1\r\nHost: localhost\r\n"
                    + "Cookie: " + auth[0] + "\r\nX-CSRF-Token: " + auth[1] + "\r\nX-Unlock-Token: " + auth[2]
                    + "\r\nX-Browser-Window-Id: window-a\r\nContent-Type: application/json\r\nContent-Length: "
                    + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body
                    + "GET /hr-toolkit/api/health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(pipeline.getBytes(StandardCharsets.UTF_8));
            assertThat(block.started.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(terminalRequest(auth, "/cancel", "{}").status).isEqualTo(200);
            String responses = readAll(socket.getInputStream());
            assertThat(responses.indexOf("\"canceled\":true")).isGreaterThan(0);
            assertThat(responses.indexOf("\"status\":\"UP\""))
                    .isGreaterThan(responses.indexOf("\"canceled\":true"));
        } finally { block.release.countDown(); }
        SqlBlock disconnected = sqlFixture.block("UPDATE HR_TOOLKIT_TEST SET X=5");
        try (Socket socket = new Socket("127.0.0.1", new URL(origin).getPort())) {
            String body = "{\"sql\":\"UPDATE HR_TOOLKIT_TEST SET X=5\",\"pageSize\":50}";
            String request = "POST /hr-toolkit/api/database/terminal/execute HTTP/1.1\r\nHost: localhost\r\nCookie: "
                    + auth[0] + "\r\nX-CSRF-Token: " + auth[1] + "\r\nX-Unlock-Token: " + auth[2]
                    + "\r\nX-Browser-Window-Id: window-a\r\nContent-Type: application/json\r\nContent-Length: "
                    + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            assertThat(disconnected.started.await(3, TimeUnit.SECONDS)).isTrue();
            socket.close();
            assertThat(disconnected.canceled).isFalse();
            assertThat(terminalRequest(auth, "/cancel", "{}").status).isEqualTo(200);
        } finally { disconnected.release.countDown(); }
        List<Map<String,Object>> cancellations=Collections.emptyList();
        for(int i=0;i<100;i++){
            cancellations=usageEvents().stream().filter(e->"请求停止 SQL".equals(e.get("action")))
                    .collect(java.util.stream.Collectors.toList());
            if(cancellations.size()>=2)break;
            Thread.sleep(10);
        }
        assertThat(cancellations).hasSize(2).allSatisfy(e->assertThat(e.get("result")).isEqualTo("SUCCEEDED"));
    }

    @Test
    void shutdownCancelsInFlightSqlBeforeClosingItsConnection() throws Exception {
        String[] auth = terminalAuth();
        SqlBlock block = sqlFixture.block("UPDATE HR_TOOLKIT_TEST SET X=6");
        ExecutorService requests = Executors.newSingleThreadExecutor();
        try {
            Future<Response> execution = requests.submit(() -> terminalRequest(auth, "/execute",
                    "{\"sql\":\"UPDATE HR_TOOLKIT_TEST SET X=6\",\"pageSize\":50}"));
            assertThat(block.started.await(3, TimeUnit.SECONDS)).isTrue();
            server.close();
            assertThat(block.finished.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(block.canceled).isTrue();
            assertThat(sqlFixture.closedWhileExecuting.get()).isZero();
            try {
                assertThat(execution.get(3, TimeUnit.SECONDS).status).isEqualTo(200);
            } catch (java.util.concurrent.ExecutionException exception) {
                assertThat(exception.getCause()).isInstanceOf(java.io.IOException.class);
            }
            try (java.util.stream.Stream<Path> markers = Files.list(temporaryDirectory.resolve("work/database-terminal/active-sql"))) {
                assertThat(markers.count()).isZero();
            }
        } finally { block.release.countDown(); requests.shutdownNow(); }
    }

    @Test
    void continuesClosingEveryResourceWhenUploadInterruptionAuditFails() throws Exception {
        FileTransferService files = field(server, "files", FileTransferService.class);
        TerminalService terminal = field(server, "terminal", TerminalService.class);
        ResourceMetricsService metrics = field(server, "metrics", ResourceMetricsService.class);
        DatabaseBackupService backups = field(server, "databaseBackup", DatabaseBackupService.class);
        io.netty.channel.EventLoopGroup workers = field(server, "workerGroup", io.netty.channel.EventLoopGroup.class);
        io.netty.channel.EventLoopGroup boss = field(server, "bossGroup", io.netty.channel.EventLoopGroup.class);
        metrics.start();
        ExecutorService metricScheduler = field(metrics, "scheduler", ExecutorService.class);
        ExecutorService terminalScheduler = field(terminal, "scheduler", ExecutorService.class);
        ExecutorService backupScheduler = field(backups, "scheduler", ExecutorService.class);
        ExecutorService searchExecutor = field(field(server, "logs", LogCenterService.class), "searchExecutor", ExecutorService.class);
        Path destination = Files.createDirectory(temporaryDirectory.resolve("interrupted-upload"));
        files.beginUpload(destination.toString(), "unfinished.bin", 10, false, "admin");
        Path failure = Files.createDirectories(temporaryDirectory.resolve("work/records/records.json.tmp"));
        Path blocker = Files.write(failure.resolve("keep-directory-nonempty"), new byte[]{1});
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(ToolkitHttpServer.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> warnings =
                new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        warnings.start(); logger.addAppender(warnings);
        try {
            assertThatCode(server::close).doesNotThrowAnyException();
            assertThatCode(server::close).doesNotThrowAnyException();
            assertThat(terminalScheduler.isShutdown()).isTrue();
            assertThat(backupScheduler.isShutdown()).isTrue();
            assertThat(metricScheduler.isShutdown()).isTrue();
            assertThat(searchExecutor.isShutdown()).isTrue();
            assertThat(workers.isTerminated()).isTrue();
            assertThat(boss.isTerminated()).isTrue();
            assertThat(warnings.list).anyMatch(event -> event.getFormattedMessage().contains("file transfers")
                    && event.getThrowableProxy() != null);
            try (java.util.stream.Stream<Path> fragments = Files.list(destination)) {
                assertThat(fragments.count()).isZero();
            }
            try (java.util.stream.Stream<Path> markers = Files.list(temporaryDirectory.resolve("work/file-transfers/active-uploads"))) {
                assertThat(markers.filter(path -> path.toString().endsWith(".json")).count()).isEqualTo(1);
            }
            try (ServerSocket rebound = new ServerSocket()) {
                rebound.setReuseAddress(true);
                rebound.bind(new java.net.InetSocketAddress("127.0.0.1", new URL(origin).getPort()));
                assertThat(rebound.isBound()).isTrue();
            }
        } finally {
            logger.detachAppender(warnings); warnings.stop();
            Files.deleteIfExists(blocker); Files.deleteIfExists(failure);
            // Also clean up the deliberately failing implementation during the RED run.
            for (String name : new String[]{"terminal", "logs", "databaseUpgrade", "databaseBackup", "packageUpgrade", "metrics", "platformSettings"}) {
                try { field(server, name, AutoCloseable.class).close(); }
                catch (Exception ignored) { }
            }
            workers.shutdownGracefully(0L, 3L, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0L, 3L, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    private static <T> T field(Object owner, String name, Class<T> type) throws Exception {
        java.lang.reflect.Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(owner));
    }

    private String[] terminalAuth() throws Exception {
        config.setInitializationState("READY"); config.getInitialization().setDatabaseVerified(true);
        Response login = request("POST", "/api/auth/login", "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie(), csrf = (String) login.json().get("csrfToken");
        Response grant = request("POST", "/api/security/unlock", "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        String[] auth = { cookie, csrf, (String) grant.json().get("unlockToken") };
        assertThat(terminalRequest(auth, "/connect", "{}").status).isEqualTo(200);
        return auth;
    }

    private Response terminalRequest(String[] auth, String suffix, String body) throws Exception {
        HttpURLConnection connection = open("POST", "/api/database/terminal" + suffix,
                body, auth[0], auth[1], auth[2], null);
        if ("/execute".equals(suffix)) connection.setReadTimeout(10000);
        return read(connection);
    }

    private static final class SqlBlock {
        final CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1), finished = new CountDownLatch(1);
        volatile boolean canceled;
        volatile String thread;
    }

    private static final class SqlFixture {
        int queryRows;
        final Map<String, SqlBlock> blocks = new ConcurrentHashMap<String, SqlBlock>();
        final AtomicInteger executions = new AtomicInteger(), closedWhileExecuting = new AtomicInteger();
        SqlBlock block(String sql) { SqlBlock value = new SqlBlock(); blocks.put(sql, value); return value; }
        Connection connection() {
            final boolean[] closed = { false };
            final SqlBlock[] current = { null };
            final AtomicInteger rowIndex = new AtomicInteger();
            java.sql.ResultSetMetaData metadata = (java.sql.ResultSetMetaData) Proxy.newProxyInstance(
                    java.sql.ResultSetMetaData.class.getClassLoader(), new Class<?>[]{java.sql.ResultSetMetaData.class},
                    (proxy, method, args) -> {
                        if ("getColumnCount".equals(method.getName())) return 1;
                        if ("getColumnLabel".equals(method.getName())) return "ID";
                        if ("getColumnTypeName".equals(method.getName())) return "INTEGER";
                        return primitiveDefault(method.getReturnType());
                    });
            java.sql.ResultSet rows = (java.sql.ResultSet) Proxy.newProxyInstance(java.sql.ResultSet.class.getClassLoader(),
                    new Class<?>[]{java.sql.ResultSet.class}, (proxy, method, args) -> {
                        if ("getMetaData".equals(method.getName())) return metadata;
                        if ("next".equals(method.getName())) return rowIndex.incrementAndGet() <= queryRows;
                        if ("getObject".equals(method.getName())) return rowIndex.get();
                        return primitiveDefault(method.getReturnType());
                    });
            Statement statement = (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] { Statement.class },
                    (proxy, method, args) -> {
                        if ("execute".equals(method.getName())) {
                            executions.incrementAndGet();
                            if ("FAIL_RUNTIME".equals(args[0])) throw new IllegalStateException("fixture-runtime-secret");
                            SqlBlock block = blocks.get(args[0]); current[0] = block;
                            if (block != null) {
                                block.thread = Thread.currentThread().getName(); block.started.countDown();
                                try {
                                    if (!block.release.await(15, TimeUnit.SECONDS)) throw new SQLException("Fixture wait expired");
                                    if (block.canceled) throw new SQLException("Canceled by fixture", "70100", 1317);
                                } catch (InterruptedException exception) {
                                    // JDBC need not honor thread interruption; shutdown must call Statement.cancel().
                                    if (!block.release.await(15, TimeUnit.SECONDS)) throw new SQLException("Fixture interrupted wait expired");
                                    if (block.canceled) throw new SQLException("Canceled by fixture", "70100", 1317);
                                } finally { block.finished.countDown(); }
                            }
                            rowIndex.set(0);
                            return queryRows > 0 && ((String) args[0]).startsWith("SELECT");
                        }
                        if ("cancel".equals(method.getName()) && current[0] != null) {
                            current[0].canceled = true; current[0].release.countDown();
                        }
                        if ("getUpdateCount".equals(method.getName())) return 1;
                        if ("getResultSet".equals(method.getName())) return rows;
                        return primitiveDefault(method.getReturnType());
                    });
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                    (proxy, method, args) -> {
                        if ("isClosed".equals(method.getName())) return closed[0];
                        if ("getAutoCommit".equals(method.getName())) return true;
                        if ("createStatement".equals(method.getName())) return statement;
                        if ("close".equals(method.getName())) {
                            if (current[0] != null && current[0].finished.getCount() != 0) closedWhileExecuting.incrementAndGet();
                            closed[0] = true;
                        }
                        return primitiveDefault(method.getReturnType());
                    });
        }
        private static Object primitiveDefault(Class<?> type) {
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            return null;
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
        assertThat(index.body).contains("<title>HR控制台</title>");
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
        assertThat(cookie).startsWith("HR_TOOLKIT_SESSION_");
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
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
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
    void freshModularCompletionImmediatelyRefreshesDriftCapabilitiesAndLogUsage() throws Exception {
        String[] auth = prepareModularInitialization(true);
        assertCompletionCachesUnchecked(auth);

        Response completed = request("POST", "/api/init/modules/complete", modularCompletion(), auth[0], auth[1]);

        assertThat(completed.status).isEqualTo(200);
        assertThat(completed.json().get("state")).isEqualTo("READY");
        assertCompletionCachesRefreshed(auth);
    }

    @Test
    void settingsModularCompletionImmediatelyRefreshesDriftCapabilitiesAndLogUsage() throws Exception {
        String[] auth = prepareModularInitialization(true);
        config.setInitializationState("READY");
        config.getInitialization().setRevalidationPending(true);
        String token = modularSettingsUnlock(auth);
        assertCompletionCachesUnchecked(auth);

        Response completed = requestWithUnlockToken("POST", "/api/settings/initialization/modules/complete",
                "{\"acceptUnavailable\":true}", auth[0], auth[1], token);

        assertThat(completed.status).isEqualTo(200);
        assertThat(completed.json().get("state")).isEqualTo("READY");
        assertThat(config.getInitialization().isRevalidationPending()).isFalse();
        assertCompletionCachesRefreshed(auth);
    }

    @Test
    void rejectedModularCompletionDoesNotRefreshCachesOrBecomeReady() throws Exception {
        String[] auth = prepareModularInitialization(false);

        assertThat(request("POST", "/api/init/modules/complete", modularCompletion(), auth[0], null).status).isEqualTo(403);
        assertThat(request("POST", "/api/init/modules/complete", modularCompletion(), auth[0], auth[1]).status).isEqualTo(400);

        assertThat(config.getInitializationState()).isEqualTo("DRAFT");
        assertCompletionCachesUnchecked(auth);
    }

    @Test
    void failedModularCompletionSaveDoesNotRefreshEvenIfReadyWasSetBeforeTheFailure() throws Exception {
        String[] auth = prepareModularInitialization(true);
        blockConfigurationSave();

        Response failed = request("POST", "/api/init/modules/complete", modularCompletion(), auth[0], auth[1]);

        assertThat(failed.status).isEqualTo(500);
        // The service currently changes memory before saving; HTTP must not refresh based on that flag alone.
        assertThat(config.getInitializationState()).isEqualTo("READY");
        assertCompletionCachesUnchecked(auth);
    }

    @Test
    void failedSettingsModularCompletionSaveKeepsPendingAndDoesNotRefreshCaches() throws Exception {
        String[] auth = prepareModularInitialization(true);
        config.setInitializationState("READY");
        config.getInitialization().setRevalidationPending(true);
        String token = modularSettingsUnlock(auth);
        blockConfigurationSave();

        Response failed = requestWithUnlockToken("POST", "/api/settings/initialization/modules/complete",
                "{\"acceptUnavailable\":true}", auth[0], auth[1], token);

        assertThat(failed.status).isEqualTo(500);
        assertThat(config.getInitialization().isRevalidationPending()).isTrue();
        assertCompletionCachesUnchecked(auth);
    }

    private String[] prepareModularInitialization(boolean resolveModules) throws Exception {
        server.close();
        includeConfigurationDrift = true;
        startServer();
        Response login = request("POST", "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        assertThat(login.status).isEqualTo(200);
        assertThat(login.json().get("initializationState")).isEqualTo("UNINITIALIZED");
        String[] auth = {login.cookie(), (String) login.json().get("csrfToken")};
        Path logs = Files.createDirectories(temporaryDirectory.resolve("modular-logs"));
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
        Files.write(logs.resolve("fixture.log"), "fixture logs\n".getBytes(StandardCharsets.UTF_8));
        Path application = temporaryDirectory.resolve("modular-application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR3\n"
                + "spring.datasource.username: HR3\nspring.datasource.password: fixture-db\n"
                + "spring.redis.host: 127.0.0.1\nspring.redis.port: 6379\n"
                + "logging.file.path: '" + logs.toString().replace("\\", "/") + "'\n")
                .getBytes(StandardCharsets.UTF_8));
        Map<String, Object> binding = new java.util.LinkedHashMap<String, Object>();
        binding.put("path", application.toString()); binding.put("applicationName", "HR3");
        binding.put("middlewareType", "OTHER"); binding.put("databaseType", "DM");
        binding.put("interfaceEnabled", false);
        assertThat(request("POST", "/api/init/bind", JSON.writeValueAsString(binding), auth[0], auth[1]).status).isEqualTo(200);
        if (resolveModules) {
            for (InitializationModuleKey key : InitializationModuleKey.values()) {
                String action = key == InitializationModuleKey.DATABASE || key == InitializationModuleKey.REDIS
                        || key == InitializationModuleKey.LOGS ? "verify" : "skip";
                Response result = request("POST", "/api/init/modules/" + key.name() + "/" + action,
                        "{}", auth[0], auth[1]);
                assertThat(result.status).as(key.name()).isEqualTo(200);
                String expected = "verify".equals(action) ? "PASSED" : "SKIPPED";
                assertThat(config.getInitialization().getModules().get(key.name()).getStatus()).isEqualTo(expected);
            }
        }
        return auth;
    }

    private static String modularCompletion() {
        return "{\"secondaryPassword\":\"secondary-secret\",\"secondaryPasswordConfirmation\":\"secondary-secret\","
                + "\"securityQuestion\":\"project\",\"securityAnswer\":\"HR3\",\"acceptUnavailable\":true}";
    }

    private String modularSettingsUnlock(String[] auth) throws Exception {
        Response unlocked = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", auth[0], auth[1]);
        assertThat(unlocked.status).isEqualTo(200);
        return (String) unlocked.json().get("unlockToken");
    }

    private void blockConfigurationSave() throws Exception {
        Path temporary = Files.createDirectories(temporaryDirectory.resolve("hr-toolkit.yml.tmp"));
        Files.write(temporary.resolve("block-replace"), new byte[]{1});
    }

    private void assertCompletionCachesUnchecked(String[] auth) throws Exception {
        Response drift = request("GET", "/api/settings/configuration", null, auth[0], null);
        assertThat(drift.status).isEqualTo(200);
        assertThat(drift.json().get("status")).isEqualTo("UNCHECKED");
        Response metrics = request("GET", "/api/metrics", null, auth[0], null);
        assertThat(metrics.status).isEqualTo(200);
        assertThat(JSON.readTree(metrics.body).path("logUsage").path("bytes").isNull()).isTrue();
        assertThat(JSON.readTree(metrics.body).path("logUsage").path("sampledAt").isNull()).isTrue();
    }

    private void assertCompletionCachesRefreshed(String[] auth) throws Exception {
        Response capabilities = request("GET", "/api/capabilities", null, auth[0], null);
        assertThat(capabilities.status).isEqualTo(200);
        for (String key : new String[]{"db.update", "db.terminal", "logs.read", "redis.flushdb"}) {
            assertThat(JSON.readTree(capabilities.body).path(key).path("available").asBoolean()).as(key).isTrue();
        }
        Response drift = request("GET", "/api/settings/configuration", null, auth[0], null);
        assertThat(drift.status).isEqualTo(200);
        assertThat(drift.json().get("status")).isEqualTo("MATCHED");
        Response metrics = request("GET", "/api/metrics", null, auth[0], null);
        assertThat(metrics.status).isEqualTo(200);
        assertThat(JSON.readTree(metrics.body).path("logUsage").path("bytes").asLong())
                .isEqualTo("fixture logs\n".getBytes(StandardCharsets.UTF_8).length);
        assertThat(JSON.readTree(metrics.body).path("logUsage").path("error").isNull()).isTrue();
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
