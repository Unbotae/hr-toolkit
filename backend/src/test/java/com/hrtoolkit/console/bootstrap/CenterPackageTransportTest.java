package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.hrtoolkit.console.features.packages.*;
import com.hrtoolkit.console.features.records.*;
import com.hrtoolkit.console.platform.auth.*;
import com.hrtoolkit.console.platform.config.*;
import com.hrtoolkit.console.platform.transport.*;
import com.sun.net.httpserver.*;
import io.netty.handler.codec.http.QueryStringDecoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

class CenterPackageTransportTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path root;
    @Test
    void singleUploadDeploysTwoLocalTargetsInManualOrderWithNodeBoundGrants() throws Exception {
        Path centerHome = Files.createDirectories(root.resolve("center"));
        PeerIdentity center = PeerIdentity.loadOrCreate(centerHome.resolve("identity"));
        NodeEnrollmentClient wire = new NodeEnrollmentClient(center);
        CenterNodeRegistry registry = new CenterNodeRegistry(centerHome.resolve("nodes.json"), wire);
        CenterAdministrator accounts = CenterAdministrator.openVault(centerHome.resolve("settings.vault"), new ToolkitConfig());
        String login = "fixture-login-only", secondary = "fixture-action-only";
        accounts.setup(accounts.setupCode(), "operator", login, secondary);
        Session session = accounts.sessions().login("operator", login).get();
        String window = "test-window", batch = UUID.randomUUID().toString();
        try (Fixture a = new Fixture(root.resolve("a"), center, registry, session); Fixture b = new Fixture(root.resolve("b"), center,
                registry, session); CenterPackageRoutes routes = new CenterPackageRoutes(centerHome, registry, wire, accounts)) {
            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(archive)) {
                zip.putNextEntry(new ZipEntry("webapp/current.txt"));
                zip.write("new".getBytes("UTF-8"));
                zip.closeEntry();
            }
            ObjectNode begin = JSON.createObjectNode().put("id", batch).put("name", "ui.zip").put("kind", "FRONTEND").put("size",
                    archive.size());
            begin.putArray("nodes").add(b.id).add(a.id);
            routes.serve("POST", "batches", session, begin, null);
            routes.serve("PUT", "batches/" + batch + "/file", session, null, new ByteArrayInputStream(archive.toByteArray()));
            ObjectNode action = JSON.createObjectNode().put("windowId", window).put("command", "START").put("nodeId",
                    b.id).put("requestId", UUID.randomUUID().toString());
            String target = "batches/" + batch + "/action";
            assertThrows(IllegalArgumentException.class, () -> routes.serve("POST", target, session, action, null));
            assertEquals(0, a.grants + b.grants);
            action.put("password", secondary);
            routes.serve("POST", target, session, action, null);
            await(routes, batch, session, "CONFIRM");
            assertEquals("old", a.current());
            assertEquals("new", b.current());
            assertEquals(0, a.grants);
            assertEquals(1, b.grants);
            action.remove("password");
            action.put("command", "NEXT").put("nodeId", a.id).put("requestId", UUID.randomUUID().toString()).put("windowId",
                    "other-window");
            assertThrows(IllegalArgumentException.class, () -> routes.serve("POST", target, session, action, null));
            action.put("windowId", window);
            routes.serve("POST", target, session, action, null);
            await(routes, batch, session, "DONE");
            assertEquals("new", a.current());
            assertEquals(1, a.grants);
            routes.serve("POST",target,session,action.put("command","CLEAN"),null);
            assertFalse(Files.exists(new PackageBatchService(centerHome).artifact(batch)));
            assertEquals("new", a.current());
            assertEquals("new", b.current());
            JsonNode history = null;
            for (int i = 0; i<50; i++) {
                history = (JsonNode) routes.serve("GET", "history", session, null, null);
                if (history.path("records").size() == 2) break;
                Thread.sleep(100);
            }
            assertEquals(2, history.path("records").size());
            assertEquals(batch, PackageHistory.read(a.work, a.config).path("records").get(0).path("batchId").asText());
            for (JsonNode row : history.path("records")) {
                assertEquals(batch, row.path("batchId").asText());
                assertTrue(row.path("current").asBoolean());
                assertEquals("ui.zip", row.path("packageName").asText());
            }
        }
    }

    static void await(CenterPackageRoutes routes, String id, Session session, String expected) throws Exception {
        PackageBatchService.Batch batch = null;
        for (int i = 0; i<160; i++) {
            batch = (PackageBatchService.Batch) routes.serve("GET", "batches/" + id, session, null, null);
            if (!"RUNNING".equals(batch.state)) break;
            Thread.sleep(100);
        }
        assertEquals(expected, batch.state, JSON.writeValueAsString(batch.targets));
    }

    static final class Fixture implements AutoCloseable {
        final Path work, site;
        final HttpsServer http;
        final MaintenancePackageUpgrade service;
        final ToolkitConfig config;
        final String token;
        volatile String id;
        volatile int grants;
        Fixture(Path dir, PeerIdentity center, CenterNodeRegistry registry, Session session) throws Exception {
            work = Files.createDirectories(dir.resolve("work"));
            site = Files.createDirectories(dir.resolve("webapp"));
            Files.write(site.resolve("current.txt"), "old".getBytes("UTF-8"));
            Path identity = dir.resolve("identity");
            PeerIdentity self = PeerIdentity.loadOrCreate(identity);
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(identity.resolve("identity.p12"))) {
                keys.load(in, new char[0]);
            }
            SSLContext tls = PeerTls.context(keys, new char[0], center.fingerprint());
            http = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 5);
            http.setHttpsConfigurator(new HttpsConfigurator(tls) {
                public void configure(HttpsParameters p) {
                    SSLParameters params = tls.getDefaultSSLParameters();
                    params.setNeedClientAuth(true);
                    p.setSSLParameters(params);
                }
            });
            config = ToolkitConfig.defaults();
            config.setInitializationState("READY");
            config.getInitialization().getPaths().setWorkDirectoriesVerified(true);
            config.getInitialization().getPaths().setFrontendDirectory(site.toString());
            YamlConfigStore store = new YamlConfigStore(dir.resolve("node.yml"));
            store.save(config);
            service = new MaintenancePackageUpgrade(store, work,
                    new ExecutionRecordService(new JsonExecutionRecordRepository(work.resolve("audit"))), Runnable::run);
            byte[] secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
            http.createContext("/", request -> {
                try {
                    String path = request.getRequestURI().getPath();
                    if ("/node/v2/status".equals(path)) {
                        request.sendResponseHeaders(204, -1);
                        return;
                    }
                    String expected = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest((id + ":" + session.getToken()).getBytes(StandardCharsets.UTF_8)));
                    if (!expected.equals(request.getRequestHeaders().getFirst(NodeRoutePolicy.DELEGATED_SESSION_HEADER))) throw new IOException("wrong session");
                    Object result;
                    byte[] data = read(request.getRequestBody());
                    if ("/api/packages/history".equals(path)) {
                        result = PackageHistory.read(work, config);
                    } else if ("/api/security/unlock".equals(path)) {
                        JsonNode approval = JSON.readTree(data);
                        if (approval.has("password") || !approval.path("centerApproved").asBoolean()
                                || !"test-window".equals(approval.path("windowId").asText())) throw new IOException("invalid approval");
                        grants++;
                        result = JSON.createObjectNode().put("unlockToken", token);
                    } else {
                        if (!token.equals(request.getRequestHeaders().getFirst(NodeRoutePolicy.UNLOCK_HEADER))
                                || !"test-window".equals(request.getRequestHeaders().getFirst(NodeRoutePolicy.WINDOW_HEADER))) throw new IOException("wrong node grant");
                        if (path.endsWith("/start") || path.endsWith("/recover")) {
                            String batchId = request.getRequestHeaders().getFirst(NodeRoutePolicy.PACKAGE_BATCH_HEADER);
                            if (batchId == null) throw new IOException("batch source is missing");
                            data = JSON.writeValueAsBytes(((ObjectNode) JSON.readTree(data)).put("batchId", batchId));
                        }
                        result = service.serve(request.getRequestMethod(), new QueryStringDecoder(request.getRequestURI().toString()),
                                "operator", token, data);
                    }
                    byte[] bytes = JSON.writeValueAsBytes(result);
                    request.sendResponseHeaders(200, bytes.length);
                    request.getResponseBody().write(bytes);
                } catch (Exception failure) {
                    ObjectNode error = JSON.createObjectNode();
                    error.putObject("error").put("message", failure.toString());
                    byte[] body = JSON.writeValueAsBytes(error);
                    request.sendResponseHeaders(400, body.length);
                    request.getResponseBody().write(body);
                } finally {
                    request.close();
                }
            });
            http.start();
            id = registry.provision(dir.getFileName().toString(), "https://127.0.0.1:" + http.getAddress().getPort(),
                    self.fingerprint()).getId();
            assertTrue(registry.recover(id).isRegistered());
        }
        static byte[] read(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
        String current() throws IOException {
            return new String(Files.readAllBytes(site.resolve("current.txt")), StandardCharsets.UTF_8);
        }
        public void close() {
            http.stop(0);
            service.close();
        }
    }

}
