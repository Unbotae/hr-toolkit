package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import static org.assertj.core.api.Assertions.*;

class PersonalUnlockServiceTest {
    private static final String INITIAL = "fixture-initial-123";
    private static final String CHANGED = "fixture-changed-456";
    private static final String SECONDARY = "fixture-secondary-789";
    private static final Duration TTL = Duration.ofMinutes(2);
    @TempDir Path directory;
    private ToolkitDatabase database;
    private AccountService accounts;
    private CenterSessionService sessions;
    private PersonalUnlockService unlocks;
    private String admin;
    private String alice;
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-01T00:00:00Z"));
    private String sessionOne;
    private String sessionTwo;

    @BeforeEach void setup() throws Exception {
        database = new ToolkitDatabase(directory);
        database.transaction(c -> { try (Statement s = c.createStatement()) { s.executeUpdate("INSERT INTO nodes(id,display_name) VALUES ('node-a','fixture-node')"); } return null; });
        accounts = new AccountService(new JdbcAccountRepository(database), new SecretHasher(), ignored -> { });
        admin = accounts.initializeAdministrator("administrator", INITIAL).getId();
        accounts.changeLoginPassword(admin, INITIAL, CHANGED);
        accounts.setSecondaryPassword(admin, CHANGED, SECONDARY);
        alice = accounts.createOperator(admin, "alice", INITIAL, set("node-a"), set("logs.read")).getId();
        accounts.changeLoginPassword(alice, INITIAL, CHANGED);
        accounts.setSecondaryPassword(alice, CHANGED, SECONDARY);
        sessions = CenterSessionService.accountBacked(accounts, Duration.ofMinutes(20), now::get);
        sessionOne = sessions.login("alice", CHANGED).getToken();
        sessionTwo = sessions.login("alice", CHANGED).getToken();
        unlocks = new PersonalUnlockService(accounts, sessions, TTL, 4, 8, now::get);
    }

    @AfterEach void close() throws Exception { if (database != null) database.close(); }

    @Test void grantsBindAccountSessionAndWindowWithoutGlobalUnlock() {
        PersonalUnlockService.Grant one = issue(sessionOne, "window-a");
        PersonalUnlockService.Grant two = issue(sessionOne, "window-b");
        PersonalUnlockService.Grant three = issue(sessionTwo, "window-a");
        assertThat(one.getSecret()).hasSize(43).isNotEqualTo(two.getSecret()).isNotEqualTo(three.getSecret());
        assertThat(one.getExpiresAt()).isEqualTo(now.get().plus(TTL));
        assertThat(valid(sessionOne, "window-a", one.getSecret())).isTrue();
        assertThat(valid(sessionOne, "window-b", one.getSecret())).isFalse();
        assertThat(valid(sessionTwo, "window-a", one.getSecret())).isFalse();
        assertThat(unlocks.verify(admin, sessionOne, "window-a", one.getSecret(), ignored -> true)).isFalse();
        assertThat(valid(sessionOne, "window-b", two.getSecret())).isTrue();
        assertThat(valid(sessionTwo, "window-a", three.getSecret())).isTrue();
    }

    @Test void anotherAccountSessionCannotIssueOrUseSomeoneElsesProof() {
        String adminSession = sessions.login("administrator", CHANGED).getToken();
        PersonalUnlockService.Grant grant = issue(sessionOne, "window-a");
        assertThat(unlocks.verify(admin, adminSession, "window-a", grant.getSecret(), ignored -> true)).isFalse();
        assertThatThrownBy(() -> unlocks.issue(alice, adminSession, "window-a", SECONDARY, ignored -> true)).isInstanceOf(SecurityException.class);
    }

    @Test void wrongProofMissingSessionAndDeniedAuthorizationCannotIssue() {
        assertThatThrownBy(() -> unlocks.issue(alice, sessionOne, "window-a", "wrong", ignored -> true)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> unlocks.issue(alice, "missing", "window-a", SECONDARY, ignored -> true)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> unlocks.issue(alice, sessionOne, "window-a", SECONDARY, ignored -> false)).isInstanceOf(SecurityException.class);
        PersonalUnlockService.Grant grant = issue(sessionOne, "window-a");
        assertThat(valid(sessionOne, "window-a", "wrong-grant")).isFalse();
        assertThat(unlocks.verify(alice, sessionOne, "window-a", grant.getSecret(), ignored -> false)).isFalse();
    }

    @Test void expiryIsAbsoluteDoesNotSlideAndCleanupFreesCapacity() {
        unlocks = new PersonalUnlockService(accounts, sessions, TTL, 1, 1, now::get);
        PersonalUnlockService.Grant grant = issue(sessionOne, "window-a");
        now.set(now.get().plusSeconds(119));
        assertThat(valid(sessionOne, "window-a", grant.getSecret())).isTrue();
        now.set(now.get().plusSeconds(1));
        assertThat(unlocks.cleanupExpired()).isEqualTo(1);
        assertThat(valid(sessionOne, "window-a", grant.getSecret())).isFalse();
        assertThat(issue(sessionTwo, "window-a").getSecret()).isNotEmpty();
    }

    @Test void resetAndSetupAgainNeverRevivesOldGrantEvenWithSameSecondaryPassword() {
        PersonalUnlockService.Grant grant = issue(sessionOne, "window-a");
        long revision = accounts.get(alice).getSecurityRevision();
        accounts.resetSecondaryPassword(admin, alice);
        accounts.setSecondaryPassword(alice, CHANGED, SECONDARY);
        assertThat(accounts.get(alice).getSecurityRevision()).isGreaterThan(revision);
        assertThat(valid(sessionOne, "window-a", grant.getSecret())).isFalse();
        assertThat(valid(sessionOne, "window-a", issue(sessionOne, "window-a").getSecret())).isTrue();
    }

    @Test void loginResetAndChangeAlsoInvalidateGrantWithoutChangingSecondary() {
        PersonalUnlockService.Grant grant = issue(sessionOne, "window-a");
        accounts.resetLoginPassword(admin, alice, INITIAL);
        accounts.changeLoginPassword(alice, INITIAL, CHANGED);
        assertThat(accounts.verifySecondary(alice, SECONDARY)).isTrue();
        assertThat(valid(sessionOne, "window-a", grant.getSecret())).isFalse();
    }

    @Test void logoutDisableReEnableDenyGrantsWhileFeatureEditsKeepSessionSnapshot() {
        PersonalUnlockService.Grant first = issue(sessionOne, "window-a");
        PersonalUnlockService.Grant second = issue(sessionTwo, "window-a");
        sessions.logout(sessionOne);
        assertThat(valid(sessionOne, "window-a", first.getSecret())).isFalse();
        assertThat(valid(sessionTwo, "window-a", second.getSecret())).isTrue();
        accounts.disable(admin, alice);
        accounts.reEnable(admin, alice);
        assertThat(valid(sessionTwo, "window-a", second.getSecret())).isFalse();
        sessionTwo = sessions.login("alice", CHANGED).getToken();
        PersonalUnlockService.Grant third = issue(sessionTwo, "window-a");
        accounts.replaceGrants(admin, alice, set("node-a"), set());
        assertThat(valid(sessionTwo, "window-a", third.getSecret())).isTrue();
    }

    @Test void capacitiesAreBoundedAndReissueOnlyReplacesTheSameContext() {
        unlocks = new PersonalUnlockService(accounts, sessions, TTL, 1, 2, now::get);
        PersonalUnlockService.Grant old = issue(sessionOne, "window-a");
        issue(sessionOne, "window-b");
        PersonalUnlockService.Grant replacement = issue(sessionOne, "window-a");
        assertThat(valid(sessionOne, "window-a", old.getSecret())).isFalse();
        assertThat(valid(sessionOne, "window-a", replacement.getSecret())).isTrue();
        assertThatThrownBy(() -> issue(sessionOne, "window-c")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> issue(sessionTwo, "window-a")).isInstanceOf(IllegalStateException.class);
        assertThat(unlocks.revokeSession(sessionOne)).isEqualTo(2);
        assertThat(issue(sessionTwo, "window-a").getSecret()).isNotEmpty();
    }

    @Test void explicitWindowAndAccountRevocationDoNotUnlockOtherContexts() {
        PersonalUnlockService.Grant first = issue(sessionOne, "window-a");
        PersonalUnlockService.Grant second = issue(sessionOne, "window-b");
        assertThat(unlocks.revokeWindow(alice, sessionOne, "window-a")).isEqualTo(1);
        assertThat(valid(sessionOne, "window-a", first.getSecret())).isFalse();
        assertThat(valid(sessionOne, "window-b", second.getSecret())).isTrue();
        assertThat(unlocks.revokeAccount(alice)).isEqualTo(1);
        assertThat(valid(sessionOne, "window-b", second.getSecret())).isFalse();
    }

    @Test void resetBetweenProofAndPublicationRejectsStaleIssuance() throws Exception {
        JdbcAccountRepository jdbc = new JdbcAccountRepository(database);
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch proofComplete = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AccountService delayedAccounts = new AccountService(new AccountRepository() {
            @Override public <T> T transact(Function<Session, T> work) {
                T result = jdbc.transact(work);
                if (calls.incrementAndGet() == 2) {
                    proofComplete.countDown();
                    try { if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timeout"); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                }
                return result;
            }
        }, new SecretHasher(), ignored -> { });
        PersonalUnlockService delayed = new PersonalUnlockService(delayedAccounts, sessions, TTL, 4, 8, now::get);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> issuing = pool.submit(() -> delayed.issue(alice, sessionOne, "window-a", SECONDARY, ignored -> true));
            assertThat(proofComplete.await(10, TimeUnit.SECONDS)).isTrue();
            accounts.resetSecondaryPassword(admin, alice);
            accounts.setSecondaryPassword(alice, CHANGED, SECONDARY);
            resume.countDown();
            assertThatThrownBy(() -> issuing.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(SecurityException.class);
        } finally { resume.countDown(); pool.shutdownNow(); }
    }

    @Test void authorizationCallbackResetCannotValidateAStaleGrant() {
        PersonalUnlockService.Grant grant = issue(sessionOne, "window-a");
        assertThat(unlocks.verify(alice, sessionOne, "window-a", grant.getSecret(), ignored -> {
            accounts.resetSecondaryPassword(admin, alice);
            accounts.setSecondaryPassword(alice, CHANGED, SECONDARY);
            return true;
        })).isFalse();
    }

    @Test void invalidLimitsAndIdentifiersAreRejected() {
        assertThatThrownBy(() -> new PersonalUnlockService(accounts, sessions, Duration.ZERO, 1, 1, now::get)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PersonalUnlockService(accounts, sessions, TTL, 0, 1, now::get)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> unlocks.issue(alice, sessionOne, " ", SECONDARY, ignored -> true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(unlocks.verify(alice, sessionOne, "window-a", null, ignored -> true)).isFalse();
    }

    private PersonalUnlockService.Grant issue(String session, String window) {
        return unlocks.issue(alice, session, window, SECONDARY, ignored -> true);
    }
    private boolean valid(String session, String window, String secret) {
        return unlocks.verify(alice, session, window, secret, ignored -> true);
    }
    private static Set<String> set(String... values) { return new HashSet<>(Arrays.asList(values)); }
}
