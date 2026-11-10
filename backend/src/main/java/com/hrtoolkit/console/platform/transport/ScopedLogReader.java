package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Read-only anchored directory handles. No caller path, custom source, write or delete operations. */
public final class ScopedLogReader implements AutoCloseable {
    private static final int MAX_FILES = 256, MAX_ENTRIES = 2048, MAX_DEPTH = 3;
    private final Map<String, Root> roots = new LinkedHashMap<>();
    private Map<String, Source> sources = new LinkedHashMap<>();
    private boolean closed;

    public ScopedLogReader(Map<String, Path> configured) throws IOException {
        if (configured == null || configured.size() > 8) throw new IllegalArgumentException("At most eight log roots are allowed");
        try {
            for (Map.Entry<String, Path> entry : configured.entrySet()) {
                String id = entry.getKey(); Path path = entry.getValue();
                if (id == null || !id.matches("[A-Za-z0-9_-]{1,40}") || path == null || !path.isAbsolute())
                    throw new IllegalArgumentException("Log roots require a local alias and absolute directory");
                SecureDirectoryStream<Path> anchor = null;
                try { anchor = openAbsolute(path); LinuxAnchoredLogFile.requireSupported(anchor); }
                catch (IOException | UnsupportedOperationException unavailable) {
                    if (anchor != null) anchor.close(); anchor = null;
                    /* One unavailable root does not disable host metrics. */
                }
                roots.put(id, new Root(id, anchor));
            }
        } catch (RuntimeException failure) { close(); throw failure; }
    }

    public synchronized ObjectNode list() {
        requireOpen();
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        ArrayNode rootList = result.putArray("roots"), files = result.putArray("sources");
        Map<String, Source> next = new LinkedHashMap<>();
        int[] budget = {MAX_ENTRIES}; boolean truncated = false;
        for (Root root : roots.values()) {
            ObjectNode view = rootList.addObject().put("id", root.id).put("available", root.anchor != null);
            if (root.anchor == null) { view.put("message", "日志目录不可用或文件系统不支持安全读取"); continue; }
            try (SecureDirectoryStream<Path> scan = root.anchor.newDirectoryStream(Paths.get("."), LinkOption.NOFOLLOW_LINKS)) {
                scan(root, scan, Paths.get(""), 0, budget, next, files);
            } catch (IOException | DirectoryIteratorException failure) {
                view.put("available", false).put("message", "日志目录暂时无法读取");
            }
            if (budget[0] <= 0 || next.size() >= MAX_FILES) truncated = true;
        }
        result.put("truncated", truncated);
        // Leave room for envelope/identity/escaping inside the 64KiB machine packet.
        while (result.toString().getBytes(StandardCharsets.UTF_8).length > 48000 && files.size() > 0) {
            String removed = files.remove(files.size() - 1).path("id").asText();
            next.remove(removed); result.put("truncated", true);
        }
        sources = next;
        return result;
    }

    private void scan(Root root, SecureDirectoryStream<Path> directory, Path relative, int depth, int[] budget,
                      Map<String, Source> next, ArrayNode files) throws IOException {
        for (Path entry : directory) {
            if (--budget[0] < 0 || next.size() >= MAX_FILES) return;
            Path name = entry.getFileName();
            BasicFileAttributes attrs;
            try { attrs = attributes(directory, name); }
            catch (IOException disappeared) { continue; }
            if (attrs.isSymbolicLink()) continue;
            Path child = relative.resolve(name);
            if (attrs.isDirectory() && depth < MAX_DEPTH) {
                try (SecureDirectoryStream<Path> nested = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                    scan(root, nested, child, depth + 1, budget, next, files);
                } catch (IOException disappeared) { /* Rotating log directories may disappear during a scan. */ }
            } else if (attrs.isRegularFile() && attrs.fileKey() != null) {
                Source prior = null;
                for (Source candidate : sources.values())
                    if (candidate.root == root && candidate.relative.equals(child) && candidate.fileKey.equals(attrs.fileKey())) {
                        prior = candidate; break;
                    }
                Source source = prior == null ? new Source(root, child, attrs.fileKey()) : prior;
                next.put(source.id, source);
                files.addObject().put("id", source.id).put("rootId", root.id).put("name", child.toString())
                        .put("size", attrs.size()).put("modifiedAt", attrs.lastModifiedTime().toMillis());
            }
        }
    }

    public synchronized ObjectNode read(String sourceId, long offset, int limit) throws IOException {
        requireOpen();
        if (offset < -1 || limit < 1 || limit > NodeReadOperation.MAX_LOG_BYTES)
            throw new IllegalArgumentException("Invalid fragment bounds");
        Source source = sources.get(sourceId);
        if (source == null) throw new SecurityException("Unknown log source");
        return read(source, source.root.anchor, 0, offset, limit);
    }

    private ObjectNode read(Source source, SecureDirectoryStream<Path> directory, int index, long offset, int limit)
            throws IOException {
        Path name = source.relative.getName(index);
        if (index < source.relative.getNameCount() - 1) {
            try (SecureDirectoryStream<Path> nested = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                return read(source, nested, index + 1, offset, limit);
            }
        }
        BasicFileAttributes before = attributes(directory, name);
        if (!before.isRegularFile() || !source.fileKey.equals(before.fileKey())) throw new IOException("Log source changed; refresh sources");
        return LinuxAnchoredLogFile.read(directory, name, source.fileKey, offset, limit).put("sourceId", source.id);
    }

    private static BasicFileAttributes attributes(SecureDirectoryStream<Path> directory, Path name) throws IOException {
        return directory.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
    }

    private static SecureDirectoryStream<Path> openAbsolute(Path path) throws IOException {
        // Open every ancestor without following links; then keep the final inode anchored for this process.
        if (!path.equals(path.normalize())) throw new IOException("Log root must be normalized");
        DirectoryStream<Path> opened = Files.newDirectoryStream(path.getRoot());
        if (!(opened instanceof SecureDirectoryStream)) { opened.close(); throw new IOException("Secure directory handles unavailable"); }
        SecureDirectoryStream<Path> current = (SecureDirectoryStream<Path>)opened;
        try {
            for (Path part : path) {
                SecureDirectoryStream<Path> next = current.newDirectoryStream(part, LinkOption.NOFOLLOW_LINKS);
                current.close(); current = next;
            }
            SecureDirectoryStream<Path> result = current; current = null; return result;
        } finally { if (current != null) current.close(); }
    }

    private void requireOpen() { if (closed) throw new IllegalStateException("Log reader is closed"); }
    @Override public synchronized void close() {
        if (closed) return; closed = true; sources.clear();
        for (Root root : roots.values()) if (root.anchor != null) try { root.anchor.close(); } catch (IOException ignored) { }
        roots.clear();
    }
    private static final class Root {
        final String id; final SecureDirectoryStream<Path> anchor;
        Root(String id, SecureDirectoryStream<Path> anchor) { this.id = id; this.anchor = anchor; }
    }
    private static final class Source {
        final String id = UUID.randomUUID().toString(); final Root root; final Path relative; final Object fileKey;
        Source(Root root, Path relative, Object fileKey) { this.root = root; this.relative = relative; this.fileKey = fileKey; }
    }
}
