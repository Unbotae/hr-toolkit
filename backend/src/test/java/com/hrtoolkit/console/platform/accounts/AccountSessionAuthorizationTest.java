package com.hrtoolkit.console.platform.accounts;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.center.CenterSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import static org.assertj.core.api.Assertions.*;

class AccountSessionAuthorizationTest {
    private static final String INITIAL = "fixture-initial-123";
    private static final String CHANGED = "fixture-changed-456";
    private static final String SECONDARY = "fixture-secondary-789";
    private InMemoryAccountRepository repository;
    private AccountService accounts;
    private String admin;
    private String alice;
    private CenterSessionService sessions;

    @BeforeEach void setup() {
        repository = new InMemoryAccountRepository();
        accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
        admin = accounts.initializeAdministrator("administrator", INITIAL).getId();
        ready(admin);
        alice = accounts.createOperator(admin, "alice", INITIAL, set("node-a"), set("shell.open")).getId();
        ready(alice);
        sessions = CenterSessionService.accountBacked(accounts, Duration.ofMinutes(20), () -> Instant.EPOCH);
    }

    @Test void snapshotsRetainFeaturesForEachLoginWhileNodeScopeRemainsLive() {
        AccountService.SessionAuthorization old = accounts.authenticateForSession("alice", CHANGED);
        accounts.replaceGrants(admin, alice, set("node-a"), set("logs.read"));
        AccountService.SessionAuthorization next = accounts.authenticateForSession("alice", CHANGED);
        assertThat(old.getFeatures()).containsExactly("shell.open");
        assertThatThrownBy(() -> old.getFeatures().add("logs.read")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(accounts.canPerformBusiness(old, "node-a", "shell.open")).isTrue();
        assertThat(accounts.canPerformBusiness(old, "node-a", "logs.read")).isFalse();
        assertThat(accounts.canPerformBusiness(next, "node-a", "shell.open")).isFalse();
        assertThat(accounts.canPerformBusiness(next, "node-a", "logs.read")).isTrue();
        accounts.replaceGrants(admin, alice, set("node-b"), set("logs.read"));
        assertThat(accounts.canPerformBusiness(old, "node-a", "shell.open")).isFalse();
        assertThat(accounts.canPerformBusiness(old, "node-b", "shell.open")).isTrue();
    }

    @Test void selfChangeRefreshesOnlyCurrentDeviceAndKeepsItsOriginalFeatures() {
        CenterSessionService.Session current = sessions.login("alice", CHANGED);
        CenterSessionService.Session other = sessions.login("alice", CHANGED);
        accounts.replaceGrants(admin, alice, set("node-a"), set());
        long committed = accounts.changeLoginPasswordAndGetRevision(alice, CHANGED, INITIAL);
        assertThat(sessions.refreshLoginRevision(current, committed)).isTrue();
        assertThat(current.getAuthorization().getFeatures()).containsExactly("shell.open");
        assertThat(accounts.canPerformBusiness(current.getAuthorization(), "node-a", "shell.open")).isTrue();
        assertThat(sessions.find(other.getToken())).isEmpty();
        assertThat(sessions.find(current.getToken())).isPresent();
    }

    @Test void disableEnableInvalidatesSessionsAndPreviouslyVerifiedProofsWithoutRouteRevocation() {
        CenterSessionService.Session old = sessions.login("alice", CHANGED);
        AccountService.SessionAuthorization proof = old.getAuthorization();
        accounts.disable(admin, alice);
        accounts.reEnable(admin, alice);
        assertThat(accounts.isSessionCurrent(proof)).isFalse();
        assertThat(accounts.canPerformBusiness(proof, "node-a", "shell.open")).isFalse();
        assertThat(sessions.verifyCsrf(old, old.getCsrfToken())).isFalse();
        assertThat(sessions.find(old.getToken())).isEmpty();
        assertThat(sessions.login("alice", CHANGED).getAuthorization().getFeatures()).containsExactly("shell.open");
    }

    @Test void disableEnableDuringProofPublishCannotCreateARevivedSession() {
        AtomicReference<Runnable> afterCommit = new AtomicReference<>();
        AccountService racing = hooked(afterCommit);
        CenterSessionService raceSessions = CenterSessionService.accountBacked(racing, Duration.ofMinutes(20), () -> Instant.EPOCH);
        afterCommit.set(() -> { accounts.disable(admin, alice); accounts.reEnable(admin, alice); });
        assertThatThrownBy(() -> raceSessions.login("alice", CHANGED)).isInstanceOf(SecurityException.class);
    }

    @Test void passwordProofKeepsItsOwnFeaturesWhenManagerEditsAfterProofTransaction() {
        AtomicReference<Runnable> afterCommit = new AtomicReference<>();
        AccountService racing = hooked(afterCommit);
        afterCommit.set(() -> accounts.replaceGrants(admin, alice, set("node-a"), set("logs.read")));
        AccountService.SessionAuthorization proof = racing.authenticateForSession("alice", CHANGED);
        assertThat(proof.getFeatures()).containsExactly("shell.open");
        assertThat(accounts.get(alice).getFeatures()).containsExactly("logs.read");
        assertThat(racing.canPerformBusiness(proof, "node-a", "shell.open")).isTrue();
    }

    @Test void accountAdmissionRegistersMembershipAtomicallyAndExistingWorkDrainsOnDisable() {
        AccountService.SessionAuthorization proof = accounts.authenticateForSession("alice", CHANGED);
        accounts.replaceGrants(admin, alice, set("node-a"), set());
        accounts.admitTask(proof, "node-a", "shell.open", "task-1");
        assertThatThrownBy(() -> accounts.admitTask(proof, "node-a", "shell.open", "task-1"))
                .isInstanceOf(IllegalArgumentException.class);
        accounts.disable(admin, alice);
        assertThat(accounts.get(alice).getState()).isEqualTo(AccountState.PENDING_DISABLE);
        assertThatThrownBy(() -> accounts.admitTask(proof, "node-a", "shell.open", "task-2"))
                .isInstanceOf(SecurityException.class);
        accounts.completeTask(alice, "task-1");
        assertThat(accounts.get(alice).getState()).isEqualTo(AccountState.DISABLED);
        assertThat(repository.<Set<String>>transact(tx -> new HashSet<>(tx.findById(alice).activeTasks))).isEmpty();
    }

    @Test void secondaryResetRetainsLoginButDeniesAdmissionsUntilSetupAndLoginResetInvalidatesAllDevices() {
        CenterSessionService.Session one = sessions.login("alice", CHANGED);
        CenterSessionService.Session two = sessions.login("alice", CHANGED);
        accounts.resetSecondaryPassword(admin, alice);
        assertThat(sessions.find(one.getToken())).isPresent();
        assertThat(sessions.find(two.getToken())).isPresent();
        assertThat(accounts.canPerformBusiness(one.getAuthorization(), "node-a", "shell.open")).isFalse();
        accounts.setSecondaryPassword(alice, CHANGED, SECONDARY);
        assertThat(accounts.canPerformBusiness(one.getAuthorization(), "node-a", "shell.open")).isTrue();
        accounts.resetLoginPassword(admin, alice, INITIAL);
        assertThat(sessions.find(one.getToken())).isEmpty();
        assertThat(sessions.find(two.getToken())).isEmpty();
    }

    @Test void unknownFeatureAndMissingParentFailClosedEvenForCorruptStoredGrants() {
        repository.transact(tx -> { Account a = tx.findById(alice); a.features = set("made.up", "logs.cleanup.app"); tx.save(a); return null; });
        AccountService.SessionAuthorization proof = accounts.authenticateForSession("alice", CHANGED);
        assertThat(accounts.canPerformBusiness(proof, "node-a", "made.up")).isFalse();
        assertThat(accounts.canPerformBusiness(proof, "node-a", "logs.cleanup.app")).isFalse();
        assertThatThrownBy(() -> accounts.admitTask(proof, "node-a", "logs.cleanup.app", "denied"))
                .isInstanceOf(SecurityException.class);
        assertThat(repository.<Set<String>>transact(tx -> new HashSet<>(tx.findById(alice).activeTasks))).isEmpty();
    }

    @Test void administratorCannotOperateOrBeResetAndZeroFeaturesRemainAValidLogin() {
        AccountService.SessionAuthorization manager = accounts.authenticateForSession("administrator", CHANGED);
        assertThat(accounts.canManage(manager)).isTrue();
        assertThat(accounts.canPerformBusiness(manager, "node-a", "shell.open")).isFalse();
        assertThatThrownBy(() -> accounts.admitTask(manager, "node-a", "shell.open", "admin-task"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> accounts.resetLoginPassword(admin, admin, INITIAL)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> accounts.resetSecondaryPassword(admin, admin)).isInstanceOf(IllegalArgumentException.class);
        accounts.replaceGrants(admin, alice, set("node-a"), set());
        CenterSessionService.Session zero = sessions.login("alice", CHANGED);
        assertThat(zero.getAuthorization().getFeatures()).isEmpty();
        assertThat(accounts.canUseLinuxReference(alice)).isTrue();
    }

    @Test void snapshotCannotBeDeserializedOrReusedByAnotherAccountService() {
        AccountService.SessionAuthorization proof = accounts.authenticateForSession("alice", CHANGED);
        AccountService other = new AccountService(repository, new SecretHasher(), ignored -> { });
        assertThat(other.isSessionCurrent(proof)).isFalse();
        assertThat(other.canPerformBusiness(proof, "node-a", "shell.open")).isFalse();
        assertThatThrownBy(() -> other.admitTask(proof, "node-a", "shell.open", "forged"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> new ObjectMapper().readValue("{}", AccountService.SessionAuthorization.class))
                .isInstanceOf(com.fasterxml.jackson.databind.JsonMappingException.class);
    }

    @Test void selfRefreshCannotJumpAcrossDisableOrAnIndependentReset() {
        CenterSessionService.Session current = sessions.login("alice", CHANGED);
        long committed = accounts.changeLoginPasswordAndGetRevision(alice, CHANGED, INITIAL);
        accounts.resetLoginPassword(admin, alice, CHANGED);
        assertThat(sessions.refreshLoginRevision(current, committed)).isFalse();
        CenterSessionService.Session later = sessions.login("alice", CHANGED);
        accounts.disable(admin, alice);
        accounts.reEnable(admin, alice);
        long afterLifecycle = accounts.changeLoginPasswordAndGetRevision(alice, CHANGED, INITIAL);
        assertThat(sessions.refreshLoginRevision(later, afterLifecycle)).isFalse();
    }

    @Test void genericCompatibilitySessionsHaveNoBusinessAuthorization() {
        CenterSessionService compatibility = new CenterSessionService((name, password) -> alice,
                id -> true, Duration.ofMinutes(20), () -> Instant.EPOCH);
        assertThatThrownBy(() -> compatibility.login("alice", CHANGED).getAuthorization()).isInstanceOf(SecurityException.class);
    }

    private AccountService hooked(AtomicReference<Runnable> hook) {
        return new AccountService(new AccountRepository() {
            @Override public <T> T transact(Function<Session,T> work) {
                T result = repository.transact(work);
                Runnable action = hook.getAndSet(null);
                if (action != null) action.run();
                return result;
            }
        }, new SecretHasher(), ignored -> { });
    }
    private void ready(String id) {
        accounts.changeLoginPassword(id, INITIAL, CHANGED);
        accounts.setSecondaryPassword(id, CHANGED, SECONDARY);
    }
    private static Set<String> set(String... values) { return new HashSet<>(Arrays.asList(values)); }
}
