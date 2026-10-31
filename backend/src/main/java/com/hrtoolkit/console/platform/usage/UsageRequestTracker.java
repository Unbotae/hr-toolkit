package com.hrtoolkit.console.platform.usage;

import io.netty.channel.ChannelFuture;
import com.hrtoolkit.console.features.initialization.InitializationView;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

/** Explicit business routes only; never reads a request body or query parameter values. */
public final class UsageRequestTracker {
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<Scope>();
    private UsageRequestTracker() { }

    public static Binding begin(UsageJournal journal, String method, String path, String actor) {
        String clean = path.split("\\?", 2)[0];
        Descriptor descriptor = describe(method, clean);
        return activate(descriptor == null || actor == null || actor.isEmpty() ? null : new Scope(journal, actor, descriptor));
    }
    public static Scope current() { return CURRENT.get(); }
    public static void responseBody(Object body) {
        Scope scope = CURRENT.get();
        if (scope == null || scope.descriptor.moduleKey == null || !(body instanceof InitializationView)) return;
        scope.businessResult = "FAILED";
        for (com.hrtoolkit.console.features.initialization.InitializationModuleView module : ((InitializationView) body).getModules()) {
            if (scope.descriptor.moduleKey.equals(module.getKey())) {
                scope.businessResult = "PASSED".equals(module.getStatus()) ? "SUCCEEDED"
                        : "SKIPPED".equals(module.getStatus()) ? "SKIPPED" : "FAILED";
                break;
            }
        }
    }
    public static Binding activate(Scope scope) {
        Scope previous = CURRENT.get();
        if (scope == null) CURRENT.remove(); else CURRENT.set(scope);
        return new Binding(previous);
    }
    static void markRecorded() { Scope scope = CURRENT.get(); if (scope != null) scope.recorded.set(true); }
    static void relatedRecord(String id) { Scope scope = CURRENT.get(); if (scope != null) scope.relatedRecordId = id; }

    public static void response(ChannelFuture future, int status, long size) {
        Scope scope = CURRENT.get();
        if (scope != null) scope.observe(future, status, size, null);
    }
    public static void fileResponse(ChannelFuture future, int status, String name, long size) {
        Scope scope = CURRENT.get();
        if (scope != null) scope.observe(future, status, size, name);
    }
    public static final class Binding implements AutoCloseable {
        private final Scope previous;
        private Binding(Scope previous) { this.previous = previous; }
        @Override public void close() { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }
    public static final class Scope {
        private final UsageJournal journal;
        private final String actor;
        private final Descriptor descriptor;
        private final long started = System.nanoTime();
        private final AtomicBoolean recorded = new AtomicBoolean(), emitted = new AtomicBoolean();
        private String businessResult;
        private String relatedRecordId;
        private Scope(UsageJournal journal, String actor, Descriptor descriptor) {
            this.journal = journal; this.actor = actor; this.descriptor = descriptor;
        }
        private void observe(ChannelFuture future, int status, long size, String file) {
            if (recorded.get() || (status < 400 && !descriptor.httpCompletion)) return;
            future.addListener(done -> {
                if (recorded.get() || !emitted.compareAndSet(false, true)) return;
                boolean rejected = status == 401 || status == 403 || status == 409 || status == 429;
                String result = !done.isSuccess() ? "INTERRUPTED" : rejected ? "REJECTED" : status >= 400 ? "FAILED"
                        : businessResult != null ? businessResult : descriptor.successResult;
                String error = !done.isSuccess() ? "TRANSFER_INTERRUPTED" : status >= 400 ? "HTTP_" + status
                        : "FAILED".equals(result) ? "VALIDATION" : null;
                String target = file != null ? file : descriptor.moduleKey != null ? descriptor.moduleKey : descriptor.feature;
                journal.outcome(actor, descriptor.feature, descriptor.action,
                        target, result, error,
                        (System.nanoTime() - started) / 1_000_000L, relatedRecordId,
                        descriptor.download && status < 400 && done.isSuccess()
                                ? Collections.singletonMap("sizeBytes", Math.max(0L, size)) : Collections.emptyMap());
            });
        }
    }
    private static Descriptor action(String feature, String name, boolean completed) { return new Descriptor(feature, name, completed, false); }
    private static Descriptor download(String feature, String name) { return new Descriptor(feature, name, true, true); }
    private static Descriptor describe(String method, String path) {
        if ("GET".equals(method)) {
            if ("/api/files/download".equals(path)) return download("文件传输", "下载文件");
            if ("/api/files/search".equals(path)) return action("文件传输", "搜索文件", true);
            if ("/api/logs/recent".equals(path)) return download("日志中心", "下载最近日志");
            if ("/api/logs/marked".equals(path)) return download("日志中心", "下载标记后日志");
            if ("/api/logs/history/download".equals(path)) return download("日志中心", "下载历史日志");
            if ("/api/logs/history/find".equals(path)) return action("日志中心", "查找日志内容", true);
            if ("/api/logs/history/time".equals(path)) return action("日志中心", "定位日志时间", true);
            if ("/api/database/terminal/definition".equals(path)) return action("数据库终端", "查看对象定义", true);
            if ("/api/database/relations".equals(path)) return action("数据库关系", "查询数据库关系", true);
            if (path.matches("/api/database/backup/records/[^/]+/(dmp|log)")) return download("数据库备份", "下载备份文件或日志");
            if ("/api/packages/injected/download".equals(path)) return download("程序包升级", "下载注入WAR");
            if (path.matches("/api/packages/records/[^/]+/log")
                    || path.matches("/api/database/upgrade/jobs/[^/]+/(log|failures)")) return download("执行记录", "下载执行日志");
            if ("/api/records/export".equals(path) || path.matches("/api/records/[^/]+/log")) return download("执行记录", "导出记录或日志");
            return null;
        }
        if (!("POST".equals(method) || "PUT".equals(method) || "DELETE".equals(method))) return null;
        if ("/api/auth/recovery/reset".equals(path)) return action("登录安全", "重置登录密码", true);
        if (path.matches("/api/(init|settings/initialization)/modules/[A-Z]+/verify")) {
            String[] segments = path.split("/");
            return new Descriptor("配置设置", "验证模块", true, false, segments[segments.length - 2], "SUCCEEDED");
        }
        if (path.matches("/api/(init|settings/initialization)/modules/(complete|[A-Z]+/skip)"))
            return action("配置设置", "确认或跳过模块", true);
        if (path.matches("/api/(init|settings/initialization)/bind")) return action("配置设置", "识别应用配置", true);
        if (path.startsWith("/api/database/terminal/")) {
            String name = path.substring("/api/database/terminal/".length());
            if ("export".equals(name)) return download("数据库终端", "导出完整Excel");
            if ("execute".equals(name)) return action("数据库终端", "执行 SQL", false);
            if ("cancel".equals(name)) return action("数据库终端", "请求停止 SQL", true);
            if ("commit".equals(name)) return action("数据库终端", "提交事务", true);
            if ("rollback".equals(name)) return action("数据库终端", "回滚事务", true);
            if ("transaction".equals(name)) return action("数据库终端", "切换事务模式", true);
            if ("connect".equals(name)) return action("数据库终端", "连接数据库", true);
            if ("disconnect".equals(name)) return action("数据库终端", "断开数据库", true);
            return null;
        }
        if ("/api/files/rename".equals(path)) return action("文件传输", "重命名", false);
        if (path.startsWith("/api/files/upload/") && !path.endsWith("/chunk")) return action("文件传输", "上传文件", false);
        if ("/api/middleware/redis/flush".equals(path)) return action("中间件控制", "清理 Redis 缓存", false);
        if (path.matches("/api/middleware/tomcat/(start|stop|restart)")) return action("中间件控制", "Tomcat操作", false);
        if ("/api/logs/search".equals(path)) return action("日志中心", "检索日志", false);
        if (path.startsWith("/api/logs/cleanup/")) return action("日志清理", "日志清理操作", false);
        if ("/api/database/upgrade/file".equals(path) && "DELETE".equals(method)) return action("数据库升级", "移除升级文件", true);
        if (path.matches("/api/(database/upgrade|packages)/upload/[^/]+/complete"))
            return action(path.startsWith("/api/packages/") ? "程序包升级" : "数据库升级", "上传升级文件", true);
        if (path.matches("/api/(database/upgrade|packages)/upload/[^/]+/cancel"))
            return new Descriptor(path.startsWith("/api/packages/") ? "程序包升级" : "数据库升级",
                    "上传升级文件", true, false, null, "CANCELED");
        if (path.startsWith("/api/database/upgrade/") && !path.endsWith("/chunk")) return action("数据库升级", "升级操作", false);
        if (path.startsWith("/api/database/backup/")) return action("数据库备份", "备份操作", false);
        if (path.startsWith("/api/packages/") && !path.contains("/upload/")) return action("程序包升级", "程序包操作", false);
        if (path.startsWith("/api/settings/")) return action("设置", "保存或校验设置", false);
        return null;
    }
    private static final class Descriptor {
        final String feature, action;
        final boolean httpCompletion, download;
        final String moduleKey, successResult;
        Descriptor(String feature, String action, boolean completed, boolean download) {
            this(feature, action, completed, download, null, "SUCCEEDED");
        }
        Descriptor(String feature, String action, boolean completed, boolean download, String moduleKey, String successResult) {
            this.feature = feature; this.action = action; this.httpCompletion = completed; this.download = download;
            this.moduleKey = moduleKey; this.successResult = successResult;
        }
    }
}
