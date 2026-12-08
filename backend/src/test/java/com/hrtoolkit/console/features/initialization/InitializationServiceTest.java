package com.hrtoolkit.console.features.initialization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    @Test void persistsChineseFailureSeparatelyFromTechnicalDetails() throws Exception {
        ToolkitConfig config=ToolkitConfig.defaults();config.getInitialization().setBindingVerified(true);
        InitializationService service=new InitializationService(config,new YamlConfigStore(temporaryDirectory.resolve("diagnostic.yml")),temporaryDirectory.resolve("work"),new ApplicationConfigDetector(),new InitializationDependencyVerifier(){
            @Override public void verifyDatabase(ToolkitConfig.Database database){throw InitializationConnectionDiagnostics.database(new java.sql.SQLException("invalid password", "28000"));}
            @Override public void verifyRedis(ToolkitConfig.Redis redis){}
        },new SecretHasher());
        service.verifyModule("DATABASE",null);
        ToolkitConfig.ModuleState result=config.getInitialization().getModules().get("DATABASE");
        assertThat(result.getMessage()).contains("数据库账号认证失败");
        assertThat(result.getDetail()).contains("SQLState=28000");
    }

    @Test
    void suggestsMissingLogsForAnOldBoundDraftWithoutSavingOrReplacingItsTargets() throws Exception {
        ToolkitConfig config = ToolkitConfig.defaults();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("toolkit.yml"));
        InitializationService service = new InitializationService(config, store, temporaryDirectory.resolve("work"), new ApplicationConfigDetector());
        Path application = temporaryDirectory.resolve("application.yml");
        Path logs = Files.createDirectories(temporaryDirectory.resolve("recognized-logs"));
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:9/HR\n" +
                "spring.datasource.username: HR\nlogging.home: '" + logs + "'\n").getBytes(StandardCharsets.UTF_8));
        service.bindApplication("HR", "OTHER", "DM", false, application);
        config.getInitialization().setLogDirectory(null);
        config.getInitialization().setLogSourcePath(null);
        store.save(config);
        byte[] before = Files.readAllBytes(temporaryDirectory.resolve("toolkit.yml"));
        assertThat(service.view().getApplicationConfig().getLogDirectory()).isEqualTo(logs.toString());
        assertThat(config.getInitialization().getLogDirectory()).isNull();
        assertThat(Files.readAllBytes(temporaryDirectory.resolve("toolkit.yml"))).isEqualTo(before);
        config.getInitialization().setLogDirectory("/manual/target");
        assertThat(service.view().getApplicationConfig().getLogDirectory()).isEqualTo("/manual/target");
        config.getInitialization().setLogDirectory(null);
        config.setInitializationState("READY");
        assertThat(service.view().getApplicationConfig().getLogDirectory()).isNull();
        config.setInitializationState("DRAFT");
        Files.write(application, "logging.home: /changed/target\n".getBytes(StandardCharsets.UTF_8));
        assertThat(service.view().getApplicationConfig().getLogDirectory()).isNull();
    }

    @Test
    void bindsDetectedLogHomeAndPersistsVerifiedManualOverrideWithoutChangingApplicationYaml() throws Exception {
        ToolkitConfig config = ToolkitConfig.defaults();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("toolkit.yml"));
        Path work = temporaryDirectory.resolve("work");
        InitializationService service = new InitializationService(config, store, work, new ApplicationConfigDetector());
        Path detectedLogs = Files.createDirectories(temporaryDirectory.resolve("detected-logs"));
        Path manualLogs = Files.createDirectories(temporaryDirectory.resolve("manual-logs"));
        Files.write(detectedLogs.resolve("longshine.error.log"), new byte[0]);
        Files.write(manualLogs.resolve("longshine.info.log"), new byte[0]);
        Path application = temporaryDirectory.resolve("application.yml");
        byte[] originalYaml = ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n" +
                "spring.datasource.username: HR\nlogging.home: '" + detectedLogs + "'\n")
                .getBytes(StandardCharsets.UTF_8);
        Files.write(application, originalYaml);

        InitializationBindingResult bound = service.bindApplication("HR", "OTHER", "DM", false, application);
        assertThat(bound.getDetection().getLogSourcePath()).isEqualTo("logging.home");
        assertThat(bound.getView().getApplicationConfig().getLogDirectory()).isEqualTo(detectedLogs.toString());
        assertThat(service.verifyModule("LOGS", new InitializationModuleRequest()).getModules())
                .anyMatch(module -> "LOGS".equals(module.getKey()) && "PASSED".equals(module.getStatus()));
        assertThat(store.load().getInitialization().getLogSourcePath()).isEqualTo("logging.home");

        InitializationPaths paths = new InitializationPaths();
        paths.setApplicationLogDirectory(manualLogs.resolve("unused/..").toString());
        InitializationModuleRequest request = new InitializationModuleRequest();
        request.setPaths(paths);
        InitializationView result = service.verifyModule("LOGS", request);

        assertThat(result.getModules()).anyMatch(module -> "LOGS".equals(module.getKey())
                && "PASSED".equals(module.getStatus()));
        assertThat(result.getApplicationConfig().getLogDirectory()).isEqualTo(manualLogs.toString());
        assertThat(store.load().getInitialization().getLogDirectory()).isEqualTo(manualLogs.toString());
        assertThat(store.load().getInitialization().getLogSourcePath()).isNull();
        assertThat(Files.readAllBytes(application)).isEqualTo(originalYaml);
    }

    @Test
    void rejectedLogDirectoriesDoNotReplaceTheLastSavedDirectoryOrSource() throws Exception {
        Path original = Files.createDirectories(temporaryDirectory.resolve("original-logs"));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.getInitialization().setBindingVerified(true);
        config.getInitialization().setLogDirectory(original.toString());
        config.getInitialization().setLogSourcePath("logging.home");
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("toolkit.yml"));
        store.save(config);
        InitializationService service = new InitializationService(config, store, temporaryDirectory.resolve("work"),
                new ApplicationConfigDetector());
        Path file = temporaryDirectory.resolve("not-a-directory");
        Files.write(file, new byte[]{1});
        for (String rejected : new String[]{temporaryDirectory.resolve("missing").toString(),
                file.toString(), ".", "", "   "}) {
            InitializationPaths paths = new InitializationPaths();
            paths.setApplicationLogDirectory(rejected);
            InitializationModuleRequest request = new InitializationModuleRequest();
            request.setPaths(paths);
            InitializationView result = service.verifyModule("LOGS", request);
            assertThat(result.getModules()).as(rejected).anyMatch(module -> "LOGS".equals(module.getKey())
                    && "FAILED".equals(module.getStatus()));
            assertThat(result.getApplicationConfig().getLogDirectory()).isEqualTo(original.toString());
            assertThat(store.load().getInitialization().getLogDirectory()).isEqualTo(original.toString());
            assertThat(store.load().getInitialization().getLogSourcePath()).isEqualTo("logging.home");
        }
    }

    @Test
    void restoresSafeSavedInterfaceAndBackupSnapshotsInDraftAndSettingsWithoutExposingSshSecrets() throws Exception {
        ObjectMapper json = new ObjectMapper();
        for (String state : new String[]{"DRAFT", "READY"}) {
            ToolkitConfig config = ToolkitConfig.defaults();
            config.setInitializationState(state);
            config.getInitialization().setInterfaceEnabled(true);
            ToolkitConfig.InterfacePackage interfacePackage = config.getInitialization().getInterfacePackage();
            interfacePackage.setJarPath("/app/integration/custom.jar");
            interfacePackage.setConfigPath("/app/integration/application.yml");
            interfacePackage.setStartCommand("java -Xmx512m -jar /app/integration/custom.jar");
            interfacePackage.setPort(19095);
            interfacePackage.setHealthUrl("http://127.0.0.1:19095/health");
            interfacePackage.setStartupTimeoutSeconds(600);
            ToolkitConfig.DatabaseBackup backup = config.getDatabaseBackup();
            backup.setHost("db-backup.internal"); backup.setSshPort(2240); backup.setUsername("hrtoolkitbackup");
            backup.setDexpPath("/custom/dm/bin/dexp"); backup.setDimpPath("/custom/dm/bin/dimp");
            backup.setRemoteDirectory("/srv/dm-backups"); backup.setLocalDirectory("/srv/app-backups");
            backup.setPrivateKeyPath("/private/key-location");
            config.getInitialization().getDatabase().setPassword("database-secret");
            config.getInitialization().getRedis().setPassword("redis-secret");
            YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve(state + ".yml"));
            store.save(config);
            ToolkitConfig saved = store.load();
            InitializationView snapshot = new InitializationService(saved, store, temporaryDirectory.resolve("work"),
                    new ApplicationConfigDetector()).view();
            // A returned view is a snapshot, not the mutable configuration object.
            saved.getInitialization().getInterfacePackage().setJarPath("/changed.jar");
            saved.getDatabaseBackup().setUsername("changed-user");
            JsonNode result = json.valueToTree(snapshot);
            JsonNode actualInterface = result.path("interfacePackage");
            assertThat(actualInterface.path("jarPath").asText()).isEqualTo("/app/integration/custom.jar");
            assertThat(actualInterface.path("configPath").asText()).isEqualTo("/app/integration/application.yml");
            assertThat(actualInterface.path("startCommand").asText()).isEqualTo("java -Xmx512m -jar /app/integration/custom.jar");
            assertThat(actualInterface.path("port").asInt()).isEqualTo(19095);
            assertThat(actualInterface.path("healthUrl").asText()).isEqualTo("http://127.0.0.1:19095/health");
            assertThat(actualInterface.path("startupTimeoutSeconds").asInt()).isEqualTo(600);
            assertThat(actualInterface.size()).isEqualTo(6);
            JsonNode actualBackup = result.path("backup");
            assertThat(actualBackup.path("host").asText()).isEqualTo("db-backup.internal");
            assertThat(actualBackup.path("sshPort").asInt()).isEqualTo(2240);
            assertThat(actualBackup.path("username").asText()).isEqualTo("hrtoolkitbackup");
            assertThat(actualBackup.path("dexpPath").asText()).isEqualTo("/custom/dm/bin/dexp");
            assertThat(actualBackup.path("dimpPath").asText()).isEqualTo("/custom/dm/bin/dimp");
            assertThat(actualBackup.path("installationDirectory").isNull()).isTrue();
            assertThat(actualBackup.path("remoteDirectory").asText()).isEqualTo("/srv/dm-backups");
            assertThat(actualBackup.path("localDirectory").asText()).isEqualTo("/srv/app-backups");
            assertThat(actualBackup.size()).isEqualTo(10);
            assertThat(actualBackup.has("sshHostFingerprint")).isTrue();
            assertThat(actualBackup.has("sshHostKeyType")).isTrue();
            assertThat(result.toString()).doesNotContain("database-secret", "redis-secret", "/private/key-location",
                    "privateKey", "\"password\"");
        }
    }

    @Test
    void interfaceVerificationRequiresAnActualPortBeforeMarkingTheModuleUsable() throws Exception {
        Path jar = temporaryDirectory.resolve("interface.jar");
        Path application = temporaryDirectory.resolve("interface-application.yml");
        Files.write(jar, new byte[]{1});
        Files.write(application, "server:\n  port: 19095\n".getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("DRAFT");
        config.getInitialization().setBindingVerified(true);
        InitializationService service = new InitializationService(config,
                new YamlConfigStore(temporaryDirectory.resolve("interface-validation.yml")),
                temporaryDirectory.resolve("work"), new ApplicationConfigDetector());
        InitializationModuleRequest.InterfaceInput value = new InitializationModuleRequest.InterfaceInput();
        value.setEnabled(true);
        value.setJarPath(jar.toString()); value.setConfigPath(application.toString());
        value.setStartCommand("nohup java -jar interface.jar > nohup.out 2>&1 &");
        InitializationModuleRequest request = new InitializationModuleRequest(); request.setInterfacePackage(value);
        for (Integer port : new Integer[]{null, 0, 65536}) {
            value.setPort(port);
            assertThat(service.verifyModule("INTERFACE", request).getModules()).anyMatch(module ->
                    "INTERFACE".equals(module.getKey()) && "FAILED".equals(module.getStatus())
                            && module.getMessage().contains("端口"));
        }
        value.setPort(19095);
        assertThat(service.verifyModule("INTERFACE", request).getModules()).anyMatch(module ->
                "INTERFACE".equals(module.getKey()) && "PASSED".equals(module.getStatus()));
    }

    @Test
    void filesVerificationChecksAndPersistsTheSubmittedUploadPathOnlyAfterPassing() throws Exception {
        for (String state : new String[]{"DRAFT", "READY"}) {
            Path root = Files.createDirectories(temporaryDirectory.resolve("files-" + state));
            Path original = Files.createDirectories(root.resolve("original-uploads"));
            Path submitted = root.resolve("unused/../new-uploads");
            Path expected = submitted.toAbsolutePath().normalize();
            ToolkitConfig config = ToolkitConfig.defaults();
            config.setInitializationState(state);
            config.getInitialization().setBindingVerified(true);
            config.getInitialization().getPaths().setUploadDirectory(original.toString());
            config.getInitialization().getPaths().setBackupDirectory("existing-backups");
            config.getInitialization().getPaths().setTomcatStartupTimeoutSeconds(1800);
            config.getInitialization().setLogSourcePath("logging.file.path");
            YamlConfigStore store = new YamlConfigStore(root.resolve("toolkit.yml"));
            store.save(config);
            InitializationService service = new InitializationService(config, store, root.resolve("work"),
                    new ApplicationConfigDetector());
            InitializationPaths paths = new InitializationPaths();
            paths.setUploadDirectory(submitted.toString());
            paths.setBackupDirectory("must-not-replace-backups");
            paths.setTomcatStartupTimeoutSeconds(900);
            InitializationModuleRequest request = new InitializationModuleRequest(); request.setPaths(paths);

            InitializationView result = service.verifyModule("FILES", request);

            assertThat(result.getModules()).anyMatch(module -> "FILES".equals(module.getKey())
                    && "PASSED".equals(module.getStatus()));
            assertThat(expected).isEmptyDirectory();
            assertThat(result.getPaths().getUploadDirectory()).isEqualTo(expected.toString());
            assertThat(config.getInitialization().getPaths().getUploadDirectory()).isEqualTo(expected.toString());
            ToolkitConfig saved = store.load();
            assertThat(saved.getInitialization().getPaths().getUploadDirectory()).isEqualTo(expected.toString());
            assertThat(saved.getInitialization().getModules().get("FILES").getStatus()).isEqualTo("PASSED");
            assertThat(saved.getInitialization().isRevalidationPending()).isEqualTo("READY".equals(state));
            assertThat(saved.getInitialization().getPaths().getBackupDirectory()).isEqualTo("existing-backups");
            assertThat(saved.getInitialization().getPaths().getTomcatStartupTimeoutSeconds()).isEqualTo(1800);
            assertThat(saved.getInitialization().getLogSourcePath()).isEqualTo("logging.file.path");
        }
    }

    @Test
    void rejectedFilesPathsFailTheModuleWithoutReplacingTheLastSavedUploadPath() throws Exception {
        Path original = Files.createDirectories(temporaryDirectory.resolve("original-uploads"));
        Path blockedParent = temporaryDirectory.resolve("not-a-directory");
        Files.write(blockedParent, new byte[]{1});
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setBindingVerified(true);
        config.getInitialization().getPaths().setUploadDirectory(original.toString());
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("files-rejected.yml"));
        store.save(config);
        InitializationService service = new InitializationService(config, store, temporaryDirectory.resolve("work"),
                new ApplicationConfigDetector());
        for (String rejected : new String[]{blockedParent.resolve("uploads").toString(), "", "   "}) {
            config.getInitialization().setRevalidationPending(false);
            config.getInitialization().getModules().put("FILES", new ToolkitConfig.ModuleState("PASSED", "old", null, null));
            InitializationPaths paths = new InitializationPaths(); paths.setUploadDirectory(rejected);
            InitializationModuleRequest request = new InitializationModuleRequest(); request.setPaths(paths);

            InitializationView result = service.verifyModule("FILES", request);

            assertThat(result.getModules()).anyMatch(module -> "FILES".equals(module.getKey())
                    && "FAILED".equals(module.getStatus()));
            assertThat(result.getPaths().getUploadDirectory()).isEqualTo(original.toString());
            assertThat(config.getInitialization().getPaths().getUploadDirectory()).isEqualTo(original.toString());
            ToolkitConfig saved = store.load();
            assertThat(saved.getInitialization().getPaths().getUploadDirectory()).isEqualTo(original.toString());
            assertThat(saved.getInitialization().getModules().get("FILES").getStatus()).isEqualTo("FAILED");
            assertThat(saved.getInitialization().isRevalidationPending()).isTrue();
        }
    }

    @Test
    void filesVerificationWithoutAnUploadEditRetainsTheSavedPathAndExistingPendingGate() throws Exception {
        Path original = Files.createDirectories(temporaryDirectory.resolve("saved-uploads"));
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setBindingVerified(true);
        config.getInitialization().getPaths().setUploadDirectory(original.toString());
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("files-unchanged.yml"));
        store.save(config);
        InitializationService service = new InitializationService(config, store, temporaryDirectory.resolve("work"),
                new ApplicationConfigDetector());
        InitializationModuleRequest withoutPaths = new InitializationModuleRequest();
        InitializationModuleRequest withoutUpload = new InitializationModuleRequest();
        withoutUpload.setPaths(new InitializationPaths());
        InitializationModuleRequest sameUpload = new InitializationModuleRequest();
        InitializationPaths paths = new InitializationPaths(); paths.setUploadDirectory(original.toString());
        sameUpload.setPaths(paths);
        for (boolean pending : new boolean[]{false, true}) {
            config.getInitialization().setRevalidationPending(pending);
            for (InitializationModuleRequest request : new InitializationModuleRequest[]{null, withoutPaths, withoutUpload, sameUpload}) {
                InitializationView result = service.verifyModule("FILES", request);
                assertThat(result.getModules()).anyMatch(module -> "FILES".equals(module.getKey())
                        && "PASSED".equals(module.getStatus()));
                ToolkitConfig saved = store.load();
                assertThat(saved.getInitialization().getPaths().getUploadDirectory()).isEqualTo(original.toString());
                assertThat(saved.getInitialization().isRevalidationPending()).isEqualTo(pending);
            }
        }
        assertThat(original).isEmptyDirectory();
    }

    @Test
    void distinguishesVerifiedManualLogOverridesFromTheApplicationYamlSource() throws Exception {
        ToolkitConfig config = ToolkitConfig.defaults();
        YamlConfigStore store = new YamlConfigStore(temporaryDirectory.resolve("manual-log.yml"));
        store.save(config);
        Path original = Files.createDirectories(temporaryDirectory.resolve("configured-logs"));
        Path manual = Files.createDirectories(temporaryDirectory.resolve("manual-logs"));
        Files.write(original.resolve("longshine.error.log"), new byte[0]);
        Files.write(manual.resolve("longshine.info.log"), new byte[0]);
        Path application = temporaryDirectory.resolve("log-source-application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\nlogging.file.path: '"
                + original.toString().replace("\\", "/") + "'\n").getBytes(StandardCharsets.UTF_8));
        InitializationService service = new InitializationService(config, store, temporaryDirectory.resolve("work"),
                new ApplicationConfigDetector());
        service.bindApplication("HR", "OTHER", "DM", false, application);
        InitializationPaths paths = new InitializationPaths();
        InitializationModuleRequest request = new InitializationModuleRequest();
        request.setPaths(paths);
        paths.setApplicationLogDirectory(manual.toString());
        service.verifyModule("LOGS", request);
        assertThat(store.load().getInitialization().getLogSourcePath()).isNull();
        paths.setApplicationLogDirectory(original.toString());
        service.verifyModule("LOGS", request);
        assertThat(store.load().getInitialization().getLogSourcePath()).isEqualTo("logging.file.path");
        InitializationPaths legacy = InitializationPaths.defaults(temporaryDirectory.resolve("work"));
        legacy.setApplicationLogDirectory(manual.toString());
        service.saveAndValidatePaths(legacy);
        assertThat(store.load().getInitialization().getLogSourcePath()).isNull();
    }

    @Test
    void validatesAndPersistsTomcatStartupTimeoutWithoutReplacingItWithWorkspaceDefaults() throws Exception {
        Path file = temporaryDirectory.resolve("timeout-toolkit.yml");
        ToolkitConfig config = ToolkitConfig.defaults();
        YamlConfigStore store = new YamlConfigStore(file);
        store.save(config);
        InitializationService service = new InitializationService(config, store, temporaryDirectory.resolve("work"),
                new ApplicationConfigDetector());
        Path application = temporaryDirectory.resolve("timeout-application.yml");
        Files.write(application, "spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n".getBytes(StandardCharsets.UTF_8));
        service.bindApplication("HR", "TOMCAT", "DM", false, application);
        Path home = Files.createDirectories(temporaryDirectory.resolve("tomcat-timeout/bin")).getParent();
        Files.write(home.resolve("bin/startup.sh"), new byte[]{1});
        Files.write(home.resolve("bin/shutdown.sh"), new byte[]{1});
        InitializationPaths paths = new InitializationPaths();
        paths.setTomcatHome(home.toString());
        paths.setTomcatStartupTimeoutSeconds(1800);
        InitializationModuleRequest request = new InitializationModuleRequest();
        request.setPaths(paths);
        InitializationView view = service.verifyModule("MIDDLEWARE", request);
        assertThat(view.getPaths().getTomcatStartupTimeoutSeconds()).isEqualTo(1800);
        assertThat(store.load().getInitialization().getPaths().getTomcatStartupTimeoutSeconds()).isEqualTo(1800);
        paths.setTomcatStartupTimeoutSeconds(3601);
        assertThat(service.verifyModule("MIDDLEWARE", request).getModules()).anyMatch(module ->
                "MIDDLEWARE".equals(module.getKey()) && "FAILED".equals(module.getStatus()));
        assertThat(config.getInitialization().getPaths().getTomcatStartupTimeoutSeconds()).isEqualTo(1800);
        InitializationPaths legacy = InitializationPaths.defaults(temporaryDirectory.resolve("work"));
        legacy.setApplicationLogDirectory(Files.createDirectories(temporaryDirectory.resolve("timeout-logs")).toString());
        legacy.setTomcatHome(home.toString());
        legacy.setTomcatStartupTimeoutSeconds(3601);
        assertThatThrownBy(() -> service.saveAndValidatePaths(legacy)).hasMessageContaining("60 至 3600");
        assertThat(config.getInitialization().getPaths().getTomcatStartupTimeoutSeconds()).isEqualTo(1800);
    }

    @Test
    void settingsRebindingKeepsInitializedShellAndSecurityWhileResettingModuleGates() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        YamlConfigStore store = new YamlConfigStore(configPath);
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().getSecurity().setSecondaryPasswordHash("existing-password-hash");
        store.save(config);
        InitializationService service = new InitializationService(config, store, temporaryDirectory.resolve("work"),
                new ApplicationConfigDetector(), new InitializationDependencyVerifier() {
                    @Override public void verifyDatabase(ToolkitConfig.Database database) { }
                    @Override public void verifyRedis(ToolkitConfig.Redis redis) { }
                }, new SecretHasher());
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n"
                + "spring.datasource.username: HR\n").getBytes(StandardCharsets.UTF_8));

        InitializationBindingResult bound = service.bindApplication("HR", "BES", "DM", false, application);

        assertThat(bound.getView().getState()).isEqualTo("READY");
        assertThat(bound.getView().getModules()).allMatch(module -> "UNVERIFIED".equals(module.getStatus()));
        assertThat(config.getInitialization().isDatabaseVerified()).isFalse();
        assertThat(new com.hrtoolkit.console.platform.capability.CapabilityService(config, configPath)
                .decision(com.hrtoolkit.console.platform.capability.CapabilityKey.SETTINGS_WRITE).isAvailable()).isTrue();
        assertThat(new com.hrtoolkit.console.platform.capability.CapabilityService(config, configPath)
                .decision(com.hrtoolkit.console.platform.capability.CapabilityKey.DB_TERMINAL).isAvailable()).isFalse();
        assertThat(store.load().getInitialization().getSecurity().getSecondaryPasswordHash()).isEqualTo("existing-password-hash");
        service.verifyModule("DATABASE", new InitializationModuleRequest());
        assertThat(new com.hrtoolkit.console.platform.capability.CapabilityService(config, configPath)
                .decision(com.hrtoolkit.console.platform.capability.CapabilityKey.DB_TERMINAL).isAvailable()).isFalse();
        for (InitializationModuleKey key : InitializationModuleKey.values()) {
            if (key != InitializationModuleKey.DATABASE) service.skipModule(key.name());
        }
        service.confirmModules(true);
        assertThat(new com.hrtoolkit.console.platform.capability.CapabilityService(config, configPath)
                .decision(com.hrtoolkit.console.platform.capability.CapabilityKey.DB_TERMINAL).isAvailable()).isTrue();
        Path replacementLogs = Files.createDirectories(temporaryDirectory.resolve("new-logs"));
        InitializationModuleRequest edited = new InitializationModuleRequest();
        InitializationPaths editedPaths = new InitializationPaths();
        editedPaths.setApplicationLogDirectory(replacementLogs.toString());
        edited.setPaths(editedPaths);
        service.verifyModule("LOGS", edited);
        assertThat(config.getInitialization().isRevalidationPending()).isTrue();
        service.confirmModules(true);
        config.getInitialization().setRevalidationPending(true);
        Path storeTemporary = configPath.resolveSibling(configPath.getFileName() + ".tmp");
        Files.createDirectories(storeTemporary);
        Files.write(storeTemporary.resolve("prevent-store-replace"), new byte[]{1});
        assertThatThrownBy(() -> service.confirmModules(true)).isInstanceOf(java.io.IOException.class);
        assertThat(config.getInitialization().isRevalidationPending()).isTrue();
    }

    @Test
    void rejectedBindingDoesNotMutatePreviouslyWorkingProject() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setApplicationName("existing-project");
        config.getInitialization().setDatabaseVerified(true);
        YamlConfigStore store = new YamlConfigStore(configPath);
        store.save(config);
        InitializationService service = new InitializationService(config, store, temporaryDirectory.resolve("work"),
                new ApplicationConfigDetector());
        assertThatThrownBy(() -> service.bindApplication("replacement", "TOMCAT", "DM", false,
                temporaryDirectory.resolve("missing.yml"))).isInstanceOf(Exception.class);
        assertThat(config.getInitializationState()).isEqualTo("READY");
        assertThat(config.getInitialization().getApplicationName()).isEqualTo("existing-project");
        assertThat(config.getInitialization().isDatabaseVerified()).isTrue();
        assertThat(store.load().getInitialization().getApplicationName()).isEqualTo("existing-project");
    }

    @Test
    void workspaceFilesystemFailureIsPersistedAsAFailedModule() throws Exception {
        Path configPath = temporaryDirectory.resolve("hr-toolkit.yml");
        ToolkitConfig config = ToolkitConfig.defaults();
        YamlConfigStore store = new YamlConfigStore(configPath); store.save(config);
        Path work = temporaryDirectory.resolve("work");
        InitializationService service = new InitializationService(config, store, work, new ApplicationConfigDetector());
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, "spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\nspring.datasource.username: HR\n".getBytes(StandardCharsets.UTF_8));
        service.bindApplication("HR", "OTHER", "DM", false, application);
        Path blockedParent = temporaryDirectory.resolve("not-a-directory");
        Files.write(blockedParent, new byte[]{1});
        InitializationPaths paths = InitializationPaths.defaults(work);
        paths.setUploadDirectory(blockedParent.resolve("uploads").toString());
        InitializationModuleRequest request = new InitializationModuleRequest(); request.setPaths(paths);

        InitializationView view = service.verifyModule("WORKSPACE", request);

        assertThat(view.getModules()).anyMatch(module -> "WORKSPACE".equals(module.getKey()) && "FAILED".equals(module.getStatus()));
        assertThat(store.load().getInitialization().getModules().get("WORKSPACE").getStatus()).isEqualTo("FAILED");
    }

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
        Files.write(temporaryDirectory.resolve("logs/longshine.info.log"), new byte[0]);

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
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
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
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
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
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n" +
                "spring.datasource.username: HR\n" +
                "spring.datasource.password: db-secret\n" +
                "spring.redis.host: 127.0.0.1\n" +
                "spring.redis.port: 6379\n" +
                "spring.redis.database: 0\n" +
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
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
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
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
        Path application = temporaryDirectory.resolve("application.yml");
        Files.write(application, ("spring.datasource.url: jdbc:dm://127.0.0.1:5236/HR\n" +
                "spring.datasource.username: HR\n" +
                "spring.datasource.password: db-secret\n" +
                "spring.redis.host: 127.0.0.1\n" +
                "spring.redis.port: 6379\n" +
                "spring.redis.database: 0\n" +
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
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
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
