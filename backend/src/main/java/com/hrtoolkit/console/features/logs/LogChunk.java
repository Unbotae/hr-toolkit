package com.hrtoolkit.console.features.logs;

public final class LogChunk {
    private final String sourceId;
    private final String fileName;
    private final String content;
    private final long startOffset;
    private final long endOffset;
    private final long fileSize;
    private final boolean truncated;
    private final boolean reset;
    private final String resetReason;
    private final String fileKey;

    public LogChunk(String sourceId, String fileName, String content, long startOffset, long endOffset,
                    long fileSize, boolean truncated, boolean reset, String resetReason) {
        this(sourceId,fileName,content,startOffset,endOffset,fileSize,truncated,reset,resetReason,null);
    }

    public LogChunk(String sourceId, String fileName, String content, long startOffset, long endOffset,
                    long fileSize, boolean truncated, boolean reset, String resetReason, String fileKey) {
        this.sourceId = sourceId;
        this.fileName = fileName;
        this.content = content;
        this.startOffset = startOffset;
        this.endOffset = endOffset;
        this.fileSize = fileSize;
        this.truncated = truncated;
        this.reset = reset;
        this.resetReason = resetReason;
        this.fileKey = fileKey;
    }

    public String getSourceId() { return sourceId; }
    public String getFileName() { return fileName; }
    public String getContent() { return content; }
    public long getStartOffset() { return startOffset; }
    public long getEndOffset() { return endOffset; }
    public long getFileSize() { return fileSize; }
    public boolean isTruncated() { return truncated; }
    public boolean isReset() { return reset; }
    public String getResetReason() { return resetReason; }
    public String getFileKey() { return fileKey; }
}
