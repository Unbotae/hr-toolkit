package com.hrtoolkit.console.features.logs;

public final class LogCleanupFile {
    private final String fileName;
    private final String path;
    private final long sizeBytes;
    private final String effectiveDate;

    public LogCleanupFile(String fileName, String path, long sizeBytes, String effectiveDate) {
        this.fileName = fileName;
        this.path = path;
        this.sizeBytes = sizeBytes;
        this.effectiveDate = effectiveDate;
    }

    public String getFileName() { return fileName; }
    public String getPath() { return path; }
    public long getSizeBytes() { return sizeBytes; }
    public String getEffectiveDate() { return effectiveDate; }
}
