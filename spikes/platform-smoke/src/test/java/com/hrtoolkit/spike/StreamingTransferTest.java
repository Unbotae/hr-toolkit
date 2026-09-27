package com.hrtoolkit.spike;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

public final class StreamingTransferTest {
    private static final String BASE_PATH = "/hr-toolkit";

    public static void main(String[] args) throws Exception {
        long transferBytes = args.length == 0 ? 64L * 1024L * 1024L : Long.parseLong(args[0]);
        Path directory = Files.createTempDirectory("hr-toolkit-transfer-");
        StreamingTransferServer server = new StreamingTransferServer(
                BASE_PATH, directory, 1536L * 1024L * 1024L);
        int port = server.start();
        try {
            verifyBasePath(port);
            long expectedCrc = upload(port, "payload.bin", transferBytes);
            verifyStoredFile(directory.resolve("payload.bin"), transferBytes, expectedCrc);
            downloadAndVerify(port, "payload.bin", transferBytes, expectedCrc);
            verifySlowDownloadsDoNotBlockHealth(port);
            rejectOversizedUpload(port, directory);
            cleanPartialUploadAfterDisconnect(port, directory);
            System.out.println("PASS StreamingTransferTest bytes=" + transferBytes);
        } finally {
            server.close();
            deleteTree(directory);
        }
    }

    private static void verifySlowDownloadsDoNotBlockHealth(int port) throws Exception {
        List<Socket> slowClients = new ArrayList<Socket>();
        try {
            for (int index = 0; index < 8; index++) {
                Socket socket = new Socket();
                socket.setReceiveBufferSize(1024);
                socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 3000);
                OutputStream output = socket.getOutputStream();
                String request = "GET " + BASE_PATH + "/api/files/download/payload.bin HTTP/1.1\r\n"
                        + "Host: 127.0.0.1\r\nConnection: close\r\n\r\n";
                output.write(request.getBytes(StandardCharsets.US_ASCII));
                output.flush();
                slowClients.add(socket);
            }
            Thread.sleep(300L);
            long began = System.nanoTime();
            for (int index = 0; index < 12; index++) {
                HttpURLConnection health = open(port, BASE_PATH + "/health", "GET");
                health.setReadTimeout(2000);
                assertEquals(200, health.getResponseCode(), "health during slow downloads");
                health.disconnect();
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
            if (elapsedMs > 5000L) {
                throw new AssertionError("health requests blocked by slow downloads: " + elapsedMs + "ms");
            }
        } finally {
            for (Socket socket : slowClients) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                    // Each client is independent; close all of them.
                }
            }
        }
    }

    private static void verifyBasePath(int port) throws Exception {
        HttpURLConnection good = open(port, BASE_PATH + "/health", "GET");
        assertEquals(200, good.getResponseCode(), "base path health");
        good.disconnect();
        HttpURLConnection wrong = open(port, "/health", "GET");
        assertEquals(404, wrong.getResponseCode(), "root path must not bypass base path");
        wrong.disconnect();
    }

    private static long upload(int port, String name, long length) throws Exception {
        HttpURLConnection connection = open(
                port, BASE_PATH + "/api/files/upload/" + name, "POST");
        connection.setFixedLengthStreamingMode(length);
        connection.setDoOutput(true);
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[64 * 1024];
        long written = 0L;
        try (OutputStream output = new BufferedOutputStream(connection.getOutputStream(), buffer.length)) {
            while (written < length) {
                int count = (int) Math.min(buffer.length, length - written);
                fill(buffer, count, written);
                output.write(buffer, 0, count);
                crc.update(buffer, 0, count);
                written += count;
            }
        }
        assertEquals(201, connection.getResponseCode(), "upload response");
        connection.disconnect();
        return crc.getValue();
    }

    private static void verifyStoredFile(Path file, long length, long expectedCrc) throws Exception {
        assertEquals(length, Files.size(file), "stored length");
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = new BufferedInputStream(Files.newInputStream(file), buffer.length)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                crc.update(buffer, 0, read);
            }
        }
        assertEquals(expectedCrc, crc.getValue(), "stored CRC");
    }

    private static void downloadAndVerify(int port, String name, long length, long expectedCrc)
            throws Exception {
        HttpURLConnection connection = open(
                port, BASE_PATH + "/api/files/download/" + name, "GET");
        assertEquals(200, connection.getResponseCode(), "download response");
        assertEquals(length, connection.getContentLengthLong(), "download length");
        CRC32 crc = new CRC32();
        long readBytes = 0L;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = new BufferedInputStream(connection.getInputStream(), buffer.length)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                crc.update(buffer, 0, read);
                readBytes += read;
            }
        }
        assertEquals(length, readBytes, "downloaded bytes");
        assertEquals(expectedCrc, crc.getValue(), "download CRC");
        connection.disconnect();
    }

    private static void rejectOversizedUpload(int port, Path directory) throws Exception {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(3000);
        OutputStream output = socket.getOutputStream();
        String headers = "POST " + BASE_PATH + "/api/files/upload/too-large.bin HTTP/1.1\r\n"
                + "Host: 127.0.0.1\r\n"
                + "Content-Length: " + (1536L * 1024L * 1024L + 1L) + "\r\n"
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.flush();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String status = reader.readLine();
        socket.close();
        if (status == null || !status.contains("413")) {
            throw new AssertionError("oversized upload response: " + status);
        }
        assertFalse(Files.exists(directory.resolve("too-large.bin")), "oversized target cleanup");
    }

    private static void cleanPartialUploadAfterDisconnect(int port, Path directory) throws Exception {
        Socket socket = new Socket("127.0.0.1", port);
        OutputStream output = socket.getOutputStream();
        String headers = "POST " + BASE_PATH + "/api/files/upload/interrupted.bin HTTP/1.1\r\n"
                + "Host: 127.0.0.1\r\n"
                + "Content-Length: 1048576\r\n"
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(new byte[32768]);
        output.flush();
        socket.close();

        Thread.sleep(200L);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
        while (System.nanoTime() < deadline && hasPartialFiles(directory)) {
            Thread.sleep(25L);
        }
        assertFalse(Files.exists(directory.resolve("interrupted.bin")), "interrupted target cleanup");
        assertFalse(hasPartialFiles(directory), "partial upload cleanup");
    }

    private static boolean hasPartialFiles(Path directory) throws Exception {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.part")) {
            return files.iterator().hasNext();
        }
    }

    private static HttpURLConnection open(int port, String path, String method) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(30000);
        return connection;
    }

    private static void fill(byte[] buffer, int count, long offset) {
        for (int index = 0; index < count; index++) {
            buffer[index] = (byte) ((offset + index) * 31L + 7L);
        }
    }

    private static void deleteTree(Path directory) throws Exception {
        if (!Files.exists(directory)) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        }
        Files.deleteIfExists(directory);
    }

    private static void assertEquals(long expected, long actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError(message);
        }
    }
}
