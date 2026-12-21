package com.hrtoolkit.console.platform.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.platform.auth.CenterAdministrator;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry;
import com.hrtoolkit.console.platform.transport.NodeEnrollmentClient;
import com.hrtoolkit.console.platform.transport.PeerIdentity;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CenterHttpServerTest {
    @TempDir Path state;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void closesTheBrowserConnectionWhenTheNodeResponseEndsEarly() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        server.createContext("/", request -> {
            try {
                request.sendResponseHeaders(200, 128);
                CenterHttpServer.forwardBody(request, new ByteArrayInputStream(new byte[32]), 128);
            } catch (IOException expected) {
                // The browser has already received response headers and must see the connection end.
            } finally {
                request.close();
            }
        });
        server.start();
        try (Socket browser = new Socket("127.0.0.1", server.getAddress().getPort())) {
            browser.setSoTimeout(2000);
            browser.getOutputStream().write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            byte[] bytes = new byte[512];
            int received = 0;
            int count;
            while ((count = browser.getInputStream().read(bytes, received, bytes.length - received)) > 0) received += count;
            String response = new String(bytes, 0, received, StandardCharsets.ISO_8859_1);
            int bodyStart = response.indexOf("\r\n\r\n") + 4;
            assertTrue(bodyStart > 3);
            assertEquals(-1, count);
            assertEquals(32, received - bodyStart);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requiresTheLocalSetupCodeAndKeepsTheHashedAdministratorOnRestart() throws Exception {
        ToolkitConfig settings = new ToolkitConfig();
        CenterAdministrator firstBoot = CenterAdministrator.open(state, settings);
        String code = firstBoot.setupCode();
        assertEquals(32, code.length());
        String api = "/hr-toolkit/api";
        String login = "{\"username\":\"operator\",\"password\":\"local-fixture-password\"}";
        String setup = login.substring(0, login.length() - 1) + ",\"code\":\"" + code + "\"}";
        String node = "/hr-toolkit/nodes/00000000-0000-0000-0000-000000000001";
        NodeEnrollmentClient nodeClient = new NodeEnrollmentClient(PeerIdentity.loadOrCreate(state.resolve("machine-channel")));
        try (CenterHttpServer center = new CenterHttpServer(new InetSocketAddress("127.0.0.1", 0),
                "/hr-toolkit", "fixture", firstBoot, null, nodeClient, null)) {
            int port = center.start();
            Reply bootstrap = request(port, api + "/bootstrap", null, null, null);
            assertEquals("UNINITIALIZED", bootstrap.body.path("initializationState").asText());
            assertFalse(bootstrap.body.toString().contains(code));
            assertEquals("center", request(port, node + "/api/bootstrap", null, null, null).body.path("mode").asText());
            assertEquals(401, request(port, node + "/api/metrics", null, null, null).status);
            assertEquals(409, request(port, api + "/auth/login", null, null, login).status);
            assertEquals(401, request(port, api + "/center/nodes", null, null, null).status);
            assertEquals(403, request(port, api + "/center/setup", null, null, setup.replace(code, "wrong")).status);
            assertEquals(400, request(port, api + "/center/setup", null, null, setup.replace("local-fixture-password", "admin")).status);
            assertFalse(Files.exists(state.resolve("center-admin.json")));
            Reply completed = request(port, api + "/center/setup", null, null, setup);
            assertEquals(204, completed.status);
            assertNull(completed.cookie);
            assertNull(firstBoot.setupCode());
            assertEquals(409, request(port, api + "/center/setup", null, null, setup).status);
            assertEquals("node", request(port, node + "/api/bootstrap", null, null, null).body.path("mode").asText());
            assertEquals(200, request(port, api + "/auth/login", null, null, login).status);
        }
        String account = new String(Files.readAllBytes(state.resolve("center-admin.json")), StandardCharsets.UTF_8);
        assertFalse(account.contains("local-fixture-password"));
        assertFalse(account.contains(code));
        CenterAdministrator afterRestart = CenterAdministrator.open(state, settings);
        assertNull(afterRestart.setupCode());
        assertFalse(afterRestart.sessions().login("admin", "admin").isPresent());
        assertTrue(afterRestart.sessions().login("operator", "local-fixture-password").isPresent());
    }

    @Test
    void concurrentFirstSetupSelectsOnlyOneAdministrator() throws Exception {
        CenterAdministrator firstBoot = CenterAdministrator.open(state, new ToolkitConfig());
        ExecutorService browsers = Executors.newFixedThreadPool(2);
        try (CenterHttpServer center = new CenterHttpServer(new InetSocketAddress("127.0.0.1", 0),
                "/hr-toolkit", "fixture", firstBoot, null, null, null)) {
            int port = center.start();
            String path = "/hr-toolkit/api/center/setup";
            String body = "{\"username\":\"%s\",\"password\":\"fixture-password\",\"code\":\"" + firstBoot.setupCode() + "\"}";
            CountDownLatch start = new CountDownLatch(1);
            Future<Reply> first = browsers.submit(() -> {
                start.await();
                return request(port, path, null, null, String.format(body, "first"));
            });
            Future<Reply> second = browsers.submit(() -> {
                start.await();
                return request(port, path, null, null, String.format(body, "second"));
            });
            start.countDown();
            int firstStatus = first.get(8, TimeUnit.SECONDS).status;
            int secondStatus = second.get(8, TimeUnit.SECONDS).status;
            assertTrue((firstStatus == 204 && secondStatus == 409) || (firstStatus == 409 && secondStatus == 204));
            SessionService persisted = CenterAdministrator.open(state, new ToolkitConfig()).sessions();
            assertTrue(persisted.login(firstStatus == 204 ? "first" : "second", "fixture-password").isPresent());
            assertFalse(persisted.login(firstStatus == 204 ? "second" : "first", "fixture-password").isPresent());
        } finally {
            browsers.shutdownNow();
        }
    }

    @Test
    void retainsTheUnusedCodeWhenSavingTheAdministratorFails() throws Exception {
        CenterAdministrator account = CenterAdministrator.open(state, new ToolkitConfig());
        String code = account.setupCode();
        Path destination = Files.createDirectory(state.resolve("center-admin.json"));
        assertThrows(IOException.class, () -> account.setup(code, "operator", "fixture-password"));
        assertNull(account.sessions());
        assertEquals(code, account.setupCode());
        Files.delete(destination);
        assertEquals(CenterAdministrator.SetupResult.COMPLETED, account.setup(code, "operator", "fixture-password"));
    }

    @Test
    void rejectsCorruptSavedAdministratorAndInvalidatesUnredeemedCodeOnRestart() throws Exception {
        ToolkitConfig settings = new ToolkitConfig();
        String previousCode = CenterAdministrator.open(state, settings).setupCode();
        CenterAdministrator restarted = CenterAdministrator.open(state, settings);
        assertEquals(CenterAdministrator.SetupResult.INVALID_CODE, restarted.setup(previousCode, "operator", "fixture-password"));
        Files.write(state.resolve("center-admin.json"), "{}".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> CenterAdministrator.open(state, settings));
    }

    @Test
    void listsAndRegistersNodesOnlyForAnAuthenticatedSessionAndAllowsSafeLogout() throws Exception {
        SessionService sessions = new SessionService("operator", "fixture-password", Duration.ofMinutes(30), Instant::now);
        CenterNodeRegistry registry = new CenterNodeRegistry(state.resolve("nodes.json"), new CenterNodeRegistry.Transport() {
            @Override public int enroll(URI address, String code) { return 204; }
            @Override public int status(URI address, byte[] pin) { return 204; }
        });
        try (CenterHttpServer center = new CenterHttpServer(new InetSocketAddress("127.0.0.1", 0),
                "/hr-toolkit", "fixture", sessions, registry)) {
            int port = center.start();
            String path = "/hr-toolkit/api";
            Reply bootstrap = request(port, path + "/bootstrap", null, null, null);
            assertEquals("center", bootstrap.body.get("mode").asText());
            assertFalse(bootstrap.body.get("authenticated").asBoolean());
            assertEquals(401, request(port, path + "/center/nodes", null, null, null).status);
            assertEquals(404, request(port, "/api/center/nodes", null, null, null).status);
            assertEquals(409, request(port, path + "/center/setup", null, null,
                    "{\"code\":\"fixture-code\",\"username\":\"other\",\"password\":\"other-password\"}").status);

            Reply login = request(port, path + "/auth/login", null, null,
                    "{\"username\":\"operator\",\"password\":\"fixture-password\"}");
            assertEquals(200, login.status);
            assertTrue(login.cookie.contains("HttpOnly"));
            assertTrue(login.cookie.contains("SameSite=Strict"));
            String cookie = login.cookie.split(";", 2)[0];
            String csrf = login.body.get("csrfToken").asText();
            byte[] data = new byte[57];
            data[0] = 2;
            String code = Base64.getUrlEncoder().withoutPadding().encodeToString(data);
            String body = "{\"name\":\"验收节点\",\"address\":\"https://127.0.0.1:18443\",\"code\":\"" + code + "\"}";
            assertEquals(403, request(port, path + "/center/nodes", cookie, null, body).status);
            Reply enrolled = request(port, path + "/center/nodes", cookie, csrf, body);
            assertEquals(200, enrolled.status);
            assertTrue(enrolled.body.get("registered").asBoolean());
            assertFalse(enrolled.body.has("fingerprint"));
            assertFalse(enrolled.body.has("code"));
            assertEquals(1, request(port, path + "/center/nodes", cookie, null, null).body.size());
            assertEquals(404, request(port, path + "/terminal", cookie, null, null).status);
            assertEquals(404, request(port, path + "/database/terminal", cookie, null, null).status);
            assertEquals(404, request(port, path + "/files", cookie, null, null).status);
            assertEquals(204, request(port, path + "/auth/logout", cookie, csrf, "{}").status);
            assertEquals(401, request(port, path + "/center/nodes", cookie, null, null).status);
        }
    }

    private static Reply request(int port, String path, String cookie, String csrf, String data) throws Exception {
        HttpURLConnection request = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path).toURL().openConnection();
        request.setConnectTimeout(3000);
        request.setReadTimeout(5000);
        try {
            if (cookie != null) request.setRequestProperty("Cookie", cookie);
            if (csrf != null) request.setRequestProperty("X-CSRF-Token", csrf);
            if (data != null) {
                request.setRequestMethod("POST");
                request.setRequestProperty("Content-Type", "application/json");
                request.setDoOutput(true);
                try (OutputStream output = request.getOutputStream()) { output.write(data.getBytes(StandardCharsets.UTF_8)); }
            }
            int status = request.getResponseCode();
            try (InputStream stream = status >= 400 ? request.getErrorStream() : request.getInputStream()) {
                return new Reply(status, request.getHeaderField("Set-Cookie"), stream == null ? null : JSON.readTree(stream));
            }
        } finally {
            request.disconnect();
        }
    }

    private static final class Reply {
        final int status;
        final String cookie;
        final JsonNode body;

        Reply(int status, String cookie, JsonNode body) {
            this.status = status;
            this.cookie = cookie;
            this.body = body;
        }
    }

    @Test
    void repeatedLoginFailuresTriggerACooldownEvenWithDifferentUsernames() throws Exception {
        SessionService sessions = new SessionService("operator", "fixture-password", Duration.ofMinutes(30), Instant::now);
        try (CenterHttpServer center = new CenterHttpServer(new InetSocketAddress("127.0.0.1", 0),
                "/hr-toolkit", "fixture", sessions, null)) {
            int port = center.start();
            String path = "/hr-toolkit/api/auth/login";
            for (int i = 0; i < 5; i++) {
                assertEquals(401, request(port,path,null,null,"{\"username\":\"test"+i+"\",\"password\":\"bad\"}").status);
            }
            assertEquals(429,request(port,path,null,null,"{\"username\":\"operator\",\"password\":\"fixture-password\"}").status);
        }
    }


    @Test void throttleExpiresAndSuccessfulLoginClearsFailures() throws Exception {
        LoginThrottle protection = new LoginThrottle();
        java.net.InetAddress ip = java.net.InetAddress.getLoopbackAddress();
        for (int i = 0; i < 4; i++) protection.record(ip, false, 0);
        protection.record(ip, true, 0);
        protection.record(ip, false, 0);
        assertEquals(0, protection.remaining(ip, 0));
        for (int i = 0; i < 4; i++) protection.record(ip, false, 0);
        assertEquals(30, protection.remaining(ip, 0));
        assertEquals(1, protection.remaining(ip, 29_900_000_000L));
        assertEquals(0, protection.remaining(ip, 30_000_000_000L));
    }

}
