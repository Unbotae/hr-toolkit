package com.hrtoolkit.console.features.logs;

public final class HistoryLogFile {
    private final String id;
    private final String group;
    private final String type;
    private final String fileName;
    private final String path;
    private final String logDate;
    private final Integer segment;
    private final long sizeBytes;
    private final long modifiedAt;
    private final boolean current;

    public HistoryLogFile(String id, String group, String type, String fileName, String path,
                          String logDate, Integer segment, long sizeBytes, long modifiedAt, boolean current) {
        this.id = id;
        this.group = group;
        this.type = type;
        this.fileName = fileName;
        this.path = path;
        this.logDate = logDate;
        this.segment = segment;
        this.sizeBytes = sizeBytes;
        this.modifiedAt = modifiedAt;
        this.current = current;
    }

    public String getId() { return id; }
    public String getGroup() { return group; }
    public String getType() { return type; }
    public String getFileName() { return fileName; }
    public String getPath() { return path; }
    public String getLogDate() { return logDate; }
    public Integer getSegment() { return segment; }
    public long getSizeBytes() { return sizeBytes; }
    public long getModifiedAt() { return modifiedAt; }
    public boolean isCurrent() { return current; }
}
