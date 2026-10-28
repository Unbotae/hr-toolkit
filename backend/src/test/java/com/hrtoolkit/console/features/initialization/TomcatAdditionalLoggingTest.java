package com.hrtoolkit.console.features.initialization;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.assertThat;

class TomcatAdditionalLoggingTest {
    @TempDir Path temp;

    private Path write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent()); Files.write(file, text.getBytes(StandardCharsets.UTF_8)); return file;
    }
    private Path external(String project, String extra) throws Exception {
        return write(temp.resolve(project + "/config/application.yml"), "spring.datasource.url: jdbc:dm://127.0.0.1:9/EXTERNAL\n" +
                "spring.datasource.username: EXTERNAL\nspring.redis.host: external.invalid\n" + extra);
    }
    private Path embedded(String project) throws Exception {
        return write(temp.resolve(project + "/tomcat/webapps/longshine/WEB-INF/classes/application.yml"),
                "#Mybatis输出sql日志\nlogging:\n  home: /home/javaweb/logs\n  name: longshine\n  level:\n    com.beenflash.web.base.common.system.mapper: debug\n" +
                "spring.datasource.url: jdbc:dm://127.0.0.1:9/WRONG_EMBEDDED_DB\nspring.datasource.username: WRONG_EMBEDDED_DB\nspring.redis.host: wrong-embedded.invalid\n");
    }
    private Path process(String pid, String project, Path bound, String property) throws Exception {
        String arguments = String.join("\u0000", Arrays.asList("java", "-Dcatalina.base=" + temp.resolve(project + "/tomcat"),
                "-Dspring.config." + property + "=" + bound.getParent().toUri(), "org.apache.catalina.startup.Bootstrap", "start")) + "\u0000";
        return write(temp.resolve("proc/" + pid + "/cmdline"), arguments);
    }
    private ApplicationConfigDetector detector() { return new ApplicationConfigDetector(temp.resolve("proc"), () -> null); }

    @Test void readsProvidedLoggingHomeDirectlyWithoutTomcat() throws Exception {
        assertThat(detector().detect(embedded("one")).getLogDirectory()).isEqualTo("/home/javaweb/logs");
    }
    @Test void externalDirectoryDoesNotSuppressTheEmbeddedLoggingNameAndKeepsItAfterStop() throws Exception {
        Path bound = external("one", "logging.home: /external/logs\n"); Path inside = embedded("one");
        write(inside, "logging.home: /inside/logs\nlogging.name: hr3\n");
        Path cmd = process("101", "one", bound, "additional-location");
        ApplicationConfigDetection detected = detector().detect(bound);
        assertThat(detected.getLogDirectory()).isEqualTo("/external/logs");
        assertThat(detected.getLogName()).isEqualTo("hr3");
        String source = detected.getLogSourcePath(); Files.delete(cmd);
        assertThat(new ApplicationConfigDetector(temp.resolve("proc"), () -> source).detect(bound).getLogName()).isEqualTo("hr3");
    }
    @Test void dottedProfileSelectorsAndActiveSettingsChooseOnlyTheEffectiveLoggingName() throws Exception {
        for (String selector : new String[]{"spring.config.activate.on-profile", "spring.profiles"}) {
            Path bound = external("one", "spring.profiles.active: prod\nlogging.name: hr-prod\n---\n"
                    + selector + ": test\nlogging.name: hr-test\n");
            assertThat(detector().detect(bound).getLogName()).as(selector).isEqualTo("hr-prod");
            external("one", "spring.profiles.active: prod\nlogging.name: hr-base\n---\n"
                    + selector + ": prod\nlogging.name: hr-live\n");
            assertThat(detector().detect(bound).getLogName()).isEqualTo("hr-live");
        }
    }
    @Test void externalNameReferencesCanResolvePropertiesFromTheAssociatedEmbeddedConfiguration() throws Exception {
        Path inside = embedded("one"); write(inside, "hr.logName: hr3\n");
        for (String value : new String[]{"${hr.logName}", "${hr.logName:longshine}"}) {
            Path bound = external("one", "logging.home: /external/logs\nlogging.name: '" + value + "'\n");
            process("101", "one", bound, "additional-location");
            assertThat(detector().detect(bound).getLogName()).as(value).isEqualTo("hr3");
        }
    }
    @Test void mergesOnlyLoggingFromTheUniqueTomcatUsingThisAdditionalFile() throws Exception {
        Path bound = external("one", ""); embedded("one"); process("101", "one", bound, "additional-location");
        ApplicationConfigDetection result = detector().detect(bound);
        assertThat(result.getLogDirectory()).isEqualTo("/home/javaweb/logs");
        assertThat(result.getDatabases().get(0).getUsername()).isEqualTo("EXTERNAL");
        assertThat(result.getRedis().getHost()).isEqualTo("external.invalid");
        assertThat(result.getLogSourcePath()).startsWith("tomcat-additional:");
    }
    @Test void preservesExternalLoggingOverridesAndDoesNotResolveUnknownExplicitValuesFromAnotherFile() throws Exception {
        Path bound = external("one", "logging.home: /external/logs\n"); embedded("one"); process("101", "one", bound, "additional-location");
        assertThat(detector().detect(bound).getLogDirectory()).isEqualTo("/external/logs");
        external("one", "logging.home: '${UNKNOWN_LOGS}'\n");
        assertThat(detector().detect(bound).getLogDirectory()).isNull();
    }
    @Test void neverPicksAnotherProjectsTomcatOrAReplacementLocation() throws Exception {
        Path one = external("one", ""), two = external("two", ""); embedded("one"); embedded("two");
        process("102", "two", two, "additional-location");
        assertThat(detector().detect(one).getLogDirectory()).isNull();
        process("101", "one", one, "location");
        assertThat(detector().detect(one).getLogDirectory()).isNull();
    }
    @Test void refusesAmbiguousMatchingProcesses() throws Exception {
        Path bound = external("one", ""); embedded("one"); process("101", "one", bound, "additional-location"); process("102", "one", bound, "additional-location");
        assertThat(detector().detect(bound).getLogDirectory()).isNull();
    }
    @Test void refusesSupplementalDiscoveryWhenJvmOverridesTheProfileOrConfigName() throws Exception {
        Path bound = external("one", ""); embedded("one");
        for (String override : new String[]{"-Dspring.profiles.active=another", "-Dspring.config.name=another", "-Dlogging.home=/other/logs"}) {
            Path cmd = process("101", "one", bound, "additional-location");
            String original = new String(Files.readAllBytes(cmd), StandardCharsets.UTF_8);
            write(cmd, original + override + "\u0000");
            assertThat(detector().detect(bound).getLogDirectory()).as(override).isNull();
        }
    }
    @Test void retainsTheConfirmedFileSourceAfterTomcatStopsAndDetectorRestarts() throws Exception {
        Path bound = external("one", ""); Path inside = embedded("one"); Path cmd = process("101", "one", bound, "additional-location");
        String source = detector().detect(bound).getLogSourcePath();
        assertThat(source).isNotNull();
        Files.delete(cmd);
        ApplicationConfigDetector restarted = new ApplicationConfigDetector(temp.resolve("proc"), () -> source);
        assertThat(restarted.detect(bound).getLogDirectory()).isEqualTo("/home/javaweb/logs");
        write(inside, "logging.home: /changed/logs\n");
        assertThat(restarted.detect(bound).getLogDirectory()).isEqualTo("/changed/logs");
        assertThat(restarted.detect(external("two", "")).getLogDirectory()).isNull();
    }
    @Test void stopsUsingSavedSourceIfTheTomcatNowUsesAReplacementLocation() throws Exception {
        Path bound = external("one", ""); embedded("one"); process("101", "one", bound, "additional-location");
        String source = detector().detect(bound).getLogSourcePath();
        assertThat(source).isNotNull(); process("101", "one", bound, "location");
        assertThat(new ApplicationConfigDetector(temp.resolve("proc"), () -> source).detect(bound).getLogDirectory()).isNull();
    }
    @Test void resolvesEmbeddedLoggingReferencesUsingTheExternalPropertyValues() throws Exception {
        Path bound = external("one", "hr.logRoot: /external-root\n"); Path inside = embedded("one");
        write(inside, "logging.home: '${hr.logRoot:/default}/logs'\n"); process("101", "one", bound, "additional-location");
        assertThat(detector().detect(bound).getLogDirectory()).isEqualTo("/external-root/logs");
    }

    @Test void usesExternalActiveProfileWhenReadingTheEmbeddedLogSettings() throws Exception {
        Path bound = external("one", "spring:\n  profiles:\n    active: dm\n"); Path inside = embedded("one");
        write(inside, "spring:\n  profiles:\n    active: mysql\n---\nspring:\n  profiles: dm\nlogging.home: /dm/logs\n---\nspring:\n  profiles: mysql\nlogging.home: /mysql/logs\n");
        process("101", "one", bound, "additional-location");
        assertThat(detector().detect(bound).getLogDirectory()).isEqualTo("/dm/logs");
    }

    @Test void autofillsAnExistingDraftWithoutSavingAndKeepsSourceThroughVerificationAfterRestart() throws Exception {
        Path bound = external("one", ""), inside = embedded("one");
        Path logs = Files.createDirectories(temp.resolve("business-logs"));
        Files.write(logs.resolve("longshine.info.log"), new byte[0]);
        write(inside, "logging.home: '" + logs + "'\n");
        Path cmd = process("101", "one", bound, "additional-location");
        com.hrtoolkit.console.platform.config.ToolkitConfig config = com.hrtoolkit.console.platform.config.ToolkitConfig.defaults();
        com.hrtoolkit.console.platform.config.YamlConfigStore store = new com.hrtoolkit.console.platform.config.YamlConfigStore(temp.resolve("toolkit.yml"));
        ApplicationConfigDetector detector = new ApplicationConfigDetector(temp.resolve("proc"), () -> config.getInitialization().getLogSourcePath());
        InitializationService service = new InitializationService(config, store, temp.resolve("work"), detector);
        service.bindApplication("HR", "TOMCAT", "DM", false, bound);
        config.getInitialization().setLogDirectory(null); config.getInitialization().setLogSourcePath(null); store.save(config);
        byte[] before = Files.readAllBytes(temp.resolve("toolkit.yml"));
        assertThat(service.view().getApplicationConfig().getLogDirectory()).isEqualTo(logs.toString());
        assertThat(Files.readAllBytes(temp.resolve("toolkit.yml"))).isEqualTo(before);
        InitializationPaths paths = new InitializationPaths(); paths.setApplicationLogDirectory(logs.toString());
        InitializationModuleRequest request = new InitializationModuleRequest(); request.setPaths(paths);
        service.verifyModule("LOGS", request);
        String source = config.getInitialization().getLogSourcePath(); assertThat(source).startsWith("tomcat-additional:");
        Files.delete(cmd);
        InitializationService restarted = new InitializationService(config, store, temp.resolve("work"),
                new ApplicationConfigDetector(temp.resolve("proc"), () -> config.getInitialization().getLogSourcePath()));
        restarted.verifyModule("LOGS", request);
        assertThat(config.getInitialization().getLogSourcePath()).isEqualTo(source);
        assertThat(store.load().getInitialization().getLogDirectory()).isEqualTo(logs.toString());
        com.hrtoolkit.console.features.notifications.NotificationService notifications = new com.hrtoolkit.console.features.notifications.NotificationService(
                new com.hrtoolkit.console.features.notifications.JsonNotificationRepository(temp.resolve("notifications.json")),
                com.hrtoolkit.console.features.notifications.ResourceAlertThresholds.defaults(), java.time.Instant::now);
        config.setInitializationState("READY");
        ConfigurationDriftService drift = new ConfigurationDriftService(config, store,
                new ApplicationConfigDetector(temp.resolve("proc"), () -> config.getInitialization().getLogSourcePath()),
                new RuntimeInitializationDependencyVerifier(temp.resolve("work")), notifications, java.time.Instant::now);
        assertThat(drift.checkNow().component("LOGS").getStatus()).isEqualTo("MATCHED");
        write(inside, "logging.home: /changed/logs\n");
        assertThat(drift.checkNow().component("LOGS").getStatus()).isEqualTo("CHANGED");
        drift.close();
    }
}
