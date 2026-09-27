package com.hrtoolkit.console.features.logs;

public final class HistoryLogChunk {
    private final String fileId;
    private final String fileName;
    private final String content;
    private final long startOffset;
    private final long startLineNumber;
    private final long nextOffset;
    private final long fileSize;
    private final boolean hasPrevious;
    private final boolean hasNext;

    public HistoryLogChunk(String fileId, String fileName, String content, long startOffset, long startLineNumber,
                           long nextOffset, long fileSize, boolean hasPrevious, boolean hasNext) {
        this.fileId = fileId;
        this.fileName = fileName;
        this.content = content;
        this.startOffset = startOffset;
        this.startLineNumber = startLineNumber;
        this.nextOffset = nextOffset;
        this.fileSize = fileSize;
        this.hasPrevious = hasPrevious;
        this.hasNext = hasNext;
    }

    public String getFileId() { return fileId; }
    public String getFileName() { return fileName; }
    public String getContent() { return content; }
    public long getStartOffset() { return startOffset; }
    public long getStartLineNumber() { return startLineNumber; }
    public long getNextOffset() { return nextOffset; }
    public long getFileSize() { return fileSize; }
    public boolean isHasPrevious() { return hasPrevious; }
    public boolean isHasNext() { return hasNext; }
}
