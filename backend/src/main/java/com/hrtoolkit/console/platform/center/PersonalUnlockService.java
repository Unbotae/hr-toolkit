package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountState;
import com.hrtoolkit.console.platform.accounts.AccountView;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Short-lived personal proof, not an account/session-wide unlocked flag or a business
 * authorization. Issuance and verification require a trusted action-authorization predicate.
 * Account and session checks run outside the cache monitor.
 */
public final class PersonalUnlockService {
    /** Sensitive response: deliver only to its requesting window; never log or persist it. */
    public static final class Grant {
        private final String secret;
        private final Instant expiresAt;
        private Grant(String secret, Instant expiresAt) { this.secret = secret; this.expiresAt = expiresAt; }
        public String getSecret() { return secret; }
        public Instant getExpiresAt() { return expiresAt; }
    }

    /** Internal proof of the exact cached grant, bound to its account security revision. */
    static final class VerifiedGrant {
        private final String key;
        private final Record record;

        private VerifiedGrant(String key, Record record) {
            this.key = key;
            this.record = record;
        }

        long getSecurityRevision() { return record.revision; }
    }

    private static final class Record {
        final String accountId;
        final String sessionFingerprint;
        final String windowId;
        final long revision;
        final Instant expiresAt;
        Record(String accountId, String sessionFingerprint, String windowId, long revision, Instant expiresAt) {
            this.accountId = accountId;
            this.sessionFingerprint = sessionFingerprint;
            this.windowId = windowId;
            this.revision = revision;
            this.expiresAt = expiresAt;
        }
        boolean contextMatches(String account, String session, String window) {
            return accountId.equals(account) && sessionFingerprint.equals(session) && windowId.equals(window);
        }
    }

    private final AccountService accounts;
    private final CenterSessionService sessions;
    private final Duration ttl;
    private final int maxSessions;
    private final int maxGrants;
    private final Supplier<Instant> clock;
    private final SecureRandom random = new SecureRandom();
    // Store only fingerprints of grant and session secrets, never the secondary password.
    private final Map<String, Record> grants = new LinkedHashMap<>();

    /** Limits bound this cache's tracked sessions/grants, not CenterSessionService's session store. */
    public PersonalUnlockService(AccountService accounts, CenterSessionService sessions, Duration ttl,
                                 int maxSessions, int maxGrants, Supplier<Instant> clock) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (ttl.isNegative() || ttl.isZero() || maxSessions <= 0 || maxGrants <= 0)
            throw new IllegalArgumentException("Positive unlock TTL and cache limits required");
        this.maxSessions = maxSessions;
        this.maxGrants = maxGrants;
    }

    /**
     * The account ID is checked against the authenticated session. Authorization must be
     * side-effect-free and may be invoked more than once. A reset during proof validation
     * rejects issuance; a later reset invalidates the revision-bound grant on every use.
     */
    public Grant issue(String accountId, String sessionToken, String windowId, String secondarySecret,
                       Predicate<String> authorized) {
        requireContext(accountId, sessionToken, windowId);
        Objects.requireNonNull(authorized, "authorized");
        cleanupExpired();
        AccountView before = snapshot(accountId, sessionToken);
        if (!authorized.test(accountId) || !accounts.verifySecondary(accountId, secondarySecret))
            throw denied();
        if (snapshot(accountId, sessionToken).getSecurityRevision() != before.getSecurityRevision()) throw denied();
        if (!current(accountId, sessionToken, before.getSecurityRevision(), authorized)) throw denied();

        String sessionKey = fingerprint(sessionToken);
        String secret;
        String key;
        Record record;
        synchronized (this) {
            cleanupExpired();
            Record previous = null;
            Set<String> trackedSessions = new HashSet<>();
            for (Record existing : grants.values()) {
                trackedSessions.add(existing.sessionFingerprint);
                if (existing.contextMatches(accountId, sessionKey, windowId)) previous = existing;
            }
            if (previous == null && (grants.size() >= maxGrants
                    || !trackedSessions.contains(sessionKey) && trackedSessions.size() >= maxSessions))
                throw new IllegalStateException("Unlock capacity reached");
            if (previous != null) {
                Record replaced = previous;
                grants.values().removeIf(value -> value == replaced);
            }
            do { secret = randomSecret(); key = fingerprint(secret); } while (grants.containsKey(key));
            record = new Record(accountId, sessionKey, windowId, before.getSecurityRevision(), clock.get().plus(ttl));
            grants.put(key, record);
        }
        try {
            if (!current(accountId, sessionToken, record.revision, authorized)) throw denied();
            synchronized (this) {
                if (grants.get(key) != record || expired(record, clock.get())) throw denied();
            }
            return new Grant(secret, record.expiresAt);
        } catch (RuntimeException | Error failure) {
            remove(key, record);
            throw failure;
        }
    }

    /**
     * Point-in-time proof check only. Caller must still perform capability/risk checks and
     * atomic task admission. This is not atomic with a later external business operation.
     */
    public boolean verify(String accountId, String sessionToken, String windowId, String grantSecret,
                          Predicate<String> authorized) {
        return verifyGrant(accountId, sessionToken, windowId, grantSecret, authorized).isPresent();
    }

    Optional<VerifiedGrant> verifyGrant(String accountId, String sessionToken, String windowId, String grantSecret,
                                        Predicate<String> authorized) {
        Objects.requireNonNull(authorized, "authorized");
        if (!identifier(accountId) || !identifier(sessionToken) || !identifier(windowId)
                || grantSecret == null || grantSecret.length() != 43) return Optional.empty();
        String key = fingerprint(grantSecret);
        Record record;
        synchronized (this) { cleanupExpired(); record = grants.get(key); }
        if (record == null || !record.contextMatches(accountId, fingerprint(sessionToken), windowId)) {
            return Optional.empty();
        }
        if (!current(accountId, sessionToken, record.revision, authorized)) {
            remove(key, record);
            return Optional.empty();
        }
        VerifiedGrant verified = new VerifiedGrant(key, record);
        return isCurrent(verified) ? Optional.of(verified) : Optional.empty();
    }

    /** Cache-only check for a caller already checking security revision under the account lock. */
    synchronized boolean isCurrent(VerifiedGrant verified) {
        return grants.get(verified.key) == verified.record && !expired(verified.record, clock.get());
    }

    /** Absolute expiry; cleanup deliberately does NOT touch sessions and refresh their idle timers. */
    public synchronized int cleanupExpired() {
        Instant now = clock.get();
        int before = grants.size();
        grants.values().removeIf(value -> expired(value, now));
        return before - grants.size();
    }

    /** Integrate on logout to promptly free cache space; verification also checks the real session. */
    public synchronized int revokeSession(String sessionToken) {
        if (!identifier(sessionToken)) return 0;
        String key = fingerprint(sessionToken);
        return removeMatching(value -> value.sessionFingerprint.equals(key));
    }

    public synchronized int revokeWindow(String accountId, String sessionToken, String windowId) {
        if (!identifier(accountId) || !identifier(sessionToken) || !identifier(windowId)) return 0;
        String key = fingerprint(sessionToken);
        return removeMatching(value -> value.contextMatches(accountId, key, windowId));
    }

    public synchronized int revokeAccount(String accountId) {
        return removeMatching(value -> value.accountId.equals(accountId));
    }

    private int removeMatching(Predicate<Record> predicate) {
        int before = grants.size();
        grants.values().removeIf(predicate);
        return before - grants.size();
    }

    private synchronized void remove(String key, Record expected) {
        if (grants.get(key) == expected) grants.remove(key);
    }

    private boolean current(String accountId, String sessionToken, long revision, Predicate<String> authorized) {
        try {
            if (snapshot(accountId, sessionToken).getSecurityRevision() != revision || !authorized.test(accountId)) return false;
            return snapshot(accountId, sessionToken).getSecurityRevision() == revision;
        } catch (SecurityException denied) { return false; }
    }

    private AccountView snapshot(String accountId, String sessionToken) {
        CenterSessionService.Session session = sessions.findWithoutActivity(sessionToken).orElseThrow(PersonalUnlockService::denied);
        if (!session.getAccountId().equals(accountId)) throw denied();
        AccountView account;
        try { account = accounts.get(accountId); }
        catch (IllegalArgumentException missing) { throw denied(); }
        if (account.getState() != AccountState.ACTIVE || account.isLoginResetRequired() || account.isSecondaryResetRequired()) throw denied();
        return account;
    }

    private static boolean expired(Record record, Instant now) { return !now.isBefore(record.expiresAt); }
    private static SecurityException denied() { return new SecurityException("Personal unlock denied"); }
    private static boolean identifier(String value) {
        return value != null && !value.isEmpty() && value.length() <= 256 && value.equals(value.trim());
    }
    private static void requireContext(String account, String session, String window) {
        if (!identifier(account) || !identifier(session) || !identifier(window)) throw new IllegalArgumentException("Invalid unlock context");
    }

    private String randomSecret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String fingerprint(String value) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
}
