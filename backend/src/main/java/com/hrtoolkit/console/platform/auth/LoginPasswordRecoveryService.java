package com.hrtoolkit.console.platform.auth;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.function.Supplier;

/** Unauthenticated login recovery; never grants secondary-operation access. */
public final class LoginPasswordRecoveryService {
    private final ToolkitConfig config;
    private final YamlConfigStore store;
    private final SecretHasher hasher;
    private final SessionService sessions;
    private final SecondaryUnlockService unlocks;
    private final Supplier<Instant> clock;
    private final SecureRandom random = new SecureRandom();
    private int failures;
    private Instant blockedUntil;
    private Grant grant;

    public LoginPasswordRecoveryService(ToolkitConfig config, YamlConfigStore store, SecretHasher hasher,
                                        SessionService sessions, SecondaryUnlockService unlocks,
                                        Supplier<Instant> clock) {
        this.config = config; this.store = store; this.hasher = hasher;
        this.sessions = sessions; this.unlocks = unlocks; this.clock = clock;
    }

    public synchronized String question(String username) {
        requireConfigured();
        requireAccount(username);
        return security().getSecurityQuestion();
    }

    public synchronized String verify(String username, String answer) {
        requireConfigured();
        Instant now = clock.get();
        if (blockedUntil != null && now.isBefore(blockedUntil)) {
            throw denied(429, "RECOVERY_RATE_LIMITED", "尝试过于频繁，请稍后再试");
        }
        if (blockedUntil != null) { failures = 0; blockedUntil = null; }
        ToolkitConfig.Security security = security();
        boolean accountMatches = same(config.getLogin().getUsername(), username);
        if (!accountMatches || answer == null
                || !hasher.matches(answer.trim(), security.getSecurityAnswerSalt(),
                security.getSecurityAnswerHash(), security.getIterations())) {
            if (++failures >= 5) {
                blockedUntil = now.plusSeconds(30);
                throw denied(429, "RECOVERY_RATE_LIMITED", "尝试过于频繁，请稍后再试");
            }
            throw denied(401, "INVALID_SECURITY_ANSWER", "用户名或安全问题答案错误");
        }
        byte[] bytes = new byte[32]; random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        grant = new Grant(token, username, security.getSecurityAnswerSalt(), security.getSecurityAnswerHash(),
                security.getSecurityQuestion(), now.plus(Duration.ofMinutes(5)));
        failures = 0;
        return token;
    }

    public synchronized void reset(String username, String token, String password, String confirmation) {
        requireConfigured();
        Grant current = grant;
        ToolkitConfig.Security security = security();
        if (current == null || !clock.get().isBefore(current.expiresAt)
                || !same(current.token, token) || !same(current.username, username)
                || !same(config.getLogin().getUsername(), username)
                || !same(current.answerSalt, security.getSecurityAnswerSalt())
                || !same(current.answerHash, security.getSecurityAnswerHash())
                || !same(current.question, security.getSecurityQuestion())) {
            throw denied(401, "INVALID_RESET_TOKEN", "验证已失效，请重新验证安全问题");
        }
        if (password == null || password.trim().isEmpty() || password.length() < 8 || password.length() > 256) {
            throw new IllegalArgumentException("新密码需要 8 至 256 位");
        }
        if (!password.equals(confirmation)) throw new IllegalArgumentException("两次输入的密码不一致");

        // Every store writer uses this monitor: no one can persist an uncommitted password.
        synchronized (store) {
            String previous = config.getLogin().getPassword();
            config.getLogin().setPassword(password);
            try {
                store.save(config);
            } catch (IOException exception) {
                config.getLogin().setPassword(previous);
                throw new IllegalStateException("工作台密码保存失败，请重试", exception);
            }
            sessions.replacePassword(password);
        }
        unlocks.revokeAll();
        grant = null;
    }

    private ToolkitConfig.Security security() { return config.getInitialization().getSecurity(); }

    private void requireConfigured() {
        ToolkitConfig.Security security = security();
        if (!"READY".equals(config.getInitializationState()) || blank(security.getSecurityQuestion())
                || blank(security.getSecurityAnswerSalt()) || blank(security.getSecurityAnswerHash())) {
            throw denied(409, "RECOVERY_NOT_CONFIGURED", "尚未设置安全问题，无法找回密码，请联系部署人员修改工具箱配置");
        }
    }

    private void requireAccount(String username) {
        if (!same(config.getLogin().getUsername(), username)) {
            throw denied(401, "RECOVERY_UNAVAILABLE", "账号不存在或尚未设置安全问题");
        }
    }

    private static boolean blank(String text) { return text == null || text.trim().isEmpty(); }
    private static boolean same(String left, String right) {
        return left != null && right != null && MessageDigest.isEqual(
                left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }
    private static RecoveryException denied(int status, String code, String message) {
        return new RecoveryException(status, code, message);
    }
    private static final class Grant {
        private final String token, username, answerSalt, answerHash, question;
        private final Instant expiresAt;
        private Grant(String token, String username, String salt, String hash, String question, Instant expiresAt) {
            this.token = token; this.username = username; this.answerSalt = salt; this.answerHash = hash;
            this.question = question; this.expiresAt = expiresAt;
        }
    }
    public static final class RecoveryException extends RuntimeException {
        private final int status;
        private final String code;
        private RecoveryException(int status, String code, String message) {
            super(message); this.status = status; this.code = code;
        }
        public int getStatus() { return status; }
        public String getCode() { return code; }
    }
}
