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
    void detectsExplicitApplicationLogDirectoryKeysWithTheirSource() throws Exception {
        for (String key : new String[]{"logging.home", "logging.path", "logging.file.path",
                "LsLog.LOG_PATH", "log.path", "logs.path", "log_path"}) {
            ApplicationConfigDetection detection = detectYaml(key + ": /srv/hr/logs\n");
            assertThat(detection.getLogDirectory()).as(key).isEqualTo("/srv/hr/logs");
            assertThat(detection.getLogSourcePath()).as(key).isEqualTo(key);
        }
    }

    @Test
    void doesNotMistakeUnrelatedLogNamedFieldsForApplicationLogDirectories() throws Exception {
        ApplicationConfigDetection detection = detectYaml("catalog.path: /srv/catalog\n" +
                "audit.log.path: /srv/audit\nplugin.log_path: /srv/plugin\n" +
                "logging.config: /srv/logback.xml\nlogging.file.name: /srv/hr/error.log\n");
        assertThat(detection.getLogDirectory()).isNull();
        assertThat(detection.getLogSourcePath()).isNull();
    }

    @Test
    void resolvesLogReferencesFromTheEffectiveYamlBeforeTheirDefaults() throws Exception {
        ApplicationConfigDetection detection = detectYaml("spring:\n  profiles:\n    active: production\n" +
                "logging:\n  home: '${logging.path:/wrong/default}'\n" +
                "---\nspring:\n  profiles: production\nlogging.path: '${log.path}/application'\n" +
                "log.path: /srv/production\n" +
                "---\nspring:\n  profiles: test\nlog.path: /srv/test\n");
        assertThat(detection.getLogDirectory()).isEqualTo("/srv/production/application");
        assertThat(detection.getLogSourcePath()).isEqualTo("logging.path");
    }

    @Test
    void resolvesReferencesAndNestedDefaultsInLogHome() throws Exception {
        ApplicationConfigDetection detection = detectYaml("logging:\n" +
                "  home: '${LOG_HOME:${log.path:/srv/default}}/application'\n" +
                "log.path: '${HR_LOG_ROOT:/srv/hr}'\n");
        assertThat(detection.getLogDirectory()).isEqualTo("/srv/hr/application");
        assertThat(detection.getLogSourcePath()).isEqualTo("logging.home");
    }

    @Test
    void usesBoundYamlReferenceValuesInsteadOfDefaultsAndIgnoresUnusedDefaults() throws Exception {
        ApplicationConfigDetection detection = detectYaml("logging.home: '${log_path:/wrong}/application'\n" +
                "log_path: /srv/bound\n");
        assertThat(detection.getLogDirectory()).isEqualTo("/srv/bound/application");
        assertThat(detection.getLogSourcePath()).isEqualTo("logging.home");
        assertThat(detectYaml("logging.home: '${LOG_HOME:${UNKNOWN}}'\nLOG_HOME: /srv/explicit\n")
                .getLogDirectory()).isEqualTo("/srv/explicit");
    }

    @Test
    void leavesUnresolvedAndCyclicLogReferencesForManualInput() throws Exception {
        for (String yaml : new String[]{"logging.path: '${UNKNOWN_LOG_ROOT}/logs'\n",
                "logging.path: '${logging.home}'\nlogging.home: '${logging.path}'\n",
                "logging.path: '${logging.path}/logs'\n",
                "logging.path: '${UNKNOWN_LOG_ROOT:${ALSO_UNKNOWN}}'\n",
                "logging.path: '${UNCLOSED'\n"}) {
            ApplicationConfigDetection detection = detectYaml(yaml);
            assertThat(detection.getLogDirectory()).isNull();
            assertThat(detection.getLogSourcePath()).isNull();
        }
    }

    @Test
    void neverFallsBackToAnotherLogDirectoryWhenAnExplicitHigherPrioritySettingIsUnresolved() throws Exception {
        ApplicationConfigDetection detection = detectYaml("logging.file.path: '${APP_LOG_DIR}'\n" +
                "log.path: /srv/other-component/logs\n");
        assertThat(detection.getLogDirectory()).isNull();
        assertThat(detection.getLogSourcePath()).isNull();
    }

    @Test
    void skipsEmptyLogSettingsAndPreservesExistingKeyPriority() throws Exception {
        ApplicationConfigDetection detection = detectYaml("logging.file.path: ''\n" +
                "logging.path: ''\nlogging.home: /srv/home\nLsLog.LOG_PATH: /srv/legacy\n");
        assertThat(detection.getLogDirectory()).isEqualTo("/srv/home");
        assertThat(detection.getLogSourcePath()).isEqualTo("logging.home");
        assertThat(detectYaml("logging.file.path: /srv/preferred\nlogging.home: /srv/home\n")
                .getLogDirectory()).isEqualTo("/srv/preferred");
    }

    private ApplicationConfigDetection detectYaml(String yaml) throws Exception {
        Path config = temporaryDirectory.resolve("logging.yml");
        Files.write(config, yaml.getBytes(StandardCharsets.UTF_8));
        return new ApplicationConfigDetector().detect(config);
    }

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
    void rejectsUnprovenRedisTargetsWhileKeepingOtherComponentsReadable() throws Exception {
        Path yaml = temporaryDirectory.resolve("redis.yml");
        String prefix = "logging.path: /logs\nspring.redis.host: localhost\n";
        ApplicationConfigDetector detector = new ApplicationConfigDetector();
        for (String fields : new String[]{"spring.redis.port: bad", "spring.redis.port: 65536",
                "spring.config.import: optional:classpath:extra.yml", "spring.redis.port: 0", "spring.redis.database: -1", "spring.redis.database: 1.5",
                "spring.redis.database: 2147483648", "spring.redis.database: null",
                "spring.redis.port: ${PORT:6379}", "spring.redis.database: ${DB:0}",
                "other.redis.host: localhost", "spring.redis: {host: another}", "spring.redis.port: [6380]", "spring.redis.url: redis://localhost/2",
                "spring.redis.cluster.nodes: [local:6379]", "spring.profiles.active: ${PROFILE:dev}"}) {
            Files.write(yaml, (prefix + fields).getBytes(StandardCharsets.UTF_8));
            ApplicationConfigDetection detection = detector.detect(yaml);
            assertThat(detection.getRedis()).as(fields).isNull();
            assertThat(detection.getLogDirectory()).isEqualTo("/logs");
        }
        Files.write(yaml, prefix.getBytes(StandardCharsets.UTF_8));
        assertThat(detector.detect(yaml).getRedis().isExplicitTarget()).isFalse();
        Files.write(yaml, (prefix + "spring.redis.port: 7123\nspring.redis.database: 8").getBytes(StandardCharsets.UTF_8));
        ApplicationConfigDetection.RedisCandidate redis = detector.detect(yaml).getRedis();
        assertThat(redis.isExplicitTarget()).isTrue();
        assertThat(redis.getPort()).isEqualTo(7123);
        assertThat(redis.getDatabase()).isEqualTo(8);
    }

    @Test
    void requiresLiteralAgreementOfSpringAndTaggedRedissonSingleServer() throws Exception {
        Path yaml = temporaryDirectory.resolve("application.yml");
        String outer = "spring.redis.host: 127.0.0.1\nspring.redis.port: 6380\nspring.redis.database: 2\n";
        String single = "singleServerConfig:\n  address: redis://127.0.0.1:6380\n  database: 2\n"
                + "  password: fixture\n  retryAttempts: 3\nthreads: 0\nnettyThreads: 0\n"
                + "codec: !<org.example.NeverInstantiate> {}\ntransportMode: NIO";
        ApplicationConfigDetector detector = new ApplicationConfigDetector();
        for (String block : new String[]{single, single.replace(":6380", ":6381"),
                single.replace("127.0.0.1", "localhost"), single.replace("database: 2", "database: 0"),
                single.replace("database: 2", "database: ${DB:2}"), single.replace("database: 2", ""),
                single.replace("database: 2", "database: 2\n  database: 7"),
                single.replace("database: 2", "database: bad"), single.replace("redis://", "rediss://"),
                single.replace(":6380", ":6380/7"), single.replace("redis://127.0.0.1:6380", "${ADDR:redis://127.0.0.1:6380}"),
                single + "\nclusterServersConfig: {}", single + "\nnatMapper: {}",
                single + "\n---\nsingleServerConfig: {}", single.replace("singleServerConfig:", "sentinelServersConfig:")}) {
            String doc = outer + "spring.redis.redisson.config: |\n  " + block.replace("\n", "\n  ") + "\n";
            Files.write(yaml, doc.getBytes(StandardCharsets.UTF_8));
            ApplicationConfigDetection.RedisCandidate redis = detector.detect(yaml).getRedis();
            if (block.equals(single)) {
                assertThat(redis.isExplicitTarget()).isTrue();
                assertThat(redis.getDatabase()).isEqualTo(2);
            } else {
                assertThat(redis).as(block).isNull();
            }
        }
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
