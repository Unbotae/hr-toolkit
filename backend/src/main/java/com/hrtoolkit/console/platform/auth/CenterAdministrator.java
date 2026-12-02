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
    private com.hrtoolkit.console.platform.config.PrivateStore privateStore;
    private SecondaryUnlockService secondary;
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

    public static CenterAdministrator openVault(Path file, ToolkitConfig settings) throws IOException {
        CenterAdministrator account = new CenterAdministrator(null, Duration.ofMinutes(Math.max(1, settings.getSessionIdleMinutes())));
        account.privateStore = new com.hrtoolkit.console.platform.config.PrivateStore(file);
        byte[] saved = account.privateStore.transact(records -> records.get("center-administrator"));
        if (saved != null) {
            JsonNode record = JSON.readTree(saved);
            account.sessions = account.readSessions(record);
            account.loadSecondary(record.path("secondary"));
        } else {
            byte[] nonce = new byte[24];
            new SecureRandom().nextBytes(nonce);
            account.setupCode = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        }
        return account;
    }

    public boolean centrallyManaged() { return privateStore != null; }

    private void loadSecondary(JsonNode saved) throws IOException {
        if (saved.path("hash").asText("").isEmpty()) throw new IOException("主控二级密码记录无法读取");
        ToolkitConfig.Security security = new ToolkitConfig.Security();
        security.setSecondaryPasswordSalt(saved.path("salt").asText());
        security.setSecondaryPasswordHash(saved.path("hash").asText());
        security.setIterations(saved.path("iterations").asInt());
        secondary = new SecondaryUnlockService(security, hasher, Instant::now);
    }

    public synchronized void verifySecondary(Session session, String window, String password) {
        if (secondary == null || sessions == null || !sessions.find(session.getToken()).isPresent())
            throw new IllegalArgumentException("请先登录主控");
        if (password == null || password.length() > 128) throw new IllegalArgumentException("请输入二级密码");
        secondary.unlock(session, window, password);
        secondary.lock(session, window);
    }

    public synchronized void change(Session current, String currentPassword, String oldSecondary, String username,
                                    String password, String secondaryPassword) throws IOException {
        SessionService previous = sessions;
        if (!centrallyManaged() || previous == null || !previous.find(current.getToken()).isPresent()
                || currentPassword == null || currentPassword.length() > 128 || !previous.verifies(currentPassword))
            throw new IllegalArgumentException("当前登录密码不正确");
        if (password == null && username == null && secondaryPassword == null) throw new IllegalArgumentException("请填写要更改的内容");
        if (username != null && (username.trim().isEmpty() || username.length() > 64 || username.chars().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("用户名无效");
        if (password != null) requireNewPassword(password);
        if (secondaryPassword != null) {
            requireNewPassword(secondaryPassword);
            verifySecondary(current, "account-settings", oldSecondary);
        }
        ObjectNode updated = privateStore.transact(records -> {
            ObjectNode record = (ObjectNode) JSON.readTree(records.get("center-administrator"));
            if (username != null) record.put("username", username.trim());
            if (password != null) putHash(record, password);
            if (secondaryPassword != null) putHash(record.putObject("secondary"), secondaryPassword);
            records.put("center-administrator", JSON.writeValueAsBytes(record));
            return record;
        });
        previous.invalidateAll();
        loadSecondary(updated.path("secondary"));
        sessions = readSessions(updated);
    }

    private static void requireNewPassword(String password) {
        if (password.length() < 8 || password.length() > 128 || password.trim().isEmpty()) throw new IllegalArgumentException("密码须为 8 至 128 个字符");
    }

    private void putHash(ObjectNode record, String value) {
        HashedSecret secret = hasher.hash(value);
        record.put("salt", secret.getSalt()).put("hash", secret.getHash()).put("iterations", secret.getIterations());
    }

    public SessionService sessions() {
        return sessions;
    }

    public synchronized String setupCode() {
        return setupCode;
    }

    public synchronized SetupResult setup(String code, String username, String password) throws IOException {
        return setup(code, username, password, null);
    }

    public synchronized SetupResult setup(String code, String username, String password, String secondaryPassword) throws IOException {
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
        if (privateStore != null) {
            if (secondaryPassword == null || secondaryPassword.trim().isEmpty() || secondaryPassword.length() < 8 || secondaryPassword.length() > 128)
                throw new IllegalArgumentException("二级密码须为 8 至 128 个字符");
            HashedSecret extra = hasher.hash(secondaryPassword);
            ObjectNode saved = record.putObject("secondary").put("salt",extra.getSalt()).put("hash",extra.getHash()).put("iterations",extra.getIterations());
            privateStore.transact(records -> {
                if (records.containsKey("center-administrator")) throw new IOException("主控管理员已设置");
                records.put("center-administrator", JSON.writeValueAsBytes(record));
                return null;
            });
            loadSecondary(saved);
            setupCode = null;
            sessions = ready;
            return SetupResult.COMPLETED;
        }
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
