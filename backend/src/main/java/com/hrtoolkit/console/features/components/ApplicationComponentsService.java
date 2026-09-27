package com.hrtoolkit.console.features.components;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.time.Instant;
import java.util.Locale;
import java.util.function.Supplier;

public final class ApplicationComponentsService {
    private final ToolkitConfig config;
    private final ComponentProbe probe;
    private final Supplier<Instant> clock;

    public ApplicationComponentsService(ToolkitConfig config, ComponentProbe probe, Supplier<Instant> clock) {
        this.config = config;
        this.probe = probe;
        this.clock = clock;
    }

    public ApplicationComponentsSnapshot collect() {
        ToolkitConfig.Initialization initialization = config.getInitialization();
        ToolkitConfig.Paths paths = initialization.getPaths();
        ApplicationComponentsSnapshot.ApplicationInfo application =
                new ApplicationComponentsSnapshot.ApplicationInfo(initialization.getApplicationName(),
                        initialization.getApplicationConfigPath(), paths.getFrontendDirectory(),
                        initialization.getLogDirectory());

        ApplicationComponentsSnapshot.MiddlewareInfo middleware = middleware(initialization, paths);
        ApplicationComponentsSnapshot.DatabaseInfo database = database(initialization);
        ApplicationComponentsSnapshot.RedisInfo redis = initialization.isRedisEnabled()
                ? redis(initialization.getRedis()) : null;
        ApplicationComponentsSnapshot.InterfacePackageInfo interfacePackage = initialization.isInterfaceEnabled()
                ? new ApplicationComponentsSnapshot.InterfacePackageInfo(null, null, null, "UNCONFIGURED",
                "接口包路径尚未配置") : null;

        return new ApplicationComponentsSnapshot(clock.get().toString(), initialization.getVerifiedAt(), application,
                middleware, database, redis, interfacePackage, paths.getNginxReferencePath());
    }

    private ApplicationComponentsSnapshot.MiddlewareInfo middleware(ToolkitConfig.Initialization initialization,
                                                                     ToolkitConfig.Paths paths) {
        String type = upper(initialization.getMiddlewareType());
        if (!"TOMCAT".equals(type)) {
            return new ApplicationComponentsSnapshot.MiddlewareInfo(type, null, null,
                    "REFERENCE_ONLY", null);
        }
        try {
            TomcatObservation observation = probe.tomcat(paths.getTomcatHome());
            return new ApplicationComponentsSnapshot.MiddlewareInfo(type, paths.getTomcatHome(),
                    observation.getPort(), observation.getStatus(), observation.getError());
        } catch (RuntimeException exception) {
            return new ApplicationComponentsSnapshot.MiddlewareInfo(type, paths.getTomcatHome(), null,
                    "UNAVAILABLE", message(exception));
        }
    }

    private ApplicationComponentsSnapshot.DatabaseInfo database(ToolkitConfig.Initialization initialization) {
        ToolkitConfig.Database database = initialization.getDatabase();
        String type = notBlank(database.getType()) ? database.getType() : initialization.getDatabaseType();
        String schema = "MYSQL".equals(upper(type)) ? database.getDatabase() : database.getUsername();
        if (!notBlank(database.getHost()) || database.getPort() <= 0 || !notBlank(database.getUsername())) {
            return new ApplicationComponentsSnapshot.DatabaseInfo(type, database.getHost(), database.getPort(),
                    database.getDatabase(), schema, database.getUsername(), "UNCONFIGURED", null,
                    "数据库连接尚未配置");
        }
        try {
            ComponentObservation observation = probe.database(database);
            return new ApplicationComponentsSnapshot.DatabaseInfo(type, database.getHost(),
                    database.getPort(), database.getDatabase(), schema, database.getUsername(), observation.getStatus(),
                    observation.getVersion(), observation.getError());
        } catch (RuntimeException exception) {
            return new ApplicationComponentsSnapshot.DatabaseInfo(type, database.getHost(),
                    database.getPort(), database.getDatabase(), schema, database.getUsername(), "UNREACHABLE", null,
                    message(exception));
        }
    }

    private ApplicationComponentsSnapshot.RedisInfo redis(ToolkitConfig.Redis redis) {
        try {
            ComponentObservation observation = probe.redis(redis);
            return new ApplicationComponentsSnapshot.RedisInfo(redis.getHost(), redis.getPort(), redis.getDatabase(),
                    observation.getStatus(), observation.getVersion(), observation.getError());
        } catch (RuntimeException exception) {
            return new ApplicationComponentsSnapshot.RedisInfo(redis.getHost(), redis.getPort(), redis.getDatabase(),
                    "UNREACHABLE", null, message(exception));
        }
    }

    private static String upper(String value) {
        return value == null ? "OTHER" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static String message(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }
}
