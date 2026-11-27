package com.hrtoolkit.console.platform.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry;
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
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
