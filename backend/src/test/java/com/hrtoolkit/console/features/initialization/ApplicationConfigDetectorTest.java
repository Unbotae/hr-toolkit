package com.hrtoolkit.console.features.initialization;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApplicationConfigDetectorTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void detectsDatabaseRedisAndLogSettingsWithoutReturningPasswords() throws Exception {
        Path config = temporaryDirectory.resolve("application.yml");
        Files.write(config, ("spring:\n" +
                "  datasource:\n" +
                "    primary:\n" +
                "      url: jdbc:dm://${DM_HOST:10.0.0.8}:5236/H5CORETEST\n" +
                "      username: BM_\n" +
                "      password: dm-secret\n" +
                "    report:\n" +
                "      url: jdbc:mysql://10.0.0.9:3306/report?useUnicode=true\n" +
                "      username: report_user\n" +
                "      password: mysql-secret\n" +
                "  redis:\n" +
                "    host: 10.0.0.10\n" +
                "    port: 6380\n" +
                "    database: 3\n" +
                "    password: redis-secret\n" +
                "logging:\n" +
                "  file:\n" +
                "    path: /app/hr3/log_path\n").getBytes(StandardCharsets.UTF_8));

        ApplicationConfigDetection detection = new ApplicationConfigDetector().detect(config);

        assertThat(detection.getDatabases()).hasSize(2);
        assertThat(detection.getDatabases().get(0).getType()).isEqualTo("DM");
        assertThat(detection.getDatabases().get(0).getHost()).isEqualTo("10.0.0.8");
        assertThat(detection.getDatabases().get(0).getPort()).isEqualTo(5236);
        assertThat(detection.getDatabases().get(0).getDatabase()).isEqualTo("H5CORETEST");
        assertThat(detection.getDatabases().get(0).getUsername()).isEqualTo("BM_");
        assertThat(detection.getDatabases().get(0).isPasswordConfigured()).isTrue();
        assertThat(detection.getDatabases().get(0).toString()).doesNotContain("dm-secret");
        assertThat(detection.getDatabases().get(1).getType()).isEqualTo("MYSQL");

        assertThat(detection.getRedis().getHost()).isEqualTo("10.0.0.10");
        assertThat(detection.getRedis().getPort()).isEqualTo(6380);
        assertThat(detection.getRedis().getDatabase()).isEqualTo(3);
        assertThat(detection.getRedis().isPasswordConfigured()).isTrue();
        assertThat(detection.getLogDirectory()).isEqualTo("/app/hr3/log_path");
        assertThat(detection.getConfigFingerprint()).hasSize(64);
    }

    @Test
    void detectsSettingsAcrossMultipleYamlDocuments() throws Exception {
        Path config = temporaryDirectory.resolve("application.yml");
        Files.write(config, ("spring:\n" +
                "  redis:\n" +
                "    host: 127.0.0.1\n" +
                "    port: 6381\n" +
                "logging:\n" +
                "  file:\n" +
                "    path: /app/hr3/log_path\n" +
                "---\n" +
                "spring:\n" +
                "  datasource:\n" +
                "    url: jdbc:dm://127.0.0.1:5236/HJDMDEMO\n" +
                "    username: HJDMDEMO\n" +
                "    password: dm-secret\n").getBytes(StandardCharsets.UTF_8));

        ApplicationConfigDetection detection = new ApplicationConfigDetector().detect(config);

        assertThat(detection.getDatabases()).hasSize(1);
        assertThat(detection.getDatabases().get(0).getType()).isEqualTo("DM");
        assertThat(detection.getDatabases().get(0).getDatabase()).isEqualTo("HJDMDEMO");
        assertThat(detection.getDatabases().get(0).isPasswordConfigured()).isTrue();
        assertThat(detection.getRedis().getPort()).isEqualTo(6381);
        assertThat(detection.getLogDirectory()).isEqualTo("/app/hr3/log_path");
    }

    @Test
    void ignoresInactiveDatabaseProfilesInsteadOfOverwritingTheActiveDmConnection() throws Exception {
        Path config = temporaryDirectory.resolve("profiled.yml");
        Files.write(config, ("spring:\n  profiles:\n    active: dm\n  redis:\n    host: 127.0.0.1\n    port: 6383\n" +
                "---\nspring:\n  profiles: dm\n  datasource:\n    url: jdbc:dm://127.0.0.1:5236/SC\n    username: SC\n    password: active-secret\n" +
                "---\nspring:\n  profiles: mysql\n  datasource:\n    url: jdbc:mysql://other:3306/demo\n    username: root\n" +
                "---\nspring:\n  profiles: vastbase\n  datasource:\n    url: jdbc:vastbase://other:5432/demo\n    username: h5core\n" +
                "---\nLsLog:\n  LOG_PATH: /app/hr5_sc/log_path\n").getBytes(StandardCharsets.UTF_8));

        ApplicationConfigDetection detection = new ApplicationConfigDetector().detect(config);

        assertThat(detection.getDatabases()).hasSize(1);
        assertThat(detection.getDatabases().get(0).getUsername()).isEqualTo("SC");
        assertThat(detection.getDatabases().get(0).password()).isEqualTo("active-secret");
        assertThat(detection.getRedis().getPort()).isEqualTo(6383);
        assertThat(detection.getLogDirectory()).isEqualTo("/app/hr5_sc/log_path");
    }

    @Test
    void appliesModernProfileSelectorsAndPreservesMultipleActiveDataSources() throws Exception {
        Path config = temporaryDirectory.resolve("modern.yml");
        Files.write(config, ("spring:\n  profiles:\n    active: [dm, production]\n" +
                "---\nspring:\n  config:\n    activate:\n      on-profile: dm\n  datasource:\n    primary:\n      url: jdbc:dm://127.0.0.1:5236/SC\n      username: SC\n" +
                "---\nspring:\n  config:\n    activate:\n      on-profile: production\n  datasource:\n    report:\n      url: jdbc:mysql://127.0.0.1:3306/report\n      username: report\n" +
                "---\nspring:\n  config:\n    activate:\n      on-profile: '!production'\n  datasource:\n    primary:\n      url: jdbc:dm://wrong:5236/WRONG\n      username: WRONG\n").getBytes(StandardCharsets.UTF_8));

        ApplicationConfigDetection detection = new ApplicationConfigDetector().detect(config);

        assertThat(detection.getDatabases()).hasSize(2);
        assertThat(detection.getDatabases().get(0).getUsername()).isEqualTo("SC");
        assertThat(detection.getDatabases().get(1).getUsername()).isEqualTo("report");
    }

    @Test
    void doesNotActivateNamedProfilesWhenNoActiveProfileIsConfigured() throws Exception {
        Path config = temporaryDirectory.resolve("default.yml");
        Files.write(config, ("spring:\n  datasource:\n    url: jdbc:dm://127.0.0.1:5236/BASE\n    username: BASE\n" +
                "---\nspring:\n  profiles: test\n  datasource:\n    url: jdbc:dm://wrong:5236/TEST\n    username: TEST\n").getBytes(StandardCharsets.UTF_8));

        assertThat(new ApplicationConfigDetector().detect(config).getDatabases().get(0).getUsername())
                .isEqualTo("BASE");
    }

    @Test
    void honorsDefaultAndIncludedProfilesButExcludesMatchingLegacyNegation() throws Exception {
        Path config = temporaryDirectory.resolve("included.yml");
        Files.write(config, ("spring:\n  profiles:\n    default: dm\n    include: production\n" +
                "---\nspring:\n  profiles: production\n  datasource:\n    url: jdbc:dm://127.0.0.1:5236/SC\n    username: SC\n" +
                "---\nspring:\n  profiles: 'production,!production'\n  datasource:\n    url: jdbc:dm://wrong:5236/WRONG\n    username: WRONG\n").getBytes(StandardCharsets.UTF_8));

        assertThat(new ApplicationConfigDetector().detect(config).getDatabases().get(0).getUsername())
                .isEqualTo("SC");
    }

    @Test
    void rejectsUnsupportedProfileExpressionsRatherThanGuessingTheConnection() throws Exception {
        Path config = temporaryDirectory.resolve("expression.yml");
        Files.write(config, ("spring:\n  profiles:\n    active: dm\n---\nspring:\n  profiles: 'dm & production'\n")
                .getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> new ApplicationConfigDetector().detect(config))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("profile");
    }

    @Test
    void rejectsRelativeAndMalformedConfigurationPaths() throws Exception {
        assertThatThrownBy(() -> new ApplicationConfigDetector().detect(Paths.get("application.yml")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("绝对路径");

        Path malformed = temporaryDirectory.resolve("broken.yml");
        Files.write(malformed, "spring: [broken".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new ApplicationConfigDetector().detect(malformed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("YAML");
    }
}
