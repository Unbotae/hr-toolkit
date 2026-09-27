package com.hrtoolkit.console.features.terminal;

import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class TerminalService implements AutoCloseable {
    private static final long TICKET_SECONDS = 30L;
    private static final int MAX_LOG_BYTES = 20 * 1024 * 1024;
    private final TerminalProcessFactory factory;
    private final ExecutionRecordService records;
    private final ScheduledExecutorService scheduler;
    private final Supplier<Instant> clock;
    private final long idleMillis;
    private final Map<String, PendingTicket> tickets = new ConcurrentHashMap<String, PendingTicket>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<String, Session>();

    public TerminalService(TerminalProcessFactory factory, ExecutionRecordService records,
                           ScheduledExecutorService scheduler, Supplier<Instant> clock, long idleMillis) {
        this.factory = factory; this.records = records; this.scheduler = scheduler; this.clock = clock;
        if (idleMillis <= 0L) throw new IllegalArgumentException("终端空闲时间必须大于零");
        this.idleMillis = idleMillis;
    }

    public TerminalTicket issueTicket(String executor) {
        purgeTickets();
        String value = UUID.randomUUID().toString(); Instant expires = clock.get().plusSeconds(TICKET_SECONDS);
        tickets.put(value, new PendingTicket(executor, expires));
        return new TerminalTicket(value, expires);
    }

    public Session open(String ticket, int columns, int rows) throws Exception {
        purgeTickets(); PendingTicket pending = tickets.remove(ticket);
        if (pending == null || !pending.expiresAt.isAfter(clock.get())) throw new IllegalArgumentException("终端票据无效或已过期");
        int safeColumns = dimension(columns, 20, 500, "终端列数无效");
        int safeRows = dimension(rows, 5, 200, "终端行数无效");
        TerminalProcess process = factory.open(safeColumns, safeRows);
        Session session = new Session(UUID.randomUUID().toString(), pending.executor, process, clock.get());
        sessions.put(session.id, session); session.touch(); return session;
    }

    public int activeSessionCount() { return sessions.size(); }

    @Override public void close() {
        for (Session session : new ArrayList<Session>(sessions.values())) session.close("SERVER_STOPPED");
        scheduler.shutdownNow(); tickets.clear();
    }

    private void purgeTickets() {
        Instant now = clock.get();
        for (Map.Entry<String, PendingTicket> entry : tickets.entrySet())
            if (!entry.getValue().expiresAt.isAfter(now)) tickets.remove(entry.getKey());
    }

    private static int dimension(int value, int min, int max, String message) {
        if (value < min || value > max) throw new IllegalArgumentException(message); return value;
    }

    public final class Session {
        private final String id, executor;
        private final TerminalProcess process;
        private final Instant startedAt;
        private final ByteArrayOutputStream log = new ByteArrayOutputStream();
        private ScheduledFuture<?> idle;
        private boolean truncated, closed;

        private Session(String id, String executor, TerminalProcess process, Instant startedAt) {
            this.id = id; this.executor = executor; this.process = process; this.startedAt = startedAt;
        }
        public String id() { return id; }
        public synchronized void write(byte[] bytes) throws Exception {
            ensureOpen(); process.input().write(bytes); process.input().flush(); touch();
        }
        public synchronized void resize(int columns, int rows) throws Exception {
            ensureOpen(); process.resize(dimension(columns, 20, 500, "终端列数无效"),
                    dimension(rows, 5, 200, "终端行数无效")); touch();
        }
        public void streamTo(Consumer<byte[]> consumer, Runnable ended) {
            Thread reader = new Thread(() -> {
                try {
                    InputStream output = process.output(); byte[] buffer = new byte[8192]; int read;
                    while ((read = output.read(buffer)) >= 0) if (read > 0) {
                        byte[] chunk = java.util.Arrays.copyOf(buffer, read); capture(chunk); consumer.accept(chunk); touch();
                    }
                } catch (Exception ignored) { }
                finally { close("EXITED"); ended.run(); }
            }, "hr-toolkit-terminal-output-" + id);
            reader.setDaemon(true); reader.start();
        }
        public synchronized void touch() {
            if (closed) return; if (idle != null) idle.cancel(false);
            idle = scheduler.schedule(() -> close("IDLE_TIMEOUT"), idleMillis, TimeUnit.MILLISECONDS);
        }
        private synchronized void capture(byte[] bytes) {
            if (truncated) return; int remaining = MAX_LOG_BYTES - log.size();
            if (bytes.length <= remaining) log.write(bytes, 0, bytes.length);
            else { if (remaining > 0) log.write(bytes, 0, remaining); truncated = true; }
        }
        public synchronized void close(String reason) {
            if (closed) return; closed = true; if (idle != null) idle.cancel(false); process.close(); sessions.remove(id);
            Instant finished = clock.get(); String result = "EXITED".equals(reason) ? "SUCCEEDED" : "INTERRUPTED";
            String output = new String(log.toByteArray(), java.nio.charset.StandardCharsets.UTF_8)
                    + (truncated ? "\n[终端记录已达到 20 MB，后续输出未保存]\n" : "");
            records.record(new ExecutionRecordInput("TERMINAL", "命令行终端", "Shell 会话", "本机 Shell", executor,
                    result, reasonText(reason), null, Collections.singletonMap("closeReason", reason),
                    Collections.singletonMap("runtimeUser", System.getProperty("user.name", "unknown")),
                    Collections.singletonList(new ExecutionStep("会话结束", result, finished.toString(), reasonText(reason))),
                    output, Collections.<String>emptyList(), Collections.emptyList(), startedAt, finished));
        }
        private void ensureOpen() { if (closed || !process.isAlive()) throw new IllegalStateException("终端会话已结束"); }
    }

    private static String reasonText(String reason) {
        if ("EXITED".equals(reason)) return "Shell 已退出";
        if ("IDLE_TIMEOUT".equals(reason)) return "空闲超过限制，Shell 已结束";
        if ("SERVER_STOPPED".equals(reason)) return "工作台停止，Shell 已结束";
        return "浏览器连接断开，Shell 已结束";
    }
    private static final class PendingTicket {
        private final String executor; private final Instant expiresAt;
        private PendingTicket(String executor, Instant expiresAt) { this.executor = executor; this.expiresAt = expiresAt; }
    }
}
