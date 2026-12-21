package com.hrtoolkit.console.platform.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.platform.auth.CenterAdministrator;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry.NodeView;
import com.hrtoolkit.console.platform.transport.NodeEnrollmentClient;
import com.hrtoolkit.console.platform.transport.NodeRoutePolicy;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CenterHttpServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CenterHttpServer.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_JSON_BYTES = 4096;
    private static final String NODES = "/api/center/nodes";
    private com.hrtoolkit.console.features.packages.CenterPackageRoutes packageRoutes;
    public void packageRoutes(com.hrtoolkit.console.features.packages.CenterPackageRoutes routes) { this.packageRoutes=routes; }
    private static final String PACKAGE_ROOT="/api/center/packages/";
    private static final Pattern SCOPED = Pattern.compile("/nodes/([0-9a-f-]{36})(/.*)?");

    private final java.util.concurrent.ConcurrentMap<String,java.util.concurrent.locks.ReentrantLock> databaseMutations =
            new java.util.concurrent.ConcurrentHashMap<>();
    private com.hrtoolkit.console.features.database.CenterDatabaseRequests databaseRequests;
    public void databaseCoordinator(com.hrtoolkit.console.features.database.CenterDatabaseCoordinator coordinator) {
        this.databaseRequests = new com.hrtoolkit.console.features.database.CenterDatabaseRequests(coordinator,registry,nodeClient);
    }
    private final HttpServer server;
    private final ExecutorService workers;
    private final ExecutorService downloads;
    private final BrowserBackupDownloads browserBackups;
    private final ExecutorService relations;
    private final ExecutorService observers;
    private final ExecutorService upgradeRequests;
    private final LoginThrottle throttle = new LoginThrottle();
    private final Semaphore loginSlots = new Semaphore(2);
    private final String basePath;
    private final String cookieName;
    private final CenterAdministrator administrator;
    private final CenterNodeRegistry registry;
    private final NodeEnrollmentClient nodeClient;
    private final boolean https;
    private final ExecutorService loginChecks = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<Runnable>(128), runnable -> {
                Thread thread = new Thread(runnable, "hr-toolkit-login-check"); thread.setDaemon(true); return thread;
            });
    private com.hrtoolkit.console.platform.transport.NodeInstaller installer;
    public void nodeInstaller(com.hrtoolkit.console.platform.transport.NodeInstaller value) { installer = value; }

    public CenterHttpServer(InetSocketAddress address, String basePath, String identity, SessionService sessions,
                            CenterNodeRegistry registry) throws IOException {
        this(address, basePath, identity, CenterAdministrator.existing(sessions), registry, null, null);
    }

    public CenterHttpServer(InetSocketAddress address, String basePath, String identity, CenterAdministrator administrator,
                            CenterNodeRegistry registry, NodeEnrollmentClient nodeClient, SSLContext browserTls)
            throws IOException {
        if (address.isUnresolved()) throw new IllegalArgumentException("无法解析主控监听地址");
        if (browserTls == null && !address.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("主控对外监听需要配置 HTTPS 证书");
        }
        this.basePath = basePath;
        this.cookieName = "HR_TOOLKIT_CENTER_" + identity.replace("-", "");
        this.administrator = administrator;
        this.registry = registry;
        this.nodeClient = nodeClient;
        https = browserTls != null;
        server = https ? browserServer(address, browserTls) : HttpServer.create(address, 32);
        workers = Executors.newFixedThreadPool(4, runnable -> new Thread(runnable, "hr-toolkit-center-http"));
        downloads = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                runnable -> new Thread(runnable, "hr-toolkit-center-download"));
        browserBackups = new BrowserBackupDownloads(downloads);
        relations = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                runnable -> new Thread(runnable, "hr-toolkit-center-relations"));
        observers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                runnable -> new Thread(runnable, "hr-toolkit-center-sql-debug"));
        upgradeRequests = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                runnable -> new Thread(runnable, "hr-toolkit-center-database-upgrade"));
        server.setExecutor(workers);
        server.createContext("/", this::handle);
    }

    private static HttpsServer browserServer(InetSocketAddress address, SSLContext tls) throws IOException {
        HttpsServer server = HttpsServer.create(address, 32);
        server.setHttpsConfigurator(new HttpsConfigurator(tls) {
            @Override public void configure(HttpsParameters connection) {
                SSLParameters parameters = tls.getDefaultSSLParameters();
                parameters.setProtocols(Arrays.stream(parameters.getProtocols())
                        .filter(protocol -> "TLSv1.2".equals(protocol) || "TLSv1.3".equals(protocol))
                        .toArray(String[]::new));
                connection.setSSLParameters(parameters);
            }
        });
        return server;
    }

    public int start() {
        server.start();
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange request) {
        // A waiting download must leave HTTP workers available for browser presence and other controls.
        String raw = request.getRequestURI().getRawPath();
        String method = request.getRequestMethod();
        if ("GET".equals(method) && raw.startsWith(basePath + BrowserBackupDownloads.ROOT)) {
            Matcher file = BrowserBackupDownloads.FILE.matcher(raw.substring(basePath.length()));
            if (file.matches()) {
                Optional<Session> session = currentSession(request);
                if (session.isPresent() && browserBackups.claim(session.get(), file.group(1), request)) return;
                try {
                    request.getResponseHeaders().set("Cache-Control", "no-store");
                    request.sendResponseHeaders(session.isPresent() ? 404 : 401, -1);
                } catch (IOException ignored) {
                    // The browser closed the download request.
                } finally { request.close(); }
                return;
            }
        }
        if ("PUT".equals(method) && raw.startsWith(basePath + PACKAGE_ROOT) && currentSession(request).isPresent()) {
            try { upgradeRequests.execute(() -> serve(request)); }
            catch (RejectedExecutionException busy) {
                sendError(request,503,"UPLOAD_BUSY","主控正在接收其他程序包，请稍后重试");request.close();
            }
            return;
        }
        if (raw.startsWith(basePath + "/nodes/")) {
            Matcher scoped = SCOPED.matcher(raw.substring(basePath.length()));
            if (scoped.matches() && scoped.group(2) != null) {
                String route = scoped.group(2);
                boolean relation = "GET".equals(method) && NodeRoutePolicy.DATABASE_RELATIONS.equals(route);
                boolean observation = NodeRoutePolicy.SQL_DEBUG.equals(route) && NodeRoutePolicy.isMaintenance(method, route);
                boolean download = "GET".equals(method) && NodeRoutePolicy.isScheduledBackupDownload(route);
                boolean upgrade = NodeRoutePolicy.isUpgrade(method, route);
                if ((relation || observation || download || upgrade) && currentSession(request).isPresent()) {
                    ExecutorService pool = upgrade ? upgradeRequests : relation ? relations : observation ? observers : downloads;
                    try { pool.execute(() -> serve(request)); }
                    catch (RejectedExecutionException busy) {
                        try {
                            if (relation) sendError(request, 503, "RELATIONS_BUSY", "关系查询繁忙，请稍后重试");
                            else if (observation) sendError(request, 503, "SQL_DEBUG_BUSY", "SQL 调试繁忙，请稍后重试");
                            else if (upgrade) sendError(request, 503, "UPGRADE_BUSY", "升级请求繁忙，请稍后重试");
                            else sendError(request, 503, "DOWNLOAD_BUSY", "下载任务繁忙，请稍后重试");
                        } finally { request.close(); }
                    }
                    return;
                }
            }
        }
        serve(request);
    }

    private void serve(HttpExchange request) {
        try {
            request.getResponseHeaders().set("Cache-Control", "no-store");
            request.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            request.getResponseHeaders().set("X-Frame-Options", "DENY");
            route(request);
        } catch (com.hrtoolkit.console.platform.auth.SecondaryUnlockService.UnlockDeniedException denied) {
            sendError(request, denied.isRateLimited() ? 429 : 403, "INVALID_SECONDARY_PASSWORD", denied.getMessage());
        } catch (JsonProcessingException failure) {
            sendError(request, 400, "INVALID_REQUEST", "请求格式有误");
        } catch (IllegalArgumentException failure) {
            sendError(request, 400, "INVALID_REQUEST", failure.getMessage());
        } catch (IOException failure) {
            LOG.warn("Center request could not be completed", failure);
            sendError(request, 500, "CENTER_IO_ERROR", "主控暂时无法完成请求，请稍后重试");
        } finally {
            request.close();
        }
    }

    private void route(HttpExchange request) throws IOException {
        String raw = request.getRequestURI().getRawPath();
        if (!(basePath.isEmpty() || raw.equals(basePath) || raw.startsWith(basePath + "/"))) {
            sendError(request, 404, "NOT_FOUND", "请求地址不存在");
            return;
        }
        String path = raw.substring(basePath.length());
        String method = request.getRequestMethod();
        if ("GET".equals(method) && path.startsWith(BrowserBackupDownloads.ROOT)) {
            request.getResponseHeaders().set("Cache-Control", "private, no-store");
            Optional<Session> session = currentSession(request);
            if (!session.isPresent()) { sendError(request, 401, "AUTH_REQUIRED", "请先登录"); return; }
            Map<String,Object> status = browserBackups.status(session.get(), path.substring(BrowserBackupDownloads.ROOT.length()));
            if (status == null) sendError(request, 404, "DOWNLOAD_EXPIRED", "下载任务已过期，请重新下载");
            else sendJson(request, 200, status);
            return;
        }
        if ("GET".equals(method) && "/api/health".equals(path)) {
            sendJson(request, 200, Collections.singletonMap("status", "UP"));
            return;
        }
        if ("GET".equals(method) && "/api/bootstrap".equals(path)) {
            sendJson(request, 200, bootstrap(currentSession(request)));
            return;
        }
        if ("POST".equals(method) && "/api/auth/login".equals(path)) {
            login(request);
            return;
        }
        if ("POST".equals(method) && "/api/center/setup".equals(path)) {
            setupAdministrator(request);
            return;
        }
        if (NODES.equals(path) || (NODES + "/recover").equals(path) || (NODES + "/issue").equals(path)
                || (NODES + "/installer").equals(path) || "/api/center/account".equals(path) || "/api/auth/logout".equals(path)) {
            authenticatedRoute(request, method, path);
            return;
        }
        if (packageRoutes != null && path.startsWith(PACKAGE_ROOT)) {
            Optional<Session> operator=currentSession(request);
            if (!operator.isPresent()) {sendError(request,401,"AUTH_REQUIRED","请先登录");return;}
            if (!"GET".equals(method) && !administrator.sessions().isValidCsrf(operator.get(),request.getRequestHeaders().getFirst("X-CSRF-Token"))) {
                sendError(request,403,"INVALID_CSRF","请求校验失败");return;
            }
            if ("PUT".equals(method)) requireContentType(request,"application/octet-stream","请上传程序包原文件");
            JsonNode input="POST".equals(method)?JSON.readTree(readJsonRequest(request,32768)):JSON.createObjectNode();
            if(input==null || !input.isObject()) throw new IllegalArgumentException("请求格式无效");
            sendJson(request,200,packageRoutes.serve(method,path.substring(PACKAGE_ROOT.length()),operator.get(),input,request.getRequestBody()));
            return;
        }
        Matcher scoped = SCOPED.matcher(path);
        if (nodeClient != null && scoped.matches()) {
            scopedRoute(request, method, scoped.group(1), scoped.group(2));
            return;
        }
        if ("GET".equals(method) && (path.isEmpty() || "/".equals(path) || "/index.html".equals(path)
                || path.matches("/assets/[A-Za-z0-9_.-]+") || "/favicon.svg".equals(path))) {
            BrowserAssets.Asset asset = BrowserAssets.load(path, basePath);
            if (asset != null) {
                send(request, 200, asset.type, asset.content);
                return;
            }
        }
        sendError(request, 404, "NOT_FOUND", "请求地址不存在");
    }

    private void scopedRoute(HttpExchange request, String method, String id, String path) throws IOException {
        String route = path == null ? "/" : path;
        if (administrator.centrallyManaged() && ("/api/security/reset".equals(route) || "/api/security/recovery-question".equals(route))) {
            sendError(request, 404, "CENTER_ACCOUNT", "请在主控账号设置中管理二级密码");
            return;
        }
        boolean bootstrap = "GET".equals(method) && "/api/bootstrap".equals(route);
        if ("GET".equals(method) && ("/".equals(route) || "/server/status".equals(route)
                || "/server/environment".equals(route) || "/server/components".equals(route)
                || "/logs".equals(route) || "/records".equals(route) || "/reference/linux".equals(route)
                || "/operations/middleware".equals(route) || "/database/backup".equals(route)
                || "/database/relations".equals(route) || "/database/debug".equals(route)
                || "/database/upgrade".equals(route) || "/packages".equals(route) || "/upgrades".equals(route) || "/settings".equals(route))) {
            if (administrator.sessions() == null) {
                request.getResponseHeaders().set("Location", basePath + "/");
                request.sendResponseHeaders(303, -1);
                return;
            }
            BrowserAssets.Asset asset = BrowserAssets.load("/", basePath);
            if (asset != null) {
                send(request, 200, asset.type, asset.content);
                return;
            }
        }
        if ("POST".equals(method) && route.endsWith("/dmp/prepare")) {
            String dataRoute = route.substring(0, route.length() - "/prepare".length());
            if (NodeRoutePolicy.isBackupDmp(dataRoute)) {
                prepareDownload(request, id, dataRoute);
                return;
            }
        }
        if ("/api/database/identity".equals(route) || !NodeRoutePolicy.allows(method, route)) {
            sendError(request, 404, "NOT_FOUND", "节点工作台不提供此操作");
            return;
        }
        Optional<Session> current = currentSession(request);
        if (!current.isPresent()) {
            if (bootstrap) {
                Map<String, Object> state = bootstrap(current);
                if ("READY".equals(state.get("initializationState"))) state.put("mode", "node");
                sendJson(request, 200, state);
            } else sendError(request, 401, "AUTH_REQUIRED", "请先登录");
            return;
        }
        Session operator = current.get();
        boolean presence = NodeRoutePolicy.isScheduledBackupPresence(method, route);
        boolean mutation = !"GET".equals(method) && !presence;
        if ((mutation || presence) && !administrator.sessions().isValidCsrf(operator,
                request.getRequestHeaders().getFirst("X-CSRF-Token"))) {
            sendError(request, 403, "INVALID_CSRF", "请求校验失败");
            return;
        }
        CenterNodeRegistry.Endpoint endpoint = registry.endpoint(id);
        if (endpoint == null) {
            sendError(request, 404, "NODE_NOT_REGISTERED", "服务器尚未完成登记");
            return;
        }
        byte[] payload = null;
        if (NodeRoutePolicy.isUpgradeChunk(method, route)) {
            requireContentType(request, "application/octet-stream", "升级文件分片格式不正确");
            payload = readBody(request, NodeRoutePolicy.UPGRADE_CHUNK_BYTES);
            if (payload.length == 0) throw new IllegalArgumentException("升级文件分片为空");
        } else if ("DELETE".equals(method) && (NodeRoutePolicy.DATABASE_UPGRADE + "/file").equals(route)) {
            readBody(request, 0);
        } else if (mutation) {
            payload = readJsonRequest(request, 64 * 1024);
        }
        if (administrator.centrallyManaged() && "POST".equals(method) && "/api/security/unlock".equals(route)) {
            JsonNode input = JSON.readTree(payload);
            String window = text(input, "windowId");
            administrator.verifySecondary(operator, window, text(input, "password"));
            payload = JSON.writeValueAsBytes(JSON.createObjectNode().put("windowId", window).put("centerApproved", "true"));
        }
        forward(request, endpoint, operator, id, method, route, payload, bootstrap);
    }

    private void prepareDownload(HttpExchange request, String node, String route) throws IOException {
        Optional<Session> current = currentSession(request);
        if (!current.isPresent()) { sendError(request, 401, "AUTH_REQUIRED", "请先登录"); return; }
        Session owner = current.get();
        if (!administrator.sessions().isValidCsrf(owner,request.getRequestHeaders().getFirst("X-CSRF-Token"))) {
            sendError(request, 403, "INVALID_CSRF", "请求校验失败");
            return;
        }
        CenterNodeRegistry.Endpoint endpoint = registry.endpoint(node);
        if (endpoint == null) { sendError(request, 404, "NODE_NOT_REGISTERED", "服务器尚未完成登记"); return; }
        Map<String,String> headers = new LinkedHashMap<>();
        copyCredential(request, headers, NodeRoutePolicy.WINDOW_HEADER, "[A-Za-z0-9_-]{1,128}");
        copyCredential(request, headers, NodeRoutePolicy.UNLOCK_HEADER, "[A-Za-z0-9_-]{43}");
        if (headers.size() != 2) { sendError(request, 403, "UNLOCK_REQUIRED", "请先解锁运维功能"); return; }
        String name = text(body(request), "name");
        try {
            String task = browserBackups.prepare(owner, node + route, name, () -> {
                headers.put(NodeRoutePolicy.DELEGATED_SESSION_HEADER, scopedToken(node, owner));
                return nodeClient.forward(endpoint.address(), endpoint.fingerprint(), "GET", route,
                        null, null, owner.getUsername(), headers);
            });
            if (task == null) sendError(request, 409, "DOWNLOAD_PENDING", "该备份正在准备或下载，请勿重复点击");
            else sendJson(request, 202, Collections.singletonMap("id",task));
        } catch (RejectedExecutionException busy) {
            sendError(request, 503, "DOWNLOAD_BUSY", "下载任务繁忙，请稍后重试");
        }
    }

    private static String scopedToken(String nodeId, Session operator) throws GeneralSecurityException {
        byte[] scoped = MessageDigest.getInstance("SHA-256")
                .digest((nodeId + ":" + operator.getToken()).getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(scoped);
    }

    private void forward(HttpExchange request, CenterNodeRegistry.Endpoint endpoint, Session operator,
                         String nodeId, String method, String route, byte[] payload, boolean bootstrap) {
        HttpsURLConnection upstream = null;
        boolean responseStarted = false;
        java.util.concurrent.locks.ReentrantLock mutation = null;
        if (databaseRequests != null && !"GET".equals(method)
                && com.hrtoolkit.console.features.database.CenterDatabaseRequests.supports(method,route)) {
            mutation = databaseMutations.computeIfAbsent(nodeId,key -> new java.util.concurrent.locks.ReentrantLock());
            if (!mutation.tryLock()) {
                sendError(request,409,"DATABASE_REQUEST_BUSY","该节点正在处理数据库操作，请刷新后重试");
                return;
            }
        }
        try {
            Map<String, String> delegation = new LinkedHashMap<>();
            delegation.put(NodeRoutePolicy.DELEGATED_SESSION_HEADER, scopedToken(nodeId, operator));
            if (NodeRoutePolicy.isMaintenance(method, route)) {
                copyCredential(request, delegation, NodeRoutePolicy.WINDOW_HEADER, "[A-Za-z0-9_-]{1,128}");
                copyCredential(request, delegation, NodeRoutePolicy.UNLOCK_HEADER, "[A-Za-z0-9_-]{43}");
                if (NodeRoutePolicy.isScheduledBackupDownload(route)) {
                    String download = request.getRequestHeaders().getFirst(NodeRoutePolicy.BACKUP_DOWNLOAD_HEADER);
                    if (download != null && !download.matches(NodeRoutePolicy.BACKUP_DOWNLOAD_ID)) {
                        sendError(request, 400, "INVALID_DOWNLOAD", "下载标识无效");
                        return;
                    }
                    if (download != null) delegation.put(NodeRoutePolicy.BACKUP_DOWNLOAD_HEADER, download);
                }
            }
            com.hrtoolkit.console.features.database.CenterDatabaseRequests.Operation coordinated = null;
            if (databaseRequests != null && com.hrtoolkit.console.features.database.CenterDatabaseRequests.supports(method,route)) {
                coordinated = databaseRequests.prepare(nodeId,operator.getUsername(),operator.getToken(),method,route,payload);
            }
            upstream = nodeClient.forward(endpoint.address(), endpoint.fingerprint(), method, route,
                    request.getRequestURI().getRawQuery(), payload, operator.getUsername(), delegation);
            int status = upstream.getResponseCode();
            if (status >= 400 && status < 500 && coordinated != null) coordinated.rejected();
            if (status < 200 || status >= 600 || (status >= 300 && status < 400)) throw new IOException("Invalid node response");
            if (status == 204 || "HEAD".equals(method)) {
                responseStarted = true;
                request.sendResponseHeaders(status, -1);
                return;
            }
            try (InputStream input = status >= 400 ? upstream.getErrorStream() : upstream.getInputStream()) {
                if (status == 200 && bootstrap) {
                    JsonNode remote = JSON.readTree(input);
                    Map<String, Object> state = bootstrap(Optional.of(operator));
                    state.put("mode", "node");
                    state.put("initializationState", remote.path("initializationState").asText("UNINITIALIZED"));
                    state.put("nodeName", endpoint.name());
                    state.put("nodeHost", endpoint.address().getHost());
                    responseStarted = true;
                    sendJson(request, 200, state);
                    return;
                }
                if (status == 200 && (NodeRoutePolicy.DATABASE_RELATIONS.equals(route) || NodeRoutePolicy.SQL_DEBUG.equals(route)
                        || NodeRoutePolicy.isUpgrade(method, route))
                        && !administrator.sessions().find(operator.getToken()).isPresent()) {
                    sendError(request, 401, "AUTH_REQUIRED", "请先登录");
                    return;
                }
                if (status == 200 && coordinated != null) {
                    Object reply = coordinated.successful(JSON.readTree(input));
                    responseStarted = true;
                    sendJson(request,200,reply);
                    return;
                }
                forwardHeader(request, upstream, "Content-Type");
                forwardHeader(request, upstream, "Content-Disposition");
                long length = upstream.getContentLengthLong();
                responseStarted = true;
                request.sendResponseHeaders(status, input == null || length == 0 ? -1 : Math.max(length, 0));
                if (input == null || length == 0) return;
                forwardBody(request, input, length);
            }
        } catch (IOException | GeneralSecurityException failure) {
            if (!responseStarted) sendError(request, 502, "NODE_UNAVAILABLE", "无法连接所选服务器，请检查节点状态");
        } finally {
            if (upstream != null) upstream.disconnect();
            if (mutation != null) mutation.unlock();
        }
    }

    static void forwardBody(HttpExchange request, InputStream input, long length) throws IOException {
        forwardBody(request, input, length, count -> {});
    }

    static void forwardBody(HttpExchange request, InputStream input, long length,
                            java.util.function.LongConsumer progress) throws IOException {
        try (OutputStream output = request.getResponseBody()) {
            try {
                byte[] buffer = new byte[64 * 1024];
                long forwarded = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    forwarded += count;
                    progress.accept(forwarded);
                }
                if (length >= 0 && forwarded != length) {
                    throw new IOException("Incomplete node response");
                }
            } catch (IOException interrupted) {
                // Close the exchange first. Java 8 can leave an incomplete fixed-length response open otherwise.
                request.close();
                throw interrupted;
            }
        }
    }

    private static void copyCredential(HttpExchange request, Map<String, String> destination, String name, String pattern) {
        String value = request.getRequestHeaders().getFirst(name);
        if (value != null && value.matches(pattern)) destination.put(name, value);
    }

    private static void forwardHeader(HttpExchange request, HttpsURLConnection upstream, String name) {
        String value = upstream.getHeaderField(name);
        if (value != null) request.getResponseHeaders().set(name, value);
    }

    private void authenticatedRoute(HttpExchange request, String method, String path) throws IOException {
        Optional<Session> current = currentSession(request);
        if (!current.isPresent()) {
            sendError(request, 401, "AUTH_REQUIRED", "请先登录");
            return;
        }
        if (NODES.equals(path) && "GET".equals(method)) {
            sendJson(request, 200, registry.list());
            return;
        }
        if (!"POST".equals(method)) {
            sendError(request, 405, "METHOD_NOT_ALLOWED", "请求方法不受支持");
            return;
        }
        Session session = current.get();
        SessionService sessions = administrator.sessions();
        if (!sessions.isValidCsrf(session, request.getRequestHeaders().getFirst("X-CSRF-Token"))) {
            sendError(request, 403, "INVALID_CSRF", "请求校验失败");
            return;
        }
        if ("/api/auth/logout".equals(path)) {
            sessions.logout(session.getToken());
            request.getResponseHeaders().set("Set-Cookie", cookie("") + "; Max-Age=0");
            request.sendResponseHeaders(204, -1);
            return;
        }
        JsonNode values = body(request);
        if ((NODES + "/issue").equals(path) && installer != null) {
            sendJson(request, 201, installer.issue(text(values, "name"), text(values, "address")));
            return;
        }
        if ("/api/center/account".equals(path)) {
            administrator.change(session, text(values, "currentPassword"), text(values, "currentSecondaryPassword"),
                    values.path("username").asText(null), values.path("password").asText(null), values.path("secondaryPassword").asText(null));
            request.getResponseHeaders().set("Set-Cookie", cookie("") + "; Max-Age=0");
            request.sendResponseHeaders(204, -1);
            return;
        }
        if ((NODES + "/installer").equals(path) && installer != null) {
            String id = text(values, "id");
            if (registry.node(id).isRegistered()) throw new IllegalArgumentException("此节点已绑定主控");
            installer.checkTemplate();
            request.getResponseHeaders().set("Content-Disposition", "attachment; filename=hr-node-" + id + ".zip");
            request.getResponseHeaders().set("Content-Type", "application/zip");
            request.getResponseHeaders().set("Cache-Control", "no-store");
            request.sendResponseHeaders(200, 0);
            installer.download(id, request.getResponseBody());
            return;
        }
        if (NODES.equals(path) && administrator.centrallyManaged()) throw new IllegalArgumentException("请先为系统生成节点安装包");
        NodeView node = NODES.equals(path) ? registry.register(text(values, "name"), text(values, "address"), text(values, "code"))
                : registry.recover(text(values, "id"));
        sendJson(request, node.isRegistered() ? 200 : 202, node);
    }

    private void login(HttpExchange request) throws IOException {
        SessionService sessions = administrator.sessions();
        if (sessions == null) {
            sendError(request, 409, "CENTER_SETUP_REQUIRED", "请先设置主控管理员");
            return;
        }
        JsonNode values = body(request);
        java.net.InetAddress peer = request.getRemoteAddress().getAddress();
        int seconds = throttle.remaining(peer, System.nanoTime());
        if (seconds > 0) {
            request.getResponseHeaders().set("Retry-After", Integer.toString(seconds));
            sendError(request, 429, "LOGIN_COOLDOWN", "连续登录失败，请在 " + seconds + " 秒后重试");
            return;
        }
        if (!loginSlots.tryAcquire()) {
            sendError(request, 429, "LOGIN_BUSY", "登录暂忙，请稍后重试");
            return;
        }
        Optional<Session> session;
        try {
            session = sessions.login(text(values, "username"), text(values, "password"));
            throttle.record(peer, session.isPresent(), System.nanoTime());
        } finally {
            loginSlots.release();
        }
        if (!session.isPresent()) {
            sendError(request, 401, "INVALID_CREDENTIALS", "用户名或密码错误");
            return;
        }
        currentSession(request).ifPresent(previous -> sessions.logout(previous.getToken()));
        if (administrator.centrallyManaged() && nodeClient != null) {
            for (NodeView node : registry.list()) {
                try { loginChecks.execute(() -> checkOnLogin(node.getId(), session.get())); }
                catch (RejectedExecutionException busy) { LOG.warn("登录时节点配置检查队列已满"); break; }
            }
        }
        request.getResponseHeaders().set("Set-Cookie", cookie(session.get().getToken()));
        sendJson(request, 200, bootstrap(session));
    }

    private void setupAdministrator(HttpExchange request) throws IOException {
        if (administrator.sessions() != null) {
            sendError(request, 409, "CENTER_ALREADY_CONFIGURED", "主控管理员已设置，请登录");
            return;
        }
        JsonNode values = body(request);
        switch (administrator.setup(text(values, "code"), text(values, "username"), text(values, "password"), text(values, "secondaryPassword"))) {
            case COMPLETED:
                request.sendResponseHeaders(204, -1);
                break;
            case INVALID_CODE:
                sendError(request, 403, "INVALID_SETUP_CODE", "设置码不正确，请核对主控当前启动时显示的设置码");
                break;
            case ALREADY_CONFIGURED:
                sendError(request, 409, "CENTER_ALREADY_CONFIGURED", "主控管理员已设置，请登录");
                break;
            default:
                throw new IllegalStateException("Unknown administrator setup result");
        }
    }

    private void checkOnLogin(String id, Session session) {
        HttpsURLConnection upstream = null;
        try {
            if (!registry.recover(id).isOnline()) return;
            CenterNodeRegistry.Endpoint node = registry.endpoint(id);
            if (node == null || !administrator.sessions().find(session.getToken()).isPresent()) return;
            byte[] scoped = MessageDigest.getInstance("SHA-256").digest((id + ":" + session.getToken()).getBytes(StandardCharsets.UTF_8));
            upstream = nodeClient.forward(node.address(), node.fingerprint(), "POST", "/api/settings/configuration/check",
                    null, new byte[]{'{','}'}, session.getUsername(), Collections.singletonMap(NodeRoutePolicy.DELEGATED_SESSION_HEADER,
                            Base64.getUrlEncoder().withoutPadding().encodeToString(scoped)));
            if (upstream.getResponseCode() != 200) LOG.warn("节点配置检查尚未完成 {}", id);
        } catch (IOException | GeneralSecurityException failed) { LOG.info("登录时节点暂不可用 {}", id); }
        finally { if (upstream != null) upstream.disconnect(); }
    }

    private Map<String, Object> bootstrap(Optional<Session> session) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", "center");
        result.put("authenticated", session.isPresent());
        result.put("initializationState", administrator.sessions() == null ? "UNINITIALIZED" : "READY");
        session.ifPresent(value -> {
            result.put("username", value.getUsername());
            result.put("csrfToken", value.getCsrfToken());
        });
        return result;
    }

    private Optional<Session> currentSession(HttpExchange request) {
        SessionService sessions = administrator.sessions();
        if (sessions == null) return Optional.empty();
        List<String> cookies = request.getRequestHeaders().getOrDefault("Cookie", Collections.emptyList());
        String prefix = cookieName + "=";
        for (String header : cookies) {
            for (String token : header.split(";")) {
                String value = token.trim();
                if (value.startsWith(prefix)) return sessions.find(value.substring(prefix.length()));
            }
        }
        return Optional.empty();
    }

    private String cookie(String value) {
        return cookieName + "=" + value + "; Path=" + (basePath.isEmpty() ? "/" : basePath)
                + "; HttpOnly; SameSite=Strict" + (https ? "; Secure" : "");
    }

    private static JsonNode body(HttpExchange request) throws IOException {
        JsonNode node = JSON.readTree(readJsonRequest(request, MAX_JSON_BYTES));
        if (node == null || !node.isObject()) throw new IllegalArgumentException("请求必须为 JSON 对象");
        return node;
    }

    private static byte[] readJsonRequest(HttpExchange request, int limit) throws IOException {
        requireContentType(request, "application/json", "请求必须使用 JSON");
        return readBody(request, limit);
    }

    private static void requireContentType(HttpExchange request, String expected, String message) {
        String contentType = request.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase(expected)) {
            throw new IllegalArgumentException(message);
        }
    }

    private static byte[] readBody(HttpExchange request, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream input = request.getRequestBody()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > limit) throw new IllegalArgumentException("请求内容过长");
                output.write(buffer, 0, count);
            }
        }
        return output.toByteArray();
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value == null ? null : value.textValue();
    }

    private static void sendJson(HttpExchange request, int status, Object value) throws IOException {
        send(request, status, "application/json; charset=UTF-8", JSON.writeValueAsBytes(value));
    }

    private static void send(HttpExchange request, int status, String mediaType, byte[] content) throws IOException {
        request.getResponseHeaders().set("Content-Type", mediaType);
        if ("HEAD".equals(request.getRequestMethod())) {
            request.sendResponseHeaders(status, -1);
            return;
        }
        request.sendResponseHeaders(status, content.length);
        request.getResponseBody().write(content);
    }

    private static void sendError(HttpExchange request, int status, String code, String message) {
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put("code", code);
        detail.put("message", message);
        try {
            sendJson(request, status, Collections.singletonMap("error", detail));
        } catch (IOException ignored) {
            // The browser disconnected before the response was sent.
        }
    }

    @Override
    public void close() {
        loginChecks.shutdownNow();
        server.stop(0);
        workers.shutdownNow();
        downloads.shutdownNow();
        browserBackups.close();
        relations.shutdownNow();
        observers.shutdownNow();
        upgradeRequests.shutdownNow();
        if (packageRoutes != null) packageRoutes.close();
    }
}
