package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.transport.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

public final class CenterPackageNodeClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ROOT = "/api/packages";
    private final CenterNodeRegistry registry;
    private final NodeEnrollmentClient transport;
    public CenterPackageNodeClient(CenterNodeRegistry registry, NodeEnrollmentClient transport) {
        this.registry = registry;
        this.transport = transport;
    }

    static long confirmedOffset(JsonNode receipt, String upload, long expected) throws IOException {
        JsonNode bytes = receipt.path("uploadedBytes");
        if (!upload.equals(receipt.path("id").asText()) || !bytes.isIntegralNumber()
                || !bytes.canConvertToLong() || bytes.longValue() != expected)
            throw new IOException("节点分块回执与当前上传位置不一致，请核对当前台");
        return expected;
    }

    JsonNode history(String node, Session session) throws IOException {
        return call(node, session, Collections.emptyMap(), "GET", ROOT + "/history", null, null);
    }

    JsonNode activeView(String node, Session session, Map<String, String> grant) throws IOException {
        return call(node, session, grant, "GET", ROOT, null, null);
    }

    Map<String, String> grant(String node, Session session, String window) throws IOException {
        ObjectNode approved = JSON.createObjectNode().put("windowId", window).put("centerApproved", true);
        JsonNode result = call(node, session, Collections.emptyMap(), "POST", "/api/security/unlock", null,
                JSON.writeValueAsBytes(approved));
        String token = result.path("unlockToken").asText();
        if (!token.matches("[A-Za-z0-9_-]{43}")) throw new IOException("节点未返回有效授权");
        Map<String, String> headers = new HashMap<>();
        headers.put(NodeRoutePolicy.WINDOW_HEADER, window);
        headers.put(NodeRoutePolicy.UNLOCK_HEADER, token);
        return headers;
    }

    JsonNode dispatch(PackageBatchService.Dispatch work, Path artifact, Session session, Map<String, String> grant,
            Runnable beforeAdmission, java.util.function.LongConsumer transferred) throws IOException {
        String node = work.target.nodeId, command = work.attempt.command, kind = work.batch.kind;
        grant = new HashMap<>(grant);
        grant.put(NodeRoutePolicy.PACKAGE_BATCH_HEADER, work.batch.id);
        ObjectNode body = JSON.createObjectNode().put("kind", kind).put("requestId", work.attempt.id);
        if ("RETRY".equals(command) || "RESTART".equals(command) || "ROLLBACK".equals(command)) {
            beforeAdmission.run();
            return call(node, session, grant, "POST", ROOT + "/records/" + work.origin + "/recover", null,
                    JSON.writeValueAsBytes(body.put("action", command)));
        }
        String upload = UUID.randomUUID().toString(), path = ROOT + "/upload/" + upload + "/", query = "kind=" + kind;
        boolean opened = false, confirmed = false;
        try {
            JsonNode view = call(node, session, grant, "GET", ROOT, null, null);
            if (!view.path("packages").path(kind).path("available").asBoolean()) throw new IOException("节点的程序包模块当前不可用");
            ObjectNode init = JSON.createObjectNode().put("uploadId", upload).put("kind", kind).put("name",
                    work.batch.name).put("size", work.batch.size);
            call(node, session, grant, "POST", ROOT + "/upload/init", null, JSON.writeValueAsBytes(init));
            opened = true;
            transferred.accept(0);
            MessageDigest digest = PackageBatchService.sha256();
            long offset = 0;
            try (InputStream in = Files.newInputStream(artifact, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[NodeRoutePolicy.UPGRADE_CHUNK_BYTES];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (n == 0) continue;
                    if (offset + n> work.batch.size) throw new IOException("留档程序包长度已改变");
                    JsonNode receipt = call(node, session, grant, "POST", path + "chunk", query + "&offset=" + offset,
                            n == buffer.length ? buffer : Arrays.copyOf(buffer, n));
                    offset = confirmedOffset(receipt, upload, offset + n);
                    transferred.accept(offset);
                    digest.update(buffer, 0, n);
                }
            }
            if (offset != work.batch.size || !work.batch.sha256.equals(PackageBatchService.hex(digest.digest()))) throw new IOException("留档程序包校验失败");
            JsonNode empty = JSON.createObjectNode();
            call(node, session, grant, "POST", path + "complete", query, JSON.writeValueAsBytes(empty));
            JsonNode ready = call(node, session, grant, "POST", path + "acknowledge", query, JSON.writeValueAsBytes(empty));
            if (!work.batch.sha256.equals(ready.path("packages").path(kind).path("uploadedRevision").asText())) throw new IOException("节点程序包摘要不一致");
            beforeAdmission.run();
            confirmed = true;
            body.put("uploadRevision", work.batch.sha256).put("clearRedis", "WAR".equals(kind));
            return call(node, session, grant, "POST", ROOT + "/" + kind + "/start", null, JSON.writeValueAsBytes(body));
        } finally {
            if (opened && !confirmed) try {
                call(node, session, grant, "POST", path + "cancel", query, JSON.writeValueAsBytes(JSON.createObjectNode()));
            } catch (IOException ignored) {
                /* The node also reaps an abandoned transfer.*/
            }
        }
    }

    static final class Rejected extends IOException {
        Rejected(String message) {
            super(message);
        }
    }

    private JsonNode call(String node, Session session, Map<String, String> grant, String method, String path, String query,
            byte[] body) throws IOException {
        CenterNodeRegistry.Endpoint endpoint = registry.endpoint(node);
        if (endpoint == null) throw new IOException("节点尚未登记");
        Map<String, String> headers = new HashMap<>(grant);
        headers.put(NodeRoutePolicy.DELEGATED_SESSION_HEADER,
                Base64.getUrlEncoder().withoutPadding().encodeToString(PackageBatchService.sha256().digest((node + ":" + session.getToken()).getBytes(StandardCharsets.UTF_8))));
        HttpsURLConnection reply = null;
        try {
            reply = transport.forward(endpoint.address(), endpoint.fingerprint(), method, path, query, body, session.getUsername(),
                    headers);
            int code = reply.getResponseCode();
            if (code != 200) {
                String reason = null;
                try (InputStream in = reply.getErrorStream()) {
                    if (in != null) {
                        JsonNode error = JSON.readTree(in);
                        if (error != null) reason = error.path("error").path("message").asText(null);
                    }
                }
                String message = reason == null ? "节点操作暂不可用（HTTP " + code + "）" : reason;
                if (code >= 400 && code<500) throw new Rejected(message);
                throw new IOException(message);
            }
            try (InputStream in = reply.getInputStream()) {
                JsonNode result = JSON.readTree(in);
                if (result == null) throw new IOException("节点响应为空");
                return result;
            }
        } catch (GeneralSecurityException failure) {
            throw new IOException("节点安全连接失败", failure);
        } finally {
            if (reply != null) reply.disconnect();
        }
    }

}
