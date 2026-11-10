package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.*;
import java.util.Base64;

/** One-time bootstrap credentials. Existing accounts are authoritative, never reset from a file. */
public final class CenterBootstrap {
    private final ToolkitDatabase database;
    private final AccountService accounts;
    private final Path credentials;

    public CenterBootstrap(ToolkitDatabase database, AccountService accounts, Path workDirectory) {
        this.database = java.util.Objects.requireNonNull(database, "database");
        this.accounts = java.util.Objects.requireNonNull(accounts, "accounts");
        this.credentials = workDirectory.toAbsolutePath().normalize().resolve("bootstrap-admin.txt");
    }

    public synchronized void initialize() throws Exception {
        if (administratorExists()) return;
        Files.createDirectories(credentials.getParent());
        rejectSymlink();
        if (!Files.exists(credentials, LinkOption.NOFOLLOW_LINKS)) {
            byte[] random = new byte[24];
            new SecureRandom().nextBytes(random);
            if (Files.getFileStore(credentials.getParent()).supportsFileAttributeView("posix"))
                Files.createFile(credentials, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            else Files.createFile(credentials);
            Files.write(credentials, ("Administrator\n" + Base64.getUrlEncoder().withoutPadding().encodeToString(random)
                    + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.WRITE);
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(credentials, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
        }
        String[] lines = readOwnedCredentials();
        accounts.initializeAdministrator(lines[0], lines[1]);
    }

    public synchronized void removeConsumedCredentials() throws Exception {
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT login_reset_required FROM accounts WHERE role = 'ADMINISTRATOR'"); ResultSet r = s.executeQuery()) {
            if (r.next() && !r.getBoolean(1) && Files.exists(credentials, LinkOption.NOFOLLOW_LINKS)) {
                readOwnedCredentials();
                Files.delete(credentials);
            }
        }
    }

    public Path credentialsPath() { return credentials; }

    private boolean administratorExists() throws SQLException {
        try (Connection c = database.openConnection(); PreparedStatement s = c.prepareStatement(
                "SELECT id FROM accounts WHERE role = 'ADMINISTRATOR'"); ResultSet r = s.executeQuery()) { return r.next(); }
    }

    private void rejectSymlink() throws java.io.IOException {
        if (Files.isSymbolicLink(credentials)) throw new java.io.IOException("Bootstrap credential file must not be a symbolic link");
    }

    private String[] readOwnedCredentials() throws java.io.IOException {
        rejectSymlink();
        if (Files.size(credentials) > 256) throw new java.io.IOException("Invalid bootstrap credential file");
        String[] lines = new String(Files.readAllBytes(credentials), StandardCharsets.UTF_8).split("\n");
        if (lines.length != 2 || !"Administrator".equals(lines[0]) || !lines[1].matches("[A-Za-z0-9_-]{32}"))
            throw new java.io.IOException("Incomplete bootstrap credential file; existing database will not be reset");
        return lines;
    }
}
