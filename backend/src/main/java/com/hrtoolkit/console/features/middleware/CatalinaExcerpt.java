package com.hrtoolkit.console.features.middleware;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;

/** Keeps the last operation's bounded excerpt across maintenance worker restarts. */
final class CatalinaExcerpt {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WORKER_ID = java.util.UUID.randomUUID().toString();
    private static final int LIMIT = 128 * 1024;
    private final Path snapshot, home, file;
    private final ObjectNode view = JSON.createObjectNode();
    private final BasicFileAttributes before;
    interface JournalReader {
        String read(Path home, String unit, Instant started, Instant finished) throws Exception;
    }
    private final String unit;
    private final JournalReader journal;
    private final Instant started = Instant.now();
    private long lastLength = -1L;

    CatalinaExcerpt(Path work, Path home, String action, String source, String unit, JournalReader journal) throws IOException {
        this.unit = unit;
        this.journal = journal;
        this.home = home.toRealPath();
        this.file = this.home.resolve("logs/catalina.out");
        this.snapshot = snapshot(work);
        this.before = attributes();
        view.put("worker", WORKER_ID);
        view.put("home", this.home.toString());
        view.put("action", action);
        view.put("source", source);
        view.put("startedAt", started.toString());
        view.put("logSource", canReadJournal() ? "JOURNAL" : "CATALINA");
        if (unit != null) view.put("unit", unit);
        view.put("text", "");
        view.put("state", "RUNNING");
        publish();
    }

    private static Path snapshot(Path work) {
        return work.resolve("middleware").resolve("last-catalina.json");
    }

    static JsonNode latest(Path work, String home) {
        Path path = snapshot(work);
        if (home == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            JsonNode value = JSON.readTree(path.toFile());
            if (value == null || !value.isObject() || !Paths.get(home).toRealPath().toString().equals(value.path("home").asText()))
                return null;
            if ("RUNNING".equals(value.path("state").asText()) && !WORKER_ID.equals(value.path("worker").asText()))
                ((ObjectNode) value).put("state", "INTERRUPTED");
            ((ObjectNode) value).remove("worker");
            return value;
        } catch (IOException | RuntimeException unavailable) { return null; }
    }

    private BasicFileAttributes attributes() {
        try {
            if (!file.toRealPath().equals(file)) return null;
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() ? attrs : null;
        } catch (IOException unavailable) { return null; }
    }

    private boolean canReadJournal() {
        return unit != null && !Files.isSymbolicLink(file.getParent()) && Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
    }

    private void captureJournal(Instant finish) {
        view.put("logSource", "JOURNAL");
        try {
            String text = journal.read(home, unit, started, finish);
            if (text.isEmpty()) {
                view.put("notice", "本次操作时段没有可见服务日志，请检查日志保留时间和 journal 读取权限。");
                return;
            }
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            int offset = Math.max(0, bytes.length - LIMIT);
            while (offset < bytes.length && (bytes[offset] & 0xc0) == 0x80) offset++;
            view.put("text", new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8));
            view.put("truncated", offset > 0);
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            view.put("notice", "无法读取本次操作的服务日志：" + unavailable.getMessage());
        }
    }

    void refresh(String state) {
        Instant finish = "RUNNING".equals(state) ? null : Instant.now();
        if (finish != null) view.put("finishedAt", finish.toString());
        BasicFileAttributes current = attributes();
        boolean stateChanged = !state.equals(view.path("state").asText());
        view.put("state", state);
        if (current != null) {
            try (SeekableByteChannel channel = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long end = channel.size();
                if (end == lastLength && !stateChanged) return;
                long start = before != null && java.util.Objects.equals(before.fileKey(), current.fileKey())
                        && end >= before.size() ? before.size() : 0L;
                long from = Math.max(start, end - LIMIT);
                ByteBuffer buffer = ByteBuffer.allocate((int) (end - from));
                channel.position(from);
                while (buffer.hasRemaining() && channel.read(buffer) > 0) { }
                buffer.flip();
                while (buffer.hasRemaining() && (buffer.get(buffer.position()) & 0xc0) == 0x80) buffer.get();
                view.put("logSource", "CATALINA");
                view.put("text", StandardCharsets.UTF_8.decode(buffer).toString());
                view.put("truncated", from > start);
                lastLength = end;
            } catch (IOException unavailable) { /* Keep the last successfully captured content. */ }
        } else if (finish != null && view.path("text").asText().isEmpty() && canReadJournal()) {
            captureJournal(finish);
        } else if (!stateChanged) return;
        publish();
    }

    private void publish() {
        Path temp = null;
        try {
            Files.createDirectories(snapshot.getParent());
            temp = Files.createTempFile(snapshot.getParent(), "catalina-", ".tmp");
            JSON.writeValue(temp.toFile(), view);
            try { Files.move(temp, snapshot, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temp, snapshot, StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException failure) {
            java.util.logging.Logger.getLogger(CatalinaExcerpt.class.getName()).warning("无法保存本次 Tomcat 日志片段：" + failure.getMessage());
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
        }
    }
}
