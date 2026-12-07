package com.hrtoolkit.console.features.middleware;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

public interface MiddlewareRuntime {
    TomcatStatus tomcatStatus(ToolkitConfig config);
    RedisStatus redisStatus(ToolkitConfig.Redis config);
    void operateTomcat(ToolkitConfig config, String action, OperationListener listener) throws Exception;
    void flushRedis(ToolkitConfig.Redis config) throws Exception;

    default com.fasterxml.jackson.databind.JsonNode lastCatalina(ToolkitConfig config) { return null; }

    default TomcatOperation bindTomcat(ToolkitConfig config) throws Exception {
        return (action, listener) -> operateTomcat(config, action, listener);
    }

    interface TomcatOperation {
        void run(String action, OperationListener listener) throws Exception;
    }

    interface OperationListener {
        void onStage(String key, String status, String message);
        void onLog(String line);
    }

    final class TomcatStatus {
        private final String status;
        private final Integer port;
        private final String user;
        private final String error;

        public TomcatStatus(String status, Integer port, String user, String error) {
            this.status = status; this.port = port; this.user = user; this.error = error;
        }
        public String getStatus() { return status; }
        public Integer getPort() { return port; }
        public String getUser() { return user; }
        public String getError() { return error; }
    }

    final class RedisStatus {
        private final String status;
        private final String error;

        public RedisStatus(String status, String error) { this.status = status; this.error = error; }
        public String getStatus() { return status; }
        public String getError() { return error; }
    }
}
