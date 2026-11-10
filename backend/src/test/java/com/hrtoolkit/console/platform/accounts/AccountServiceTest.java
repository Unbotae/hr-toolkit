package com.hrtoolkit.console.platform.accounts;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class AccountServiceTest {
    private static final String INITIAL = "fixture-initial-123";
    private static final String CHANGED = "fixture-changed-456";
    private static final String SECONDARY = "fixture-secondary-789";
    private final Set<String> nodes = set("node-a");
    private InMemoryAccountRepository repository;
    private AccountService service;
    private String admin;
    private final List<String> cancelled = new ArrayList<>();

    @BeforeEach void setup() {
        repository = new InMemoryAccountRepository();
        service = new AccountService(repository, new SecretHasher(), cancelled::add);
        admin = service.initializeAdministrator("Administrator", INITIAL).getId();
        service.changeLoginPassword(admin, INITIAL, CHANGED);
        service.setSecondaryPassword(admin, CHANGED, SECONDARY);
    }

    @Test void featureOnlyEditDoesNotRevokeUnlockSecurityRevision() {
        String id = ready("alice", nodes, set("shell.open")).getId();
        long revision = service.get(id).getSecurityRevision();
        service.replaceGrants(admin, id, nodes, set("logs.read"));
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(revision);
        service.replaceGrants(admin, id, set("node-b"), set("logs.read"));
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(revision + 1);
    }

    @Test void creationRequiresExplicitNodeSelectionButAllowsZeroFeatures() {
        assertThatThrownBy(() -> create("empty", Collections.emptySet(), set())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> create("short", nodes, set(), "short")).isInstanceOf(IllegalArgumentException.class);
        AccountView view = create("  Alice  ", nodes, set());
        assertThat(view.getUsername()).isEqualTo("alice");
        assertThat(view.getRole()).isEqualTo(AccountRole.OPERATOR);
        assertThat(view.getState()).isEqualTo(AccountState.ACTIVE);
        assertThat(view.isLoginResetRequired()).isTrue();
        assertThat(view.isSecondaryResetRequired()).isTrue();
        assertThat(view.getFeatures()).isEmpty();
    }

    @Test void namesAreCaseInsensitiveAndPermanentlyReservedAfterDelete() {
        AccountView view = create("Alice", nodes, set());
        assertThatThrownBy(() -> create(" ALICE ", nodes, set())).isInstanceOf(IllegalArgumentException.class);
        service.delete(admin, view.getId());
        assertThat(service.get(view.getId()).getState()).isEqualTo(AccountState.DELETED);
        assertThatThrownBy(() -> create("alice", nodes, set())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void administratorIsUniqueAndOperatorsCannotManageAccounts() {
        AccountView operator = ready("alice", nodes, set("logs.read"));
        assertThatThrownBy(() -> service.initializeAdministrator("other-admin", INITIAL)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createOperator(operator.getId(), "bob", INITIAL, nodes, set())).isInstanceOf(SecurityException.class);
        assertThat(service.canManage(admin)).isTrue();
        assertThat(service.canManage(operator.getId())).isFalse();
        assertThat(service.canPerformBusiness(admin, "node-a", "logs.read")).isFalse();
        assertThatThrownBy(() -> service.disable(admin, admin)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void independentNodeAndFeatureGrantsDoNotLeakAcrossUsers() {
        AccountView alice = ready("alice", set("node-a", "node-b"), set("logs.read"));
        AccountView bob = ready("bob", set("node-c"), set("db.backup.mode"));
        assertThat(service.canPerformBusiness(alice.getId(), "node-b", "logs.read")).isTrue();
        assertThat(service.canPerformBusiness(alice.getId(), "node-c", "logs.read")).isFalse();
        assertThat(service.canPerformBusiness(alice.getId(), "node-a", "db.backup.mode")).isFalse();
        assertThat(service.canPerformBusiness(bob.getId(), "node-a", "db.backup.mode")).isFalse();
        assertThat(service.canPerformBusiness(bob.getId(), "node-c", "db.backup.mode")).isTrue();
    }

    @Test void dependenciesAreValidatedWithoutImplicitFeatureGrants() {
        assertThatThrownBy(() -> create("alice", nodes, set("logs.cleanup.app"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> create("bob", nodes, set("db.restore.table"))).isInstanceOf(IllegalArgumentException.class);
        AccountView view = ready("carol", nodes, set("logs.read", "logs.cleanup.app", "db.backup.mode", "db.restore.table"));
        assertThat(service.canPerformBusiness(view.getId(), "node-a", "db.restore.table")).isTrue();
        assertThatThrownBy(() -> service.replaceGrants(admin, view.getId(), nodes, set("logs.cleanup.tomcat"))).isInstanceOf(IllegalArgumentException.class);
        service.replaceGrants(admin, view.getId(), set("node-b"), set());
        assertThat(service.canPerformBusiness(view.getId(), "node-a", "logs.read")).isFalse();
    }

    @Test void linuxReferenceIsUniversalForReadyOperatorsAndNeverABusinessGrant() {
        AccountView view = ready("alice", nodes, set());
        assertThat(service.canUseLinuxReference(view.getId())).isTrue();
        assertThat(service.canUseLinuxReference(admin)).isFalse();
        assertThat(service.canPerformBusiness(view.getId(), "node-a", "linux.reference")).isFalse();
        assertThatThrownBy(() -> create("bob", nodes, set("linux.reference"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void firstLoginMustChangeLoginBeforeSettingPersonalSecondary() {
        AccountView view = create("alice", nodes, set("logs.read"));
        String id = view.getId();
        assertThat(service.authenticate(" ALICE ", INITIAL).getId()).isEqualTo(id);
        assertThat(service.canPerformBusiness(id, "node-a", "logs.read")).isFalse();
        assertThatThrownBy(() -> service.setSecondaryPassword(id, INITIAL, SECONDARY)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.changeLoginPassword(id, "wrong", CHANGED)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.changeLoginPassword(id, INITIAL, INITIAL)).isInstanceOf(IllegalArgumentException.class);
        service.changeLoginPassword(id, INITIAL, CHANGED);
        assertThat(service.get(id).isLoginResetRequired()).isFalse();
        assertThat(service.get(id).isSecondaryResetRequired()).isTrue();
        service.setSecondaryPassword(id, CHANGED, SECONDARY);
        assertThat(service.verifySecondary(id, SECONDARY)).isTrue();
        assertThat(service.verifySecondary(id, "wrong")).isFalse();
        assertThatThrownBy(() -> service.setSecondaryPassword(id, CHANGED, "replacement")).isInstanceOf(IllegalStateException.class);
        assertThat(service.canPerformBusiness(id, "node-a", "logs.read")).isTrue();
    }

    @Test void passwordResetsAreIndependentAndDoNotExposeOrChoosePersonalSecondary() {
        String id = ready("alice", nodes, set()).getId();
        service.resetLoginPassword(admin, id, INITIAL);
        assertThat(service.get(id).isLoginResetRequired()).isTrue();
        assertThat(service.get(id).isSecondaryResetRequired()).isFalse();
        service.changeLoginPassword(id, INITIAL, CHANGED);
        assertThat(service.verifySecondary(id, SECONDARY)).isTrue();
        service.resetSecondaryPassword(admin, id);
        assertThat(service.get(id).isLoginResetRequired()).isFalse();
        assertThat(service.get(id).isSecondaryResetRequired()).isTrue();
        assertThat(service.verifySecondary(id, SECONDARY)).isFalse();
        assertThat(service.authenticate("alice", CHANGED).getId()).isEqualTo(id);
        service.setSecondaryPassword(id, CHANGED, SECONDARY);
    }

    @Test void multipleLoginsDoNotInvalidateEachOther() {
        String id = ready("alice", nodes, set()).getId();
        assertThat(service.authenticate("alice", CHANGED).getId()).isEqualTo(id);
        assertThat(service.authenticate("alice", CHANGED).getId()).isEqualTo(id);
        assertThat(service.verifySecondary(id, SECONDARY)).isTrue();
    }

    @Test void publicViewsAreImmutableDetachedAndSerializeNoSecrets() throws Exception {
        Set<String> input = set("node-a");
        AccountView view = create("alice", input, set());
        input.add("node-b");
        assertThat(view.getNodeIds()).containsExactly("node-a");
        assertThatThrownBy(() -> view.getNodeIds().add("node-c")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> view.getFeatures().add("logs.read")).isInstanceOf(UnsupportedOperationException.class);
        String json = new ObjectMapper().writeValueAsString(view).toLowerCase(Locale.ROOT);
        assertThat(json).doesNotContain("hash", "salt", "password", INITIAL, SECONDARY);
        service.delete(admin, view.getId());
        assertThat(view.getState()).isEqualTo(AccountState.ACTIVE);
    }

    @Test void disableRevokesAdmissionImmediatelyAndWaitsForRegisteredTasks() {
        String id = ready("alice", nodes, set("logs.read")).getId();
        service.admitTask(id, "node-a", "logs.read", "task-1");
        service.disable(admin, id);
        assertThat(service.get(id).getState()).isEqualTo(AccountState.PENDING_DISABLE);
        assertThat(cancelled).containsExactly(id);
        assertThat(service.canPerformBusiness(id, "node-a", "logs.read")).isFalse();
        assertThatThrownBy(() -> service.authenticate("alice", CHANGED)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.admitTask(id, "node-a", "logs.read", "task-2")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.reEnable(admin, id)).isInstanceOf(IllegalStateException.class);
        service.completeTask(id, "unknown-task");
        assertThat(service.get(id).getState()).isEqualTo(AccountState.PENDING_DISABLE);
        service.completeTask(id, "task-1");
        service.completeTask(id, "task-1");
        assertThat(service.get(id).getState()).isEqualTo(AccountState.DISABLED);
        service.reEnable(admin, id);
        assertThat(service.canPerformBusiness(id, "node-a", "logs.read")).isTrue();
    }

    @Test void deleteCanEscalatePendingDisableAndCannotBeReEnabled() {
        String id = ready("alice", nodes, set("logs.read")).getId();
        service.admitTask(id, "node-a", "logs.read", "task-1");
        assertThatThrownBy(() -> service.admitTask(id, "node-a", "logs.read", "task-1")).isInstanceOf(IllegalArgumentException.class);
        service.disable(admin, id);
        service.delete(admin, id);
        assertThat(service.get(id).getState()).isEqualTo(AccountState.PENDING_DELETE);
        assertThatThrownBy(() -> service.disable(admin, id)).isInstanceOf(IllegalStateException.class);
        service.completeTask(id, "task-1");
        assertThat(service.get(id).getState()).isEqualTo(AccountState.DELETED);
        assertThatThrownBy(() -> service.reEnable(admin, id)).isInstanceOf(IllegalStateException.class);
    }

    @Test void cancellationFailureDoesNotReopenAdmissionsOrPretendTerminalStopped() {
        String id = ready("alice", nodes, set("logs.read")).getId();
        AccountService failing = new AccountService(repository, new SecretHasher(), ignored -> {
            assertThat(service.canPerformBusiness(id, "node-a", "logs.read")).isFalse();
            throw new IllegalStateException("fixture cancellation failure");
        });
        assertThatThrownBy(() -> failing.disable(admin, id)).hasMessage("fixture cancellation failure");
        assertThat(service.get(id).getState()).isEqualTo(AccountState.PENDING_DISABLE);
        service.disable(admin, id);
        assertThat(service.get(id).getState()).isEqualTo(AccountState.DISABLED);
    }

    @Test void staleCancellationCannotConfirmANewerDisableAfterReEnable() {
        String id = ready("alice", nodes, set()).getId();
        AccountService failing = new AccountService(repository, new SecretHasher(), ignored -> {
            throw new IllegalStateException("new cancellation failed");
        });
        AccountService delayed = new AccountService(repository, new SecretHasher(), ignored -> {
            service.disable(admin, id);
            service.reEnable(admin, id);
            assertThatThrownBy(() -> failing.disable(admin, id)).hasMessage("new cancellation failed");
        });
        delayed.disable(admin, id);
        assertThat(service.get(id).getState()).isEqualTo(AccountState.PENDING_DISABLE);
    }

    @Test void operatorCreationRejectsManagementAndUnknownFeatureKeys() {
        for (String feature : Arrays.asList("settings.write", "made.up", "db.backup", "db.backup.table.restore")) {
            assertThatThrownBy(() -> create("alice", nodes, set(feature))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void onlyAdministratorCanListDetachedPublicAccountViews() {
        AccountView operator = ready("alice", nodes, set());
        assertThatThrownBy(() -> service.listAccounts(operator.getId())).isInstanceOf(SecurityException.class);
        assertThat(service.listAccounts(admin)).extracting(AccountView::getUsername).containsExactly("administrator", "alice");
    }

    @Test void securityRevisionAdvancesForCredentialsAndNodeScopeButNotFeatureOnlyChanges() {
        String id = create("alice", nodes, set("logs.read")).getId();
        long revision = service.get(id).getSecurityRevision();
        assertThat(revision).isZero();
        service.changeLoginPassword(id, INITIAL, CHANGED);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(++revision);
        service.setSecondaryPassword(id, CHANGED, SECONDARY);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(++revision);
        service.resetSecondaryPassword(admin, id);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(++revision);
        service.setSecondaryPassword(id, CHANGED, SECONDARY);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(++revision);
        service.resetLoginPassword(admin, id, INITIAL);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(++revision);
        service.changeLoginPassword(id, INITIAL, CHANGED);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(++revision);
        assertThat(service.verifySecondary(id, SECONDARY)).isTrue();
        service.replaceGrants(admin, id, nodes, set());
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(revision);
        service.disable(admin, id);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(++revision);
        service.reEnable(admin, id);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(++revision);
        assertThatThrownBy(() -> service.changeLoginPassword(id, "wrong", INITIAL)).isInstanceOf(SecurityException.class);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(revision);
    }

    @Test void displayNameIsPreservedIndependentlyOfPermanentUsername() throws Exception {
        AccountView named = service.createOperator(admin, " Alice ", "  Alice Operations  ", INITIAL, nodes, set());
        assertThat(named.getUsername()).isEqualTo("alice");
        assertThat(named.getDisplayName()).isEqualTo("Alice Operations");
        assertThat(create("bob", nodes, set()).getDisplayName()).isEqualTo("bob");
        assertThat(service.createOperator(admin, "carol", "Alice Operations", INITIAL, nodes, set()).getDisplayName())
                .isEqualTo("Alice Operations");
        assertThat(new ObjectMapper().writeValueAsString(named)).contains("\"displayName\":\"Alice Operations\"");
        assertThatThrownBy(() -> service.createOperator(admin, "large", String.join("", Collections.nCopies(301, "x")), INITIAL, nodes, set()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void loginRevisionGuardsLoginCredentialsAndDisableLifecycleButKeepsSecondaryIndependent() {
        String id = create("alice", nodes, set("logs.read")).getId();
        AccountView firstProof = service.authenticate("alice", INITIAL);
        assertThat(firstProof.getLoginRevision()).isEqualTo(1);
        assertThat(service.changeLoginPasswordAndGetRevision(id, INITIAL, CHANGED)).isEqualTo(2);
        service.setSecondaryPassword(id, CHANGED, SECONDARY);
        service.resetSecondaryPassword(admin, id);
        service.setSecondaryPassword(id, CHANGED, SECONDARY);
        service.replaceGrants(admin, id, nodes, set());
        service.disable(admin, id);
        service.reEnable(admin, id);
        assertThat(service.authenticate("alice", CHANGED).getLoginRevision()).isEqualTo(3);
        assertThat(service.get(id).getSecurityRevision()).isGreaterThan(2);
        service.resetLoginPassword(admin, id, INITIAL);
        assertThat(service.authenticate("alice", INITIAL).getLoginRevision()).isEqualTo(4);
        service.changeLoginPassword(id, INITIAL, CHANGED);
        assertThat(service.get(id).getLoginRevision()).isEqualTo(5);
        assertThat(service.verifySecondary(id, SECONDARY)).isTrue();
        assertThat(firstProof.getLoginRevision()).isEqualTo(1);
        assertThatThrownBy(() -> service.changeLoginPasswordAndGetRevision(id, "wrong", INITIAL)).isInstanceOf(SecurityException.class);
        assertThat(service.get(id).getLoginRevision()).isEqualTo(5);
    }

    @Test void proofAndPasswordChangeReturnTheirOwnTransactionRevisionNotALaterResetRevision() {
        String id = ready("alice", nodes, set()).getId();
        AccountRepository resetAfterCommit = new AccountRepository() {
            @Override public <T> T transact(java.util.function.Function<Session, T> work) {
                T result = repository.transact(work);
                service.resetLoginPassword(admin, id, INITIAL);
                return result;
            }
        };
        AccountService racing = new AccountService(resetAfterCommit, new SecretHasher(), ignored -> { });
        AccountView oldProof = racing.authenticate("alice", CHANGED);
        assertThat(oldProof.getLoginRevision()).isEqualTo(2);
        assertThat(service.get(id).getLoginRevision()).isEqualTo(3);
        assertThatThrownBy(() -> service.authenticate("alice", CHANGED)).isInstanceOf(SecurityException.class);
        long changedRevision = racing.changeLoginPasswordAndGetRevision(id, INITIAL, CHANGED);
        assertThat(changedRevision).isEqualTo(4);
        assertThat(service.get(id).getLoginRevision()).isEqualTo(5);
        assertThat(service.authenticate("alice", INITIAL).getLoginRevision()).isEqualTo(5);
    }

    @Test void loginRevisionOverflowRollsBackPasswordAndBothRevisionChanges() {
        String id = ready("alice", nodes, set()).getId();
        repository.transact(tx -> {
            Account account = tx.findById(id);
            account.loginRevision = Long.MAX_VALUE;
            tx.save(account);
            return null;
        });
        long securityRevision = service.get(id).getSecurityRevision();
        assertThatThrownBy(() -> service.changeLoginPasswordAndGetRevision(id, CHANGED, INITIAL)).isInstanceOf(ArithmeticException.class);
        assertThat(service.authenticate("alice", CHANGED).getLoginRevision()).isEqualTo(Long.MAX_VALUE);
        assertThat(service.get(id).getSecurityRevision()).isEqualTo(securityRevision);
        assertThatThrownBy(() -> service.resetLoginPassword(admin, id, INITIAL)).isInstanceOf(ArithmeticException.class);
        assertThat(service.authenticate("alice", CHANGED).getLoginRevision()).isEqualTo(Long.MAX_VALUE);
    }

    @Test void repositoryRollsBackFailedTransactionsAndSerializesNameReservation() throws Exception {
        assertThatThrownBy(() -> repository.transact(tx -> {
            Account account = tx.findById(admin);
            account.state = AccountState.DISABLED;
            tx.save(account);
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(service.get(admin).getState()).isEqualTo(AccountState.ACTIVE);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger successes = new AtomicInteger();
        try {
            Callable<Void> action = () -> {
                try { create("race", nodes, set()); successes.incrementAndGet(); }
                catch (IllegalArgumentException expected) { /* Unique-name loser. */ }
                return null;
            };
            for (Future<Void> result : pool.invokeAll(Arrays.asList(action, action))) result.get();
            assertThat(successes.get()).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }

    private AccountView create(String name, Set<String> scope, Set<String> features) {
        return create(name, scope, features, INITIAL);
    }
    private AccountView create(String name, Set<String> scope, Set<String> features, String password) {
        return service.createOperator(admin, name, password, scope, features);
    }
    private AccountView ready(String name, Set<String> scope, Set<String> features) {
        AccountView view = create(name, scope, features);
        service.changeLoginPassword(view.getId(), INITIAL, CHANGED);
        service.setSecondaryPassword(view.getId(), CHANGED, SECONDARY);
        return service.get(view.getId());
    }
    private static Set<String> set(String... values) { return new HashSet<>(Arrays.asList(values)); }
}
