package com.hrtoolkit.console.platform.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry.NodeView;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CenterHttpServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CenterHttpServer.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_JSON_BYTES = 4096;
    private static final String NODES = "/api/center/nodes";

    private final HttpServer server;
    private final ExecutorService workers;
    private final String basePath;
    private final String cookieName;
    private final SessionService sessions;
    private final CenterNodeRegistry registry;

    public CenterHttpServer(InetSocketAddress address, String basePath, String identity, SessionService sessions,
                            CenterNodeRegistry registry) throws IOException {
        if (address.getAddress() == null || !address.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("当前主控 HTTP 入口仅支持本机监听");
        }
        this.basePath = basePath;
        this.cookieName = "HR_TOOLKIT_CENTER_" + identity.replace("-", "");
        this.sessions = sessions;
        this.registry = registry;
        server = HttpServer.create(address, 32);
        workers = Executors.newFixedThreadPool(4, runnable -> new Thread(runnable, "hr-toolkit-center-http"));
        server.setExecutor(workers);
        server.createContext("/", this::handle);
    }

    public int start() {
        server.start();
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange request) {
        try {
            request.getResponseHeaders().set("Cache-Control", "no-store");
            request.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            request.getResponseHeaders().set("X-Frame-Options", "DENY");
            route(request);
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
        if (NODES.equals(path) || (NODES + "/recover").equals(path) || "/api/auth/logout".equals(path)) {
            authenticatedRoute(request, method, path);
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
        NodeView node = NODES.equals(path) ? registry.register(text(values, "name"), text(values, "address"), text(values, "code"))
                : registry.recover(text(values, "id"));
        sendJson(request, node.isRegistered() ? 200 : 202, node);
    }

    private void login(HttpExchange request) throws IOException {
        JsonNode values = body(request);
        Optional<Session> session = sessions.login(text(values, "username"), text(values, "password"));
        if (!session.isPresent()) {
            sendError(request, 401, "INVALID_CREDENTIALS", "用户名或密码错误");
            return;
        }
        currentSession(request).ifPresent(previous -> sessions.logout(previous.getToken()));
        request.getResponseHeaders().set("Set-Cookie", cookie(session.get().getToken()));
        sendJson(request, 200, bootstrap(session));
    }

    private Map<String, Object> bootstrap(Optional<Session> session) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", "center");
        result.put("authenticated", session.isPresent());
        result.put("initializationState", "READY");
        session.ifPresent(value -> {
            result.put("username", value.getUsername());
            result.put("csrfToken", value.getCsrfToken());
        });
        return result;
    }

    private Optional<Session> currentSession(HttpExchange request) {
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
                + "; HttpOnly; SameSite=Strict";
    }

    private static JsonNode body(HttpExchange request) throws IOException {
        String contentType = request.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
            throw new IllegalArgumentException("请求必须使用 JSON");
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream input = request.getRequestBody()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_JSON_BYTES) throw new IllegalArgumentException("请求内容过长");
                output.write(buffer, 0, count);
            }
        }
        JsonNode node = JSON.readTree(output.toByteArray());
        if (node == null || !node.isObject()) throw new IllegalArgumentException("请求必须为 JSON 对象");
        return node;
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
        server.stop(0);
        workers.shutdownNow();
    }
}
