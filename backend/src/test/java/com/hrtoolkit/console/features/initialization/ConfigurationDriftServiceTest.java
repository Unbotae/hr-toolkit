package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.features.notifications.JsonNotificationRepository;
import com.hrtoolkit.console.features.notifications.NotificationService;
import com.hrtoolkit.console.features.notifications.ResourceAlertThresholds;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigurationDriftServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void comparesSemanticCoreValuesAndIgnoresUnrelatedYamlChanges() throws Exception {
        Fixture fixture = fixture();
        Files.write(fixture.application, (yaml(5236, 6379, fixture.logDirectory.toString()) +
                "feature:\n  harmless: changed\n").getBytes(StandardCharsets.UTF_8));

        ConfigurationDriftView view = fixture.service.checkNow();

        assertThat(view.getStatus()).isEqualTo("MATCHED");
        assertThat(view.component("DATABASE").getStatus()).isEqualTo("MATCHED");
        assertThat(view.component("REDIS").getStatus()).isEqualTo("MATCHED");
        assertThat(view.component("LOGS").getStatus()).isEqualTo("MATCHED");
        assertThat(fixture.notifications.view().getEvents()).isEmpty();
    }

    @Test
    void disablesOnlyChangedComponentAndAdoptsItAfterSuccessfulRevalidation() throws Exception {
        Fixture fixture = fixture();
        Files.write(fixture.application, yaml(5237, 6379, fixture.logDirectory.toString()).getBytes(StandardCharsets.UTF_8));

        ConfigurationDriftView changed = fixture.service.checkNow();

        assertThat(changed.getStatus()).isEqualTo("CHANGED");
        assertThat(changed.component("DATABASE").getStatus()).isEqualTo("CHANGED");
        assertThat(changed.component("REDIS").getStatus()).isEqualTo("MATCHED");
        assertThat(fixture.notifications.view().getEvents()).extracting("resourceKey")
                .contains("CONFIG_DRIFT:DATABASE");

        ConfigurationDriftView adopted = fixture.service.revalidate();

        assertThat(adopted.getStatus()).isEqualTo("MATCHED");
        assertThat(fixture.config.getInitialization().getDatabase().getPort()).isEqualTo(5237);
        assertThat(fixture.verifier.databaseChecks).isEqualTo(1);
        assertThat(fixture.verifier.redisChecks).isEqualTo(1);
        assertThat(fixture.notifications.view().getEvents().get(0).getState()).startsWith("RESOLVED_");
    }

    @Test
    void keepsAManuallyConfiguredLogDirectoryWhenYamlDoesNotDeclareOne() throws Exception {
        Fixture fixture = fixture();
        fixture.config.getInitialization().setLogSourcePath(null);
        Files.write(fixture.application, yamlWithoutLogs(5236, 6379).getBytes(StandardCharsets.UTF_8));

        ConfigurationDriftView view = fixture.service.checkNow();

        assertThat(view.component("DATABASE").getStatus()).isEqualTo("MATCHED");
        assertThat(view.component("REDIS").getStatus()).isEqualTo("MATCHED");
        assertThat(view.component("LOGS").getStatus()).isEqualTo("MATCHED");
        assertThat(view.component("LOGS").getCurrentSummary()).isEqualTo(fixture.logDirectory.toString());
    }

    private Fixture fixture() throws Exception {
        Path application = temporaryDirectory.resolve("application.yml");
        Path logDirectory = Files.createDirectories(temporaryDirectory.resolve("logs"));
        Files.write(logDirectory.resolve("longshine.info.log"), new byte[0]);
        Files.write(application, yaml(5236, 6379, logDirectory.toString()).getBytes(StandardCharsets.UTF_8));
        ApplicationConfigDetector detector = new ApplicationConfigDetector();
        ApplicationConfigDetection detected = detector.detect(application);
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        ToolkitConfig.Initialization init = config.getInitialization();
        init.setApplicationConfigPath(application.toString());
        init.setApplicationConfigFingerprint(detected.getConfigFingerprint());
        init.setDatabaseType("DM"); init.setRedisEnabled(true);
        init.setDatabase(database(detected.getDatabases().get(0)));
        init.setRedis(redis(detected.getRedis()));
        init.setLogDirectory(detected.getLogDirectory()); init.setLogSourcePath(detected.getLogSourcePath());
        init.setDatabaseVerified(true); init.setRedisVerified(true); init.setVerifiedAt("2026-09-27T10:00:00Z");
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("hr-toolkit.yml")); store.save(config);
        NotificationService notifications = new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("notifications.json")),
                ResourceAlertThresholds.defaults(), Instant::now);
        FakeVerifier verifier = new FakeVerifier();
        ConfigurationDriftService service = new ConfigurationDriftService(
                config, store, detector, verifier, notifications, Instant::now);
        return new Fixture(application, logDirectory, config, notifications, verifier, service);
    }

    private static ToolkitConfig.Database database(ApplicationConfigDetection.DatabaseCandidate value) {
        ToolkitConfig.Database result = new ToolkitConfig.Database();
        result.setId(value.getId()); result.setType(value.getType()); result.setHost(value.getHost());
        result.setPort(value.getPort()); result.setDatabase(value.getDatabase()); result.setUsername(value.getUsername());
        result.setPassword(value.password()); result.setUrl(value.getUrl()); result.setSourcePath(value.getSourcePath());
        return result;
    }

    private static ToolkitConfig.Redis redis(ApplicationConfigDetection.RedisCandidate value) {
        ToolkitConfig.Redis result = new ToolkitConfig.Redis();
        result.setHost(value.getHost()); result.setPort(value.getPort()); result.setDatabase(value.getDatabase());
        result.setPassword(value.password()); result.setSourcePath(value.getSourcePath()); return result;
    }

    private static String yaml(int databasePort, int redisPort, String logs) {
        return yamlWithoutLogs(databasePort, redisPort) + "logging:\n  file:\n    path: " + logs + "\n";
    }

    private static String yamlWithoutLogs(int databasePort, int redisPort) {
        return "spring:\n  datasource:\n    primary:\n      url: jdbc:dm://127.0.0.1:" + databasePort + "/HR3\n" +
                "      username: HR3\n      password: db-pass\n  redis:\n    host: 127.0.0.1\n    port: " + redisPort +
                "\n    database: 2\n    password: redis-pass\n";
    }

    private static final class FakeVerifier implements InitializationDependencyVerifier {
        int databaseChecks, redisChecks;
        public void verifyDatabase(ToolkitConfig.Database database) { databaseChecks++; }
        public void verifyRedis(ToolkitConfig.Redis redis) { redisChecks++; }
    }

    private static final class Fixture {
        final Path application, logDirectory; final ToolkitConfig config; final NotificationService notifications;
        final FakeVerifier verifier; final ConfigurationDriftService service;
        Fixture(Path application, Path logDirectory, ToolkitConfig config, NotificationService notifications,
                FakeVerifier verifier, ConfigurationDriftService service) {
            this.application = application; this.logDirectory = logDirectory; this.config = config; this.notifications = notifications;
            this.verifier = verifier; this.service = service;
        }
    }
}
