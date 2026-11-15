package com.hrtoolkit.console.platform.maintenance;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** Verifies socket ownership instead of accepting a listener anywhere in a process's network namespace. */
public final class LinuxProcessSockets {
    @FunctionalInterface public interface SocketLinkReader { String read(Path path) throws IOException; }
    @FunctionalInterface public interface ProcessCheck { boolean stillMatches() throws IOException; }

    private LinuxProcessSockets() { }

    public static boolean ownsListener(Path process, int port, SocketLinkReader links, ProcessCheck stillMatches)
            throws IOException {
        String identity = processIdentity(process);
        Set<String> sockets = socketInodes(process, links);
        for (String table : new String[]{"tcp", "tcp6"}) {
            try (BufferedReader reader = Files.newBufferedReader(process.resolve("net").resolve(table), StandardCharsets.US_ASCII)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] fields = line.trim().split("\\s+");
                    if (fields[0].isEmpty() || "sl".equals(fields[0])) continue;
                    if (fields.length < 10) throw new IOException("Invalid /proc socket table: " + table);
                    if (!"0A".equals(fields[3]) || !sockets.contains(fields[9])) continue;
                    int separator = fields[1].lastIndexOf(':');
                    if (separator < 0) throw new IOException("Invalid /proc local socket address");
                    int localPort;
                    try {
                        localPort = Integer.parseInt(fields[1].substring(separator + 1), 16);
                    } catch (NumberFormatException exception) {
                        throw new IOException("Invalid /proc socket port", exception);
                    }
                    if (localPort == port && identity.equals(processIdentity(process)) && stillMatches.stillMatches()
                            && socketInodes(process, links).contains(fields[9])) return true;
                }
            } catch (NoSuchFileException ignored) {
                // IPv6 may be disabled; a vanished process cannot verify ownership.
            }
        }
        return false;
    }

    private static Set<String> socketInodes(Path process, SocketLinkReader links) throws IOException {
        Set<String> sockets = new HashSet<>();
        try (DirectoryStream<Path> descriptors = Files.newDirectoryStream(process.resolve("fd"))) {
            for (Path descriptor : descriptors) {
                String link;
                try {
                    link = links.read(descriptor);
                } catch (NoSuchFileException closedSocket) {
                    continue;
                }
                if (link.matches("socket:\\[[0-9]+\\]")) sockets.add(link.substring(8, link.length() - 1));
            }
        }
        return sockets;
    }

    private static String processIdentity(Path process) throws IOException {
        String stat = new String(Files.readAllBytes(process.resolve("stat")), StandardCharsets.US_ASCII);
        int end = stat.lastIndexOf(')');
        if (end < 0) throw new IOException("Invalid /proc process stat");
        String[] fields = stat.substring(end + 1).trim().split("\\s+");
        if (fields.length <= 19 || !fields[19].matches("[0-9]+")) throw new IOException("Missing /proc process start time");
        return fields[19];
    }
}
