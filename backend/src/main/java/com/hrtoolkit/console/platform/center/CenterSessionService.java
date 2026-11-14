package com.hrtoolkit.console.platform.center;

import java.nio.charset.StandardCharsets;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountService.SessionAuthorization;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/** Browser sessions only. Node machine identity and window unlock grants are separate. */
public final class CenterSessionService {
    public static final class LoginIdentity {
        private final String accountId;
        private final long revision;
        private final SessionAuthorization authorization;
        public LoginIdentity(String accountId, long revision) {
            this.accountId = Objects.requireNonNull(accountId, "accountId");
            this.revision = revision;
            this.authorization = null;
        }
        private LoginIdentity(SessionAuthorization authorization) {
            this.accountId = authorization.getAccountId();
            this.revision = authorization.getLoginRevision();
            this.authorization = authorization;
        }
    }

    public static final class Session {
        private final String token;
        private final String csrfToken;
        private final String accountId;
        private long loginRevision;
        private volatile SessionAuthorization authorization;
        private Instant lastAccess;

        private Session(String token, String csrfToken, String accountId, long loginRevision, SessionAuthorization authorization, Instant now) {
            this.token = token;
            this.csrfToken = csrfToken;
            this.accountId = accountId;
            this.loginRevision = loginRevision;
            this.authorization = authorization;
            this.lastAccess = now;
        }

        public String getToken() { return token; }
        public String getCsrfToken() { return csrfToken; }
        public String getAccountId() { return accountId; }
        /** Fails closed for generic compatibility sessions without an account proof. */
        public SessionAuthorization getAuthorization() {
            if (authorization == null) throw new SecurityException("Trusted login authorization required");
            return authorization;
        }
    }

    private AccountService accountPolicy;
    private final BiFunction<String, String, LoginIdentity> authenticator;
    private final ToLongFunction<String> loginRevision;
    private final boolean revisionChecked;
    private final Predicate<String> accountActive;
    private final Duration idle;
    private final Supplier<Instant> clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new LinkedHashMap<>();

    /** Production composition must share ONE AccountService instance with routes/admission. */
    public static CenterSessionService accountBacked(AccountService accounts, Duration idle, Supplier<Instant> clock) {
        Objects.requireNonNull(accounts, "accounts");
        CenterSessionService service = new CenterSessionService((name, password) ->
                new LoginIdentity(accounts.authenticateForSession(name, password)), id -> true, id -> 0, idle, clock, true);
        service.accountPolicy = accounts;
        return service;
    }

    /** Compatibility session-only API: produces no business authorization. */
    public CenterSessionService(BiFunction<String, String, String> authenticator,
                                Predicate<String> accountActive, Duration idle, Supplier<Instant> clock) {
        this((name, password) -> new LoginIdentity(authenticator.apply(name, password), 0),
                accountActive, account -> 0, idle, clock, false);
        Objects.requireNonNull(authenticator, "authenticator");
    }

    /** Compatibility revision/idle service only; no per-login business authorization is issued. */
    public static CenterSessionService revisionChecked(BiFunction<String, String, LoginIdentity> authenticator,
            Predicate<String> accountActive, ToLongFunction<String> revision, Duration idle, Supplier<Instant> clock) {
        return new CenterSessionService(authenticator, accountActive, revision, idle, clock, true);
    }

    private CenterSessionService(BiFunction<String, String, LoginIdentity> authenticator,
            Predicate<String> accountActive, ToLongFunction<String> revision, Duration idle,
            Supplier<Instant> clock, boolean revisionChecked) {
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
        this.accountActive = Objects.requireNonNull(accountActive, "accountActive");
        this.loginRevision = Objects.requireNonNull(revision, "revision");
        this.revisionChecked = revisionChecked;
        this.idle = Objects.requireNonNull(idle, "idle");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (idle.isZero() || idle.isNegative()) throw new IllegalArgumentException("idle timeout must be positive");
    }

    public Session login(String username, String password) {
        LoginIdentity proof = authenticator.apply(username, password);
        if (proof == null || proof.accountId.trim().isEmpty() || !validProof(proof.accountId, proof.revision, proof.authorization))
            throw new SecurityException("Invalid credentials or inactive account");
        synchronized (this) {
            expireIdle();
            // Admission is checked again after password verification, which may be slow.
            if (!validProof(proof.accountId, proof.revision, proof.authorization)) throw new SecurityException("Stale login proof");
            if (sessions.size() >= 10000) throw new IllegalStateException("Session capacity reached");
            Session session = new Session(token(), token(), proof.accountId, proof.revision, proof.authorization, clock.get());
            sessions.put(session.token, session);
            if (!validProof(proof.accountId, proof.revision, proof.authorization)) {
                sessions.remove(session.token);
                throw new SecurityException("Stale login proof");
            }
            return session;
        }
    }

    public synchronized Optional<Session> find(String token) {
        return find(token, true);
    }

    synchronized Optional<Session> findWithoutActivity(String token) {
        return find(token, false);
    }

    private Optional<Session> find(String token, boolean recordActivity) {
        Session session = sessions.get(token);
        if (session == null) return Optional.empty();
        Instant now = clock.get();
        if (expired(session, now) || !validProof(session.accountId, session.loginRevision, session.authorization)) {
            sessions.remove(token);
            return Optional.empty();
        }
        if (recordActivity) session.lastAccess = now;
        return Optional.of(session);
    }

    public synchronized void logout(String token) { sessions.remove(token); }

    public synchronized void revokeAccount(String accountId) {
        sessions.values().removeIf(session -> session.accountId.equals(accountId));
    }

    public synchronized void revokeAccountExcept(String accountId, Session current) {
        if (current == null || sessions.get(current.token) != current || !current.accountId.equals(accountId))
            throw new SecurityException("Current authenticated session required");
        sessions.values().removeIf(session -> session != current && session.accountId.equals(accountId));
    }

    /** Trusted self-password-change callback; never accept a browser-supplied revision. */
    public synchronized boolean refreshLoginRevision(Session session, long committedRevision) {
        if (session == null || sessions.get(session.token) != session || expired(session, clock.get())) return false;
        if (accountPolicy != null) {
            try {
                SessionAuthorization refreshed = accountPolicy.refreshSessionAuthorization(session.authorization, committedRevision);
                if (!accountPolicy.isSessionCurrent(refreshed)) throw new SecurityException("Stale session revision");
                session.authorization = refreshed;
                session.loginRevision = committedRevision;
                return true;
            } catch (SecurityException stale) {
                sessions.remove(session.token);
                return false;
            }
        }
        if (!revisionChecked) return accountActive.test(session.accountId);
        if (committedRevision <= 0 || committedRevision < session.loginRevision
                || !validProof(session.accountId, committedRevision, null)) {
            sessions.remove(session.token);
            return false;
        }
        session.loginRevision = committedRevision;
        return true;
    }

    public synchronized boolean verifyCsrf(Session session, String csrfToken) {
        return session != null && csrfToken != null && sessions.get(session.token) == session
                && !expired(session, clock.get()) && validProof(session.accountId, session.loginRevision, session.authorization)
                && MessageDigest.isEqual(session.csrfToken.getBytes(StandardCharsets.UTF_8),
                        csrfToken.getBytes(StandardCharsets.UTF_8));
    }

    public synchronized int expireIdle() {
        Instant now = clock.get();
        int removed = 0;
        Iterator<Session> iterator = sessions.values().iterator();
        while (iterator.hasNext()) {
            Session session = iterator.next();
            if (expired(session, now)) { iterator.remove(); removed++; }
        }
        return removed;
    }

    private boolean expired(Session session, Instant now) {
        return !now.isBefore(session.lastAccess.plus(idle));
    }

    private boolean validProof(String accountId, long proofRevision, SessionAuthorization authorization) {
        if (accountPolicy != null) return accountPolicy.isSessionCurrent(authorization);
        return accountActive.test(accountId) && (!revisionChecked
                || proofRevision > 0 && loginRevision.applyAsLong(accountId) == proofRevision);
    }

    private String token() {
        byte[] value = new byte[32];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
}
