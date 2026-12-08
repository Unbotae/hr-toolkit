package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.database.backup.DatabaseBackupService;
import com.hrtoolkit.console.features.database.relations.DatabaseRelationsQuery;
import com.hrtoolkit.console.features.database.terminal.EmbeddedDatabaseTerminalRuntime;
import com.hrtoolkit.console.features.database.backup.RemoteDatabaseBackupPlan;
import com.hrtoolkit.console.features.database.backup.ScheduledBackupSpool;
import com.hrtoolkit.console.features.middleware.LinuxMiddlewareRuntime;
import com.hrtoolkit.console.features.middleware.MiddlewareControlService;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.platform.transport.NodeRoutePolicy;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Node-owned child process with a loopback-only service and lifetime tied to its input pipe. */
public final class MaintenanceProcess implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int STARTUP_TIMEOUT_SECONDS = 45;
    private static final String LOOPBACK = "127.0.0.1";
    private static final String ROUTE = "/middleware";
    private static final String BACKUP = "/backup";
    private static final String RELATIONS = "/database-relations";
    private static final String SQL_DEBUG = "/sql-debug";
    private static final String BACKUP_RECORDS = BACKUP + "/records/";
    private static final String AUTOMATIC_RECORDS = BACKUP + "/automatic-records";
    private static final String RECORD_ID = "[A-Za-z0-9_-]{1,160}";
    private static final int MAX_ACTION_BODY = 64 * 1024;
    private static final Pattern BACKUP_ARTIFACT = Pattern.compile(BACKUP_RECORDS + "(" + RECORD_ID + ")/(log|dmp)");
    private static final Pattern SCHEDULED_ARTIFACT = Pattern.compile(AUTOMATIC_RECORDS + "/("
            + NodeRoutePolicy.SCHEDULED_BACKUP_ID + ")/(log|dmp)");
    private static final String REDIS_FLUSH = ROUTE + "/redis/flush";
    private static final String TOMCAT = ROUTE + "/tomcat/";
    private static final String ACTOR = "X-HR-Operator";
    private static final String RECEIVER = "X-HR-Download-Receiver";
    private static final String UPGRADE_OWNER = "X-HR-Upgrade-Owner";
    private static final String REVOKE_UPGRADE = "upgrade ";
    private static final Pattern CAPABILITY = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern OBSERVER_SCOPE = Pattern.compile("[a-f0-9]{32}");

    private final Process process;
    private final int port;
    private final String capability;
    private boolean draining;

    private MaintenanceProcess(Process process, int port, String capability) {
        this.process = process;
        this.port = port;
        this.capability = capability;
    }

    static MaintenanceProcess start(Path configuration, Path nodeWork) throws IOException {
        Path work = nodeWork.toAbsolutePath().normalize();
        Path workerDirectory = Files.createDirectories(work.resolve("maintenance"));
        String executable = File.separatorChar == '\\' ? "java.exe" : "java";
        Path java = Paths.get(System.getProperty("java.home"), "bin", executable);
        Process process = new ProcessBuilder(java.toString(), "-cp", absoluteClassPath(),
                MaintenanceProcess.class.getName(), configuration.toAbsolutePath().normalize().toString(),
                work.toString()).directory(workerDirectory.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            String capability = Base64.getUrlEncoder().withoutPadding().encodeToString(key);
            OutputStream owner = process.getOutputStream();
            owner.write((capability + "\n").getBytes(StandardCharsets.US_ASCII));
            owner.flush();
            return new MaintenanceProcess(process, awaitPort(process), capability);
        } catch (IOException | RuntimeException failure) {
            abortStart(process);
            throw failure;
        }
    }

    JsonNode logCleanup(String scope,String action,String operator,String body) throws IOException {
        return request("POST",MaintenanceLogCleanup.ROUTE+"/"+scope+"/"+action,operator,body.getBytes(StandardCharsets.UTF_8));
    }

    JsonNode middlewareStatus() throws IOException {
        return request(ROUTE, null);
    }

    JsonNode activity() throws IOException { return request("/activity", null); }

    JsonNode backupHistory() throws IOException {
        return request(BACKUP, null);
    }

    JsonNode backupSchedule() throws IOException {
        return request("/backup/schedule", null);
    }

    JsonNode scheduledBackupHistory() throws IOException {
        return request(AUTOMATIC_RECORDS, null);
    }

    JsonNode scheduledBackupArtifact(String id, boolean log, String receiver) throws IOException {
        if (!id.matches(NodeRoutePolicy.SCHEDULED_BACKUP_ID)) throw new IllegalArgumentException("自动备份执行编号无效");
        return request("GET", AUTOMATIC_RECORDS + "/" + id + (log ? "/log" : "/dmp"), null, new byte[0], receiver);
    }

    JsonNode backupArtifact(String id, boolean log) throws IOException {
        if (!id.matches(RECORD_ID)) throw new IllegalArgumentException("备份记录编号无效");
        return request(BACKUP_RECORDS + id + (log ? "/log" : "/dmp"), null);
    }

    JsonNode backupAction(String method, String path, String operator, byte[] body) throws IOException {
        if (!NodeRoutePolicy.isBackupMutation(method, "/api/database" + path) || body.length > MAX_ACTION_BODY) {
            throw new IllegalArgumentException("备份操作请求无效");
        }
        return request(method, path, operator, body);
    }

    JsonNode startTomcat(String action, String operator) throws IOException {
        return request(TOMCAT + tomcatAction(action), operator);
    }

    JsonNode flushRedis(String operator) throws IOException {
        return request(REDIS_FLUSH, operator);
    }

    JsonNode databaseRelations(String query) throws IOException {
        if (query != null && (query.length() > 4096 || query.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("关系查询参数过长或包含无效字符");
        }
        return request(RELATIONS + (query == null || query.isEmpty() ? "" : "?" + query), null);
    }

    JsonNode sqlDebug(String owner, String operator, String action, String query) throws IOException {
        if (!OBSERVER_SCOPE.matcher(owner).matches() || query != null && query.length() > 2048) {
            throw new IllegalArgumentException("观察请求无效或搜索文字过长");
        }
        return request("POST", SQL_DEBUG, operator, JSON.writeValueAsBytes(
                JSON.createObjectNode().put("owner", owner).put("action", action).put("query", query)));
    }

    synchronized void discardSqlDebug(String owner) {
        if (draining || !OBSERVER_SCOPE.matcher(owner).matches()) return;
        signalOwner(owner);
    }

    synchronized void discardUpgradeUpload(String owner) {
        if (draining || !CAPABILITY.matcher(owner).matches()) return;
        signalOwner(REVOKE_UPGRADE + owner);
    }

    private void signalOwner(String signal) {
        try {
            OutputStream input = process.getOutputStream();
            input.write((signal + "\n").getBytes(StandardCharsets.US_ASCII));
            input.flush();
        } catch (IOException disconnected) {
            // A broken owner pipe ends the child's admission.
            drain();
        }
    }

    private JsonNode request(String route, String operator) throws IOException {
        return request(operator == null ? "GET" : "POST", route, operator, new byte[0]);
    }

    private JsonNode request(String method, String route, String operator, byte[] body) throws IOException {
        return request(method, route, operator, body, null);
    }

    private JsonNode request(String method, String route, String operator, byte[] body, String receiver) throws IOException {
        return request(method, route, operator, body, receiver, null);
    }

    JsonNode databaseUpgrade(String method, String path, String query, String operator, String owner, byte[] body)
            throws IOException {
        if (!CAPABILITY.matcher(owner).matches() || !NodeRoutePolicy.isDatabaseUpgrade(method, path)
                || query != null && (!NodeRoutePolicy.isDatabaseUpgradeChunk(method, path)
                || !query.matches("offset=[0-9]{1,10}"))) {
            throw new IllegalArgumentException("数据库升级请求无效");
        }
        String route = query == null ? path : path + "?" + query;
        return request(method, route, operator, body, null, owner);
    }

    JsonNode packageUpgrade(String method, String path, String query, String operator, String owner, byte[] body)
            throws IOException {
        boolean upload = path.startsWith(NodeRoutePolicy.PACKAGES + "/upload/") && !path.endsWith("/init");
        String kind = "kind=(?:FRONTEND|WAR|INTERFACE|INJECT)";
        String expectedQuery = null;
        if (upload) expectedQuery = kind + (path.endsWith("/chunk") ? "&offset=[0-9]{1,10}" : "");
        if (NodeRoutePolicy.isPackageVersion(path)) expectedQuery = "kind=(?:FRONTEND|WAR|INTERFACE)";
        boolean queryValid = expectedQuery == null ? query == null : query != null && query.matches(expectedQuery);
        if (!CAPABILITY.matcher(owner).matches() || !NodeRoutePolicy.isPackageUpgrade(method, path) || !queryValid) {
            throw new IllegalArgumentException("程序包升级请求无效");
        }
        return request(method, query == null ? path : path + "?" + query, operator, body, null, owner);
    }

    private JsonNode request(String method, String route, String operator, byte[] body, String receiver, String upgradeOwner)
            throws IOException {
        if (!process.isAlive()) throw new IOException("维护进程已停止");
        HttpURLConnection request = (HttpURLConnection) new URL(
                "http", LOOPBACK, port, route).openConnection(Proxy.NO_PROXY);
        request.setInstanceFollowRedirects(false);
        request.setConnectTimeout(2000);
        request.setReadTimeout(route.startsWith(MaintenanceLogCleanup.ROUTE+"/") ? 120_000 : upgradeOwner != null ? (route.startsWith(NodeRoutePolicy.PACKAGES) ? 112_000 : 85_000) : "/backup/schedule".equals(route) || AUTOMATIC_RECORDS.equals(route)
                ? 110_000 : SCHEDULED_ARTIFACT.matcher(route).matches()
                ? RemoteDatabaseBackupPlan.DOWNLOAD_TIMEOUT + 10_000
                : "/backup/verify".equals(route) ? 90_000 : route.startsWith(RELATIONS) || SQL_DEBUG.equals(route)
                ? 35_000 : 15_000);
        request.setRequestProperty("Authorization", "Bearer " + capability);
        if (receiver != null) request.setRequestProperty(RECEIVER, receiver);
        if (upgradeOwner != null) {
            request.setRequestProperty(UPGRADE_OWNER, upgradeOwner);
            request.setRequestProperty("Content-Type", route.contains("/chunk?")
                    ? "application/octet-stream" : "application/json; charset=UTF-8");
        }
        try {
            request.setRequestMethod(method);
            if (operator != null) {
                request.setRequestProperty(ACTOR, Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(operator.getBytes(StandardCharsets.UTF_8)));
            }
            if (body.length != 0 || "POST".equals(method) || "PUT".equals(method)) {
                request.setDoOutput(true);
                request.setFixedLengthStreamingMode(body.length); // Do not replay a disconnected operation.
                try (OutputStream output = request.getOutputStream()) { output.write(body); }
            }
            int status = request.getResponseCode();
            if (status == HttpURLConnection.HTTP_UNAVAILABLE) {
                try (InputStream response = request.getErrorStream()) {
                    JsonNode error = response == null ? null : JSON.readTree(response);
                    if (error != null && DatabaseBackupService.TableLookupUnavailable.CODE.equals(error.path("code").asText())) {
                        throw new DatabaseBackupService.TableLookupUnavailable(error.path("message").asText());
                    }
                }
            }
            if (status == HttpURLConnection.HTTP_BAD_REQUEST) {
                try (InputStream response = request.getErrorStream()) {
                    JsonNode error = response == null ? null : JSON.readTree(response);
                    if (error != null) throw new IllegalArgumentException(error.path("message").asText("中间件操作未完成"));
                }
            }
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("维护进程未返回操作结果，请查看执行记录");
            }
            try (InputStream response = request.getInputStream()) {
                return JSON.readTree(response);
            }
        } finally {
            request.disconnect();
        }
    }

    boolean isAlive() {
        return process.isAlive();
    }

    int port() {
        return port;
    }

    synchronized boolean isDraining() {
        return draining;
    }

    synchronized void drain() {
        if (draining) return;
        draining = true;
        closeOwner(process);
    }

    boolean awaitExit(int seconds) {
        try {
            return process.waitFor(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void close() {
        drain();
        awaitExit(5);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("维护进程需要节点配置和工作目录");
        }
        BufferedReader owner = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        String capability = owner.readLine();
        if (capability == null || !CAPABILITY.matcher(capability).matches()) {
            throw new IllegalArgumentException("维护进程启动令牌无效");
        }
        YamlConfigStore configStore = new YamlConfigStore(Paths.get(args[0]));
        ToolkitConfig config;
        try {
            config = configStore.load();
        } catch (IOException failure) {
            System.err.println("维护进程无法读取节点配置");
            return;
        }
        Path work = Paths.get(args[1]);
        try (RuntimeInstanceLock ignored = RuntimeInstanceLock.acquire(work.resolve("maintenance"))) {
            serveWorker(owner, capability, config, configStore, work);
        }
    }

    private static void serveWorker(BufferedReader owner, String capability, ToolkitConfig config,
                                    YamlConfigStore configStore, Path work)
            throws IOException, InterruptedException {
        ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("records")));
        OperationExecutor operations = new OperationExecutor();
        ExecutorService requests = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(8));
        ExecutorService historyReads = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<Runnable>());
        ExecutorService relationReads = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<Runnable>(), runnable -> {
                    Thread thread = new Thread(runnable, "hr-toolkit-maintenance-relations");
                    thread.setDaemon(true);
                    return thread;
                });
        ExecutorService sqlDebugReads = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<Runnable>(), runnable -> {
                    Thread thread = new Thread(runnable, "hr-toolkit-maintenance-sql-debug");
                    thread.setDaemon(true);
                    return thread;
                });
        ExecutorService upgradeRequests = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<Runnable>());
        ExecutorService packageRequests = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<Runnable>());
        EmbeddedDatabaseTerminalRuntime runtime = new EmbeddedDatabaseTerminalRuntime(work.resolve("maintenance"));
        MaintenanceDatabaseRelations relations = new MaintenanceDatabaseRelations(configStore, runtime);
        try (MaintenanceSqlDebug observer = new MaintenanceSqlDebug(configStore, runtime, records);
             MaintenanceDatabaseUpgrade upgrade = new MaintenanceDatabaseUpgrade(configStore, work, records, operations);
             MaintenancePackageUpgrade packages = new MaintenancePackageUpgrade(configStore, work, records, operations::execute);
             MaintenanceBackup backup = new MaintenanceBackup(configStore, work, records, operations);
             MiddlewareControlService middleware = new MiddlewareControlService(config, new LinuxMiddlewareRuntime(work),
                records, work.resolve("middleware"), operations, Instant::now, configStore)) {
            HttpServer server = HttpServer.create(new InetSocketAddress(LOOPBACK, 0), 16);
            byte[] authorization = ("Bearer " + capability).getBytes(StandardCharsets.US_ASCII);
            server.createContext("/activity", request -> {
                try {
                    if (!authorized(request, authorization)) request.sendResponseHeaders(403, -1);
                    else json(request, 200, operations.snapshot());
                } finally { request.close(); }
            });
            MaintenanceLogCleanup cleanup = new MaintenanceLogCleanup(configStore,work,records);
            server.createContext(MaintenanceLogCleanup.ROUTE, request -> {
                try {
                    if (!authorized(request,authorization)) { request.sendResponseHeaders(403,-1); return; }
                    String path = request.getRequestURI().getRawPath();
                    if (!"POST".equals(request.getRequestMethod()) || !path.startsWith(MaintenanceLogCleanup.ROUTE+"/") || request.getRequestURI().getRawQuery()!=null) {request.sendResponseHeaders(404,-1); return;}
                    JsonNode body = JSON.readTree(readBody(request,MAX_ACTION_BODY));
                    json(request,200,cleanup.execute(path.substring(MaintenanceLogCleanup.ROUTE.length()+1),operator(request),body));
                } catch (IllegalArgumentException invalid) {json(request,400,Collections.singletonMap("message",invalid.getMessage()));}
                  catch (IOException | IllegalStateException failure) {json(request,500,Collections.singletonMap("message","日志清理失败，请查看执行记录"));}
                  finally {request.close();}
            });
            server.createContext(ROUTE, request -> serve(request, authorization, middleware, backup, work));
            server.createContext(BACKUP, request -> serve(request, authorization, middleware, backup, work));
            server.createContext(RELATIONS, request -> dispatchRelations(request, authorization, relationReads, relations));
            server.createContext(SQL_DEBUG, request -> dispatchSqlDebug(request, authorization, sqlDebugReads, observer));
            server.createContext(NodeRoutePolicy.DATABASE_UPGRADE,
                    request -> dispatchUpgrade(request, authorization, upgradeRequests, upgrade::serve));
            server.createContext(NodeRoutePolicy.PACKAGES,
                    request -> dispatchUpgrade(request, authorization, packageRequests, packages::serve));
            server.createContext(AUTOMATIC_RECORDS, request -> {
                try {
                    historyReads.execute(() -> {
                        try { serve(request, authorization, middleware, backup, work); }
                        catch (IOException failure) { request.close(); }
                    });
                } catch (RejectedExecutionException busy) {
                    try { json(request, 400, Collections.singletonMap("message", "自动备份正在读取，请稍后重试")); }
                    finally { request.close(); }
                }
            });
            server.setExecutor(requests);
            try {
                server.start();
                System.out.println("READY " + server.getAddress().getPort());
                System.out.flush();
                String revoked;
                while ((revoked = owner.readLine()) != null) {
                    if (OBSERVER_SCOPE.matcher(revoked).matches()) observer.discard(revoked);
                    if (revoked.startsWith(REVOKE_UPGRADE)) {
                        String uploadOwner = revoked.substring(REVOKE_UPGRADE.length());
                        if (CAPABILITY.matcher(uploadOwner).matches()) {
                            upgrade.revoke(uploadOwner);
                            packages.revoke(uploadOwner);
                        }
                    }
                }
            } finally {
                server.stop(0);
                relations.stopAccepting();
                observer.close();
                sqlDebugReads.shutdownNow();
                relationReads.shutdownNow();
                historyReads.shutdownNow();
                finish(requests);
                finish(upgradeRequests);
                finish(packageRequests);
                finish(historyReads);
                finish(operations);
            }
        } finally {
            relationReads.shutdownNow();
            sqlDebugReads.shutdownNow();
            upgradeRequests.shutdownNow();
            packageRequests.shutdownNow();
            relations.close();
            Thread closeDrivers = new Thread(runtime::close, "hr-toolkit-maintenance-driver-close");
            closeDrivers.setDaemon(true);
            closeDrivers.start();
        }
    }

    private interface UpgradeAction {
        Object serve(String method, io.netty.handler.codec.http.QueryStringDecoder uri, String actor,
                     String owner, byte[] body) throws IOException;
    }

    private static void dispatchUpgrade(HttpExchange request, byte[] authorization, ExecutorService requests,
                                        UpgradeAction upgrade) throws IOException {
        if (!authorized(request, authorization)) {
            request.sendResponseHeaders(403, -1);
            request.close();
            return;
        }
        String method = request.getRequestMethod();
        String path = request.getRequestURI().getRawPath();
        if (!NodeRoutePolicy.isUpgrade(method, path)) {
            request.sendResponseHeaders(404, -1);
            request.close();
            return;
        }
        try {
            requests.execute(() -> {
                try {
                    String owner = request.getRequestHeaders().getFirst(UPGRADE_OWNER);
                    if (owner == null || !CAPABILITY.matcher(owner).matches()) {
                        throw new IllegalArgumentException("升级操作授权无效");
                    }
                    int limit = NodeRoutePolicy.isUpgradeChunk(method, path)
                            ? NodeRoutePolicy.UPGRADE_CHUNK_BYTES : MAX_ACTION_BODY;
                    io.netty.handler.codec.http.QueryStringDecoder uri =
                            new io.netty.handler.codec.http.QueryStringDecoder(request.getRequestURI().toASCIIString());
                    json(request, 200, upgrade.serve(method, uri, operator(request), owner, readBody(request, limit)));
                } catch (IllegalArgumentException invalid) {
                    try { json(request, 400, Collections.singletonMap("message", invalid.getMessage())); }
                    catch (IOException disconnected) { /* The node stopped waiting. */ }
                } catch (IOException | IllegalStateException failure) {
                    try { json(request, 500, Collections.singletonMap("message", "升级状态读取或保存失败，请查看执行记录")); }
                    catch (IOException disconnected) { /* The node stopped waiting. */ }
                } finally {
                    request.close();
                }
            });
        } catch (RejectedExecutionException busy) {
            try { json(request, 503, Collections.singletonMap("message", "升级正在处理请求，请稍后重试")); }
            finally { request.close(); }
        }
    }

    private static void dispatchSqlDebug(HttpExchange request, byte[] authorization,
                                         ExecutorService reads, MaintenanceSqlDebug observer) throws IOException {
        if (!authorized(request, authorization)) {
            request.sendResponseHeaders(403, -1);
            request.close();
            return;
        }
        if (!"POST".equals(request.getRequestMethod()) || !SQL_DEBUG.equals(request.getRequestURI().toASCIIString())) {
            request.sendResponseHeaders(404, -1);
            request.close();
            return;
        }
        try {
            reads.execute(() -> {
                try {
                    JsonNode body = readAction(request);
                    String owner = body.path("owner").asText("");
                    String action = body.path("action").asText("");
                    if (!OBSERVER_SCOPE.matcher(owner).matches()
                            || !("view".equals(action) || "start".equals(action) || "stop".equals(action))) {
                        throw new IllegalArgumentException("观察请求无效");
                    }
                    json(request, 200, observer.observe(owner, operator(request), action, body.path("query").asText("")));
                } catch (IllegalArgumentException invalid) {
                    try { json(request, 400, Collections.singletonMap("message", invalid.getMessage())); }
                    catch (IOException disconnected) { /* The parent stopped waiting. */ }
                } catch (IOException disconnected) {
                    // No successful result may be delivered after an incomplete read.
                } finally {
                    request.close();
                }
            });
        } catch (RejectedExecutionException busy) {
            try { json(request, 400, Collections.singletonMap("message", "SQL 调试正在读取监控记录，请稍后重试")); }
            finally { request.close(); }
        }
    }

    private static void dispatchRelations(HttpExchange request, byte[] authorization,
                                          ExecutorService reads, MaintenanceDatabaseRelations relations) throws IOException {
        if (!authorized(request, authorization)) {
            request.sendResponseHeaders(403, -1);
            request.close();
            return;
        }
        if (!"GET".equals(request.getRequestMethod()) || !RELATIONS.equals(request.getRequestURI().getRawPath())) {
            request.sendResponseHeaders(404, -1);
            request.close();
            return;
        }
        try {
            reads.execute(() -> {
                try {
                    try {
                        io.netty.handler.codec.http.QueryStringDecoder decoder =
                                new io.netty.handler.codec.http.QueryStringDecoder(request.getRequestURI().toASCIIString());
                        json(request, 200, relations.inspect(DatabaseRelationsQuery.parse(decoder.parameters())));
                    } catch (IllegalArgumentException invalid) {
                        json(request, 400, Collections.singletonMap("message", invalid.getMessage()));
                    }
                } catch (IOException failure) {
                    request.close();
                } finally {
                    request.close();
                }
            });
        } catch (RejectedExecutionException busy) {
            try { json(request, 400, Collections.singletonMap("message", "关系查询正在读取元数据，请稍后重试")); }
            finally { request.close(); }
        }
    }

    private static final class OperationExecutor extends ThreadPoolExecutor {
        private final java.util.concurrent.atomic.AtomicInteger pending = new java.util.concurrent.atomic.AtomicInteger();
        private volatile long lastCompletion;
        OperationExecutor() { super(1, 1, 0L, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<Runnable>()); }

        @Override public void execute(Runnable task) {
            pending.incrementAndGet();
            try {
                super.execute(() -> {
                    try { task.run(); }
                    finally { lastCompletion = System.nanoTime(); pending.decrementAndGet(); }
                });
            } catch (RuntimeException failed) { pending.decrementAndGet(); throw failed; }
        }

        java.util.Map<String, Object> snapshot() {
            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("busy", pending.get() != 0);
            long finished = lastCompletion;
            result.put("sinceFinishedNanos", finished == 0 ? Long.MAX_VALUE : Math.max(0L, System.nanoTime() - finished));
            return result;
        }
    }

    private static boolean authorized(HttpExchange request, byte[] authorization) {
        String seen = request.getRequestHeaders().getFirst("Authorization");
        return seen != null && MessageDigest.isEqual(authorization, seen.getBytes(StandardCharsets.US_ASCII));
    }

    private static void serve(HttpExchange request, byte[] authorization, MiddlewareControlService middleware,
                              MaintenanceBackup backup, Path work) throws IOException {
        try {
            if (!authorized(request, authorization)) {
                request.sendResponseHeaders(403, -1);
                return;
            }
            String path = request.getRequestURI().getRawPath();
            Matcher artifact = BACKUP_ARTIFACT.matcher(path);
            Matcher scheduled = SCHEDULED_ARTIFACT.matcher(path);
            boolean get = "GET".equals(request.getRequestMethod());
            if (request.getRequestURI().getRawQuery() != null) {
                request.sendResponseHeaders(404, -1);
            } else if (get && ROUTE.equals(path)) {
                json(request, 200, middleware.view());
            } else if (get && BACKUP.equals(path)) {
                json(request, 200, backup.history());
            } else if (get && "/backup/schedule".equals(path)) {
                json(request, 200, backup.schedule(null, null));
            } else if (get && AUTOMATIC_RECORDS.equals(path)) {
                json(request, 200, backup.scheduledHistory());
            } else if (get && scheduled.matches()) {
                Path file = backup.scheduledArtifact(scheduled.group(1), "log".equals(scheduled.group(2)),
                        request.getRequestHeaders().getFirst(RECEIVER));
                try { json(request, 200, Collections.singletonMap("path", file.toString())); }
                catch (IOException failure) {
                    ScheduledBackupSpool.release(file);
                    throw failure;
                }
            } else if (get && artifact.matches()) {
                Path registered = DatabaseBackupService.registeredArtifact(work, artifact.group(1), "log".equals(artifact.group(2)));
                json(request, 200, Collections.singletonMap("path", registered.toString()));
            } else if (NodeRoutePolicy.isBackupMutation(request.getRequestMethod(), "/api/database" + path)) {
                json(request, 200, backup.apply(request.getRequestMethod(), path, readAction(request), operator(request)));
            } else if ("POST".equals(request.getRequestMethod()) && (REDIS_FLUSH.equals(path) || path.startsWith(TOMCAT))) {
                String operator = operator(request);
                Object result = REDIS_FLUSH.equals(path) ? middleware.flushRedis(operator)
                        : middleware.startTomcat(tomcatAction(path.substring(TOMCAT.length())), operator);
                json(request, 200, result);
            } else {
                request.sendResponseHeaders(404, -1);
            }
        } catch (DatabaseBackupService.TableLookupUnavailable failure) {
            json(request, 503, JSON.createObjectNode().put("code", DatabaseBackupService.TableLookupUnavailable.CODE)
                    .put("message", failure.getMessage()));
        } catch (IllegalArgumentException failure) {
            json(request, 400, Collections.singletonMap("message", failure.getMessage()));
        } finally {
            request.close();
        }
    }

    private static JsonNode readAction(HttpExchange request) throws IOException {
        byte[] payload = readBody(request, MAX_ACTION_BODY);
        if (payload.length == 0) return JSON.createObjectNode();
        JsonNode body = JSON.readTree(payload);
        if (body == null || !body.isObject()) throw new IllegalArgumentException("备份操作请求格式有误");
        return body;
    }

    private static byte[] readBody(HttpExchange request, int limit) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        try (InputStream input = request.getRequestBody()) {
            while ((count = input.read(buffer)) != -1) {
                if (payload.size() + count > limit) throw new IllegalArgumentException("维护操作请求过大");
                payload.write(buffer, 0, count);
            }
        }
        return payload.toByteArray();
    }

    private static String operator(HttpExchange request) {
        String encoded = request.getRequestHeaders().getFirst(ACTOR);
        if (encoded == null || encoded.isEmpty() || encoded.length() > 768) {
            throw new IllegalArgumentException("操作者无效");
        }
        return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
    }

    private static String tomcatAction(String value) {
        String action = value.toLowerCase(java.util.Locale.ROOT);
        if (!"start".equals(action) && !"stop".equals(action) && !"restart".equals(action)) {
            throw new IllegalArgumentException("不支持的 Tomcat 操作");
        }
        return action;
    }

    private static void json(HttpExchange request, int status, Object body) throws IOException {
        byte[] response = JSON.writeValueAsBytes(body);
        request.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        request.sendResponseHeaders(status, response.length);
        request.getResponseBody().write(response);
    }

    private static void finish(ExecutorService executor) throws InterruptedException {
        executor.shutdown();
        while (!executor.awaitTermination(1, TimeUnit.MINUTES)) {
            // Running operations retain ownership of the worker until their result is persisted.
        }
    }

    private static int awaitPort(Process process) throws IOException {
        CompletableFuture<Integer> port = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader output = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.US_ASCII))) {
                String ready = output.readLine();
                if (ready == null || !ready.matches("READY [0-9]{1,5}")) {
                    throw new IOException("维护进程未报告启动成功");
                }
                int number = Integer.parseInt(ready.substring("READY ".length()));
                if (number < 1 || number > 65535) {
                    throw new IOException("维护进程端口无效");
                }
                port.complete(number);
            } catch (IOException failure) {
                port.completeExceptionally(failure);
            }
        }, "hr-toolkit-maintenance-startup");
        reader.setDaemon(true);
        reader.start();
        try {
            return port.get(STARTUP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("维护进程启动等待已中断", failure);
        } catch (TimeoutException failure) {
            throw new IOException("维护进程未在 " + STARTUP_TIMEOUT_SECONDS + " 秒内就绪，请查看节点运行日志", failure);
        } catch (ExecutionException failure) {
            throw new IOException("维护进程启动失败，请查看节点运行日志", failure);
        }
    }

    private static String absoluteClassPath() {
        StringJoiner result = new StringJoiner(File.pathSeparator);
        for (String entry : System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator), -1)) {
            result.add(Paths.get(entry).toAbsolutePath().normalize().toString());
        }
        return result.toString();
    }

    private static void closeOwner(Process process) {
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // An exited child may have closed the pipe already.
        }
    }

    private static void abortStart(Process process) {
        // The child has not accepted an operation during startup.
        closeOwner(process);
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
