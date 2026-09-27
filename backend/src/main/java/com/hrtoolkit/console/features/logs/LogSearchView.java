package com.hrtoolkit.console.features.logs;

import java.util.Collections;
import java.util.List;

public final class LogSearchView {
    private final String id;
    private final String state;
    private final int scannedFiles;
    private final int totalFiles;
    private final List<LogSearchHit> matches;
    private final boolean truncated;
    private final String error;
    private final long startedAt;
    private final Long finishedAt;

    public LogSearchView(String id, String state, int scannedFiles, int totalFiles,
                         List<LogSearchHit> matches, boolean truncated, String error,
                         long startedAt, Long finishedAt) {
        this.id = id;
        this.state = state;
        this.scannedFiles = scannedFiles;
        this.totalFiles = totalFiles;
        this.matches = Collections.unmodifiableList(matches);
        this.truncated = truncated;
        this.error = error;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
    }

    public String getId() { return id; }
    public String getState() { return state; }
    public int getScannedFiles() { return scannedFiles; }
    public int getTotalFiles() { return totalFiles; }
    public List<LogSearchHit> getMatches() { return matches; }
    public boolean isTruncated() { return truncated; }
    public String getError() { return error; }
    public long getStartedAt() { return startedAt; }
    public Long getFinishedAt() { return finishedAt; }
}
