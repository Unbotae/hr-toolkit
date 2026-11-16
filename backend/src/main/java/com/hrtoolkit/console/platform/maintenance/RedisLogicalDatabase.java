package com.hrtoolkit.console.platform.maintenance;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Fixed operations scoped to one Redis endpoint and logical database. */
public final class RedisLogicalDatabase {
    private static final int TIMEOUT_MILLIS = 3000;
    private final String host;
    private final int port;
    private final int database;
    private final String password;

    public RedisLogicalDatabase(String host, int port, int database, String password) {
        this.host = host;
        this.port = port;
        this.database = database;
        this.password = password;
    }

    public void ping() throws IOException { execute("PING", "PONG"); }

    public void flush() throws IOException { execute("FLUSHDB", "OK"); }

    private void execute(String command, String expected) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), TIMEOUT_MILLIS);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            InputStream input = new BufferedInputStream(socket.getInputStream());
            OutputStream output = new BufferedOutputStream(socket.getOutputStream());
            if (password != null && !password.trim().isEmpty()) {
                expect(input, output, "OK", "AUTH", password);
            }
            expect(input, output, "OK", "SELECT", Integer.toString(database));
            expect(input, output, expected, command);
        }
    }

    private static void expect(InputStream input, OutputStream output, String expected, String... parts)
            throws IOException {
        output.write(("*" + parts.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (String part : parts) {
            byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
            output.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            output.write(bytes);
            output.write('\r');
            output.write('\n');
        }
        output.flush();
        byte[] reply = ("+" + expected + "\r\n").getBytes(StandardCharsets.US_ASCII);
        for (byte expectedByte : reply) {
            if (input.read() != expectedByte) throw new IOException("Redis 未确认 " + parts[0]);
        }
    }
}
