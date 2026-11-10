package com.hrtoolkit.console.platform.accounts;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.*;

class JdbcAccountRepositoryTest {
    private static final String INITIAL = "fixture-initial-123";
    private static final String CHANGED = "fixture-changed-456";
    private static final String SECONDARY = "fixture-secondary-789";
    @TempDir Path directory;

    @Test void credentialsGrantsAndPendingTasksSurviveReopenAndDeletionKeepsHistory() throws Exception {
        String admin;
        String id;
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            seedNode(db, "node-a");
            AccountService service = service(db);
            admin = initialize(service);
            id = service.createOperator(admin, " Alice ", INITIAL, set("node-a"), set("logs.read")).getId();
            service.changeLoginPassword(id, INITIAL, CHANGED);
            service.setSecondaryPassword(id, CHANGED, SECONDARY);
            service.admitTask(id, "node-a", "logs.read", "task-1");
            service.delete(admin, id);
            db.transaction(c -> {
                try (PreparedStatement s = c.prepareStatement("INSERT INTO audit_events(account_id,event_type) VALUES (?,?)")) {
                    s.setString(1, id); s.setString(2, "fixture-account-history"); s.executeUpdate();
                }
                return null;
            });
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            assertThat(service.authenticate("administrator", CHANGED).getId()).isEqualTo(admin);
            assertThat(service.get(id).getState()).isEqualTo(AccountState.PENDING_DELETE);
            assertThat(service.get(id).getNodeIds()).containsExactly("node-a");
            assertThat(service.get(id).getFeatures()).containsExactly("logs.read");
            assertThat(service.canPerformBusiness(id, "node-a", "logs.read")).isFalse();
            service.completeTask(id, "task-1");
            assertThat(service.get(id).getState()).isEqualTo(AccountState.DELETED);
            assertThatThrownBy(() -> service.createOperator(admin, "ALICE", INITIAL, set("node-a"), set()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(service.listAccounts(admin)).extracting(AccountView::getUsername).containsExactly("administrator", "alice");
            try (Connection c = db.openConnection(); Statement s = c.createStatement()) {
                try (ResultSet r = s.executeQuery("SELECT COUNT(*) FROM audit_events")) { r.next(); assertThat(r.getInt(1)).isEqualTo(1); }
                try (ResultSet r = s.executeQuery("SELECT login_password_hash,secondary_password_hash,deleted_at FROM accounts WHERE username='alice'")) {
                    r.next(); assertThat(r.getString(1)).isNull(); assertThat(r.getString(2)).isNull(); assertThat(r.getTimestamp(3)).isNotNull();
                }
            }
        }
    }

    @Test void independentPasswordResetsRoundTripWithoutPlaintextPersistence() throws Exception {
        String admin;
        String id;
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            seedNode(db, "node-a");
            AccountService service = service(db);
            admin = initialize(service);
            id = service.createOperator(admin, "alice", INITIAL, set("node-a"), set()).getId();
            service.changeLoginPassword(id, INITIAL, CHANGED);
            service.setSecondaryPassword(id, CHANGED, SECONDARY);
            service.resetLoginPassword(admin, id, INITIAL);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            assertThat(service.get(id).isLoginResetRequired()).isTrue();
            assertThat(service.get(id).isSecondaryResetRequired()).isFalse();
            service.changeLoginPassword(id, INITIAL, CHANGED);
            assertThat(service.verifySecondary(id, SECONDARY)).isTrue();
            service.resetSecondaryPassword(admin, id);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            assertThat(service.authenticate("alice", CHANGED).getId()).isEqualTo(id);
            assertThat(service.get(id).isLoginResetRequired()).isFalse();
            assertThat(service.get(id).isSecondaryResetRequired()).isTrue();
            assertThat(service.verifySecondary(id, SECONDARY)).isFalse();
        }
        byte[] bytes = Files.readAllBytes(directory.resolve("toolkit.mv.db"));
        String file = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(file).doesNotContain(INITIAL, CHANGED, SECONDARY);
    }

    @Test void invalidRestoredCredentialsFailClosed() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            initialize(service);
            db.transaction(c -> {
                try (Statement s = c.createStatement()) { s.executeUpdate("UPDATE accounts SET login_salt='not-base64' WHERE username='administrator'"); }
                return null;
            });
            assertThatThrownBy(() -> service.authenticate("administrator", CHANGED)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void unknownNodeRollsBackAccountAndDoesNotReserveUsername() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            String admin = initialize(service);
            assertThatThrownBy(() -> service.createOperator(admin, "alice", INITIAL, set("missing"), set())).isInstanceOf(IllegalArgumentException.class);
            seedNode(db, "node-a");
            assertThat(service.createOperator(admin, "alice", INITIAL, set("node-a"), set()).getUsername()).isEqualTo("alice");
        }
    }

    @Test void transactionRollbackAndEscapedSessionAreEnforced() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService service = new AccountService(repository, new SecretHasher(), ignored -> { });
            String admin = initialize(service);
            assertThatThrownBy(() -> repository.transact(tx -> {
                Account account = tx.findById(admin);
                account.loginResetRequired = true;
                tx.save(account);
                throw new IllegalStateException("fixture-rollback");
            })).hasMessage("fixture-rollback");
            assertThat(service.get(admin).isLoginResetRequired()).isFalse();
            AccountRepository.Session escaped = repository.transact(tx -> tx);
            assertThatThrownBy(escaped::hasAdministrator).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> repository.transact(tx -> repository.transact(inner -> null))).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void taskRegistrationAndTrustedSqlRollBackTogether() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            seedNode(db, "node-a");
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService service = new AccountService(repository, new SecretHasher(), ignored -> { });
            AccountService.SessionAuthorization authorization = readyOperator(service);
            AtomicReference<Consumer<String>> escapedRegistration = new AtomicReference<>();

            assertThatThrownBy(() -> service.withTaskAdmission(authorization, "node-a", "logs.read", (tx, register) -> {
                escapedRegistration.set(register);
                register.accept("task-1");
                return repository.withConnection(tx, c -> {
                    try (PreparedStatement s = c.prepareStatement("INSERT INTO audit_events(account_id,event_type) VALUES (?,?)")) {
                        s.setString(1, authorization.getAccountId());
                        s.setString(2, "fixture-admission");
                        s.executeUpdate();
                    }
                    throw new SQLException("fixture-private-details", "22000");
                });
            })).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Account persistence transaction failed (SQLState 22000)");
            assertThatThrownBy(() -> escapedRegistration.get().accept("late-task")).isInstanceOf(IllegalStateException.class);

            int activeTaskCount = repository.transact(tx -> tx.findById(authorization.getAccountId()).activeTasks.size());
            assertThat(activeTaskCount).isZero();
            try (Connection c = db.openConnection(); Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT COUNT(*) FROM audit_events WHERE event_type='fixture-admission'")) {
                assertThat(r.next()).isTrue();
                assertThat(r.getInt(1)).isZero();
            }
            service.admitTask(authorization, "node-a", "logs.read", "task-1");
            assertThatThrownBy(() -> service.admitTask(authorization, "node-a", "logs.read", "task-1"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Task already registered");
        }
    }

    @Test void admissionCallbackMayReturnWithoutRegisteringAndCannotRegisterLater() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            seedNode(db, "node-a");
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService service = new AccountService(repository, new SecretHasher(), ignored -> { });
            AccountService.SessionAuthorization authorization = readyOperator(service);

            Consumer<String> escapedRegistration = service.withTaskAdmission(
                    authorization, "node-a", "logs.read", (tx, register) -> register);

            assertThatThrownBy(() -> escapedRegistration.accept("late-task")).isInstanceOf(IllegalStateException.class);
            int activeTaskCount = repository.transact(tx -> tx.findById(authorization.getAccountId()).activeTasks.size());
            assertThat(activeTaskCount).isZero();
        }
    }

    @Test void connectionBridgeRejectsForeignAndExpiredSessions() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            JdbcAccountRepository owner = new JdbcAccountRepository(db);
            JdbcAccountRepository other = new JdbcAccountRepository(db);
            AccountRepository.Session expired = owner.transact(tx -> {
                assertThatThrownBy(() -> other.withConnection(tx, c -> { throw new AssertionError("foreign session ran"); }))
                        .isInstanceOf(IllegalStateException.class);
                return tx;
            });

            assertThatThrownBy(() -> owner.withConnection(expired, c -> { throw new AssertionError("expired session ran"); }))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void liveConnectionBridgeRejectsUseOnAnotherThread() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                repository.transact(tx -> {
                    Future<?> result = pool.submit(() -> repository.withConnection(tx,
                            c -> { throw new AssertionError("foreign thread ran"); }));
                    assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(IllegalStateException.class);
                    return null;
                });
            } finally { pool.shutdownNow(); }
        }
    }

    @Test void independentRepositoriesSerializeAbsentNameAndSingletonAdministratorCreation() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            seedNode(db, "node-a");
            AccountService first = service(db);
            AccountService second = service(db);
            AtomicInteger adminWins = new AtomicInteger();
            race(() -> { try { first.initializeAdministrator("administrator", INITIAL); adminWins.incrementAndGet(); } catch (IllegalArgumentException expected) { } },
                    () -> { try { second.initializeAdministrator("other-admin", INITIAL); adminWins.incrementAndGet(); } catch (IllegalArgumentException expected) { } });
            assertThat(adminWins.get()).isEqualTo(1);
            String username;
            try (Connection c = db.openConnection(); Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT username FROM accounts")) {
                r.next(); username = r.getString(1);
            }
            String admin = first.authenticate(username, INITIAL).getId();
            first.changeLoginPassword(admin, INITIAL, CHANGED);
            first.setSecondaryPassword(admin, CHANGED, SECONDARY);
            AtomicInteger nameWins = new AtomicInteger();
            race(() -> createRace(first, admin, nameWins), () -> createRace(second, admin, nameWins));
            assertThat(nameWins.get()).isEqualTo(1);
        }
    }

    @Test void registryLockActuallySerializesCallbacksAcrossRepositoryInstances() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            JdbcAccountRepository first = new JdbcAccountRepository(db);
            JdbcAccountRepository second = new JdbcAccountRepository(db);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> holding = pool.submit(() -> first.transact(tx -> {
                    entered.countDown();
                    try { if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timeout"); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                    return null;
                }));
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                Future<?> waiting = pool.submit(() -> second.transact(tx -> tx.hasAdministrator()));
                assertThatThrownBy(() -> waiting.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                release.countDown();
                holding.get(5, TimeUnit.SECONDS);
                waiting.get(5, TimeUnit.SECONDS);
            } finally { release.countDown(); pool.shutdownNow(); }
        }
    }

    @Test void missingRegistryLockFailsClosedWithoutRepairingTheDatabase() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            db.transaction(c -> { try (Statement s = c.createStatement()) { s.executeUpdate("DELETE FROM account_registry_lock"); } return null; });
            assertThatThrownBy(() -> new JdbcAccountRepository(db).transact(tx -> tx.hasAdministrator()))
                    .isInstanceOf(IllegalStateException.class).hasMessage("Account registry lock missing");
        }
    }

    @Test void retiredNodeDoesNotPreventFinishingAlreadyAdmittedWorkAndDeletingAccount() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            seedNode(db, "node-a");
            AccountService service = service(db);
            String admin = initialize(service);
            String id = service.createOperator(admin, "alice", INITIAL, set("node-a"), set("logs.read")).getId();
            service.changeLoginPassword(id, INITIAL, CHANGED);
            service.setSecondaryPassword(id, CHANGED, SECONDARY);
            service.admitTask(id, "node-a", "logs.read", "task-1");
            db.transaction(c -> { try (Statement s = c.createStatement()) { s.executeUpdate("UPDATE nodes SET deleted_at=CURRENT_TIMESTAMP"); } return null; });
            service.delete(admin, id);
            service.completeTask(id, "task-1");
            assertThat(service.get(id).getState()).isEqualTo(AccountState.DELETED);
        }
    }

    @Test void securityRevisionPersistsAndCannotMoveBackwards() throws Exception {
        String id;
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            id = initialize(service);
            assertThat(service.get(id).getSecurityRevision()).isEqualTo(2);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            assertThat(service.get(id).getSecurityRevision()).isEqualTo(2);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            assertThatThrownBy(() -> repository.transact(tx -> {
                Account account = tx.findById(id);
                account.securityRevision = 1;
                tx.save(account);
                return null;
            })).isInstanceOf(IllegalArgumentException.class);
            assertThat(service.get(id).getSecurityRevision()).isEqualTo(2);
        }
    }

    @Test void displayNamePersistsAcrossUpdatesAndDatabaseReopen() throws Exception {
        String id;
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            seedNode(db, "node-a");
            AccountService service = service(db);
            String admin = initialize(service);
            id = service.createOperator(admin, "alice", "Alice Operations", INITIAL, set("node-a"), set()).getId();
            service.disable(admin, id);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            assertThat(service(db).get(id).getDisplayName()).isEqualTo("Alice Operations");
            assertThat(service(db).get(id).getUsername()).isEqualTo("alice");
        }
    }

    @Test void loginRevisionSurvivesReopenAndIsIndependentFromSecondaryResetAndGrantUpdates() throws Exception {
        String admin;
        String id;
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            seedNode(db, "node-a");
            AccountService service = service(db);
            admin = initialize(service);
            id = service.createOperator(admin, "alice", INITIAL, set("node-a"), set()).getId();
            assertThat(service.authenticate("alice", INITIAL).getLoginRevision()).isEqualTo(1);
            assertThat(service.changeLoginPasswordAndGetRevision(id, INITIAL, CHANGED)).isEqualTo(2);
            service.setSecondaryPassword(id, CHANGED, SECONDARY);
            service.resetSecondaryPassword(admin, id);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            assertThat(service.authenticate("alice", CHANGED).getLoginRevision()).isEqualTo(2);
            service.setSecondaryPassword(id, CHANGED, SECONDARY);
            service.replaceGrants(admin, id, set("node-a"), set("logs.read"));
            assertThat(service.get(id).getLoginRevision()).isEqualTo(2);
            service.resetLoginPassword(admin, id, INITIAL);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            assertThat(service.authenticate("alice", INITIAL).getLoginRevision()).isEqualTo(3);
            assertThat(service.changeLoginPasswordAndGetRevision(id, INITIAL, CHANGED)).isEqualTo(4);
            assertThat(service.verifySecondary(id, SECONDARY)).isTrue();
        }
    }

    @Test void jdbcRejectsDecreasingLoginRevisionAndKeepsCommittedRevision() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            AccountService service = service(db);
            String admin = initialize(service);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            assertThat(service.get(admin).getLoginRevision()).isEqualTo(2);
            assertThatThrownBy(() -> repository.transact(tx -> {
                Account account = tx.findById(admin);
                account.loginRevision = 1;
                tx.save(account);
                return null;
            })).isInstanceOf(IllegalArgumentException.class);
            assertThat(service.authenticate("administrator", CHANGED).getLoginRevision()).isEqualTo(2);
        }
    }

    private void createRace(AccountService service, String admin, AtomicInteger wins) {
        try { service.createOperator(admin, " Alice ", INITIAL, set("node-a"), set()); wins.incrementAndGet(); }
        catch (IllegalArgumentException expected) { }
    }
    private static void race(Runnable first, Runnable second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = pool.submit(first); Future<?> b = pool.submit(second);
            a.get(20, TimeUnit.SECONDS); b.get(20, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }
    private static AccountService service(ToolkitDatabase db) {
        return new AccountService(new JdbcAccountRepository(db), new SecretHasher(), ignored -> { });
    }
    private static String initialize(AccountService service) {
        String admin = service.initializeAdministrator("administrator", INITIAL).getId();
        service.changeLoginPassword(admin, INITIAL, CHANGED);
        service.setSecondaryPassword(admin, CHANGED, SECONDARY);
        return admin;
    }
    private static void seedNode(ToolkitDatabase db, String node) throws Exception {
        db.transaction(c -> {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO nodes(id,display_name) VALUES (?,?)")) {
                s.setString(1, node); s.setString(2, node); s.executeUpdate();
            }
            return null;
        });
    }
    private static AccountService.SessionAuthorization readyOperator(AccountService service) {
        String admin = initialize(service);
        String operator = service.createOperator(admin, "alice", INITIAL, set("node-a"), set("logs.read")).getId();
        service.changeLoginPassword(operator, INITIAL, CHANGED);
        service.setSecondaryPassword(operator, CHANGED, SECONDARY);
        return service.authenticateForSession("alice", CHANGED);
    }

    private static Set<String> set(String... values) { return new HashSet<>(Arrays.asList(values)); }
}
