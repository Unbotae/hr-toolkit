package com.hrtoolkit.console.platform.maintenance;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisLogicalDatabaseTest {
    @Test void clearsOnlyTheSelectedDatabaseAndStopsIfSelectionFails() throws Exception {
        assertThat(exchange(false)).containsExactly("AUTH fixture", "SELECT 3", "FLUSHDB");
        assertThat(exchange(true)).containsExactly("AUTH fixture", "SELECT 3");
    }

    private static List<String> exchange(boolean rejectSelection) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            Future<List<String>> commands = worker.submit(() -> {
                List<String> received = new ArrayList<>();
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                            StandardCharsets.US_ASCII));
                    OutputStream output = socket.getOutputStream();
                    String header;
                    while ((header = input.readLine()) != null) {
                        List<String> parts = new ArrayList<>();
                        int count = Integer.parseInt(header.substring(1));
                        for (int i = 0; i < count; i++) {
                            int length = Integer.parseInt(input.readLine().substring(1));
                            String part = input.readLine();
                            assertThat(part).hasSize(length);
                            parts.add(part);
                        }
                        received.add(String.join(" ", parts));
                        String response = rejectSelection && "SELECT".equals(parts.get(0))
                                ? "-ERR selection rejected\r\n" : "+OK\r\n";
                        output.write(response.getBytes(StandardCharsets.US_ASCII));
                        output.flush();
                    }
                }
                return received;
            });
            RedisLogicalDatabase database = new RedisLogicalDatabase("127.0.0.1", server.getLocalPort(), 3, "fixture");
            if (rejectSelection) assertThatThrownBy(database::flush).isInstanceOf(IOException.class);
            else database.flush();
            return commands.get(5, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }
}
