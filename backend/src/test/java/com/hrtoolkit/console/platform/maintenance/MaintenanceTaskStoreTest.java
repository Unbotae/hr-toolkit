package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountState;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class MaintenanceTaskStoreTest {
    @TempDir Path directory;
    private static final String INITIAL = "fixture-initial-password";
    private static final String LOGIN = "fixture-login-password";
    private static final String SECONDARY = "fixture-secondary-password";

    @Test void admissionSurvivesReopenAndReplaysOnlyAnIdenticalRequest() throws Exception {
        String taskId;
        String nodeId;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            nodeId = f.nodeId;
            MaintenanceTaskStore.Admission admitted = f.store.admit(f.login, request(nodeId, "primary", 1, "request-a"));
            taskId = admitted.getTaskId();
            assertThat(admitted.isNewlyQueued()).isTrue();
            assertRecords(db, 1);
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            AccountService.SessionAuthorization login = accounts.authenticateForSession("operator", LOGIN);
            MaintenanceTaskStore store = new MaintenanceTaskStore(accounts, repository);
            MaintenanceTaskStore.Admission replayed = store.admit(login, request(nodeId, "primary", 1, "request-a"));
            assertThat(replayed.getTaskId()).isEqualTo(taskId);
            assertThat(replayed.isNewlyQueued()).isFalse();
            assertThatThrownBy(() -> store.admit(login, request(nodeId, "other", 1, "request-a")))
                    .isInstanceOf(IllegalStateException.class).hasMessage("IDEMPOTENCY_CONFLICT");
            assertThatThrownBy(() -> store.admit(login, request(nodeId, "alias", 1, "request-b")))
                    .isInstanceOf(IllegalStateException.class).hasMessage("TARGET_BUSY");
            assertRecords(db, 1);
        }
        assertThatThrownBy(() -> new ToolkitDatabase(directory)).hasMessageContaining("newer");
    }

    @Test void revokedStaleAndUnvalidatedTargetsCannotQueue() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            addRevision(db, f.nodeId, 2);
            assertThatThrownBy(() -> f.store.admit(f.login, request(f.nodeId, "primary", 1, "request-a")))
                    .isInstanceOf(IllegalStateException.class).hasMessage("TARGET_UNAVAILABLE");
            assertThatThrownBy(() -> f.store.admit(f.login, request(f.nodeId, "missing", 2, "request-a")))
                    .isInstanceOf(IllegalStateException.class).hasMessage("TARGET_UNAVAILABLE");
            f.registration.revoke(f.nodeId);
            assertThatThrownBy(() -> f.store.admit(f.login, request(f.nodeId, "primary", 2, "request-a")))
                    .isInstanceOf(IllegalStateException.class).hasMessage("NODE_UNAVAILABLE");
            assertRecords(db, 0);
        }
    }

    @Test void disablesNewWorkEvenWithAnIdenticalReplayAndKeepsAcceptedMembership() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            MaintenanceTaskRequest request = request(f.nodeId, "primary", 1, "request-a");
            f.store.admit(f.login, request);
            f.accounts.disable(f.admin, f.login.getAccountId());
            assertThat(f.accounts.get(f.login.getAccountId()).getState()).isEqualTo(AccountState.PENDING_DISABLE);
            assertThatThrownBy(() -> f.store.admit(f.login, request)).isInstanceOf(SecurityException.class);
            assertRecords(db, 1);
        }
    }

    @Test void failureAfterRegistrationRollsBackEveryAdmissionRecord() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            try (Connection c = db.openConnection(); Statement s = c.createStatement()) {
                s.execute("ALTER TABLE maintenance_task_outbox ADD CHECK (1 = 0)");
            }
            assertThatThrownBy(() -> f.store.admit(f.login, request(f.nodeId, "primary", 1, "request-a")))
                    .isInstanceOf(IllegalStateException.class);
            assertRecords(db, 0);
        }
    }

    @Test void independentNodeEntriesCannotReserveTheSameResource() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            MaintenanceTaskStore other = new MaintenanceTaskStore(accounts, repository);
            Invitation secondNode = f.registration.createInvitation("another entry", Duration.ofMinutes(5));
            f.registration.pair(secondNode.getNodeId(), secondNode.getCode());
            addRevision(db, secondNode.getNodeId(), 1);
            f.accounts.replaceGrants(f.admin, f.login.getAccountId(),
                    new HashSet<>(Arrays.asList(f.nodeId, secondNode.getNodeId())), Collections.singleton("db.relations"));
            AccountService.SessionAuthorization otherLogin = accounts.authenticateForSession("operator", LOGIN);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<String> first = pool.submit(() -> admitAfter(start, f.store, f.login,
                        request(f.nodeId, "primary", 1, "request-a")));
                Future<String> second = pool.submit(() -> admitAfter(start, other, otherLogin,
                        request(secondNode.getNodeId(), "alias", 1, "request-b")));
                start.countDown();
                assertThat(new String[] { first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS) })
                        .containsExactlyInAnyOrder("QUEUED", "TARGET_BUSY");
            } finally {
                pool.shutdownNow();
            }
            assertRecords(db, 1);
        }
    }

    @Test void simultaneousIdenticalRequestsReturnOneTaskId() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            MaintenanceTaskStore other = new MaintenanceTaskStore(accounts, repository);
            AccountService.SessionAuthorization otherLogin = accounts.authenticateForSession("operator", LOGIN);
            MaintenanceTaskRequest request = request(f.nodeId, "primary", 1, "request-a");
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<MaintenanceTaskStore.Admission> first = pool.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not start");
                    return f.store.admit(f.login, request);
                });
                Future<MaintenanceTaskStore.Admission> second = pool.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not start");
                    return other.admit(otherLogin, request);
                });
                start.countDown();
                MaintenanceTaskStore.Admission a = first.get(15, TimeUnit.SECONDS);
                MaintenanceTaskStore.Admission b = second.get(15, TimeUnit.SECONDS);
                assertThat(a.getTaskId()).isEqualTo(b.getTaskId());
                assertThat(a.isNewlyQueued()).isNotEqualTo(b.isNewlyQueued());
            } finally {
                pool.shutdownNow();
            }
            assertRecords(db, 1);
        }
    }

    @Test void interruptedMaintenanceMigrationRequiresExplicitRecoveryAndPreservesData() throws Exception {
        String accountId;
        String nodeId;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            accountId = f.login.getAccountId();
            nodeId = f.nodeId;
            db.transaction(c -> {
                try (Statement s = c.createStatement()) {
                    s.executeUpdate("DELETE FROM schema_migrations WHERE version=3");
                    s.executeUpdate("UPDATE migration_journal SET migration_state='STARTED' WHERE version=3");
                }
                return null;
            });
        }
        assertThatThrownBy(() -> MaintenanceDatabase.open(directory)).isInstanceOf(SQLException.class)
                .hasMessageContaining("explicit recovery required");
        try (ToolkitDatabase db = MaintenanceDatabase.recover(directory)) {
            assertThat(db.schemaVersion()).isEqualTo(3);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            AccountService.SessionAuthorization login = accounts.authenticateForSession("operator", LOGIN);
            assertThat(login.getAccountId()).isEqualTo(accountId);
            assertThat(new MaintenanceTaskStore(accounts, repository).admit(login,
                    request(nodeId, "primary", 1, "request-a")).isNewlyQueued()).isTrue();
            assertRecords(db, 1);
        }
    }

    private static String admitAfter(CountDownLatch start, MaintenanceTaskStore store,
                                     AccountService.SessionAuthorization login, MaintenanceTaskRequest request) throws Exception {
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not start");
        try { return store.admit(login, request).isNewlyQueued() ? "QUEUED" : "REPLAY"; }
        catch (IllegalStateException denied) { return denied.getMessage(); }
    }

    private static MaintenanceTaskRequest request(String node, String target, long revision, String key) {
        return new MaintenanceTaskRequest(node, target, revision, key, MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW);
    }

    private static void assertRecords(ToolkitDatabase db, int expected) throws Exception {
        try (Connection c = db.openConnection(); Statement s = c.createStatement()) {
            for (String table : new String[] { "tasks", "task_events", "audit_events", "account_active_tasks",
                    "maintenance_tasks", "maintenance_resource_locks", "maintenance_task_outbox" }) {
                try (ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getInt(1)).as(table).isEqualTo(expected);
                }
            }
        }
    }

    private static void addRevision(ToolkitDatabase db, String node, long revision) throws Exception {
        db.transaction(c -> {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO node_settings "
                    + "(node_id,revision,settings_json,validated_at) VALUES (?,?,'{}',CURRENT_TIMESTAMP)")) {
                s.setString(1, node);
                s.setLong(2, revision);
                s.executeUpdate();
            }
            try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_targets "
                    + "(node_id,settings_revision,target_id,operation_id,resource_id) VALUES (?,?,?,?,?)")) {
                for (String target : new String[] { "primary", "alias", "other" }) {
                    s.setString(1, node);
                    s.setLong(2, revision);
                    s.setString(3, target);
                    s.setString(4, "RELATIONS_OVERVIEW");
                    s.setString(5, target.equals("other") ? "other-db" : "primary-db");
                    s.executeUpdate();
                }
            }
            return null;
        });
    }

    private static final class Fixture {
        final NodeRegistrationService registration;
        final String nodeId;
        final AccountService accounts;
        final String admin;
        final AccountService.SessionAuthorization login;
        final MaintenanceTaskStore store;

        Fixture(ToolkitDatabase db) throws Exception {
            registration = new NodeRegistrationService(db);
            Invitation invitation = registration.createInvitation("fixture", Duration.ofMinutes(5));
            nodeId = invitation.getNodeId();
            registration.pair(nodeId, invitation.getCode());
            addRevision(db, nodeId, 1);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            admin = accounts.initializeAdministrator("administrator", INITIAL).getId();
            accounts.changeLoginPassword(admin, INITIAL, LOGIN);
            accounts.setSecondaryPassword(admin, LOGIN, SECONDARY);
            String operator = accounts.createOperator(admin, "operator", INITIAL, Collections.singleton(nodeId),
                    Collections.singleton("db.relations")).getId();
            accounts.changeLoginPassword(operator, INITIAL, LOGIN);
            accounts.setSecondaryPassword(operator, LOGIN, SECONDARY);
            login = accounts.authenticateForSession("operator", LOGIN);
            store = new MaintenanceTaskStore(accounts, repository);
        }
    }
}
