package com.hrtoolkit.console.platform.transport;

import com.hrtoolkit.console.features.metrics.ResourceMetricsView;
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
    private final ScopedLogCatalog catalog = new ScopedLogCatalog(roots.values());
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
                scan(root, scan, Paths.get(""), Collections.emptyList(), budget, next, files);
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

    public synchronized ObjectNode catalog(String cursor) {
        requireOpen();
        return catalog.page(cursor);
    }

    /** Complete union of locally configured roots; a failed/bounded scan never publishes a subtotal. */
    public synchronized ResourceMetricsView.LogUsage measureUsage() {
        requireOpen();
        long sampledAt = System.currentTimeMillis();
        if (roots.isEmpty()) return new ResourceMetricsView.LogUsage(null, sampledAt, "节点未配置日志统计范围");
        UsageBudget budget = new UsageBudget();
        try {
            for (Root root : roots.values()) {
                budget.check();
                if (root.anchor == null) throw new IOException("Unavailable scoped root");
                try (SecureDirectoryStream<Path> scan = root.anchor.newDirectoryStream(Paths.get("."), LinkOption.NOFOLLOW_LINKS)) {
                    measureDirectory(scan, 0, budget);
                }
            }
            budget.check();
            return new ResourceMetricsView.LogUsage(budget.bytes, sampledAt, null);
        } catch (IOException | RuntimeException incomplete) {
            return new ResourceMetricsView.LogUsage(null, sampledAt, "限定日志目录统计未完成或不支持安全读取");
        }
    }

    private void measureDirectory(SecureDirectoryStream<Path> directory, int depth, UsageBudget budget) throws IOException {
        budget.check();
        BasicFileAttributes self = directory.getFileAttributeView(BasicFileAttributeView.class).readAttributes();
        if (self.fileKey() == null || !self.isDirectory()) throw new IOException("Unknown directory identity");
        if (!budget.directories.add(self.fileKey())) return;
        for (Path entry : directory) {
            budget.entry();
            Path name = entry.getFileName();
            BasicFileAttributes attrs = attributes(directory, name);
            if (attrs.isSymbolicLink()) continue;
            if (attrs.isDirectory()) {
                if (depth >= 32 || attrs.fileKey() == null) throw new IOException("Scoped usage depth exceeded");
                try (SecureDirectoryStream<Path> nested = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                    Object opened = nested.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey();
                    if (!attrs.fileKey().equals(opened)) throw new IOException("Directory changed during measurement");
                    measureDirectory(nested, depth + 1, budget);
                }
            } else if (attrs.isRegularFile()) {
                if (attrs.fileKey() == null || attrs.size() < 0) throw new IOException("Unknown file identity");
                if (budget.files.add(attrs.fileKey())) budget.bytes = Math.addExact(budget.bytes, attrs.size());
            }
        }
        budget.check();
    }

    private static final class UsageBudget {
        final long began = System.nanoTime();
        final Set<Object> files = new HashSet<>(), directories = new HashSet<>();
        int entries;
        long bytes;
        void check() throws IOException {
            if (Thread.currentThread().isInterrupted() || System.nanoTime() - began >= 2_000_000_000L)
                throw new IOException("Scoped usage interrupted or deadline exceeded");
        }
        void entry() throws IOException {
            check();
            if (++entries > 100000) throw new IOException("Scoped usage entry limit exceeded");
        }
    }

    private void scan(Root root, SecureDirectoryStream<Path> directory, Path relative, List<Object> ancestors, int[] budget,
                      Map<String, Source> next, ArrayNode files) throws IOException {
        for (Path entry : directory) {
            if (--budget[0] < 0 || next.size() >= MAX_FILES) return;
            Path name = entry.getFileName();
            BasicFileAttributes attrs;
            try { attrs = attributes(directory, name); }
            catch (IOException disappeared) { continue; }
            if (attrs.isSymbolicLink()) continue;
            Path child = relative.resolve(name);
            if (attrs.isDirectory() && attrs.fileKey() != null && ancestors.size() < MAX_DEPTH) {
                try (SecureDirectoryStream<Path> nested = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                    if (!attrs.fileKey().equals(directoryKey(nested))) continue;
                    List<Object> nestedAncestors = new ArrayList<>(ancestors);
                    nestedAncestors.add(attrs.fileKey());
                    scan(root, nested, child, nestedAncestors, budget, next, files);
                } catch (IOException disappeared) { /* Rotating log directories may disappear during a scan. */ }
            } else if (attrs.isRegularFile() && attrs.fileKey() != null) {
                Source prior = null;
                for (Source candidate : sources.values())
                    if (candidate.root == root && candidate.relative.equals(child) && candidate.fileKey.equals(attrs.fileKey()) && candidate.ancestors.equals(ancestors)) {
                        prior = candidate; break;
                    }
                Source source = prior == null ? new Source(root, child, attrs.fileKey(), ancestors) : prior;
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
        Source source = source(sourceId);
        return withParent(source, source.root.anchor, 0, (directory, name) -> {
            try {
                LinuxAnchoredLogFile.requireIdentity(attributes(directory, name), source.fileKey);
                return LinuxAnchoredLogFile.read(directory, name, source.fileKey, offset, limit).put("sourceId", source.id);
            } catch (NoSuchFileException absent) {
                throw new SourceChangedException();
            }
        });
    }

    public synchronized ObjectNode history(String sourceId, long offset, int limit, String version) throws IOException {
        requireOpen();
        if (offset < 0 || limit < 1 || limit > 32768) throw new IllegalArgumentException("Invalid history bounds");
        Source source = source(sourceId);
        if ((offset > 0 && version == null) || (version != null && !version.matches("[0-9a-f]{64}"))) return historyChanged();
        try {
            return withParent(source, source.root.anchor, 0, (directory, name) -> {
                try {
                    LinuxAnchoredLogFile.requireIdentity(attributes(directory, name), source.fileKey);
                    ObjectNode fragment = LinuxAnchoredLogFile.history(directory, name, source.fileKey, offset, limit, version);
                    return fragment.has("failed") ? fragment : fragment.put("sourceId", source.id);
                } catch (NoSuchFileException absent) {
                    return historyChanged();
                }
            });
        } catch (SourceChangedException changed) {
            return historyChanged();
        }
    }

    public synchronized ObjectNode reopen(String sourceId) throws IOException {
        requireOpen();
        Source source = source(sourceId);
        return withParent(source, source.root.anchor, 0, (directory, name) -> {
            BasicFileAttributes opened;
            try {
                opened = LinuxAnchoredLogFile.inspect(directory, name);
            } catch (NoSuchFileException absent) {
                return reopenPending();
            }
            if (source.fileKey.equals(opened.fileKey())) throw new IOException("Log source has not rotated");
            // The first anchored parent may have been detached while its leaf was open.
            return withParent(source, source.root.anchor, 0, (currentDirectory, currentName) -> {
                try {
                    LinuxAnchoredLogFile.requireIdentity(attributes(currentDirectory, currentName), opened.fileKey());
                } catch (NoSuchFileException absent) {
                    return reopenPending();
                }
                ObjectNode result = JsonNodeFactory.instance.objectNode().put("previousSourceId", source.id);
                result.set("source", catalog.replacement(source, opened));
                return result;
            });
        });
    }

    private static ObjectNode reopenPending() {
        return JsonNodeFactory.instance.objectNode().put("failed", true).put("code", "LOG_SOURCE_PENDING");
    }

    static ObjectNode historyChanged() {
        return JsonNodeFactory.instance.objectNode().put("failed", true).put("code", "LOG_HISTORY_CHANGED");
    }

    private Source source(String sourceId) {
        Source source = sources.get(sourceId);
        if (source == null) source = catalog.source(sourceId);
        if (source == null) throw new SecurityException("Unknown log source");
        return source;
    }

    private ObjectNode withParent(Source source, SecureDirectoryStream<Path> directory, int index, ParentOperation operation)
            throws IOException {
        Path name = source.relative.getName(index);
        if (index == source.relative.getNameCount() - 1) return operation.apply(directory, name);
        try (SecureDirectoryStream<Path> nested = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
            if (!source.ancestors.get(index).equals(directoryKey(nested)))
                throw new IOException("Log source directory changed");
            return withParent(source, nested, index + 1, operation);
        }
    }

    private interface ParentOperation {
        ObjectNode apply(SecureDirectoryStream<Path> directory, Path name) throws IOException;
    }

    public static final class SourceChangedException extends IOException {
        private static final long serialVersionUID = 1L;

        SourceChangedException() {
            super("Log source changed; refresh sources");
        }
    }

    static Object directoryKey(SecureDirectoryStream<Path> directory) throws IOException {
        return directory.getFileAttributeView(BasicFileAttributeView.class).readAttributes().fileKey();
    }

    static BasicFileAttributes attributes(SecureDirectoryStream<Path> directory, Path name) throws IOException {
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
        catalog.close();
        for (Root root : roots.values()) if (root.anchor != null) try { root.anchor.close(); } catch (IOException ignored) { }
        roots.clear();
    }
    static final class Root {
        final String id; final SecureDirectoryStream<Path> anchor;
        Root(String id, SecureDirectoryStream<Path> anchor) { this.id = id; this.anchor = anchor; }
    }
    static final class Source {
        final String id = UUID.randomUUID().toString(); final Root root; final Path relative; final Object fileKey;
        final List<Object> ancestors;
        Source(Root root, Path relative, Object fileKey, List<Object> ancestors) {
            this.root = root; this.relative = relative; this.fileKey = fileKey; this.ancestors = ancestors;
        }
    }
}
