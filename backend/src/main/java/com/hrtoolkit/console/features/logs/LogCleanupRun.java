package com.hrtoolkit.console.features.logs;

public final class LogCleanupRun {
    private String id;
    private String scope;
    private String trigger;
    private String status;
    private String startedAt;
    private String finishedAt;
    private int scannedFiles;
    private int deletedFiles;
    private int skippedFiles;
    private int failedFiles;
    private long releasedBytes;
    private String error;

    public LogCleanupRun() { }

    public LogCleanupRun(String id, String scope, String trigger, String status, String startedAt,
                         String finishedAt, int scannedFiles, int deletedFiles, int skippedFiles,
                         int failedFiles, long releasedBytes, String error) {
        this.id = id;
        this.scope = scope;
        this.trigger = trigger;
        this.status = status;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
        this.scannedFiles = scannedFiles;
        this.deletedFiles = deletedFiles;
        this.skippedFiles = skippedFiles;
        this.failedFiles = failedFiles;
        this.releasedBytes = releasedBytes;
        this.error = error;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }
    public String getTrigger() { return trigger; }
    public void setTrigger(String trigger) { this.trigger = trigger; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getStartedAt() { return startedAt; }
    public void setStartedAt(String startedAt) { this.startedAt = startedAt; }
    public String getFinishedAt() { return finishedAt; }
    public void setFinishedAt(String finishedAt) { this.finishedAt = finishedAt; }
    public int getScannedFiles() { return scannedFiles; }
    public void setScannedFiles(int scannedFiles) { this.scannedFiles = scannedFiles; }
    public int getDeletedFiles() { return deletedFiles; }
    public void setDeletedFiles(int deletedFiles) { this.deletedFiles = deletedFiles; }
    public int getSkippedFiles() { return skippedFiles; }
    public void setSkippedFiles(int skippedFiles) { this.skippedFiles = skippedFiles; }
    public int getFailedFiles() { return failedFiles; }
    public void setFailedFiles(int failedFiles) { this.failedFiles = failedFiles; }
    public long getReleasedBytes() { return releasedBytes; }
    public void setReleasedBytes(long releasedBytes) { this.releasedBytes = releasedBytes; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
}
