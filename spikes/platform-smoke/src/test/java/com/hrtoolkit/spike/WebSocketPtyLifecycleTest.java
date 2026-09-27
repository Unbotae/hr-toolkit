package com.hrtoolkit.spike;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

public final class WebSocketPtyLifecycleTest {
    public static void main(String[] args) throws Exception {
        WebSocketPtyBridge bridge = new WebSocketPtyBridge(800L);
        int port = bridge.start();
        try {
            disconnectReleasesSession(bridge, port);
            reconnectCreatesUsableSession(bridge, port);
            idleSessionClosesAutomatically(bridge, port);
            System.out.println("PASS WebSocketPtyLifecycleTest");
        } finally {
            bridge.close();
        }
    }

    private static void disconnectReleasesSession(WebSocketPtyBridge bridge, int port)
            throws Exception {
        Client client = new Client(port);
        client.send("echo __DISCONNECT_READY__\n");
        client.awaitText("__DISCONNECT_READY__", 3000L);
        awaitSessions(bridge, 1, 2000L);
        client.close();
        awaitSessions(bridge, 0, 3000L);
    }

    private static void reconnectCreatesUsableSession(WebSocketPtyBridge bridge, int port)
            throws Exception {
        Client client = new Client(port);
        try {
            client.send("echo __RECONNECTED__\n");
            client.awaitText("__RECONNECTED__", 3000L);
            awaitSessions(bridge, 1, 2000L);
        } finally {
            client.close();
        }
        awaitSessions(bridge, 0, 3000L);
    }

    private static void idleSessionClosesAutomatically(WebSocketPtyBridge bridge, int port)
            throws Exception {
        Client client = new Client(port);
        try {
            client.send("echo __IDLE_READY__\n");
            client.awaitText("__IDLE_READY__", 3000L);
            awaitSessions(bridge, 1, 2000L);
            client.awaitClosed(4000L);
            awaitSessions(bridge, 0, 3000L);
        } finally {
            client.close();
        }
    }

    private static void awaitSessions(WebSocketPtyBridge bridge, int expected, long timeoutMillis)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (bridge.activeSessionCount() == expected) {
                return;
            }
            Thread.sleep(25L);
        }
        throw new AssertionError(
                "Expected " + expected + " active sessions, got " + bridge.activeSessionCount());
    }

    private static final class Client implements AutoCloseable {
        private static final byte[] MASK = new byte[] {0x21, 0x43, 0x65, 0x12};

        private final Socket socket;
        private final InputStream input;
        private final OutputStream output;
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();

        private Client(int port) throws Exception {
            socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(1000);
            input = socket.getInputStream();
            output = socket.getOutputStream();
            String request = "GET /terminal HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n";
            output.write(request.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String response = readHttpHeaders();
            if (!response.startsWith("HTTP/1.1 101")) {
                throw new AssertionError("WebSocket handshake failed: " + response);
            }
        }

        private void send(String value) throws Exception {
            byte[] payload = value.getBytes(StandardCharsets.UTF_8);
            output.write(0x82);
            output.write(0x80 | payload.length);
            output.write(MASK);
            for (int index = 0; index < payload.length; index++) {
                output.write(payload[index] ^ MASK[index % MASK.length]);
            }
            output.flush();
        }

        private void awaitText(String marker, long timeoutMillis) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (System.nanoTime() < deadline) {
                try {
                    readFrame();
                } catch (SocketTimeoutException ignored) {
                    continue;
                }
                if (new String(received.toByteArray(), StandardCharsets.UTF_8).contains(marker)) {
                    return;
                }
            }
            throw new AssertionError("Timed out waiting for " + marker);
        }

        private void awaitClosed(long timeoutMillis) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (System.nanoTime() < deadline) {
                try {
                    int first = input.read();
                    if (first < 0 || (first & 0x0f) == 0x8) {
                        return;
                    }
                    readFrameAfterFirst(first);
                } catch (SocketTimeoutException ignored) {
                    continue;
                }
            }
            throw new AssertionError("Idle WebSocket was not closed");
        }

        private void readFrame() throws Exception {
            int first = input.read();
            if (first < 0) {
                throw new AssertionError("Connection closed before terminal output");
            }
            readFrameAfterFirst(first);
        }

        private void readFrameAfterFirst(int first) throws Exception {
            int second = requiredByte();
            int length = second & 0x7f;
            if (length == 126) {
                length = (requiredByte() << 8) | requiredByte();
            }
            byte[] payload = new byte[length];
            int offset = 0;
            while (offset < payload.length) {
                int read = input.read(payload, offset, payload.length - offset);
                if (read < 0) {
                    throw new AssertionError("Connection closed while reading a frame");
                }
                offset += read;
            }
            int opcode = first & 0x0f;
            if (opcode == 0x1 || opcode == 0x2) {
                received.write(payload);
            }
        }

        private String readHttpHeaders() throws Exception {
            ByteArrayOutputStream headers = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int value = requiredByte();
                headers.write(value);
                if ((state == 0 || state == 2) && value == '\r') {
                    state++;
                } else if ((state == 1 || state == 3) && value == '\n') {
                    state++;
                } else {
                    state = value == '\r' ? 1 : 0;
                }
            }
            return new String(headers.toByteArray(), StandardCharsets.US_ASCII);
        }

        private int requiredByte() throws Exception {
            int value = input.read();
            if (value < 0) {
                throw new AssertionError("Connection closed unexpectedly");
            }
            return value;
        }

        @Override
        public void close() throws Exception {
            socket.close();
        }
    }
}
