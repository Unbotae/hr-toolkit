package com.hrtoolkit.spike;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class WebSocketPtyBridgeTest {
    public static void main(String[] args) throws Exception {
        WebSocketPtyBridge bridge = new WebSocketPtyBridge();
        int port = bridge.start();
        try (WebSocketClient client = new WebSocketClient("127.0.0.1", port, "/terminal")) {
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            String lineBreak = windows ? "\r\n" : "\n";
            client.sendBinary(("echo HR_WS_PTY_READY" + lineBreak).getBytes(StandardCharsets.UTF_8));
            client.await("HR_WS_PTY_READY", 5000L);

            if (!windows) {
                client.sendBinary(("stty -echo" + lineBreak).getBytes(StandardCharsets.UTF_8));
                Thread.sleep(200L);
                client.sendText("resize:100x40");
                Thread.sleep(100L);
                client.sendBinary(("printf '__WS_SIZE__'; stty size; printf '__WS_SIZE_END__\\n'" + lineBreak)
                        .getBytes(StandardCharsets.UTF_8));
                String output = client.await("__WS_SIZE_END__", 5000L)
                        .replace("\r", "")
                        .replace("\n", " ")
                        .replaceAll("\\s+", " ");
                int start = output.lastIndexOf("__WS_SIZE__");
                int end = output.indexOf("__WS_SIZE_END__", start + "__WS_SIZE__".length());
                String size = start >= 0 && end >= 0
                        ? output.substring(start + "__WS_SIZE__".length(), end).trim()
                        : "";
                if (!"40 100".equals(size)) {
                    throw new AssertionError("WebSocket resize was not applied. Output: " + output);
                }
            }

            client.sendBinary(("exit" + lineBreak).getBytes(StandardCharsets.UTF_8));
            System.out.println("PASS WebSocketPtyBridgeTest os=" + System.getProperty("os.name")
                    + " arch=" + System.getProperty("os.arch"));
        } finally {
            bridge.close();
        }
    }

    private static final class WebSocketClient implements AutoCloseable {
        private static final byte[] MASK = new byte[] {0x13, 0x37, 0x42, 0x21};

        private final Socket socket;
        private final InputStream input;
        private final OutputStream output;
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();

        private WebSocketClient(String host, int port, String path) throws Exception {
            socket = new Socket(host, port);
            socket.setSoTimeout(5000);
            input = socket.getInputStream();
            output = socket.getOutputStream();
            String request = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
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

        private void sendText(String value) throws Exception {
            sendFrame(0x1, value.getBytes(StandardCharsets.UTF_8));
        }

        private void sendBinary(byte[] value) throws Exception {
            sendFrame(0x2, value);
        }

        private String await(String marker, long timeoutMillis) throws Exception {
            long deadline = System.nanoTime() + timeoutMillis * 1000000L;
            while (System.nanoTime() < deadline) {
                readFrame();
                String value = new String(received.toByteArray(), StandardCharsets.UTF_8);
                if (value.contains(marker)) {
                    return value;
                }
            }
            throw new AssertionError("Timed out waiting for " + marker);
        }

        private void sendFrame(int opcode, byte[] payload) throws Exception {
            output.write(0x80 | opcode);
            if (payload.length <= 125) {
                output.write(0x80 | payload.length);
            } else if (payload.length <= 65535) {
                output.write(0x80 | 126);
                output.write((payload.length >>> 8) & 0xff);
                output.write(payload.length & 0xff);
            } else {
                throw new IllegalArgumentException("Smoke-test frame is too large");
            }
            output.write(MASK);
            for (int index = 0; index < payload.length; index++) {
                output.write(payload[index] ^ MASK[index % MASK.length]);
            }
            output.flush();
        }

        private void readFrame() throws Exception {
            int first = requiredByte();
            int second = requiredByte();
            int opcode = first & 0x0f;
            long length = second & 0x7f;
            if (length == 126) {
                length = (requiredByte() << 8) | requiredByte();
            } else if (length == 127) {
                throw new AssertionError("Unexpected large server frame");
            }
            if ((second & 0x80) != 0) {
                throw new AssertionError("Server frames must not be masked");
            }
            byte[] payload = new byte[(int) length];
            int offset = 0;
            while (offset < payload.length) {
                int read = input.read(payload, offset, payload.length - offset);
                if (read < 0) {
                    throw new AssertionError("Connection closed while reading a frame");
                }
                offset += read;
            }
            if (opcode == 0x1 || opcode == 0x2) {
                received.write(payload);
            } else if (opcode == 0x8) {
                throw new AssertionError("Server closed before expected terminal output");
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
