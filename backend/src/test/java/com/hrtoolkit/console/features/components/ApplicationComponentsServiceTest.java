package com.hrtoolkit.console.features.components;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ApplicationComponentsServiceTest {
    @Test
    void reportsOnlyTheConfiguredApplicationTargets() {
        ToolkitConfig config = configuredTomcatApplication();
        ComponentProbe probe = new ComponentProbe() {
            @Override public ComponentObservation database(ToolkitConfig.Database database) {
                return ComponentObservation.available("DM Database Server 64 V8.1.3");
            }
            @Override public ComponentObservation redis(ToolkitConfig.Redis redis) {
                return ComponentObservation.available("6.2.6");
            }
            @Override public TomcatObservation tomcat(String home) {
                return new TomcatObservation(8082, "RUNNING", null);
            }
        };

        ApplicationComponentsSnapshot result = new ApplicationComponentsService(
                config, probe, () -> Instant.parse("2026-09-26T10:00:00Z")).collect();

        assertThat(result.getApplication().getName()).isEqualTo("HR3");
        assertThat(result.getApplication().getConfigPath()).isEqualTo("/app/hr3/config/application.yml");
        assertThat(result.getMiddleware().getType()).isEqualTo("TOMCAT");
        assertThat(result.getMiddleware().getPort()).isEqualTo(8082);
        assertThat(result.getMiddleware().getStatus()).isEqualTo("RUNNING");
        assertThat(result.getDatabase().getHost()).isEqualTo("127.0.0.1");
        assertThat(result.getDatabase().getSchema()).isEqualTo("HJDMDEMO");
        assertThat(result.getDatabase().getVersion()).isEqualTo("DM Database Server 64 V8.1.3");
        assertThat(result.getRedis().getPort()).isEqualTo(6381);
        assertThat(result.getRedis().getVersion()).isEqualTo("6.2.6");
        assertThat(result.getNginxReferencePath()).isEqualTo("/usr/local/nginx");
        assertThat(result.getCollectedAt()).isEqualTo("2026-09-26T10:00:00Z");
    }

    @Test
    void preservesHealthyComponentsWhenOneProbeFails() {
        ToolkitConfig config = configuredTomcatApplication();
        ComponentProbe probe = new ComponentProbe() {
            @Override public ComponentObservation database(ToolkitConfig.Database database) {
                throw new IllegalStateException("connection refused");
            }
            @Override public ComponentObservation redis(ToolkitConfig.Redis redis) {
                return ComponentObservation.available("6.2.6");
            }
            @Override public TomcatObservation tomcat(String home) {
                return new TomcatObservation(8082, "STOPPED", null);
            }
        };

        ApplicationComponentsSnapshot result = new ApplicationComponentsService(config, probe, Instant::now).collect();

        assertThat(result.getDatabase().getStatus()).isEqualTo("UNREACHABLE");
        assertThat(result.getDatabase().getError()).contains("connection refused");
        assertThat(result.getRedis().getStatus()).isEqualTo("AVAILABLE");
        assertThat(result.getMiddleware().getStatus()).isEqualTo("STOPPED");
    }

    @Test
    void doesNotProbeDisabledRedisOrUnmanagedMiddleware() {
        ToolkitConfig config = configuredTomcatApplication();
        config.getInitialization().setRedisEnabled(false);
        config.getInitialization().setMiddlewareType("BES");
        final int[] calls = new int[2];
        ComponentProbe probe = new ComponentProbe() {
            @Override public ComponentObservation database(ToolkitConfig.Database database) {
                return ComponentObservation.available("V8");
            }
            @Override public ComponentObservation redis(ToolkitConfig.Redis redis) {
                calls[0]++;
                return ComponentObservation.available("unexpected");
            }
            @Override public TomcatObservation tomcat(String home) {
                calls[1]++;
                return new TomcatObservation(8080, "RUNNING", null);
            }
        };

        ApplicationComponentsSnapshot result = new ApplicationComponentsService(config, probe, Instant::now).collect();

        assertThat(result.getRedis()).isNull();
        assertThat(result.getMiddleware().getType()).isEqualTo("BES");
        assertThat(result.getMiddleware().getStatus()).isEqualTo("REFERENCE_ONLY");
        assertThat(calls).containsExactly(0, 0);
    }

    @Test
    void distinguishesMissingDatabaseConfigurationFromConnectionFailure() {
        ToolkitConfig config = configuredTomcatApplication();
        config.getInitialization().setDatabase(new ToolkitConfig.Database());
        final int[] calls = new int[1];
        ComponentProbe probe = new ComponentProbe() {
            @Override public ComponentObservation database(ToolkitConfig.Database database) {
                calls[0]++;
                return ComponentObservation.available("unexpected");
            }
            @Override public ComponentObservation redis(ToolkitConfig.Redis redis) {
                return ComponentObservation.available("6.2.6");
            }
            @Override public TomcatObservation tomcat(String home) {
                return new TomcatObservation(8082, "RUNNING", null);
            }
        };

        ApplicationComponentsSnapshot result = new ApplicationComponentsService(config, probe, Instant::now).collect();

        assertThat(result.getDatabase().getStatus()).isEqualTo("UNCONFIGURED");
        assertThat(result.getDatabase().getError()).isEqualTo("数据库连接尚未配置");
        assertThat(calls[0]).isZero();
    }

    @Test
    void keepsMysqlDatabaseAndLoginUserAsSeparateFacts() {
        ToolkitConfig config = configuredTomcatApplication();
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        database.setType("MYSQL");
        database.setDatabase("java_dhr1");
        database.setUsername("hr4_app");

        ApplicationComponentsSnapshot result = new ApplicationComponentsService(config, new ComponentProbe() {
            @Override public ComponentObservation database(ToolkitConfig.Database value) {
                return ComponentObservation.available("8.0.28");
            }
            @Override public ComponentObservation redis(ToolkitConfig.Redis redis) {
                return ComponentObservation.available("6.2.6");
            }
            @Override public TomcatObservation tomcat(String home) {
                return new TomcatObservation(8083, "RUNNING", null);
            }
        }, Instant::now).collect();

        assertThat(result.getDatabase().getDatabase()).isEqualTo("java_dhr1");
        assertThat(result.getDatabase().getSchema()).isEqualTo("java_dhr1");
        assertThat(result.getDatabase().getUsername()).isEqualTo("hr4_app");
    }

    private static ToolkitConfig configuredTomcatApplication() {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        ToolkitConfig.Initialization initialization = config.getInitialization();
        initialization.setApplicationName("HR3");
        initialization.setApplicationConfigPath("/app/hr3/config/application.yml");
        initialization.setMiddlewareType("TOMCAT");
        initialization.setRedisEnabled(true);
        initialization.setLogDirectory("/app/hr3/log_path");
        initialization.setVerifiedAt("2026-09-26T09:00:00Z");

        ToolkitConfig.Database database = new ToolkitConfig.Database();
        database.setType("DM");
        database.setHost("127.0.0.1");
        database.setPort(5236);
        database.setDatabase("DM8");
        database.setUsername("HJDMDEMO");
        database.setPassword("db-password");
        database.setUrl("jdbc:dm://127.0.0.1:5236/DM8");
        initialization.setDatabase(database);

        ToolkitConfig.Redis redis = new ToolkitConfig.Redis();
        redis.setHost("127.0.0.1");
        redis.setPort(6381);
        redis.setDatabase(0);
        redis.setPassword("redis-password");
        initialization.setRedis(redis);

        initialization.getPaths().setTomcatHome("/app/hr3/tomcat");
        initialization.getPaths().setFrontendDirectory("/app/hr3/webapp");
        initialization.getPaths().setNginxReferencePath("/usr/local/nginx");
        return config;
    }
}
