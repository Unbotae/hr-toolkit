package com.hrtoolkit.console.features.database.upgrade;

import java.util.ArrayList;
import java.util.List;

public final class DatabaseUpgradeView {
    private final FileInfo file;
    private final DatabaseInfo database;
    private final Job job;
    private final String polledAt;
    public DatabaseUpgradeView(FileInfo file, DatabaseInfo database, Job job, String polledAt) {
        this.file = file; this.database = database; this.job = job; this.polledAt = polledAt;
    }
    public FileInfo getFile() { return file; }
    public DatabaseInfo getDatabase() { return database; }
    public Job getJob() { return job; }
    public String getPolledAt() { return polledAt; }

    public static final class FileInfo {
        private final boolean present, valid;
        private final String name, path, sha256, uploadedAt, minDate, maxDate, error;
        private final long sizeBytes;
        private final int scriptCount;
        private final List<UpdTabRuntime.ScriptGroup> groups;
        public FileInfo(boolean present, boolean valid, String name, String path, long sizeBytes, String sha256,
                        String uploadedAt, int scriptCount, String minDate, String maxDate,
                        List<UpdTabRuntime.ScriptGroup> groups, String error) {
            this.present = present; this.valid = valid; this.name = name; this.path = path;
            this.sizeBytes = sizeBytes; this.sha256 = sha256; this.uploadedAt = uploadedAt;
            this.scriptCount = scriptCount; this.minDate = minDate; this.maxDate = maxDate;
            this.groups = groups == null ? new ArrayList<UpdTabRuntime.ScriptGroup>() : groups; this.error = error;
        }
        public boolean isPresent() { return present; }
        public boolean isValid() { return valid; }
        public String getName() { return name; }
        public String getPath() { return path; }
        public long getSizeBytes() { return sizeBytes; }
        public String getSha256() { return sha256; }
        public String getUploadedAt() { return uploadedAt; }
        public int getScriptCount() { return scriptCount; }
        public String getMinDate() { return minDate; }
        public String getMaxDate() { return maxDate; }
        public List<UpdTabRuntime.ScriptGroup> getGroups() { return groups; }
        public String getError() { return error; }
    }

    public static final class DatabaseInfo {
        private final boolean verified;
        private final String type, host, database, username;
        private final int port;
        public DatabaseInfo(boolean verified, String type, String host, int port, String database, String username) {
            this.verified = verified; this.type = type; this.host = host; this.port = port;
            this.database = database; this.username = username;
        }
        public boolean isVerified() { return verified; }
        public String getType() { return type; }
        public String getHost() { return host; }
        public int getPort() { return port; }
        public String getDatabase() { return database; }
        public String getUsername() { return username; }
    }

    public static final class Upload {
        private final String id, state, message;
        private final long uploadedBytes, totalBytes;
        public Upload(String id, String state, String message, long uploadedBytes, long totalBytes) {
            this.id = id; this.state = state; this.message = message;
            this.uploadedBytes = uploadedBytes; this.totalBytes = totalBytes;
        }
        public String getId() { return id; }
        public String getState() { return state; }
        public String getMessage() { return message; }
        public long getUploadedBytes() { return uploadedBytes; }
        public long getTotalBytes() { return totalBytes; }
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

    public static final class Job {
        private final String id, mode, status, message, begin, end, startedAt, finishedAt,
                currentScript, errorCategory, log, strategy;
        private final int candidateScripts, currentIndex, total, okCount, skippedCount, failedCount;
        private final List<String> failures;
        private final List<Stage> stages;
        private final boolean fullLogAvailable, failureLogAvailable;
        public Job(String id, String mode, String status, String message, String begin, String end,
                   String startedAt, String finishedAt, String currentScript, String errorCategory, String log,
                   String strategy, int candidateScripts, int currentIndex, int total, int okCount,
                   int skippedCount, int failedCount, List<String> failures, List<Stage> stages,
                   boolean fullLogAvailable, boolean failureLogAvailable) {
            this.id = id; this.mode = mode; this.status = status; this.message = message;
            this.begin = begin; this.end = end; this.startedAt = startedAt; this.finishedAt = finishedAt;
            this.currentScript = currentScript; this.errorCategory = errorCategory; this.log = log;
            this.strategy = strategy; this.candidateScripts = candidateScripts; this.currentIndex = currentIndex;
            this.total = total; this.okCount = okCount; this.skippedCount = skippedCount;
            this.failedCount = failedCount; this.failures = failures; this.stages = stages;
            this.fullLogAvailable = fullLogAvailable; this.failureLogAvailable = failureLogAvailable;
        }
        public String getId() { return id; }
        public String getMode() { return mode; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getBegin() { return begin; }
        public String getEnd() { return end; }
        public String getStartedAt() { return startedAt; }
        public String getFinishedAt() { return finishedAt; }
        public String getCurrentScript() { return currentScript; }
        public String getErrorCategory() { return errorCategory; }
        public String getLog() { return log; }
        public String getStrategy() { return strategy; }
        public int getCandidateScripts() { return candidateScripts; }
        public int getCurrentIndex() { return currentIndex; }
        public int getTotal() { return total; }
        public int getOkCount() { return okCount; }
        public int getSkippedCount() { return skippedCount; }
        public int getFailedCount() { return failedCount; }
        public List<String> getFailures() { return failures; }
        public List<Stage> getStages() { return stages; }
        public boolean isFullLogAvailable() { return fullLogAvailable; }
        public boolean isFailureLogAvailable() { return failureLogAvailable; }
    }
}
