package com.hrtoolkit.console.platform.auth;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

public final class SecondaryUnlockService {
    private final ToolkitConfig.Security security;
    private final SecretHasher hasher;
    private final Supplier<Instant> clock;
    private final int maxFailures;
    private final Duration cooldown;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentMap<String, GrantState> grants = new ConcurrentHashMap<String, GrantState>();
    private final ConcurrentMap<String, FailureState> failures = new ConcurrentHashMap<String, FailureState>();

    public SecondaryUnlockService(ToolkitConfig.Security security, SecretHasher hasher,
                                  Supplier<Instant> clock) {
        this(security, hasher, clock, 5, Duration.ofSeconds(30));
    }

    SecondaryUnlockService(ToolkitConfig.Security security, SecretHasher hasher,
                           Supplier<Instant> clock, int maxFailures, Duration cooldown) {
        if (maxFailures < 1 || cooldown == null || cooldown.isNegative() || cooldown.isZero()) {
            throw new IllegalArgumentException("解锁冷却配置无效");
        }
        this.security = security;
        this.hasher = hasher;
        this.clock = clock;
        this.maxFailures = maxFailures;
        this.cooldown = cooldown;
    }

    public UnlockGrant unlock(Session session, String windowId, String password) {
        requireSessionAndWindow(session, windowId);
        Instant now = clock.get();
        FailureState failure = failures.get(session.getToken());
        if (failure != null && failure.blockedUntil != null && now.isBefore(failure.blockedUntil)) {
            throw new UnlockDeniedException("尝试过于频繁，请稍后再试", true);
        }

        if (!hasher.matches(password, security.getSecondaryPasswordSalt(),
                security.getSecondaryPasswordHash(), security.getIterations())) {
            int attempts = failure == null || failure.blockedUntil != null
                    ? 1 : failure.attempts + 1;
            if (attempts >= maxFailures) {
                failures.put(session.getToken(), new FailureState(attempts, now.plus(cooldown)));
                throw new UnlockDeniedException("尝试过于频繁，请稍后再试", true);
            }
            failures.put(session.getToken(), new FailureState(attempts, null));
            throw new UnlockDeniedException("二级密码错误", false);
        }

        failures.remove(session.getToken());
        return grantAuthenticatedWindow(session, windowId);
    }

    public UnlockGrant grantAuthenticatedWindow(Session session, String windowId) {
        requireSessionAndWindow(session, windowId);
        lock(session, windowId);
        String token = randomToken();
        grants.put(token, new GrantState(token, session.getToken(), windowId));
        return new UnlockGrant(token);
    }

    public boolean isUnlocked(Session session, String windowId, String token) {
        if (session == null || blank(windowId) || blank(token)) {
            return false;
        }
        GrantState state = grants.get(token);
        return state != null
                && constantTimeEquals(token, state.token)
                && constantTimeEquals(session.getToken(), state.sessionToken)
                && constantTimeEquals(windowId, state.windowId);
    }

    public void lock(Session session, String windowId) {
        if (session == null || blank(windowId)) {
            return;
        }
        for (Map.Entry<String, GrantState> entry : grants.entrySet()) {
            GrantState state = entry.getValue();
            if (constantTimeEquals(session.getToken(), state.sessionToken)
                    && constantTimeEquals(windowId, state.windowId)) {
                grants.remove(entry.getKey(), state);
            }
        }
    }

    public void revokeSession(String sessionToken) {
        if (blank(sessionToken)) {
            return;
        }
        failures.remove(sessionToken);
        for (Map.Entry<String, GrantState> entry : grants.entrySet()) {
            GrantState state = entry.getValue();
            if (constantTimeEquals(sessionToken, state.sessionToken)) {
                grants.remove(entry.getKey(), state);
            }
        }
    }

    public void revokeAll() {
        grants.clear();
        failures.clear();
    }

    private static void requireSessionAndWindow(Session session, String windowId) {
        if (session == null) {
            throw new IllegalArgumentException("登录会话无效");
        }
        if (blank(windowId) || windowId.length() > 128) {
            throw new IllegalArgumentException("浏览器窗口标识无效");
        }
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean constantTimeEquals(String left, String right) {
        return MessageDigest.isEqual(bytes(left), bytes(right));
    }

    private static byte[] bytes(String value) {
        return (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
    }

    private static boolean blank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static final class GrantState {
        private final String token;
        private final String sessionToken;
        private final String windowId;

        private GrantState(String token, String sessionToken, String windowId) {
            this.token = token;
            this.sessionToken = sessionToken;
            this.windowId = windowId;
        }
    }

    private static final class FailureState {
        private final int attempts;
        private final Instant blockedUntil;

        private FailureState(int attempts, Instant blockedUntil) {
            this.attempts = attempts;
            this.blockedUntil = blockedUntil;
        }
    }

    public static final class UnlockGrant {
        private final String token;

        private UnlockGrant(String token) {
            this.token = token;
        }

        public String getToken() {
            return token;
        }
    }

    public static final class UnlockDeniedException extends RuntimeException {
        private final boolean rateLimited;

        private UnlockDeniedException(String message, boolean rateLimited) {
            super(message);
            this.rateLimited = rateLimited;
        }

        public boolean isRateLimited() {
            return rateLimited;
        }
    }
}
