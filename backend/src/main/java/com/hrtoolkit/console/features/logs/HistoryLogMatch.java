package com.hrtoolkit.console.features.logs;

public final class HistoryLogMatch {
    private final boolean found;
    private final long offset;
    private final long nextOffset;
    private final long lineNumber;
    private final String line;

    public HistoryLogMatch(boolean found, long offset, long nextOffset, long lineNumber, String line) {
        this.found = found;
        this.offset = offset;
        this.nextOffset = nextOffset;
        this.lineNumber = lineNumber;
        this.line = line;
    }

    public static HistoryLogMatch notFound() { return new HistoryLogMatch(false, -1L, -1L, -1L, null); }
    public boolean isFound() { return found; }
    public long getOffset() { return offset; }
    public long getNextOffset() { return nextOffset; }
    public long getLineNumber() { return lineNumber; }
    public String getLine() { return line; }
}
