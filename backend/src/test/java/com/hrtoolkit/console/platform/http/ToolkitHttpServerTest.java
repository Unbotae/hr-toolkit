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
    void packageUploadCancellationRequiresUnlockAndDoesNotAffectANewerUpload() throws Exception {
        config.setInitializationState("READY");
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        Path frontend = Files.createDirectories(temporaryDirectory.resolve("webapp"));
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());
        Response login = request("POST", "/api/auth/login", "{\"username\":\"admin\",\"password\":\"secret\"}", null, null);
        String cookie = login.cookie(), csrf = (String) login.json().get("csrfToken");
        Response grant = request("POST", "/api/security/unlock",
                "{\"windowId\":\"window-a\",\"password\":\"secondary-secret\"}", cookie, csrf);
        String unlock = (String) grant.json().get("unlockToken");
        String oldId = java.util.UUID.randomUUID().toString();
        String init = "{\"kind\":\"FRONTEND\",\"name\":\"webapp.zip\",\"size\":100,\"uploadId\":\"" + oldId + "\"}";
        assertThat(requestWithUnlockToken("POST", "/api/packages/upload/init", init, cookie, csrf, unlock).status).isEqualTo(200);
        String cancel = "/api/packages/upload/" + oldId + "/cancel?kind=FRONTEND";
        assertThat(request("POST", cancel, "{}", cookie, csrf).status).isEqualTo(403);
        assertThat(requestWithUnlockToken("POST", "/api/packages/upload/" + oldId + "/cancel?kind=WAR", "{}", cookie, csrf, unlock).status).isEqualTo(400);
        assertThat(request("GET", "/api/packages", null, cookie, null).body).contains(oldId);
        assertThat(requestWithUnlockToken("POST", cancel, "{}", cookie, csrf, unlock).status).isEqualTo(200);
        assertThat(requestWithUnlockToken("POST", cancel, "{}", cookie, csrf, unlock).status).isEqualTo(200);

        String nextId = java.util.UUID.randomUUID().toString();
        assertThat(requestWithUnlockToken("POST", "/api/packages/upload/init", init.replace(oldId, nextId), cookie, csrf, unlock).status).isEqualTo(200);
        assertThat(requestWithUnlockToken("POST", cancel, "{}", cookie, csrf, unlock).status).isEqualTo(200);
        assertThat(request("GET", "/api/packages", null, cookie, null).body).contains(nextId);
        assertThat(requestWithUnlockToken("POST", "/api/packages/upload/" + nextId + "/cancel?kind=FRONTEND", "{}", cookie, csrf, unlock).status).isEqualTo(200);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("assets/main.js"));
            zip.write("// sample".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        String completedId = java.util.UUID.randomUUID().toString();
        String completedInit = "{\"kind\":\"FRONTEND\",\"name\":\"webapp.zip\",\"size\":" + bytes.size()
                + ",\"uploadId\":\"" + completedId + "\"}";
        assertThat(requestWithUnlockToken("POST", "/api/packages/upload/init", completedInit, cookie, csrf, unlock).status).isEqualTo(200);
        HttpURLConnection chunk = open("POST", "/api/packages/upload/" + completedId + "/chunk?kind=FRONTEND&offset=0",
                null, cookie, csrf, unlock, null);
        chunk.setDoOutput(true);
        chunk.setRequestProperty("Content-Type", "application/octet-stream");
        chunk.getOutputStream().write(bytes.toByteArray());
        assertThat(read(chunk).status).isEqualTo(200);
        Response completed = requestWithUnlockToken("POST", "/api/packages/upload/" + completedId + "/complete?kind=FRONTEND",
                "{\"awaitAcknowledgement\":true}", cookie, csrf, unlock);
        assertThat(completed.status).isEqualTo(200);
        assertThat(JSON.readTree(completed.body).path("packages").path("FRONTEND").path("uploadedValid").asBoolean()).isFalse();
        String acknowledge = "/api/packages/upload/" + completedId + "/acknowledge?kind=FRONTEND";
        assertThat(request("POST", acknowledge, "{}", cookie, csrf).status).isEqualTo(403);
        Response confirmed = requestWithUnlockToken("POST", acknowledge, "{}", cookie, csrf, unlock);
        assertThat(confirmed.status).isEqualTo(200);
        assertThat(JSON.readTree(confirmed.body).path("packages").path("FRONTEND").path("uploadedValid").asBoolean()).isTrue();
        Response deployment = requestWithUnlockToken("POST", "/api/packages/FRONTEND/start", "{}", cookie, csrf, unlock);
        assertThat(deployment.status).isEqualTo(200);
        String record = JSON.readTree(deployment.body).path("activeJob").path("id").asText();
        String download = "/api/packages/records/" + record + "/file?kind=FRONTEND";
        assertThat(request("GET", download, null, cookie, csrf).status).isEqualTo(403);
        HttpURLConnection artifact = open("GET", download, null, cookie, csrf, unlock, null);
        assertThat(artifact.getResponseCode()).isEqualTo(200);
        assertThat(artifact.getHeaderField("Content-Disposition")).contains("webapp.zip");
        try (java.io.DataInputStream data = new java.io.DataInputStream(artifact.getInputStream())) {
            byte[] received = new byte[bytes.size()];
            data.readFully(received);
            assertThat(received).isEqualTo(bytes.toByteArray());
            assertThat(data.read()).isEqualTo(-1);
        } finally { artifact.disconnect(); }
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
                + "spring.redis.host: 127.0.0.1\nspring.redis.port: 6379\nspring.redis.database: 0\n"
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
