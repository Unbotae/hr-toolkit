package com.hrtoolkit.console.features.database.backup;

import java.util.List;

public final class DatabaseBackupView {
    private final boolean available, configured, running;
    private final String unavailableReason, database, schema, databaseHost, databaseUsername, polledAt;
    private final int databasePort;
    private final Settings settings;
    private final Job activeJob;
    private final List<Record> records;

    public DatabaseBackupView(boolean available, boolean configured, boolean running, String unavailableReason,
                              String database, String schema, String databaseHost, int databasePort,
                              String databaseUsername, Settings settings, Job activeJob,
                              List<Record> records, String polledAt) {
        this.available = available; this.configured = configured; this.running = running;
        this.unavailableReason = unavailableReason; this.database = database; this.schema = schema;
        this.databaseHost = databaseHost; this.databasePort = databasePort; this.databaseUsername = databaseUsername;
        this.settings = settings; this.activeJob = activeJob; this.records = records; this.polledAt = polledAt;
    }
    public boolean isAvailable() { return available; }
    public boolean isConfigured() { return configured; }
    public boolean isRunning() { return running; }
    public String getUnavailableReason() { return unavailableReason; }
    public String getDatabase() { return database; }
    public String getSchema() { return schema; }
    public String getDatabaseHost() { return databaseHost; }
    public int getDatabasePort() { return databasePort; }
    public String getDatabaseUsername() { return databaseUsername; }
    public Settings getSettings() { return settings; }
    public Job getActiveJob() { return activeJob; }
    public List<Record> getRecords() { return records; }
    public String getPolledAt() { return polledAt; }

    public static final class Settings {
        private final boolean verified, scheduleEnabled;
        private final String host, username, dexpPath, remoteDirectory, localDirectory, verifiedAt,
                cycle, fileVersion, nextRunAt, lastRunAt, sshHostFingerprint, sshHostKeyType, dimpPath;
        private final int sshPort, weekday, hour, retentionCopies, retentionDays;
        public Settings(boolean verified, String host, int sshPort, String username, String dexpPath,
                        String remoteDirectory, String localDirectory, String verifiedAt, boolean scheduleEnabled,
                        String cycle, int weekday, int hour, int retentionCopies, int retentionDays,
                        String fileVersion, String nextRunAt, String lastRunAt,
                        String sshHostFingerprint, String sshHostKeyType, String dimpPath) {
            this.verified = verified; this.host = host; this.sshPort = sshPort; this.username = username;
            this.dexpPath = dexpPath; this.remoteDirectory = remoteDirectory; this.localDirectory = localDirectory;
            this.verifiedAt = verifiedAt; this.scheduleEnabled = scheduleEnabled; this.cycle = cycle;
            this.weekday = weekday; this.hour = hour; this.retentionCopies = retentionCopies;
            this.retentionDays = retentionDays; this.fileVersion = fileVersion; this.nextRunAt = nextRunAt;
            this.lastRunAt = lastRunAt;
            this.sshHostFingerprint = sshHostFingerprint;
            this.sshHostKeyType = sshHostKeyType;
            this.dimpPath = dimpPath;
        }
        public boolean isVerified() { return verified; }
        public String getHost() { return host; }
        public int getSshPort() { return sshPort; }
        public String getUsername() { return username; }
        public String getDexpPath() { return dexpPath; }
        public String getDimpPath() { return dimpPath; }
        public String getSshHostFingerprint() { return sshHostFingerprint; }
        public String getSshHostKeyType() { return sshHostKeyType; }
        public String getRemoteDirectory() { return remoteDirectory; }
        public String getLocalDirectory() { return localDirectory; }
        public String getVerifiedAt() { return verifiedAt; }
        public boolean isScheduleEnabled() { return scheduleEnabled; }
        public String getCycle() { return cycle; }
        public int getWeekday() { return weekday; }
        public int getHour() { return hour; }
        public int getRetentionCopies() { return retentionCopies; }
        public int getRetentionDays() { return retentionDays; }
        public String getFileVersion() { return fileVersion; }
        public String getNextRunAt() { return nextRunAt; }
        public String getLastRunAt() { return lastRunAt; }
    }

    public static final class Job {
        private final String id, kind, status, message, startedAt, finishedAt, log;
        private final List<Stage> stages;
        public Job(String id, String kind, String status, String message, String startedAt, String finishedAt, List<Stage> stages, String log) {
            this.id = id; this.kind = kind; this.status = status; this.message = message;
            this.startedAt = startedAt; this.finishedAt = finishedAt; this.stages = stages; this.log = log;
        }
        public String getId() { return id; }
        public String getKind() { return kind; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getStartedAt() { return startedAt; }
        public String getFinishedAt() { return finishedAt; }
        public List<Stage> getStages() { return stages; }
        public String getLog() { return log; }
    }

    public static final class Stage {
        private final String key, label, status, message, updatedAt;
        public Stage(String key, String label, String status, String message, String updatedAt) {
            this.key = key; this.label = label; this.status = status; this.message = message; this.updatedAt = updatedAt;
        }
        public String getKey() { return key; }
        public String getLabel() { return label; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getUpdatedAt() { return updatedAt; }
    }

    public static final class Record {
        private final String id, kind, status, fileName, filePath, logPath, startedAt, finishedAt, message, command;
        private final long sizeBytes;
        private final boolean fileAvailable;
        public Record(String id, String kind, String status, String fileName, String filePath, String logPath,
                      long sizeBytes, String startedAt, String finishedAt, String message, String command, boolean fileAvailable) {
            this.id = id; this.kind = kind; this.status = status; this.fileName = fileName; this.filePath = filePath;
            this.logPath = logPath; this.sizeBytes = sizeBytes; this.startedAt = startedAt; this.finishedAt = finishedAt;
            this.message = message; this.command = command;
            this.fileAvailable = fileAvailable;
        }
        public String getId() { return id; }
        public String getKind() { return kind; }
        public String getStatus() { return status; }
        public String getFileName() { return fileName; }
        public String getFilePath() { return filePath; }
        public String getLogPath() { return logPath; }
        public long getSizeBytes() { return sizeBytes; }
        public boolean isFileAvailable() { return fileAvailable; }
        public String getStartedAt() { return startedAt; }
        public String getFinishedAt() { return finishedAt; }
        public String getMessage() { return message; }
        public String getCommand() { return command; }
    }
}
