package com.hrtoolkit.console.features.logs;

public final class LogSearchHit {
    private final String fileId;
    private final String fileName;
    private final String logDate;
    private final Integer segment;
    private final long lineNumber;
    private final long offset;
    private final String timestamp;
    private final String line;
    private final String before;
    private final String after;

    public LogSearchHit(String fileId, String fileName, String logDate, Integer segment,
                        long lineNumber, long offset, String timestamp, String line,
                        String before, String after) {
        this.fileId = fileId;
        this.fileName = fileName;
        this.logDate = logDate;
        this.segment = segment;
        this.lineNumber = lineNumber;
        this.offset = offset;
        this.timestamp = timestamp;
        this.line = line;
        this.before = before;
        this.after = after;
    }

    public String getFileId() { return fileId; }
    public String getFileName() { return fileName; }
    public String getLogDate() { return logDate; }
    public Integer getSegment() { return segment; }
    public long getLineNumber() { return lineNumber; }
    public long getOffset() { return offset; }
    public String getTimestamp() { return timestamp; }
    public String getLine() { return line; }
    public String getBefore() { return before; }
    public String getAfter() { return after; }
}
