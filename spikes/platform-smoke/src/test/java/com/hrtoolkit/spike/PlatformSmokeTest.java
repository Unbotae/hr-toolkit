package com.hrtoolkit.spike;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class PlatformSmokeTest {
    public static void main(String[] args) throws Exception {
        testSqlitePersistsAndReadsState();
        testNettyServesHealthAndWebSocketHandshake();
        System.out.println("PASS PlatformSmokeTest");
    }

    private static void testSqlitePersistsAndReadsState() throws Exception {
        Path directory = Files.createTempDirectory("hr-toolkit-sqlite-spike-");
        Path database = directory.resolve("state.db");
        try {
            String actual = PlatformSmoke.sqliteRoundTrip(database, "operation-1", "RUNNING");

            assertEquals("RUNNING", actual, "SQLite round trip");
            assertTrue(Files.size(database) > 0L, "SQLite database file should be non-empty");
        } finally {
            Files.deleteIfExists(database);
            Files.deleteIfExists(directory);
        }
    }

    private static void testNettyServesHealthAndWebSocketHandshake() throws Exception {
        PlatformSmoke.ServerHandle server = PlatformSmoke.startServer(0);
        try {
            URL url = new URL("http://127.0.0.1:" + server.port() + "/health");
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(3000);

            assertEquals(200, connection.getResponseCode(), "Health response status");
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8)
            );
            assertEquals("ok", reader.readLine(), "Health response body");

            Socket socket = new Socket("127.0.0.1", server.port());
            socket.setSoTimeout(3000);
            PrintWriter writer = new PrintWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII)
            );
            writer.print("GET /ws HTTP/1.1\r\n");
            writer.print("Host: 127.0.0.1:" + server.port() + "\r\n");
            writer.print("Upgrade: websocket\r\n");
            writer.print("Connection: Upgrade\r\n");
            writer.print("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n");
            writer.print("Sec-WebSocket-Version: 13\r\n\r\n");
            writer.flush();

            BufferedReader socketReader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)
            );
            String statusLine = socketReader.readLine();
            assertTrue(statusLine != null && statusLine.contains("101"), "WebSocket handshake status");
            socket.close();
        } finally {
            server.close();
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
