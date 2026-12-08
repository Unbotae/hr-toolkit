package com.hrtoolkit.console.features.initialization;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ApplicationConfigDetection {
    private final List<DatabaseCandidate> databases;
    private final RedisCandidate redis;
    private final String logDirectory;
    private final String logSourcePath;
    private final String configFingerprint;
    private final String logName;

    public ApplicationConfigDetection(List<DatabaseCandidate> databases, RedisCandidate redis,
                                      String logDirectory, String logSourcePath, String configFingerprint) {
        this(databases, redis, logDirectory, logSourcePath, configFingerprint, "longshine");
    }

    public ApplicationConfigDetection(List<DatabaseCandidate> databases, RedisCandidate redis,
                                      String logDirectory, String logSourcePath, String configFingerprint, String logName) {
        this.databases = Collections.unmodifiableList(new ArrayList<DatabaseCandidate>(databases));
        this.redis = redis;
        this.logDirectory = logDirectory;
        this.logSourcePath = logSourcePath;
        this.configFingerprint = configFingerprint;
        this.logName = logName;
    }

    public List<DatabaseCandidate> getDatabases() { return databases; }
    public RedisCandidate getRedis() { return redis; }
    public String getLogDirectory() { return logDirectory; }
    public String getLogSourcePath() { return logSourcePath; }
    public String getConfigFingerprint() { return configFingerprint; }
    public String getLogName() { return logName; }

    public static final class DatabaseCandidate {
        private final String id;
        private final String type;
        private final String host;
        private final int port;
        private final String database;
        private final String username;
        private final String password;
        private final String url;
        private final String sourcePath;

        public DatabaseCandidate(String id, String type, String host, int port, String database,
                                 String username, String password, String url, String sourcePath) {
            this.id = id;
            this.type = type;
            this.host = host;
            this.port = port;
            this.database = database;
            this.username = username;
            this.password = password;
            this.url = url;
            this.sourcePath = sourcePath;
        }

        public String getId() { return id; }
        public String getType() { return type; }
        public String getHost() { return host; }
        public int getPort() { return port; }
        public String getDatabase() { return database; }
        public String getUsername() { return username; }
        public boolean isPasswordConfigured() { return password != null && !password.isEmpty(); }
        public String getUrl() { return url; }
        public String getSourcePath() { return sourcePath; }
        @JsonIgnore String password() { return password; }

        @Override
        public String toString() {
            return "DatabaseCandidate{" + id + "," + type + "," + host + ":" + port + "," + database + "," + username + "}";
        }
    }

    public static final class RedisCandidate {
        private final String host;
        private final int port;
        private final int database;
        private final String password;
        private final String sourcePath;

        private final boolean explicitTarget;

        public RedisCandidate(String host, int port, int database, String password, String sourcePath) {
            this(host, port, database, password, sourcePath, false);
        }

        RedisCandidate(String host, int port, int database, String password, String sourcePath, boolean explicitTarget) {
            this.explicitTarget = explicitTarget;
            this.host = host;
            this.port = port;
            this.database = database;
            this.password = password;
            this.sourcePath = sourcePath;
        }

        ToolkitConfig.Redis toConfig() {
            ToolkitConfig.Redis result = new ToolkitConfig.Redis();
            result.setHost(host);
            result.setPort(port);
            result.setDatabase(database);
            result.setPassword(password);
            result.setSourcePath(sourcePath);
            return result;
        }

        public boolean isExplicitTarget() { return explicitTarget; }
        public String getHost() { return host; }
        public int getPort() { return port; }
        public int getDatabase() { return database; }
        public boolean isPasswordConfigured() { return password != null && !password.isEmpty(); }
        public String getSourcePath() { return sourcePath; }
        @JsonIgnore String password() { return password; }
    }
}
