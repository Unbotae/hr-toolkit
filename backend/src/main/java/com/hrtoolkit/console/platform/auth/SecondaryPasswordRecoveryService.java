package com.hrtoolkit.console.platform.auth;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

public final class SecondaryPasswordRecoveryService {
    private final ToolkitConfig config;
    private final YamlConfigStore store;
    private final SecretHasher hasher;
    private final SecondaryUnlockService unlocks;
    private final Supplier<Instant> clock;
    private final int maxFailures;
    private final Duration cooldown;
    private final ConcurrentMap<String, FailureState> failures = new ConcurrentHashMap<String, FailureState>();

    public SecondaryPasswordRecoveryService(ToolkitConfig config, YamlConfigStore store,
                                            SecretHasher hasher, SecondaryUnlockService unlocks,
                                            Supplier<Instant> clock) {
        this(config, store, hasher, unlocks, clock, 5, Duration.ofSeconds(30));
    }

    SecondaryPasswordRecoveryService(ToolkitConfig config, YamlConfigStore store,
                                     SecretHasher hasher, SecondaryUnlockService unlocks,
                                     Supplier<Instant> clock, int maxFailures, Duration cooldown) {
        this.config = config;
        this.store = store;
        this.hasher = hasher;
        this.unlocks = unlocks;
        this.clock = clock;
        this.maxFailures = maxFailures;
        this.cooldown = cooldown;
    }

    public String question() {
        String question = config.getInitialization().getSecurity().getSecurityQuestion();
        if (question == null || question.trim().isEmpty()) {
            throw new IllegalStateException("未配置安全问题");
        }
        return question;
    }

    public synchronized void reset(Session session, String answer,
                                   String newPassword, String confirmation) {
        if (session == null) {
            throw new IllegalArgumentException("登录会话无效");
        }
        validatePassword(newPassword, confirmation);
        Instant now = clock.get();
        FailureState failure = failures.get(session.getToken());
        if (failure != null && failure.blockedUntil != null && now.isBefore(failure.blockedUntil)) {
            throw new RecoveryDeniedException("尝试过于频繁，请稍后再试", true);
        }

        ToolkitConfig.Security security = config.getInitialization().getSecurity();
        if (!hasher.matches(answer == null ? null : answer.trim(), security.getSecurityAnswerSalt(),
                security.getSecurityAnswerHash(), security.getIterations())) {
            int attempts = failure == null || failure.blockedUntil != null ? 1 : failure.attempts + 1;
            if (attempts >= maxFailures) {
                failures.put(session.getToken(), new FailureState(attempts, now.plus(cooldown)));
                throw new RecoveryDeniedException("尝试过于频繁，请稍后再试", true);
            }
            failures.put(session.getToken(), new FailureState(attempts, null));
            throw new RecoveryDeniedException("安全问题答案错误", false);
        }

        String oldSalt = security.getSecondaryPasswordSalt();
        String oldHash = security.getSecondaryPasswordHash();
        int oldIterations = security.getIterations();
        SecretHasher.HashedSecret replacement = hasher.hash(newPassword);
        security.setSecondaryPasswordSalt(replacement.getSalt());
        security.setSecondaryPasswordHash(replacement.getHash());
        security.setIterations(replacement.getIterations());
        try {
            store.save(config);
        } catch (IOException exception) {
            security.setSecondaryPasswordSalt(oldSalt);
            security.setSecondaryPasswordHash(oldHash);
            security.setIterations(oldIterations);
            throw new IllegalStateException("二级密码保存失败", exception);
        }
        failures.remove(session.getToken());
        unlocks.revokeSession(session.getToken());
    }

    private static void validatePassword(String password, String confirmation) {
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("二级密码不能为空");
        }
        if (password.length() < 8) {
            throw new IllegalArgumentException("二级密码至少需要 8 位");
        }
        if (!password.equals(confirmation)) {
            throw new IllegalArgumentException("两次输入的二级密码不一致");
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

    public static final class RecoveryDeniedException extends RuntimeException {
        private final boolean rateLimited;

        private RecoveryDeniedException(String message, boolean rateLimited) {
            super(message);
            this.rateLimited = rateLimited;
        }

        public boolean isRateLimited() {
            return rateLimited;
        }
    }
}
