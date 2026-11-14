package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountView;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import io.netty.handler.codec.http.*;
import io.netty.buffer.Unpooled;
import java.net.URI;
import java.util.*;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.*;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;

/**
 * Browser control-plane routes only; no local business services or machine listener.
 * All paths are relative to the configured browser base path. GET bootstrap returns
 * authenticated/runtimeRole/initializationState plus username/csrfToken/account when signed in.
 * POST auth/login accepts username/password; auth/logout accepts an empty object.
 * POST account/change-password accepts currentPassword/newPassword; account/setup-secondary
 * accepts loginPassword/secondaryPassword. Every authenticated POST requires X-CSRF-Token.
 * GET admin/accounts and admin/nodes return arrays. POST admin/accounts accepts
 * username/displayName/initialPassword/nodeIds/features and returns a public account with status 201.
 * POST admin/accounts/{id}/grants accepts nodeIds/features; reset-login-password accepts
 * initialPassword; reset-secondary-password/disable/enable/delete accept an empty object.
 * Successful mutations other than creation return 204. Domain errors never expose exceptions.
 * displayName is persisted when supplied; omission remains compatible with old clients
 * and defaults to the normalized username through the account domain.
 * POST security/unlock accepts windowId/password and returns unlocked/unlockToken.
 * GET security/unlock?windowId=... verifies X-Unlock-Token for this account/session/window.
 * POST security/lock accepts windowId and returns 204. Unlock is personal proof only,
 * not authorization for any particular business action, and is never returned by bootstrap.
 */
public final class CenterRoutes {
    public interface BrowserExtension {
        /** Returns "GET", "POST", or "GET, POST" for an exact path, or null if unhandled. */
        String allowedMethod(String path);

        default boolean handlesAsync(String path) { return false; }

        default CompletableFuture<FullHttpResponse> handleAsync(String path, FullHttpRequest request,
                CenterSessionService.Session session, JsonNode body, PersonalUnlockService unlocks,
                java.util.concurrent.Executor completion) {
            throw new UnsupportedOperationException();
        }

        default boolean streamsRequest(String path) { return false; }

        default StreamUpload openUpload(String path, HttpRequest request, CenterSessionService.Session session,
                                        PersonalUnlockService unlocks, java.util.function.BooleanSupplier connected)
                throws IOException {
            throw new UnsupportedOperationException();
        }

        /** Handles an authenticated request. Body is null on GET and a validated JSON object on POST. */
        FullHttpResponse handle(String path, FullHttpRequest request, CenterSessionService.Session session,
                                JsonNode body, PersonalUnlockService unlocks);
    }

    interface StreamUpload extends AutoCloseable {
        void write(byte[] bytes) throws IOException;
        FullHttpResponse finish() throws IOException;
        @Override void close() throws IOException;
    }

    boolean streamsRequest(HttpRequest request) {
        if (browserExtension == null || !HttpMethod.POST.equals(request.method())) return false;
        try {
            String path = safePath(request.uri());
            return path.startsWith(basePath + "/") && browserExtension.streamsRequest(path.substring(basePath.length()));
        } catch (ApiFailure invalid) {
            return false;
        }
    }

    StreamUpload openUpload(HttpRequest request, java.util.function.BooleanSupplier connected) throws IOException {
        if (!request.decoderResult().isSuccess() || request.uri().contains("?")) {
            throw failure(400, "INVALID_REQUEST", "上传请求格式无效");
        }
        checkOrigin(request);
        CenterSessionService.Session session = session(request);
        requireSession(session);
        if (request.headers().getAll("X-CSRF-Token").size() != 1
                || !sessions.verifyCsrf(session, request.headers().get("X-CSRF-Token"))) {
            throw failure(403, "CSRF_REJECTED", "安全校验失败，请刷新页面后重试");
        }
        return browserExtension.openUpload(safePath(request.uri()).substring(basePath.length()), request, session,
                personalUnlocks, connected);
    }

    public static final String SESSION_COOKIE = "HR_TOOLKIT_CENTER_SESSION";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final AccountService accounts;
    private final CenterSessionService sessions;
    private final CenterStaticAssets assets;
    private final CenterAccountRoutes admin;
    private final PersonalUnlockService personalUnlocks;
    private final CenterUnlockRoutes unlockRoutes;
    private final String basePath;
    private final CenterNodeRoutes nodeRoutes;
    private final CenterHostProbes hostProbes;
    private final boolean operationalNodes;
    private final RuntimeEdition edition;
    private final BrowserExtension browserExtension;
    private final Semaphore pendingProbeResponses = new Semaphore(256);
    public CenterRoutes(AccountService accounts, CenterSessionService sessions,
                        CenterStaticAssets assets, CenterNodeDirectory nodes) {
        this(accounts, sessions, assets, nodes, "");
    }

    public CenterRoutes(AccountService accounts, CenterSessionService sessions,
                        CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath) {
        this(accounts, sessions, assets, nodes, basePath, RuntimeEdition.REGULAR);
    }

    public CenterRoutes(AccountService accounts, CenterSessionService sessions,
                        CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath, RuntimeEdition edition) {
        this(accounts, sessions, assets, nodes, basePath, null, null, null, edition);
    }

    public CenterRoutes(AccountService accounts, CenterSessionService sessions,
                        CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath,
                        CenterNodeManagement management, NodeRegistrationService registration, CenterHostProbes hostProbes) {
        this(accounts, sessions, assets, nodes, basePath, management, registration, hostProbes, RuntimeEdition.REGULAR);
    }

    public CenterRoutes(AccountService accounts, CenterSessionService sessions,
                        CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath,
                        CenterNodeManagement management, NodeRegistrationService registration, CenterHostProbes hostProbes,
                        RuntimeEdition edition) {
        this(accounts, sessions, assets, nodes, basePath, management, registration, hostProbes, edition, null);
    }

    public CenterRoutes(AccountService accounts, CenterSessionService sessions,
                        CenterStaticAssets assets, CenterNodeDirectory nodes, String basePath,
                        CenterNodeManagement management, NodeRegistrationService registration, CenterHostProbes hostProbes,
                        RuntimeEdition edition, BrowserExtension browserExtension) {
        this.edition = Objects.requireNonNull(edition, "edition");
        this.browserExtension = edition == RuntimeEdition.MAINTENANCE ? browserExtension : null;
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.assets = Objects.requireNonNull(assets, "assets");
        Objects.requireNonNull(nodes, "nodes");
        this.personalUnlocks = new PersonalUnlockService(accounts, sessions, Duration.ofMinutes(30), 2000, 10000, Instant::now);
        this.unlockRoutes = new CenterUnlockRoutes(accounts, personalUnlocks, nodes, edition);
        this.admin = new CenterAccountRoutes(accounts, sessions, nodes, personalUnlocks, edition);
        this.basePath = normalizeBasePath(basePath);
        this.nodeRoutes = new CenterNodeRoutes(accounts, management, registration);
        this.hostProbes = hostProbes;
        this.operationalNodes = management != null && registration != null;
    }

    /** Remote reads are asynchronous. Input validation completes while the request is still retained. */
    CompletableFuture<FullHttpResponse> handleAsync(FullHttpRequest request, java.util.concurrent.Executor completion) {
        String path;
        try { path = safePath(request.uri()); }
        catch (ApiFailure invalid) { return CompletableFuture.completedFuture(probeFailure(invalid)); }
        if (!basePath.isEmpty()) {
            if (!path.startsWith(basePath + "/")) return CompletableFuture.completedFuture(handle(request));
            path = path.substring(basePath.length());
        }
        if (browserExtension != null && browserExtension.handlesAsync(path)) {
            try {
                checkOrigin(request);
                if (!HttpMethod.POST.equals(request.method())) return CompletableFuture.completedFuture(methodNotAllowed("POST"));
                CenterSessionService.Session session = session(request);
                requireSession(session);
                if (!sessions.verifyCsrf(session, request.headers().get("X-CSRF-Token")))
                    throw failure(403, "CSRF_REJECTED", "安全校验失败，请刷新页面后重试");
                return browserExtension.handleAsync(path, request, session, body(request), personalUnlocks, completion)
                        .thenApply(response -> {
                            if (sessions.find(session.getToken()).filter(current -> current == session).isPresent()) return response;
                            response.release();
                            return expiredSession(session);
                        });
            } catch (Exception failure) {
                return CompletableFuture.completedFuture(probeFailure(failure));
            }
        }
        if (!CenterReadTarget.matches(path))
            return CompletableFuture.completedFuture(handle(request));
        try {
            checkOrigin(request);
            if (!HttpMethod.GET.equals(request.method())) return CompletableFuture.completedFuture(methodNotAllowed("GET"));
            if (request.content().isReadable())
                throw failure(400, "INVALID_PROBE_INPUT", "服务器信息读取不接受目标覆盖参数");
            CenterReadTarget target = CenterReadTarget.parse(path, request.uri());
            if (!edition.allows(target.operation.feature())) throw new SecurityException("Read unavailable in this edition");
            CenterSessionService.Session session = session(request);
            requireSession(session);
            if (hostProbes == null) throw failure(503, "NODE_SERVICE_UNAVAILABLE", "节点采集服务暂不可用");
            return probeResponse(session, target, completion);
        } catch (Exception failure) { return CompletableFuture.completedFuture(probeFailure(failure)); }
    }

    private CompletableFuture<FullHttpResponse> probeResponse(CenterSessionService.Session session, CenterReadTarget target,
                                                              java.util.concurrent.Executor completion) {
        if (!pendingProbeResponses.tryAcquire())
            throw failure(503, "NODE_PROBE_BUSY", "节点采集请求较多，请稍后重试");
        try {
            return hostProbes.request(session.getAuthorization(), target.nodeId, target.operation, target.arguments).handleAsync((result, failure) -> {
                try {
                    // Revalidate cookie/idle/logout as well as domain policy at actual delivery time.
                    if (!sessions.find(session.getToken()).filter(current -> current == session).isPresent())
                        return expiredSession(session);
                    hostProbes.requireCurrent(session.getAuthorization(), target.nodeId, target.operation);
                    if (failure != null) return probeFailure(failure);
                    return json(200, result);
                } catch (RuntimeException denied) { return probeFailure(denied); }
            }, completion).whenComplete((response, failure) -> pendingProbeResponses.release());
        } catch (RuntimeException failure) { pendingProbeResponses.release(); throw failure; }
    }

    private static FullHttpResponse probeFailure(Throwable failure) {
        while (failure instanceof CompletionException || failure instanceof ExecutionException) failure = failure.getCause();
        if (failure instanceof ApiFailure) {
            ApiFailure denied = (ApiFailure) failure; return error(denied.status, denied.code, denied.getMessage());
        }
        if (failure instanceof SecurityException) return error(403, "ACCESS_DENIED", "服务器读取未获授权");
        if (failure instanceof NodeMetricsProjection.TooLarge) return error(503, "NODE_METRICS_VIEW_TOO_LARGE", "节点资源数据量过大，当前无法读取，请联系管理员检查采集范围");
        if (failure instanceof NodeReadProjection.CatalogCursorExpired) return error(409, "NODE_LOG_CATALOG_CURSOR_EXPIRED", "日志来源分页已失效，请刷新来源");
        if (failure instanceof NodeReadProjection.HistoryChanged) return error(409, "NODE_LOG_HISTORY_CHANGED", "日志已变化，请重新读取");
        if (failure instanceof NodeReadProjection.LogSourceChanged) return error(409, "NODE_LOG_SOURCE_CHANGED", "日志文件已轮转");
        if (failure instanceof NodeReadProjection.LogSourcePending) return error(409, "NODE_LOG_SOURCE_PENDING", "轮转后的日志文件尚未就绪");
        if (failure instanceof TimeoutException) return error(504, "NODE_PROBE_TIMEOUT", "节点采集超时，请检查节点连接后重试");
        return error(503, "NODE_PROBE_UNAVAILABLE", "服务器未连接或采集不可用，请稍后重试");
    }

    FullHttpResponse handle(FullHttpRequest request) {
        try {
            String path = safePath(request.uri());
            if (!basePath.isEmpty()) {
                if (path.equals(basePath)) {
                    FullHttpResponse redirect = empty(308);
                    redirect.headers().set(HttpHeaderNames.LOCATION, basePath + "/");
                    return redirect;
                }
                if (!path.startsWith(basePath + "/")) return error(404, "NOT_FOUND", "接口不存在");
                path = path.substring(basePath.length());
            }
            if (!path.equals("/api") && !path.startsWith("/api/")) {
                if (!HttpMethod.GET.equals(request.method()) && !HttpMethod.HEAD.equals(request.method()))
                    return methodNotAllowed("GET, HEAD");
                return assets.serve(path, HttpMethod.HEAD.equals(request.method()), basePath);
            }
            checkOrigin(request);
            String method = request.method().name();
            String allowed = allowedMethod(path);
            boolean extensionRoute = allowed == null && browserExtension != null && !CenterReadTarget.matches(path);
            if (extensionRoute) {
                allowed = browserExtension.allowedMethod(path);
                if (!"GET".equals(allowed) && !"POST".equals(allowed) && !"GET, POST".equals(allowed))
                    return error(404, "NOT_FOUND", "接口不存在");
            }
            if (allowed == null) return error(404, "NOT_FOUND", "接口不存在");
            if (!Arrays.asList(allowed.split(", ")).contains(method)) return methodNotAllowed(allowed);
            CenterSessionService.Session session = session(request);
            if (method.equals("GET")) {
                if (extensionRoute) {
                    requireSession(session);
                    if (path.startsWith("/api/admin/")) requireManager(session);
                    FullHttpResponse response = browserExtension.handle(path, request, session, null, personalUnlocks);
                    if (sessions.find(session.getToken()).filter(current -> current == session).isPresent()) return response;
                    response.release();
                    return expiredSession(session);
                }
                if (path.equals("/api/bootstrap")) return json(200, bootstrap(session));
                if (path.equals("/api/security/unlock")) {
                    requireSession(session);
                    return unlockRoutes.status(request, session);
                }
                if (path.equals("/api/nodes")) {
                    requireSession(session); return nodeRoutes.inventory(session, false);
                }
                requireManager(session);
                if (path.equals("/api/admin/nodes") && operationalNodes) return nodeRoutes.inventory(session, true);
                return admin.read(path, session.getAccountId());
            }
            if (session != null && !sessions.verifyCsrf(session, request.headers().get("X-CSRF-Token")))
                throw failure(403, "CSRF_REJECTED", "安全校验失败，请刷新页面后重试");
            if (!path.equals("/api/auth/login")) requireSession(session);
            if (path.startsWith("/api/admin/")) requireManager(session);
            JsonNode body = body(request);
            if (extensionRoute) return browserExtension.handle(path, request, session, body, personalUnlocks);
            if (path.equals("/api/auth/login")) {
                fields(body, "username", "password");
                CenterSessionService.Session created;
                try { created = sessions.login(text(body, "username", "用户名"), text(body, "password", "登录密码")); }
                catch (SecurityException denied) { return error(401, "INVALID_CREDENTIALS", "用户名、密码不正确或账号不可用"); }
                if (session != null) {
                    sessions.logout(session.getToken());
                    personalUnlocks.revokeSession(session.getToken());
                }
                FullHttpResponse response = json(200, bootstrap(created));
                response.headers().set(HttpHeaderNames.SET_COOKIE, cookie(created.getToken(), false));
                return response;
            }
            if (path.equals("/api/auth/logout")) {
                fields(body);
                sessions.logout(session.getToken());
                personalUnlocks.revokeSession(session.getToken());
                FullHttpResponse response = empty(204);
                response.headers().set(HttpHeaderNames.SET_COOKIE, cookie("", true));
                return response;
            }
            if (path.equals("/api/account/change-password")) {
                fields(body, "currentPassword", "newPassword");
                String current = text(body, "currentPassword", "当前登录密码");
                String next = loginPassword(body, "newPassword");
                long committedRevision = accounts.changeLoginPasswordAndGetRevision(session.getAccountId(), current, next);
                personalUnlocks.revokeAccount(session.getAccountId());
                if (!sessions.refreshLoginRevision(session, committedRevision)) return expiredSession(session);
                try {
                    sessions.revokeAccountExcept(session.getAccountId(), session);
                } catch (SecurityException revoked) {
                    return expiredSession(session);
                }
                return empty(204);
            }
            if (path.equals("/api/account/setup-secondary")) {
                fields(body, "loginPassword", "secondaryPassword");
                accounts.setSecondaryPassword(session.getAccountId(), text(body, "loginPassword", "登录密码"),
                        text(body, "secondaryPassword", "二级密码"));
                personalUnlocks.revokeAccount(session.getAccountId());
                return empty(204);
            }
            if (path.equals("/api/security/unlock")) return unlockRoutes.issue(session, body);
            if (path.equals("/api/security/lock")) return unlockRoutes.lock(session, body);
            if (nodeRoutes.isMutation(path)) return nodeRoutes.mutate(path, session, body);
            return admin.mutate(path, session.getAccountId(), body);
        } catch (ApiFailure denied) {
            return error(denied.status, denied.code, denied.getMessage());
        } catch (SecurityException denied) {
            return error(403, "ACCESS_DENIED", "操作未获授权或当前密码校验失败");
        } catch (IllegalArgumentException invalid) {
            return error(400, "INVALID_ACCOUNT_INPUT", "账号或授权参数无效，请检查用户名是否已被使用、账号是否存在及功能依赖");
        } catch (IllegalStateException conflict) {
            return error(409, "ACCOUNT_STATE_CONFLICT", "当前账号状态不允许此操作，请确认已修改初始登录密码、设置二级密码且没有待结束任务");
        }
    }

    private String allowedMethod(String path) {
        if (path.equals("/api/security/unlock")) return edition == RuntimeEdition.MAINTENANCE ? "GET, POST" : null;
        if (path.equals("/api/security/lock")) return edition == RuntimeEdition.MAINTENANCE ? "POST" : null;
        if (path.equals("/api/admin/accounts")) return "GET, POST";
        if (path.equals("/api/bootstrap") || path.equals("/api/admin/nodes") || path.equals("/api/nodes"))
            return "GET";
        if (path.equals("/api/auth/login") || path.equals("/api/auth/logout")
                || path.equals("/api/account/change-password") || path.equals("/api/account/setup-secondary")
                || admin.isMutation(path) || nodeRoutes.isMutation(path)) return "POST";
        return null;
    }

    private CenterSessionService.Session session(HttpRequest request) {
        String found = null;
        for (String header : request.headers().getAll(HttpHeaderNames.COOKIE)) {
            // decodeAll retains duplicate names so ambiguous cookies cannot choose an identity.
            for (Cookie cookie : ServerCookieDecoder.STRICT.decodeAll(header)) {
                if (SESSION_COOKIE.equals(cookie.name())) {
                    if (found != null) throw failure(400, "INVALID_COOKIE", "登录凭据重复，请清除本站 Cookie 后重试");
                    found = cookie.value();
                }
            }
        }
        return found == null ? null : sessions.find(found).orElse(null);
    }

    private Map<String,Object> bootstrap(CenterSessionService.Session session) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("authenticated", session != null);
        result.put("runtimeRole", "CENTER");
        result.put("runtimeEdition", edition.name());
        result.put("availableFeatures", edition.features());
        result.put("initializationState", "READY");
        if (session != null) {
            AccountView view = accounts.get(session.getAccountId());
            result.put("username", view.getUsername());
            result.put("csrfToken", session.getCsrfToken());
            result.put("role", view.getRole().name());
            result.put("loginResetRequired", view.isLoginResetRequired());
            result.put("secondaryResetRequired", view.isSecondaryResetRequired());
            Map<String,Object> account = CenterAccountRoutes.publicAccount(view);
            account.put("features", edition.visibleFeatures(session.getAuthorization().getFeatures()));
            result.put("account", account);
        }
        return result;
    }

    private String cookie(String token, boolean expire) {
        return SESSION_COOKIE + "=" + token + "; Path=" + basePath + "/; HttpOnly; SameSite=Lax" + (expire ? "; Max-Age=0" : "");
    }

    private FullHttpResponse expiredSession(CenterSessionService.Session session) {
        sessions.logout(session.getToken());
        personalUnlocks.revokeSession(session.getToken());
        FullHttpResponse response = error(401, "SESSION_EXPIRED", "登录已失效，请重新登录");
        response.headers().set(HttpHeaderNames.SET_COOKIE, cookie("", true));
        return response;
    }

    private static String normalizeBasePath(String value) {
        Objects.requireNonNull(value, "basePath");
        if (value.equals("/") || value.isEmpty()) return "";
        String path = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        if (!path.matches("/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*")) throw new IllegalArgumentException("Invalid browser base path");
        return path;
    }

    private static void requireSession(CenterSessionService.Session session) {
        if (session == null) throw failure(401, "SESSION_EXPIRED", "登录已失效，请重新登录");
    }

    private void requireManager(CenterSessionService.Session session) {
        requireSession(session);
        if (!accounts.canManage(session.getAuthorization()))
            throw failure(403, "MANAGEMENT_DENIED", "仅完成首次密码设置的管理员可以管理账号和节点");
    }

    static String safePath(String target) {
        try {
            URI uri = new URI(target);
            String path = uri.getPath();
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getFragment() != null
                    || path == null || !path.startsWith("/") || path.contains("//")) throw new IllegalArgumentException();
            for (int i = 0; i < path.length(); i++) {
                char c = path.charAt(i);
                if (c == '\\' || c == '%' || c == ';' || c == '\ufffd' || Character.isISOControl(c))
                    throw new IllegalArgumentException();
            }
            for (String segment : path.split("/")) if (segment.startsWith(".")) throw new IllegalArgumentException();
            return path;
        } catch (Exception invalid) { throw failure(400, "INVALID_PATH", "请求路径无效"); }
    }

    private static void checkOrigin(HttpRequest request) {
        if (request.headers().getAll(HttpHeaderNames.HOST).size() != 1)
            throw failure(400, "INVALID_HOST", "请求主机无效");
        URI expected = origin("http://" + request.headers().get(HttpHeaderNames.HOST), 400);
        List<String> origins = request.headers().getAll(HttpHeaderNames.ORIGIN);
        if (origins.size() > 1) throw failure(403, "ORIGIN_REJECTED", "请求来源校验失败");
        if (!origins.isEmpty()) {
            URI actual = origin(origins.get(0), 403);
            if (!actual.getScheme().equalsIgnoreCase(expected.getScheme())
                    || !actual.getHost().equalsIgnoreCase(expected.getHost()) || port(actual) != port(expected))
                throw failure(403, "ORIGIN_REJECTED", "请求来源与本站不一致");
        }
        if ("cross-site".equalsIgnoreCase(request.headers().get("Sec-Fetch-Site")))
            throw failure(403, "ORIGIN_REJECTED", "不接受跨站请求");
    }

    private static URI origin(String value, int status) {
        try {
            URI uri = new URI(value);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getPort() > 65535
                    || value.contains(",")) throw new IllegalArgumentException();
            return uri;
        } catch (Exception invalid) { throw failure(status, "ORIGIN_REJECTED", "请求来源或主机格式无效"); }
    }
    private static int port(URI uri) { return uri.getPort() < 0 ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort(); }

    private static JsonNode body(FullHttpRequest request) {
        String type = request.headers().get(HttpHeaderNames.CONTENT_TYPE);
        if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json"))
            throw failure(415, "JSON_REQUIRED", "请使用 application/json 提交请求");
        if (request.content().readableBytes() > CenterHttpServer.MAX_JSON_BYTES)
            throw failure(413, "BODY_TOO_LARGE", "请求内容不能超过 1 MiB");
        byte[] bytes = new byte[request.content().readableBytes()];
        request.content().getBytes(request.content().readerIndex(), bytes);
        try {
            JsonNode result = JSON.readTree(bytes);
            if (result == null || !result.isObject()) throw new IOException();
            return result;
        } catch (IOException malformed) { throw failure(400, "INVALID_JSON", "JSON 格式无效，必须提交单个对象且字段不能重复"); }
    }

    static void fields(JsonNode body, String... names) {
        Set<String> allowed = new HashSet<>(Arrays.asList(names));
        body.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name)) throw failure(400, "UNKNOWN_FIELD", "请求包含不支持的字段");
        });
    }
    static String text(JsonNode body, String name, String label) {
        JsonNode value = body.get(name);
        if (value == null || !value.isTextual() || value.textValue().isEmpty())
            throw failure(400, "REQUIRED_FIELD", label + "不能为空且必须为文本");
        return value.textValue();
    }
    static String loginPassword(JsonNode body, String name) {
        String value = text(body, name, "登录密码");
        if (value.length() < 8) throw failure(400, "PASSWORD_TOO_SHORT", "登录密码至少需要 8 个字符");
        return value;
    }
    static FullHttpResponse json(int status, Object value) {
        try { return response(status, JSON.writeValueAsBytes(value)); }
        catch (IOException impossible) { throw new IllegalStateException("Cannot serialize public response", impossible); }
    }
    static FullHttpResponse empty(int status) { return response(status, new byte[0]); }
    private static FullHttpResponse response(int status, byte[] bytes) {
        return new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status), Unpooled.wrappedBuffer(bytes));
    }
    private static FullHttpResponse methodNotAllowed(String allowed) {
        FullHttpResponse result = error(405, "METHOD_NOT_ALLOWED", "请求方法不支持");
        result.headers().set(HttpHeaderNames.ALLOW, allowed);
        return result;
    }

    static FullHttpResponse error(int status, String code, String message) {
        Map<String,Object> detail = new LinkedHashMap<>();
        detail.put("code", code); detail.put("message", message);
        return json(status, Collections.singletonMap("error", detail));
    }

    static ApiFailure failure(int status, String code, String message) { return new ApiFailure(status, code, message); }
    static final class ApiFailure extends RuntimeException {
        final int status; final String code;
        ApiFailure(int status, String code, String message) { super(message); this.status=status; this.code=code; }
    }
}
