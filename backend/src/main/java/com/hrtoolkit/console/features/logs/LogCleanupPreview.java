package com.hrtoolkit.console.features.logs;

import java.util.Collections;
import java.util.List;

public final class LogCleanupPreview {
    private final String scope;
    private final String root;
    private final int scannedFiles;
    private final int skippedFiles;
    private final long candidateBytes;
    private final List<LogCleanupFile> candidates;

    public LogCleanupPreview(String scope, String root, int scannedFiles, int skippedFiles,
                             long candidateBytes, List<LogCleanupFile> candidates) {
        this.scope = scope;
        this.root = root;
        this.scannedFiles = scannedFiles;
        this.skippedFiles = skippedFiles;
        this.candidateBytes = candidateBytes;
        this.candidates = Collections.unmodifiableList(candidates);
    }

    public String getScope() { return scope; }
    public String getRoot() { return root; }
    public int getScannedFiles() { return scannedFiles; }
    public int getSkippedFiles() { return skippedFiles; }
    public long getCandidateBytes() { return candidateBytes; }
    public List<LogCleanupFile> getCandidates() { return candidates; }
}
