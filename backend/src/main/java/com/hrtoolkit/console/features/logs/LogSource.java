package com.hrtoolkit.console.features.logs;

public final class LogSource {
    private final String id;
    private final String group;
    private final String label;
    private final String path;
    private final String fileName;
    private final long sizeBytes;
    private final long modifiedAt;
    private final boolean custom;

    public LogSource(String id, String group, String label, String path, String fileName,
                     long sizeBytes, long modifiedAt, boolean custom) {
        this.id = id;
        this.group = group;
        this.label = label;
        this.path = path;
        this.fileName = fileName;
        this.sizeBytes = sizeBytes;
        this.modifiedAt = modifiedAt;
        this.custom = custom;
    }

    public String getId() { return id; }
    public String getGroup() { return group; }
    public String getLabel() { return label; }
    public String getPath() { return path; }
    public String getFileName() { return fileName; }
    public long getSizeBytes() { return sizeBytes; }
    public long getModifiedAt() { return modifiedAt; }
    public boolean isCustom() { return custom; }
}
