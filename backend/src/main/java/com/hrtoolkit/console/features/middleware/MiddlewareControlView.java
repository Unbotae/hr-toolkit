package com.hrtoolkit.console.features.middleware;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class MiddlewareControlView {
    private final Tomcat tomcat;
    private final Redis redis;
    private final Operation operation;
    private final String collectedAt;
    private final com.fasterxml.jackson.databind.JsonNode catalina;

    public MiddlewareControlView(Tomcat tomcat, Redis redis, Operation operation, String collectedAt, com.fasterxml.jackson.databind.JsonNode catalina) {
        this.catalina = catalina;
        this.tomcat = tomcat; this.redis = redis; this.operation = operation; this.collectedAt = collectedAt;
    }
    public com.fasterxml.jackson.databind.JsonNode getCatalina() { return catalina; }
    public Tomcat getTomcat() { return tomcat; }
    public Redis getRedis() { return redis; }
    public Operation getOperation() { return operation; }
    public String getCollectedAt() { return collectedAt; }

    public static final class Tomcat {
        private final boolean available;
        private final String home, status, user, error;
        private final Integer port;
        public Tomcat(boolean available, String home, String status, Integer port, String user, String error) {
            this.available = available; this.home = home; this.status = status; this.port = port;
            this.user = user; this.error = error;
        }
        public boolean isAvailable() { return available; }
        public String getHome() { return home; }
        public String getStatus() { return status; }
        public Integer getPort() { return port; }
        public String getUser() { return user; }
        public String getError() { return error; }
    }

    public static final class Redis {
        private final boolean available;
        private final String host, status, error, lastMessage;
        private final int port, database;
        public Redis(boolean available, String host, int port, int database, String status, String error,
                     String lastMessage) {
            this.available = available; this.host = host; this.port = port; this.database = database;
            this.status = status; this.error = error; this.lastMessage = lastMessage;
        }
        public boolean isAvailable() { return available; }
        public String getHost() { return host; }
        public int getPort() { return port; }
        public int getDatabase() { return database; }
        public String getStatus() { return status; }
        public String getError() { return error; }
        public String getLastMessage() { return lastMessage; }
    }

    public static final class Operation {
        private final String id, action, status, message, startedAt, finishedAt, log;
        private final List<Stage> stages;
        public Operation(String id, String action, String status, String message, String startedAt,
                         String finishedAt, List<Stage> stages, String log) {
            this.id = id; this.action = action; this.status = status; this.message = message;
            this.startedAt = startedAt; this.finishedAt = finishedAt;
            this.stages = Collections.unmodifiableList(new ArrayList<Stage>(stages)); this.log = log;
        }
        public String getId() { return id; }
        public String getAction() { return action; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getStartedAt() { return startedAt; }
        public String getFinishedAt() { return finishedAt; }
        public List<Stage> getStages() { return stages; }
        public String getLog() { return log; }
    }

    public static final class Stage {
        private final String key, status, message, updatedAt;
        public Stage(String key, String status, String message, String updatedAt) {
            this.key = key; this.status = status; this.message = message; this.updatedAt = updatedAt;
        }
        public String getKey() { return key; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getUpdatedAt() { return updatedAt; }
    }
}
