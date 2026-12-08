package com.hrtoolkit.console.platform.capability;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.features.initialization.ApplicationConfigDetector;
import com.hrtoolkit.console.features.initialization.ConfigurationDriftService;
import com.hrtoolkit.console.features.initialization.InitializationDependencyVerifier;
import com.hrtoolkit.console.features.notifications.JsonNotificationRepository;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.notifications.ResourceAlertThresholds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class CapabilityServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void explicitModuleSkipOverridesOldFlagsWithoutDisablingOtherModules() {
        ToolkitConfig config = readyConfig();
        config.getInitialization().setDatabaseVerified(true);
        config.getInitialization().setRedisEnabled(true);
        config.getInitialization().setRedisVerified(true);
        config.getInitialization().getModules().put("DATABASE", new ToolkitConfig.ModuleState("PASSED", "已通过", null, null));
        config.getInitialization().getModules().put("REDIS", new ToolkitConfig.ModuleState("SKIPPED", "已跳过", null, null));
        CapabilityService service = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"));
        assertThat(service.decision(CapabilityKey.DB_TERMINAL).isAvailable()).isTrue();
        assertThat(service.decision(CapabilityKey.REDIS_FLUSHDB).isAvailable()).isFalse();
        assertThat(service.decision(CapabilityKey.HOST_READ).isAvailable()).isTrue();
        assertThat(service.decision(CapabilityKey.SHELL_OPEN).isAvailable()).isFalse();
    }

    @Test
    void keepsEveryCapabilityUnavailableBeforeInitializationCompletes() throws Exception {
        ToolkitConfig config = ToolkitConfig.defaults();
        CapabilityService service = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"));

        Map<String, CapabilityDecision> snapshot = service.snapshot();

        assertThat(snapshot).containsKeys("host.read", "db.update", "shell.open");
        assertThat(snapshot.values()).allMatch(decision -> !decision.isAvailable());
        assertThat(snapshot.get("host.read").getReasonCode()).isEqualTo("INITIALIZATION_REQUIRED");
    }

    @Test
    void exposesSafeAndVerifiedComponentCapabilitiesAfterInitialization() throws Exception {
        Path logs = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Path uploads = Files.createDirectories(temporaryDirectory.resolve("uploads"));
        Path packages = Files.createDirectories(temporaryDirectory.resolve("packages"));
        Path injections = Files.createDirectories(temporaryDirectory.resolve("injected"));
        Path frontend = Files.createDirectories(temporaryDirectory.resolve("webapp"));
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat"));
        Path applicationConfig = temporaryDirectory.resolve("application.yml");
        Files.write(applicationConfig, "spring.redis: {host: localhost, port: 6379, database: 0}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        createControllableTomcat(tomcat);

        ToolkitConfig config = readyConfig();
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().setRedisEnabled(true);
        config.getInitialization().setDatabaseVerified(true);
        config.getInitialization().setRedisVerified(true);
        config.getInitialization().setLogDirectory(logs.toString());
        config.getInitialization().setApplicationConfigPath(applicationConfig.toString());
        config.getInitialization().getRedis().setHost("localhost");
        config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);
        config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
        config.getInitialization().getPaths().setUploadDirectory(uploads.toString());
        config.getInitialization().getPaths().setPackageDirectory(packages.toString());
        config.getInitialization().getPaths().setInjectionDirectory(injections.toString());
        config.getInitialization().getPaths().setFrontendDirectory(frontend.toString());

        Map<String, CapabilityDecision> snapshot = new CapabilityService(
                config, temporaryDirectory.resolve("hr-toolkit.yml")).snapshot();

        assertAvailable(snapshot, "host.read", "metrics.read", "logs.read", "logs.cleanup.app",
                "logs.cleanup.tomcat", "tomcat.control",
                "redis.flushdb", "db.update", "db.terminal", "package.frontend",
                "package.war", "package.inject", "file.browse", "file.write");
        assertThat(snapshot.get("db.backup.mode").isAvailable()).isFalse();
        assertThat(snapshot.get("db.backup.mode").getReasonCode()).isEqualTo("DATABASE_SSH_NOT_VERIFIED");
        assertThat(snapshot.get("shell.open").isAvailable()).isTrue();
    }

    @Test
    void requiresTheVerifiedTomcatLogDirectoryToBeWritableForCleanup() throws Exception {
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat-without-logs"));
        ToolkitConfig config = readyConfig();
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);

        CapabilityDecision decision = new CapabilityService(
                config, temporaryDirectory.resolve("hr-toolkit.yml"))
                .decision(CapabilityKey.LOGS_CLEANUP_TOMCAT);

        assertThat(decision.isAvailable()).isFalse();
        assertThat(decision.getReasonCode()).isEqualTo("TOMCAT_LOG_DIRECTORY_NOT_WRITABLE");
    }

    @Test
    void disablesTomcatControlWhenRuntimePathsCannotBeWritten() throws Exception {
        Path tomcat = Files.createDirectories(temporaryDirectory.resolve("tomcat-unwritable-runtime"));
        Files.createDirectories(tomcat.resolve("bin"));
        Files.createDirectories(tomcat.resolve("logs"));
        Files.createDirectories(tomcat.resolve("temp"));
        Files.createDirectories(tomcat.resolve("webapps"));
        Files.write(tomcat.resolve("work"), "not-a-directory".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ToolkitConfig config = readyConfig();
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().getPaths().setTomcatHome(tomcat.toString());
        config.getInitialization().getPaths().setTomcatVerified(true);

        CapabilityDecision decision = new CapabilityService(
                config, temporaryDirectory.resolve("hr-toolkit.yml")).decision(CapabilityKey.TOMCAT_CONTROL);

        assertThat(decision.isAvailable()).isFalse();
        assertThat(decision.getReasonCode()).isEqualTo("TOMCAT_RUNTIME_PERMISSION_DENIED");
        assertThat(decision.getReason()).contains("当前用户");
    }

    @Test
    void doesNotEnableTomcatOrRedisOperationsFromSelectionAlone() throws Exception {
        ToolkitConfig config = readyConfig();
        config.getInitialization().setMiddlewareType("TOMCAT");
        config.getInitialization().setRedisEnabled(true);

        Map<String, CapabilityDecision> snapshot = new CapabilityService(
                config, temporaryDirectory.resolve("hr-toolkit.yml")).snapshot();

        assertThat(snapshot.get("tomcat.control").isAvailable()).isFalse();
        assertThat(snapshot.get("tomcat.control").getReasonCode()).isEqualTo("TOMCAT_NOT_VERIFIED");
        assertThat(snapshot.get("redis.flushdb").isAvailable()).isFalse();
        assertThat(snapshot.get("redis.flushdb").getReasonCode()).isEqualTo("REDIS_NOT_VERIFIED");
    }

    @Test
    void reportsMiddlewareTypeAsTheReasonWhenTomcatControlDoesNotApply() throws Exception {
        ToolkitConfig config = readyConfig();
        config.getInitialization().setMiddlewareType("TONGWEB");

        CapabilityDecision decision = new CapabilityService(
                config, temporaryDirectory.resolve("hr-toolkit.yml")).decision(CapabilityKey.TOMCAT_CONTROL);

        assertThat(decision.isAvailable()).isFalse();
        assertThat(decision.getReasonCode()).isEqualTo("MIDDLEWARE_NOT_TOMCAT");
        assertThat(decision.getReason()).contains("仅 Tomcat");
    }

    @Test
    void requireAvailableRejectsWithTheSameDecisionReturnedToTheUi() throws Exception {
        ToolkitConfig config = readyConfig();
        CapabilityService service = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"));

        CapabilityUnavailableException failure = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> service.requireAvailable(CapabilityKey.DB_BACKUP_MODE),
                CapabilityUnavailableException.class);

        assertThat(failure.getDecision().getReasonCode()).isEqualTo("DATABASE_SSH_NOT_VERIFIED");
        assertThat(failure.getMessage()).isEqualTo(failure.getDecision().getReason());
    }

    @Test
    void databaseConfigurationDriftDisablesOnlyDatabaseCapabilities() throws Exception {
        Path application = temporaryDirectory.resolve("application-drift.yml");
        Files.write(application, applicationYaml(5236).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ToolkitConfig config = readyConfig();
        config.getInitialization().setDatabaseType("DM");
        config.getInitialization().setRedisEnabled(true);
        config.getInitialization().setApplicationConfigPath(application.toString());
        config.getInitialization().setLogDirectory(".");
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        database.setType("DM"); database.setHost("127.0.0.1"); database.setPort(5236); database.setDatabase("HR3");
        database.setUsername("HR3"); database.setPassword("db-pass"); database.setUrl("jdbc:dm://127.0.0.1:5236/HR3");
        database.setSourcePath("spring.datasource.primary"); config.getInitialization().setDatabaseVerified(true);
        ToolkitConfig.Redis redis = config.getInitialization().getRedis(); redis.setHost("127.0.0.1"); redis.setPort(6379);
        redis.setDatabase(2); redis.setPassword("redis-pass"); config.getInitialization().setRedisVerified(true);
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml")); store.save(config);
        NotificationService notifications = new NotificationService(new JsonNotificationRepository(
                temporaryDirectory.resolve("notifications.json")), ResourceAlertThresholds.defaults(), Instant::now);
        ConfigurationDriftService drift = new ConfigurationDriftService(config, store, new ApplicationConfigDetector(),
                new NoOpVerifier(), notifications, Instant::now);
        Files.write(application, applicationYaml(5237).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        drift.checkNow();

        CapabilityService service = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"), drift);

        assertThat(service.decision(CapabilityKey.DB_TERMINAL).getReasonCode()).isEqualTo("CONFIG_DRIFT_DETECTED");
        assertThat(service.decision(CapabilityKey.REDIS_FLUSHDB).isAvailable()).isTrue();
        assertThat(service.decision(CapabilityKey.LOGS_READ).isAvailable()).isTrue();
    }

    @Test
    void pendingUnrelatedSettingsKeepVerifiedLogReadingButGateEveryRiskCapability() throws Exception {
        ToolkitConfig config = pendingLogsConfig();
        config.getInitialization().getModules().put("WORKSPACE", new ToolkitConfig.ModuleState("UNVERIFIED", null, null, null));
        CapabilityService service = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"));

        assertThat(service.decision(CapabilityKey.LOGS_READ).isAvailable()).isTrue();
        assertThat(service.decision(CapabilityKey.HOST_READ).isAvailable()).isTrue();
        assertThat(service.decision(CapabilityKey.METRICS_READ).isAvailable()).isTrue();
        assertThat(service.decision(CapabilityKey.SETTINGS_WRITE).isAvailable()).isTrue();
        for (CapabilityKey key : CapabilityKey.values()) {
            if (key == CapabilityKey.HOST_READ || key == CapabilityKey.METRICS_READ
                    || key == CapabilityKey.LOGS_READ || key == CapabilityKey.SETTINGS_WRITE) continue;
            CapabilityDecision decision = service.decision(key);
            assertThat(decision.isAvailable()).as(key.name()).isFalse();
            assertThat(decision.getReasonCode()).as(key.name()).isEqualTo("CONFIGURATION_CONFIRMATION_REQUIRED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNVERIFIED", "FAILED", "SKIPPED", "MISSING", "NULL"})
    void pendingSettingsDoNotBypassLogModuleVerification(String status) throws Exception {
        ToolkitConfig config = pendingLogsConfig();
        config.getInitialization().getModules().put("WORKSPACE", new ToolkitConfig.ModuleState("PASSED", null, null, null));
        config.getInitialization().getModules().remove("LOGS");
        if (!"MISSING".equals(status)) config.getInitialization().getModules().put("LOGS",
                new ToolkitConfig.ModuleState("NULL".equals(status) ? null : status, null, null, null));

        CapabilityDecision decision = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"))
                .decision(CapabilityKey.LOGS_READ);

        assertThat(decision.isAvailable()).isFalse();
        assertThat(decision.getReasonCode()).isEqualTo("MODULE_NOT_VERIFIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "file"})
    void pendingSettingsDoNotBypassCurrentLogDirectoryAvailability(String changed) throws Exception {
        ToolkitConfig config = pendingLogsConfig();
        Path logs = java.nio.file.Paths.get(config.getInitialization().getLogDirectory());
        CapabilityService service = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"));
        Files.delete(logs);
        if ("file".equals(changed)) Files.write(logs, new byte[]{1});

        CapabilityDecision decision = service.decision(CapabilityKey.LOGS_READ);

        assertThat(decision.isAvailable()).isFalse();
        assertThat(decision.getReasonCode()).isEqualTo("LOG_DIRECTORY_UNAVAILABLE");
    }

    @Test
    void pendingSettingsStillBlockLogSpecificDriftAndAllowReadingWhenItRecovers() throws Exception {
        ToolkitConfig config = pendingLogsConfig();
        Path logs = java.nio.file.Paths.get(config.getInitialization().getLogDirectory());
        Path replacement = Files.createDirectory(temporaryDirectory.resolve("replacement-logs"));
        Path application = temporaryDirectory.resolve("log-drift-application.yml");
        writeLogSource(application, logs);
        config.getInitialization().setApplicationConfigPath(application.toString());
        config.getInitialization().setLogSourcePath("logging.file.path");
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml"));
        NotificationService notifications = new NotificationService(new JsonNotificationRepository(
                temporaryDirectory.resolve("log-notifications.json")), ResourceAlertThresholds.defaults(), Instant::now);
        try (ConfigurationDriftService drift = new ConfigurationDriftService(config, store, new ApplicationConfigDetector(),
                new NoOpVerifier(), notifications, Instant::now)) {
            CapabilityService service = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"), drift);
            drift.checkNow();
            assertThat(drift.isAffected("LOGS")).isFalse();
            assertThat(service.decision(CapabilityKey.LOGS_READ).isAvailable()).isTrue();

            writeLogSource(application, replacement);
            drift.checkNow();
            CapabilityDecision changed = service.decision(CapabilityKey.LOGS_READ);
            assertThat(changed.isAvailable()).isFalse();
            assertThat(changed.getReasonCode()).isEqualTo("CONFIG_DRIFT_DETECTED");

            writeLogSource(application, logs);
            drift.checkNow();
            assertThat(service.decision(CapabilityKey.LOGS_READ).isAvailable()).isTrue();
            assertThat(service.decision(CapabilityKey.LOGS_CLEANUP_APP).getReasonCode())
                    .isEqualTo("CONFIGURATION_CONFIRMATION_REQUIRED");
        }
    }

    private ToolkitConfig pendingLogsConfig() throws Exception {
        ToolkitConfig config = readyConfig();
        config.getInitialization().setRevalidationPending(true);
        config.getInitialization().setLogDirectory(Files.createDirectory(temporaryDirectory.resolve("pending-logs")).toString());
        config.getInitialization().getModules().put("LOGS", new ToolkitConfig.ModuleState("PASSED", null, null, null));
        return config;
    }

    private static void writeLogSource(Path application, Path logs) throws Exception {
        new com.fasterxml.jackson.databind.ObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .writeValue(application.toFile(), java.util.Collections.singletonMap("logging.file.path", logs.toString()));
    }

    private ToolkitConfig readyConfig() {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setVerifiedAt("2026-09-24T10:00:00Z");
        return config;
    }

    private static void createControllableTomcat(Path tomcat) throws Exception {
        Path bin = Files.createDirectories(tomcat.resolve("bin"));
        Files.write(bin.resolve("startup.sh"), "#!/bin/sh\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(bin.resolve("shutdown.sh"), "#!/bin/sh\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        bin.resolve("startup.sh").toFile().setExecutable(true);
        bin.resolve("shutdown.sh").toFile().setExecutable(true);
        Files.createDirectories(tomcat.resolve("logs"));
        Files.createDirectories(tomcat.resolve("temp"));
        Files.createDirectories(tomcat.resolve("work"));
        Path webapps = Files.createDirectories(tomcat.resolve("webapps"));
        Files.write(webapps.resolve("longshine.war"), "war".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void assertAvailable(Map<String, CapabilityDecision> snapshot, String... keys) {
        for (String key : keys) {
            assertThat(snapshot.get(key).isAvailable()).as(key).isTrue();
        }
    }

    private static String applicationYaml(int port) {
        return "spring:\n  datasource:\n    primary:\n      url: jdbc:dm://127.0.0.1:" + port + "/HR3\n" +
                "      username: HR3\n      password: db-pass\n  redis:\n    host: 127.0.0.1\n    port: 6379\n" +
                "    database: 2\n    password: redis-pass\nlogging:\n  file:\n    path: .\n";
    }

    private static final class NoOpVerifier implements InitializationDependencyVerifier {
        public void verifyDatabase(ToolkitConfig.Database database) { }
        public void verifyRedis(ToolkitConfig.Redis redis) { }
    }
}
