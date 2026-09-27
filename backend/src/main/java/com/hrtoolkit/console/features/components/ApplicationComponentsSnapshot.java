package com.hrtoolkit.console.features.components;

public final class ApplicationComponentsSnapshot {
    private final String collectedAt;
    private final String verifiedAt;
    private final ApplicationInfo application;
    private final MiddlewareInfo middleware;
    private final DatabaseInfo database;
    private final RedisInfo redis;
    private final InterfacePackageInfo interfacePackage;
    private final String nginxReferencePath;

    public ApplicationComponentsSnapshot(String collectedAt, String verifiedAt, ApplicationInfo application,
                                         MiddlewareInfo middleware, DatabaseInfo database, RedisInfo redis,
                                         InterfacePackageInfo interfacePackage, String nginxReferencePath) {
        this.collectedAt = collectedAt;
        this.verifiedAt = verifiedAt;
        this.application = application;
        this.middleware = middleware;
        this.database = database;
        this.redis = redis;
        this.interfacePackage = interfacePackage;
        this.nginxReferencePath = nginxReferencePath;
    }

    public String getCollectedAt() { return collectedAt; }
    public String getVerifiedAt() { return verifiedAt; }
    public ApplicationInfo getApplication() { return application; }
    public MiddlewareInfo getMiddleware() { return middleware; }
    public DatabaseInfo getDatabase() { return database; }
    public RedisInfo getRedis() { return redis; }
    public InterfacePackageInfo getInterfacePackage() { return interfacePackage; }
    public String getNginxReferencePath() { return nginxReferencePath; }

    public static final class ApplicationInfo {
        private final String name;
        private final String configPath;
        private final String frontendDirectory;
        private final String logDirectory;

        public ApplicationInfo(String name, String configPath, String frontendDirectory, String logDirectory) {
            this.name = name;
            this.configPath = configPath;
            this.frontendDirectory = frontendDirectory;
            this.logDirectory = logDirectory;
        }
        public String getName() { return name; }
        public String getConfigPath() { return configPath; }
        public String getFrontendDirectory() { return frontendDirectory; }
        public String getLogDirectory() { return logDirectory; }
    }

    public static final class MiddlewareInfo {
        private final String type;
        private final String home;
        private final Integer port;
        private final String status;
        private final String error;

        public MiddlewareInfo(String type, String home, Integer port, String status, String error) {
            this.type = type;
            this.home = home;
            this.port = port;
            this.status = status;
            this.error = error;
        }
        public String getType() { return type; }
        public String getHome() { return home; }
        public Integer getPort() { return port; }
        public String getStatus() { return status; }
        public String getError() { return error; }
    }

    public static final class DatabaseInfo {
        private final String type;
        private final String host;
        private final int port;
        private final String database;
        private final String schema;
        private final String username;
        private final String status;
        private final String version;
        private final String error;

        public DatabaseInfo(String type, String host, int port, String database, String schema, String username,
                            String status, String version, String error) {
            this.type = type;
            this.host = host;
            this.port = port;
            this.database = database;
            this.schema = schema;
            this.username = username;
            this.status = status;
            this.version = version;
            this.error = error;
        }
        public String getType() { return type; }
        public String getHost() { return host; }
        public int getPort() { return port; }
        public String getDatabase() { return database; }
        public String getSchema() { return schema; }
        public String getUsername() { return username; }
        public String getStatus() { return status; }
        public String getVersion() { return version; }
        public String getError() { return error; }
    }

    public static final class RedisInfo {
        private final String host;
        private final int port;
        private final int database;
        private final String status;
        private final String version;
        private final String error;

        public RedisInfo(String host, int port, int database, String status, String version, String error) {
            this.host = host;
            this.port = port;
            this.database = database;
            this.status = status;
            this.version = version;
            this.error = error;
        }
        public String getHost() { return host; }
        public int getPort() { return port; }
        public int getDatabase() { return database; }
        public String getStatus() { return status; }
        public String getVersion() { return version; }
        public String getError() { return error; }
    }

    public static final class InterfacePackageInfo {
        private final String path;
        private final String configPath;
        private final Integer port;
        private final String status;
        private final String error;

        public InterfacePackageInfo(String path, String configPath, Integer port, String status, String error) {
            this.path = path;
            this.configPath = configPath;
            this.port = port;
            this.status = status;
            this.error = error;
        }
        public String getPath() { return path; }
        public String getConfigPath() { return configPath; }
        public Integer getPort() { return port; }
        public String getStatus() { return status; }
        public String getError() { return error; }
    }
}
