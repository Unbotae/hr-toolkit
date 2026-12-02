package com.hrtoolkit.console.platform.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class SessionService {
    private final String configuredUsername;
    private Predicate<String> passwordVerifier;
    private final Duration idleTimeout;
    private final Supplier<Instant> clock;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<String, Session>();

    public SessionService(String username, String password, Duration idleTimeout, Supplier<Instant> clock) {
        this(username, plainPassword(password), idleTimeout, clock);
    }

    static SessionService withPasswordVerifier(String username, Predicate<String> verifier,
                                               Duration idleTimeout, Supplier<Instant> clock) {
        return new SessionService(username, verifier, idleTimeout, clock);
    }

    private SessionService(String username, Predicate<String> verifier, Duration idleTimeout, Supplier<Instant> clock) {
        if (idleTimeout == null || idleTimeout.isZero() || idleTimeout.isNegative()) {
            throw new IllegalArgumentException("idleTimeout must be positive");
        }
        this.configuredUsername = username;
        this.passwordVerifier = verifier;
        this.idleTimeout = idleTimeout;
        this.clock = clock;
    }

    public synchronized Optional<Session> login(String username, String password) {
        boolean usernameMatches = constantTimeEquals(bytes(configuredUsername), bytes(username));
        boolean passwordMatches = passwordVerifier.test(password);
        if (!usernameMatches || !passwordMatches) {
            return Optional.empty();
        }
        Session session = new Session(randomToken(), randomToken(), configuredUsername, clock.get());
        sessions.put(session.getToken(), session);
        return Optional.of(session);
    }

    public Optional<Session> find(String token) {
        if (token == null || token.isEmpty()) {
            return Optional.empty();
        }
        Session session = sessions.get(token);
        if (session == null) {
            return Optional.empty();
        }
        Instant now = clock.get();
        if (session.getLastAccess().plus(idleTimeout).isBefore(now)) {
            sessions.remove(token, session);
            return Optional.empty();
        }
        session.touch(now);
        return Optional.of(session);
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    synchronized boolean verifies(String password) { return passwordVerifier.test(password); }
    void invalidateAll() { sessions.clear(); }

    public synchronized void replacePassword(String password) {
        passwordVerifier = plainPassword(password);
        sessions.clear();
    }

    public boolean isValidCsrf(Session session, String csrfToken) {
        return session != null && constantTimeEquals(bytes(session.getCsrfToken()), bytes(csrfToken));
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] bytes(String value) {
        return (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
    }

    private static Predicate<String> plainPassword(String password) {
        byte[] configured = bytes(password);
        return provided -> constantTimeEquals(configured, bytes(provided));
    }

    private static boolean constantTimeEquals(byte[] left, byte[] right) {
        return MessageDigest.isEqual(left, right);
    }
}
