package com.hrtoolkit.console.features.files;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class FileTransferView {
    private FileTransferView() { }

    public static final class Directory {
        private final String path, parent;
        private final List<Entry> entries;
        public Directory(String path, String parent, List<Entry> entries) {
            this.path = path; this.parent = parent;
            this.entries = Collections.unmodifiableList(new ArrayList<Entry>(entries));
        }
        public String getPath() { return path; }
        public String getParent() { return parent; }
        public List<Entry> getEntries() { return entries; }
    }

    public static final class Entry {
        private final String name, path, type, modifiedAt, permissions;
        private final long sizeBytes;
        private final boolean readable, writable;
        public Entry(String name, String path, String type, long sizeBytes, String modifiedAt,
                     String permissions, boolean readable, boolean writable) {
            this.name = name; this.path = path; this.type = type; this.sizeBytes = sizeBytes;
            this.modifiedAt = modifiedAt; this.permissions = permissions;
            this.readable = readable; this.writable = writable;
        }
        public String getName() { return name; }
        public String getPath() { return path; }
        public String getType() { return type; }
        public long getSizeBytes() { return sizeBytes; }
        public String getModifiedAt() { return modifiedAt; }
        public String getPermissions() { return permissions; }
        public boolean isReadable() { return readable; }
        public boolean isWritable() { return writable; }
    }

    public static final class Search {
        private final String root, query;
        private final boolean recursive, truncated;
        private final List<SearchResult> results;
        private final List<String> errors;
        public Search(String root, String query, boolean recursive, boolean truncated,
                      List<SearchResult> results, List<String> errors) {
            this.root = root; this.query = query; this.recursive = recursive; this.truncated = truncated;
            this.results = Collections.unmodifiableList(new ArrayList<SearchResult>(results));
            this.errors = Collections.unmodifiableList(new ArrayList<String>(errors));
        }
        public String getRoot() { return root; }
        public String getQuery() { return query; }
        public boolean isRecursive() { return recursive; }
        public boolean isTruncated() { return truncated; }
        public List<SearchResult> getResults() { return results; }
        public List<String> getErrors() { return errors; }
    }

    public static final class SearchResult {
        private final String name, path, parent, type, modifiedAt;
        private final long sizeBytes;
        public SearchResult(String name, String path, String parent, String type, long sizeBytes, String modifiedAt) {
            this.name = name; this.path = path; this.parent = parent; this.type = type;
            this.sizeBytes = sizeBytes; this.modifiedAt = modifiedAt;
        }
        public String getName() { return name; }
        public String getPath() { return path; }
        public String getParent() { return parent; }
        public String getType() { return type; }
        public long getSizeBytes() { return sizeBytes; }
        public String getModifiedAt() { return modifiedAt; }
    }

    public static final class Preview {
        private final String path, fileName, encoding, content;
        private final long sizeBytes;
        public Preview(String path, String fileName, long sizeBytes, String encoding, String content) {
            this.path = path; this.fileName = fileName; this.sizeBytes = sizeBytes;
            this.encoding = encoding; this.content = content;
        }
        public String getPath() { return path; }
        public String getFileName() { return fileName; }
        public long getSizeBytes() { return sizeBytes; }
        public String getEncoding() { return encoding; }
        public String getContent() { return content; }
    }

    public static final class Upload {
        private final String id, fileName, targetPath, state, message;
        private final long totalBytes, uploadedBytes;
        public Upload(String id, String fileName, String targetPath, long totalBytes, long uploadedBytes,
                      String state, String message) {
            this.id = id; this.fileName = fileName; this.targetPath = targetPath;
            this.totalBytes = totalBytes; this.uploadedBytes = uploadedBytes; this.state = state; this.message = message;
        }
        public String getId() { return id; }
        public String getFileName() { return fileName; }
        public String getTargetPath() { return targetPath; }
        public long getTotalBytes() { return totalBytes; }
        public long getUploadedBytes() { return uploadedBytes; }
        public String getState() { return state; }
        public String getMessage() { return message; }
    }
}
