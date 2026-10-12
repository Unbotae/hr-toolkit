package com.hrtoolkit.console.features.initialization;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InitializationServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void persistsProjectDetectionSelectionAndValidatedDirectories() throws Exception {
        Path toolkitConfigPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(toolkitConfigPath);
        ToolkitConfig config = ToolkitConfig.defaults();
        store.save(config);
        Path work = temporaryDirectory.resolve("work");
        Files.createDirectories(work);
        InitializationService service = new InitializationService(config, store, work, new ApplicationConfigDetector());

        InitializationProject project = new InitializationProject("HR3", "TOMCAT", "DM", true, false);
        InitializationView afterProject = service.saveProject(project);
        assertThat(afterProject.getState()).isEqualTo("DRAFT");
        assertThat(afterProject.getProject().getApplicationName()).isEqualTo("HR3");

        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring:\n" +
                "  datasource:\n" +
                "    url: jdbc:dm://127.0.0.1:5236/HJDMDEMO\n" +
                "    username: HJDMDEMO\n" +
                "    password: secret\n" +
                "  redis:\n" +
                "    host: 127.0.0.1\n" +
                "    port: 6381\n" +
                "    database: 2\n" +
                "logging.file.path: " + temporaryDirectory.resolve("logs").toString().replace("\\", "\\\\") + "\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(temporaryDirectory.resolve("logs"));

        ApplicationConfigDetection detection = service.detectApplication(application);
        assertThat(detection.getDatabases()).hasSize(1);
        assertThat(service.view().getApplicationConfig().getSelectedDatabaseId()).isEqualTo("database-1");
        assertThat(service.view().getApplicationConfig().getDatabasePassword()).isNull();
        assertThat(store.load().getInitialization().getApplicationConfigPath()).isEqualTo(application.toString());

        Path tomcat = temporaryDirectory.resolve("tomcat");
        Files.createDirectories(tomcat.resolve("bin"));
        Files.write(tomcat.resolve("bin/startup.sh"), "#!/bin/sh".getBytes(StandardCharsets.UTF_8));
        Files.write(tomcat.resolve("bin/shutdown.sh"), "#!/bin/sh".getBytes(StandardCharsets.UTF_8));
        InitializationPaths paths = InitializationPaths.defaults(work);
        paths.setTomcatHome(tomcat.toString());
        paths.setFrontendDirectory(temporaryDirectory.resolve("webapp").toString());

        InitializationView completedLocalValidation = service.saveAndValidatePaths(paths);
        assertThat(completedLocalValidation.getPaths().isWorkDirectoriesVerified()).isTrue();
        assertThat(completedLocalValidation.getPaths().isTomcatVerified()).isTrue();
        assertThat(Files.list(work.resolve("uploads")).count()).isZero();
    }

    @Test
    void rejectsMismatchedDatabaseTypeAndInvalidTomcatDirectory() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        ToolkitConfig config = ToolkitConfig.defaults();
        store.save(config);
        InitializationService service = new InitializationService(
                config, store, temporaryDirectory.resolve("work"), new ApplicationConfigDetector());
        service.saveProject(new InitializationProject("HR", "TOMCAT", "MYSQL", false, false));

        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/DMDEMO\n" +
                "spring.datasource.username: DMDEMO\n").getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> service.detectApplication(application))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MySQL");

        Path logs = temporaryDirectory.resolve("logs");
        Files.createDirectories(logs);
        Files.write(application, ("spring.datasource.url: jdbc:mysql://127.0.0.1:3306/hr\n" +
                "spring.datasource.username: hr\n" +
                "logging.file.path: " + logs.toString().replace("\\", "\\\\") + "\n")
                .getBytes(StandardCharsets.UTF_8));
        service.detectApplication(application);

        InitializationPaths paths = InitializationPaths.defaults(temporaryDirectory.resolve("work"));
        paths.setTomcatHome(temporaryDirectory.resolve("missing-tomcat").toString());
        assertThatThrownBy(() -> service.saveAndValidatePaths(paths))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Tomcat");
    }

    @Test
    void acceptsManualLogDirectoryWhenApplicationConfigurationDoesNotDeclareOne() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        ToolkitConfig config = ToolkitConfig.defaults();
        store.save(config);
        Path work = temporaryDirectory.resolve("work");
        InitializationService service = new InitializationService(
                config, store, work, new ApplicationConfigDetector());
        service.saveProject(new InitializationProject("HR3", "OTHER", "DM", false, false));

        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HJDMDEMO\n" +
                "spring.datasource.username: HJDMDEMO\n").getBytes(StandardCharsets.UTF_8));

        ApplicationConfigDetection detection = service.detectApplication(application);
        assertThat(detection.getLogDirectory()).isNull();

        Path logs = temporaryDirectory.resolve("log_path");
        Files.createDirectories(logs);
        InitializationPaths paths = InitializationPaths.defaults(work);
        paths.setApplicationLogDirectory(logs.toString());
        InitializationView validated = service.saveAndValidatePaths(paths);

        assertThat(validated.getApplicationConfig().getLogDirectory()).isEqualTo(logs.toString());
        assertThat(store.load().getInitialization().getLogDirectory()).isEqualTo(logs.toString());
    }

    @Test
    void completesOnlyAfterDependenciesAndSecurityAreVerified() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        ToolkitConfig config = ToolkitConfig.defaults();
        store.save(config);
        AtomicInteger databaseChecks = new AtomicInteger();
        AtomicInteger redisChecks = new AtomicInteger();
        InitializationDependencyVerifier verifier = new InitializationDependencyVerifier() {
            @Override public void verifyDatabase(ToolkitConfig.Database database) { databaseChecks.incrementAndGet(); }
            @Override public void verifyRedis(ToolkitConfig.Redis redis) { redisChecks.incrementAndGet(); }
        };
        InitializationService service = new InitializationService(
                config, store, temporaryDirectory.resolve("work"), new ApplicationConfigDetector(), verifier,
                new SecretHasher());
        ToolkitConfig.Security originalSecurity = config.getInitialization().getSecurity();

        service.saveProject(new InitializationProject("HR", "OTHER", "DM", true, false));
        Path logs = temporaryDirectory.resolve("logs");
        Files.createDirectories(logs);
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n" +
                "spring.datasource.username: HR\n" +
                "spring.datasource.password: db-secret\n" +
                "spring.redis.host: 127.0.0.1\n" +
                "spring.redis.port: 6379\n" +
                "spring.redis.password: redis-secret\n" +
                "logging.file.path: " + logs.toString().replace("\\", "\\\\") + "\n")
                .getBytes(StandardCharsets.UTF_8));
        service.detectApplication(application);
        service.saveAndValidatePaths(InitializationPaths.defaults(temporaryDirectory.resolve("work")));

        InitializationView completed = service.complete(new InitializationCompletion(
                "secondary-secret", "部署项目名称", "HR"));

        assertThat(completed.getState()).isEqualTo("READY");
        assertThat(databaseChecks).hasValue(1);
        assertThat(redisChecks).hasValue(1);
        ToolkitConfig persisted = store.load();
        assertThat(persisted.getInitializationState()).isEqualTo("READY");
        assertThat(config.getInitialization().getSecurity()).isSameAs(originalSecurity);
        assertThat(persisted.getInitialization().getSecurity().getSecondaryPasswordHash())
                .isNotBlank().doesNotContain("secondary-secret");
        assertThat(new SecretHasher().matches("secondary-secret",
                persisted.getInitialization().getSecurity().getSecondaryPasswordSalt(),
                persisted.getInitialization().getSecurity().getSecondaryPasswordHash(),
                persisted.getInitialization().getSecurity().getIterations())).isTrue();
    }

    @Test
    void refusesCompletionWhenApplicationConfigurationChangedAfterDetection() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        ToolkitConfig config = ToolkitConfig.defaults();
        store.save(config);
        InitializationService service = new InitializationService(
                config, store, temporaryDirectory.resolve("work"), new ApplicationConfigDetector(),
                new InitializationDependencyVerifier() {
                    @Override public void verifyDatabase(ToolkitConfig.Database database) { }
                    @Override public void verifyRedis(ToolkitConfig.Redis redis) { }
                }, new SecretHasher());
        service.saveProject(new InitializationProject("HR", "OTHER", "DM", false, false));
        Path logs = temporaryDirectory.resolve("logs");
        Files.createDirectories(logs);
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n" +
                "spring.datasource.username: HR\n" +
                "logging.file.path: " + logs.toString().replace("\\", "\\\\") + "\n")
                .getBytes(StandardCharsets.UTF_8));
        service.detectApplication(application);
        service.saveAndValidatePaths(InitializationPaths.defaults(temporaryDirectory.resolve("work")));
        Files.write(application, "# changed\n".getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);

        assertThatThrownBy(() -> service.complete(new InitializationCompletion(
                "secondary-secret", "部署项目名称", "HR")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("发生变化");
        assertThat(config.getInitializationState()).isEqualTo("DRAFT");
    }

    @Test
    void moduleWorkflowKeepsFailedModulesLocalAndCompletesAfterExplicitSkips() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        ToolkitConfig config = ToolkitConfig.defaults();
        store.save(config);
        Path work = temporaryDirectory.resolve("work");
        Files.createDirectories(work);
        InitializationDependencyVerifier verifier = new InitializationDependencyVerifier() {
            @Override public void verifyDatabase(ToolkitConfig.Database database) { }
            @Override public void verifyRedis(ToolkitConfig.Redis redis) { }
        };
        InitializationService service = new InitializationService(config, store, work,
                new ApplicationConfigDetector(), verifier, new SecretHasher());
        Path logs = temporaryDirectory.resolve("logs");
        Files.createDirectories(logs);
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n" +
                "spring.datasource.username: HR\n" +
                "spring.datasource.password: db-secret\n" +
                "spring.redis.host: 127.0.0.1\n" +
                "spring.redis.port: 6379\n" +
                "logging.file.path: " + logs.toString().replace("\\", "\\\\") + "\n")
                .getBytes(StandardCharsets.UTF_8));

        InitializationBindingResult bound = service.bindApplication("HR", "OTHER", "DM", false, application);
        assertThat(bound.getView().isBindingVerified()).isTrue();
        service.verifyModule("LOGS", new InitializationModuleRequest());
        service.verifyModule("DATABASE", new InitializationModuleRequest());
        service.verifyModule("REDIS", new InitializationModuleRequest());
        service.skipModule("WORKSPACE");
        for (InitializationModuleKey key : InitializationModuleKey.values()) {
            if (!Arrays.asList("LOGS", "DATABASE", "REDIS", "WORKSPACE").contains(key.name())) service.skipModule(key.name());
        }
        InitializationView done = service.completeModules(new InitializationCompletion(
                "secondary-secret", "部署项目名称", "HR"), true);
        assertThat(done.getState()).isEqualTo("READY");
        assertThat(done.getModules()).anyMatch(module -> "DATABASE".equals(module.getKey()) && "PASSED".equals(module.getStatus()));
        assertThat(done.getModules()).anyMatch(module -> "WAR".equals(module.getKey()) && "SKIPPED".equals(module.getStatus()));
    }

    @Test
    void moduleLogVerificationUsesThePathSubmittedByTheCurrentStep() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        ToolkitConfig config = ToolkitConfig.defaults();
        store.save(config);
        Path work = temporaryDirectory.resolve("work");
        Files.createDirectories(work);
        InitializationService service = new InitializationService(config, store, work,
                new ApplicationConfigDetector(), new InitializationDependencyVerifier() {
                    @Override public void verifyDatabase(ToolkitConfig.Database database) { }
                    @Override public void verifyRedis(ToolkitConfig.Redis redis) { }
                }, new SecretHasher());

        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n" +
                "spring.datasource.username: HR\n").getBytes(StandardCharsets.UTF_8));
        service.bindApplication("HR", "OTHER", "DM", false, application);
        Path logs = temporaryDirectory.resolve("manual-log-path");
        Files.createDirectories(logs);
        InitializationModuleRequest request = new InitializationModuleRequest();
        InitializationPaths paths = InitializationPaths.defaults(work);
        paths.setApplicationLogDirectory(logs.toString());
        request.setPaths(paths);

        InitializationView result = service.verifyModule("LOGS", request);

        assertThat(result.getModules()).anyMatch(module -> "LOGS".equals(module.getKey())
                && "PASSED".equals(module.getStatus()));
        assertThat(store.load().getInitialization().getLogDirectory()).isEqualTo(logs.toString());
    }
}
