package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.transport.ScopedLogReader.Root;
import com.hrtoolkit.console.platform.transport.ScopedLogReader.Source;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Bounded catalog state over reader-owned roots. A scan owns only its open DFS frames and one pending entry. */
final class ScopedLogCatalog implements AutoCloseable {
    private static final int MAX_SCANS = 4, MAX_DEPTH = 32, MAX_STEPS = 512, MAX_SOURCES = 4096;
    private static final int PAGE_BYTES = 48000;
    private static final long PAGE_NANOS = TimeUnit.SECONDS.toNanos(2), IDLE_SECONDS = 120;
    private static final ObjectMapper WIRE_JSON = new ObjectMapper();
    private static final ScheduledThreadPoolExecutor CLEANUP = cleanupExecutor();
    private final Collection<Root> roots;
    private final Deque<Scan> scans = new ArrayDeque<>();
    private final Map<Root, Map<Path, Source>> byPath = new HashMap<>();
    private final Map<String, Source> byId = new LinkedHashMap<>(16, 0.75f, true);

    ScopedLogCatalog(Collection<Root> roots) { this.roots = roots; }

    synchronized ObjectNode page(String cursor) {
        if (cursor == null) {
            if (scans.size() == MAX_SCANS) scans.removeFirst().close();
            Scan scan = new Scan(roots);
            ObjectNode result = advanceOrClose(scan);
            if (scan.next != null) retain(scan);
            return result;
        }
        Scan scan = find(cursor);
        if (scan == null) return JsonNodeFactory.instance.objectNode()
                .put("failed", true).put("code", "LOG_CATALOG_CURSOR_EXPIRED");
        if (cursor.equals(scan.replayed)) {
            retain(scan);
            return scan.reply.deepCopy();
        }
        ObjectNode result = advanceOrClose(scan);
        scan.replayed = cursor;
        scan.reply = result.deepCopy();
        retain(scan);
        return result;
    }

    synchronized Source source(String id) { return byId.get(id); }

    private Scan find(String cursor) {
        for (Iterator<Scan> it = scans.iterator(); it.hasNext();) {
            Scan scan = it.next();
            if (System.nanoTime() - scan.expiresAt >= 0) {
                it.remove();
                scan.close();
            } else if (cursor.equals(scan.next) || cursor.equals(scan.replayed)) {
                return scan;
            }
        }
        return null;
    }

    private void retain(Scan scan) {
        scans.remove(scan);
        scans.addLast(scan);
        if (scan.timeout != null) scan.timeout.cancel(false);
        long expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(IDLE_SECONDS);
        scan.expiresAt = expiry;
        // A timer already dequeued when a continuation renews its lease must leave that continuation alone.
        scan.timeout = CLEANUP.schedule(() -> expire(scan, expiry), IDLE_SECONDS, TimeUnit.SECONDS);
    }

    private synchronized void expire(Scan scan, long expiry) {
        if (scan.expiresAt == expiry && scans.remove(scan)) scan.close();
    }

    private ObjectNode advanceOrClose(Scan scan) {
        try {
            return advance(scan);
        } catch (RuntimeException failure) {
            scans.remove(scan);
            scan.close();
            throw failure;
        }
    }

    private ObjectNode advance(Scan scan) {
        String next = UUID.randomUUID().toString();
        ObjectNode page = JsonNodeFactory.instance.objectNode();
        page.set("roots", scan.rootViews.deepCopy());
        ArrayNode rows = page.putArray("sources");
        page.put("truncated", false).put("nextCursor", next);
        int bytes = wireLength(page); // Reserve the full cursor and the longer boolean spelling.
        long started = System.nanoTime();
        scan.revalidateFrames();
        for (int steps = 0; steps < MAX_STEPS && rows.size() < NodeReadOperation.MAX_LOG_CATALOG_SOURCES && !scan.done(); steps++) {
            if (Thread.currentThread().isInterrupted()) {
                scan.abort();
                break;
            }
            if (steps > 0 && System.nanoTime() - started >= PAGE_NANOS) break;
            Candidate candidate = scan.step();
            if (candidate == null) continue;
            Source source = sourceFor(candidate);
            ObjectNode row = candidate.view(source);
            int rowBytes = wireLength(row) + (rows.isEmpty() ? 0 : 1);
            if (bytes + rowBytes > PAGE_BYTES) {
                if (rows.isEmpty()) {
                    scan.truncated = true; // A single entry cannot fit in any page.
                    continue;
                }
                scan.pending = candidate;
                break;
            }
            remember(source);
            rows.add(row);
            bytes += rowBytes;
        }
        scan.next = scan.done() ? null : next;
        page.put("truncated", scan.truncated);
        if (scan.next == null) page.putNull("nextCursor");
        return page;
    }

    private Source sourceFor(Candidate candidate) {
        return sourceFor(candidate.frame.root, candidate.path, candidate.attrs.fileKey(), candidate.ancestors);
    }

    private Source sourceFor(Root root, Path path, Object fileKey, List<Object> ancestors) {
        Map<Path, Source> locations = byPath.get(root);
        Source prior = locations == null ? null : locations.get(path);
        if (prior != null && prior.fileKey.equals(fileKey) && prior.ancestors.equals(ancestors)) return prior;
        return new Source(root, path, fileKey, ancestors);
    }

    synchronized ObjectNode replacement(Source previous, BasicFileAttributes attrs) throws IOException {
        String name = previous.relative.toString();
        if (!ScopedLogCatalogSourceContract.validDisplayName(name)
                || !ScopedLogCatalogSourceContract.validUnsignedInteger(attrs.size())
                || !ScopedLogCatalogSourceContract.validUnsignedInteger(attrs.lastModifiedTime().toMillis()))
            throw new IOException("Replacement log source is unavailable");
        Source current = sourceFor(previous.root, previous.relative, attrs.fileKey(), previous.ancestors);
        remember(current);
        return view(current, name, attrs);
    }

    private void remember(Source source) {
        Map<Path, Source> locations = byPath.computeIfAbsent(source.root, root -> new HashMap<>());
        locations.put(source.relative, source);
        // Prior opaque IDs remain usable for rotation recovery until ordinary LRU eviction.
        byId.put(source.id, source);
        if (byId.size() <= MAX_SOURCES) return;
        Iterator<Source> oldest = byId.values().iterator();
        Source evicted = oldest.next();
        oldest.remove();
        byPath.get(evicted.root).remove(evicted.relative, evicted);
    }

    private static ObjectNode view(Source source, String label, BasicFileAttributes attrs) {
        return JsonNodeFactory.instance.objectNode().put("id", source.id).put("rootId", source.root.id)
                .put("name", label).put("size", attrs.size()).put("modifiedAt", attrs.lastModifiedTime().toMillis());
    }

    @Override public synchronized void close() {
        for (Scan scan : scans) scan.close();
        scans.clear();
        byPath.clear();
        byId.clear();
    }

    private static int wireLength(ObjectNode value) {
        try {
            return WIRE_JSON.writeValueAsBytes(value).length;
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Unable to size log catalog JSON", invalid);
        }
    }

    private static ScheduledThreadPoolExecutor cleanupExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread worker = new Thread(task, "scoped-log-catalog-cleanup");
            worker.setDaemon(true);
            return worker;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static final class Scan {
        private final Iterator<Root> remaining;
        private final List<Frame> stack = new ArrayList<>();
        private final ArrayNode rootViews = JsonNodeFactory.instance.arrayNode();
        private boolean truncated;
        private Candidate pending;
        private String next, replayed;
        private ObjectNode reply;
        private ScheduledFuture<?> timeout;
        private long expiresAt;

        Scan(Collection<Root> roots) {
            remaining = roots.iterator();
            for (Root root : roots) {
                ObjectNode view = rootViews.addObject().put("id", root.id).put("available", root.anchor != null);
                if (root.anchor == null) {
                    view.put("message", "日志目录不可用或文件系统不支持安全读取");
                    truncated = true;
                }
            }
        }

        boolean done() { return pending == null && stack.isEmpty() && !remaining.hasNext(); }
        Frame top() { return stack.get(stack.size() - 1); }

        void revalidateFrames() {
            // A retained child handle may have been moved out of the configured root while a page was idle.
            for (int i = 1; i < stack.size(); i++) {
                Frame child = stack.get(i);
                Frame parent = stack.get(i - 1);
                try {
                    BasicFileAttributes current = ScopedLogReader.attributes(parent.directory, child.path.getFileName());
                    if (current.isDirectory() && child.key.equals(current.fileKey())) continue;
                } catch (IOException changed) { /* The retained subtree is no longer attached here. */ }
                truncated = true;
                pending = null;
                while (stack.size() > i) pop();
                return;
            }
        }

        Candidate step() {
            if (pending != null) {
                Candidate candidate = pending;
                pending = null;
                return file(candidate.frame, candidate.path.getFileName(), candidate.attrs.fileKey());
            }
            if (stack.isEmpty()) {
                Root root = remaining.next();
                if (root.anchor != null) open(root, root.anchor, Paths.get("."), Paths.get(""), null);
                return null;
            }
            Frame frame = top();
            Path name;
            try {
                if (!frame.entries.hasNext()) {
                    pop();
                    return null;
                }
                name = frame.entries.next().getFileName();
            } catch (DirectoryIteratorException failure) {
                truncated = true;
                pop();
                return null;
            }
            return file(frame, name, null);
        }

        private Candidate file(Frame frame, Path name, Object expected) {
            try {
                BasicFileAttributes attrs = ScopedLogReader.attributes(frame.directory, name);
                Path path = frame.path.resolve(name);
                Object key = attrs.fileKey();
                if (expected != null && (!attrs.isRegularFile() || !expected.equals(key))) {
                    truncated = true;
                } else if (attrs.isDirectory()) {
                    if (stack.size() > MAX_DEPTH || key == null) truncated = true;
                    else open(frame.root, frame.directory, name, path, key);
                } else if (attrs.isRegularFile()) {
                    String label = path.toString();
                    if (key != null && ScopedLogCatalogSourceContract.validDisplayName(label)
                            && ScopedLogCatalogSourceContract.validUnsignedInteger(attrs.size())
                            && ScopedLogCatalogSourceContract.validUnsignedInteger(attrs.lastModifiedTime().toMillis())) {
                        List<Object> ancestors = new ArrayList<>(stack.size() - 1);
                        for (int i = 1; i < stack.size(); i++) ancestors.add(stack.get(i).key);
                        return new Candidate(frame, path, label, attrs, ancestors);
                    }
                    truncated = true;
                }
            } catch (IOException unavailable) {
                truncated = true;
            }
            return null;
        }

        private void open(Root root, SecureDirectoryStream<Path> parent, Path name, Path relative, Object expected) {
            SecureDirectoryStream<Path> opened = null;
            try {
                opened = parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS);
                Object key = ScopedLogReader.directoryKey(opened);
                if (key == null || (expected != null && !expected.equals(key))) {
                    truncated = true;
                    return;
                }
                stack.add(new Frame(root, opened, relative, key));
                opened = null;
            } catch (IOException | DirectoryIteratorException unavailable) {
                truncated = true;
            } finally {
                if (opened != null) closeDirectory(opened);
            }
        }

        void abort() {
            truncated = true;
            closeFrames();
            while (remaining.hasNext()) remaining.next();
        }

        void close() {
            if (timeout != null) timeout.cancel(false);
            closeFrames();
        }

        private void closeFrames() {
            pending = null;
            while (!stack.isEmpty()) pop();
        }

        private void pop() { closeDirectory(stack.remove(stack.size() - 1).directory); }

        private void closeDirectory(SecureDirectoryStream<Path> stream) {
            try { stream.close(); }
            catch (IOException failure) { truncated = true; }
        }
    }

    private static final class Frame {
        final Root root;
        final SecureDirectoryStream<Path> directory;
        final Path path;
        final Object key;
        final Iterator<Path> entries;

        Frame(Root root, SecureDirectoryStream<Path> directory, Path path, Object key) {
            this.root = root;
            this.directory = directory;
            this.path = path;
            this.key = key;
            entries = directory.iterator();
        }
    }

    private static final class Candidate {
        final Frame frame;
        final Path path;
        final String label;
        final BasicFileAttributes attrs;
        final List<Object> ancestors;

        Candidate(Frame frame, Path path, String label, BasicFileAttributes attrs, List<Object> ancestors) {
            this.frame = frame;
            this.path = path;
            this.label = label;
            this.attrs = attrs;
            this.ancestors = ancestors;
        }

        ObjectNode view(Source source) {
            return ScopedLogCatalog.view(source, label, attrs);
        }
    }
}
