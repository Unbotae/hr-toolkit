package com.hrtoolkit.console.platform.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.features.initialization.SecretHasher.HashedSecret;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

public final class CenterAdministrator {
    public enum SetupResult { COMPLETED, ALREADY_CONFIGURED, INVALID_CODE }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path accountFile;
    private final Duration idleTimeout;
    private final SecretHasher hasher = new SecretHasher();
    private volatile SessionService sessions;
    private String setupCode;

    private CenterAdministrator(Path accountFile, Duration idleTimeout) {
        this.accountFile = accountFile;
        this.idleTimeout = idleTimeout;
    }

    public static CenterAdministrator existing(SessionService sessions) {
        CenterAdministrator account = new CenterAdministrator(null, null);
        account.sessions = sessions;
        return account;
    }

    public static CenterAdministrator open(Path workDir, ToolkitConfig settings) throws IOException {
        Path file = workDir.resolve("center-admin.json");
        Duration timeout = Duration.ofMinutes(Math.max(1, settings.getSessionIdleMinutes()));
        CenterAdministrator account = new CenterAdministrator(file, timeout);
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 4096) {
                throw new IOException("主控管理员记录无法读取");
            }
            account.sessions = account.readSessions(JSON.readTree(file.toFile()));
        } else {
            String username = settings.getLogin().getUsername();
            String password = settings.getLogin().getPassword();
            if (username != null && !username.trim().isEmpty() && password != null
                    && !password.trim().isEmpty() && !"admin".equals(password)) {
                account.sessions = new SessionService(username, password, timeout, Instant::now);
            } else {
                byte[] bytes = new byte[24];
                new SecureRandom().nextBytes(bytes);
                account.setupCode = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            }
        }
        return account;
    }

    public SessionService sessions() {
        return sessions;
    }

    public synchronized String setupCode() {
        return setupCode;
    }

    public synchronized SetupResult setup(String code, String username, String password) throws IOException {
        if (sessions != null) return SetupResult.ALREADY_CONFIGURED;
        if (setupCode == null || code == null || !MessageDigest.isEqual(setupCode.getBytes(StandardCharsets.UTF_8),
                code.trim().getBytes(StandardCharsets.UTF_8))) {
            return SetupResult.INVALID_CODE;
        }
        String user = username == null ? "" : username.trim();
        if (user.isEmpty() || user.length() > 64 || user.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请输入 1 至 64 字的用户名");
        }
        if (password == null || password.length() < 8 || password.length() > 128 || password.trim().isEmpty()) {
            throw new IllegalArgumentException("密码须为 8 至 128 个字符");
        }
        HashedSecret secret = hasher.hash(password);
        ObjectNode record = JSON.createObjectNode().put("username", user).put("salt", secret.getSalt())
                .put("hash", secret.getHash()).put("iterations", secret.getIterations());
        SessionService ready = readSessions(record);
        // The center owns the work directory lock. Publish credentials only after the private file is in place.
        Path directory = accountFile.getParent();
        boolean posix = Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null;
        Path temporary = posix ? Files.createTempFile(directory, ".center-admin-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(directory, ".center-admin-", ".tmp");
        boolean installed = false;
        try {
            JSON.writeValue(temporary.toFile(), record);
            try (FileChannel contents = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                contents.force(true);
            }
            Files.move(temporary, accountFile, StandardCopyOption.ATOMIC_MOVE);
            installed = true;
            if (posix) {
                try (FileChannel parent = FileChannel.open(directory, StandardOpenOption.READ)) {
                    parent.force(true);
                }
            }
        } finally {
            if (installed) {
                setupCode = null;
                sessions = ready;
            } else {
                Files.deleteIfExists(temporary);
            }
        }
        return SetupResult.COMPLETED;
    }

    private SessionService readSessions(JsonNode record) throws IOException {
        if (record == null || !record.isObject()) throw new IOException("主控管理员记录格式有误");
        String username = record.path("username").asText("");
        String salt = record.path("salt").asText("");
        String hash = record.path("hash").asText("");
        int iterations = record.path("iterations").asInt(0);
        try {
            if (username.isEmpty() || username.length() > 64 || iterations < 1 || iterations > 1_000_000
                    || Base64.getDecoder().decode(salt).length != 16 || Base64.getDecoder().decode(hash).length != 32) {
                throw new IOException("主控管理员记录格式有误");
            }
        } catch (IllegalArgumentException malformed) {
            throw new IOException("主控管理员记录格式有误", malformed);
        }
        return SessionService.withPasswordVerifier(username,
                password -> password != null && password.length() <= 128 && hasher.matches(password, salt, hash, iterations),
                idleTimeout, Instant::now);
    }
}
