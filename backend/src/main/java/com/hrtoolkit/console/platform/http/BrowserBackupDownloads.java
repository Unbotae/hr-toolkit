package com.hrtoolkit.console.platform.http;

import com.hrtoolkit.console.platform.auth.Session;
import com.sun.net.httpserver.HttpExchange;
import javax.net.ssl.HttpsURLConnection;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The node may first retrieve the backup from a database host. Keep this wait off the
 * browser connection and the center HTTP workers. Only the originating session can
 * claim the prepared stream, once. Browser URLs never contain a maintenance grant.
 */
final class BrowserBackupDownloads implements AutoCloseable {
    static final String ROOT = "/api/center/backup-downloads/";
    static final Pattern FILE = Pattern.compile(ROOT + "([a-f0-9]{32})/file");
    private static final long READY_NANOS = TimeUnit.SECONDS.toNanos(45);
    private static final long RETAIN_NANOS = TimeUnit.MINUTES.toNanos(2);
    private final Map<String, Task> tasks = new HashMap<>();
    private final ExecutorService workers;

    interface Source {
        HttpsURLConnection open() throws IOException, GeneralSecurityException;
    }

    BrowserBackupDownloads(ExecutorService workers) { this.workers = workers; }

    synchronized String prepare(Session owner, String resource, String name, Source source) {
        prune();
        for (Task other : tasks.values()) {
            if (other.owner == owner && resource.equals(other.resource) && !other.finished()) return null;
        }
        if (tasks.size() >= 128) throw new RejectedExecutionException();
        String id = UUID.randomUUID().toString().replace("-", "");
        Task task = new Task(owner, resource, name);
        workers.execute(() -> task.run(source));
        tasks.put(id, task);
        return id;
    }

    synchronized Map<String, Object> status(Session owner, String id) {
        prune();
        Task task = tasks.get(id);
        return task == null || task.owner != owner ? null : task.status();
    }

    /** On success the download worker owns and closes the exchange. */
    synchronized boolean claim(Session owner, String id, HttpExchange browser) {
        Task task = tasks.get(id);
        return owner != null && task != null && task.owner == owner && task.claim(browser);
    }

    private void prune() {
        long now = System.nanoTime();
        tasks.values().removeIf(task -> task.finished() && now - task.finishedAt >= RETAIN_NANOS);
    }

    @Override public synchronized void close() {
        tasks.clear();
    }

    private enum Phase { PREPARING, READY, TRANSFERRING, COMPLETE, FAILED }

    private static final class Task {
        final Session owner;
        final String resource;
        final String filename;
        private Phase phase = Phase.PREPARING;
        private String error;
        private long total;
        private long finishedAt;
        private long readyUntil;
        private volatile long sent;
        private HttpExchange browser;

        Task(Session owner, String resource, String name) {
            this.owner = owner;
            this.resource = resource;
            this.filename = name != null && name.matches("(?i)[A-Za-z0-9_][A-Za-z0-9._-]{0,218}\\.dmp")
                    ? name : "backup.dmp";
        }

        synchronized boolean finished() { return phase == Phase.COMPLETE || phase == Phase.FAILED; }

        synchronized Map<String,Object> status() {
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("phase", phase.name());
            result.put("total", total);
            result.put("sent", sent);
            if (error != null) result.put("message", error);
            return result;
        }

        synchronized boolean claim(HttpExchange exchange) {
            if (phase != Phase.READY || System.nanoTime() - readyUntil >= 0) return false;
            browser = exchange;
            phase = Phase.TRANSFERRING;
            notifyAll();
            return true;
        }

        private synchronized HttpExchange waitForBrowser(long length) throws InterruptedException {
            total = length;
            readyUntil = System.nanoTime() + READY_NANOS;
            phase = Phase.READY;
            long left;
            while (browser == null && (left = readyUntil - System.nanoTime()) > 0) {
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            return browser;
        }

        private synchronized void finish(String message) {
            error = message;
            phase = message == null ? Phase.COMPLETE : Phase.FAILED;
            finishedAt = System.nanoTime();
        }

        void run(Source source) {
            HttpsURLConnection node = null;
            try {
                node = source.open();
                int code = node.getResponseCode();
                if (code != 200) {
                    finish(code == 401 || code == 403 ? "运维授权已失效，请重新解锁后下载"
                            : code == 404 || code == 410 ? "备份文件不存在，请刷新备份记录"
                            : code == 409 || code == 429 || code == 503 ? "节点正忙，请稍后重试"
                            : "节点无法准备备份文件，请检查文件和备份连接");
                    return;
                }
                long length = node.getContentLengthLong();
                if (length <= 0 || !"application/octet-stream".equalsIgnoreCase(node.getContentType())) {
                    finish("节点返回的备份文件为空或格式异常，请检查备份记录");
                    return;
                }
                try (InputStream input = node.getInputStream()) {
                    HttpExchange response = waitForBrowser(length);
                    if (response == null) {
                        finish("浏览器未接收下载，请允许此站点下载文件后重试");
                        return;
                    }
                    response.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    response.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + filename + "\"");
                    response.getResponseHeaders().set("Cache-Control", "private, no-store");
                    response.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                    response.getResponseHeaders().set("X-Accel-Buffering", "no");
                    response.sendResponseHeaders(200, length);
                    CenterHttpServer.forwardBody(response, input, length, count -> sent = count);
                    finish(null);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                finish("主控正在停止，请稍后重新下载");
            } catch (IOException | GeneralSecurityException | RuntimeException failed) {
                finish(browser == null ? "无法读取节点备份，请确认节点连接和备份状态"
                        : "下载已取消或连接中断，请检查浏览器下载记录后重试");
            } finally {
                HttpExchange exchange;
                synchronized (this) { exchange = browser; browser = null; }
                if (exchange != null) exchange.close();
                if (node != null) node.disconnect();
            }
        }
    }
}
