package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountState;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenanceResultStoreTest {
    @Test void losesLeaseAfterWritesAndRollsBackBeforeRetry() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db);
            MaintenanceResult result = fixture.result(Outcome.SUCCEEDED, 1);
            java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
            assertThat(fixture.results.accept(fixture.executor, result, () -> checks.incrementAndGet() == 1)).isFalse();
            assertThat(checks).hasValue(2);
            assertCount(db, "maintenance_task_results", 0);
            assertCount(db, "tasks WHERE task_state='DISPATCHED'", 1);
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);
            assertThat(fixture.results.accept(fixture.executor, result)).isTrue();
        }
    }

    @TempDir Path directory;

    @Test void acceptsOldDispatchAfterReopenAndEntryRevocationAndSettlesPendingDeletion() throws Exception {
        String executor;
        String account;
        MaintenanceResult result;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db);
            executor = fixture.executor;
            account = fixture.account;
            result = fixture.result(Outcome.SUCCEEDED, 0);
            assertThat(fixture.accounts.delete(fixture.admin, account).getState()).isEqualTo(AccountState.PENDING_DELETE);
            assertThat(fixture.registration.revoke(fixture.entry)).isTrue();
        }

        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            MaintenanceResultStore results = new MaintenanceResultStore(accounts, repository);
            assertThat(results.accept(executor, result)).isTrue();
            assertThat(results.accept(executor, result)).isTrue();
            assertThat(results.accept(executor, new MaintenanceResult(result.getTaskId(), result.getDispatchId(),
                    Outcome.SUCCEEDED, 1))).isFalse();
            assertThat(accounts.get(account).getState()).isEqualTo(AccountState.DELETED);
            assertCount(db, "maintenance_task_results WHERE outcome='SUCCEEDED' AND table_count=0", 1);
            assertCount(db, "tasks WHERE task_state='SUCCEEDED'", 1);
            assertCount(db, "task_events WHERE event_type='SUCCEEDED'", 1);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_RESULT_RECORDED'", 1);
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);
            assertThat(new NodeRegistrationService(db).revoke(executor)).isTrue();
            assertThat(results.accept(executor, result)).isFalse();
        }
    }

    @Test void unknownRetainsBothHoldsAndRejectsAnInconsistentReplay() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db);
            MaintenanceResult result = fixture.result(Outcome.UNKNOWN, null);
            assertThat(fixture.results.accept(fixture.executor, result)).isTrue();
            assertThat(fixture.results.accept(fixture.executor, result)).isTrue();
            assertThat(fixture.results.accept(fixture.executor, fixture.result(Outcome.FAILED_SAFE, null))).isFalse();
            assertCount(db, "maintenance_task_results WHERE outcome='UNKNOWN' AND table_count IS NULL", 1);
            assertCount(db, "tasks WHERE task_state='UNKNOWN'", 1);
            assertCount(db, "task_events WHERE event_type='UNKNOWN'", 1);
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);
        }
    }

    @Test void rejectsWrongExecutorDispatchStateAndMissingHoldEvidence() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db);
            MaintenanceResult result = fixture.result(Outcome.FAILED_SAFE, null);
            assertThat(fixture.results.accept(fixture.entry, result)).isFalse();
            assertThat(fixture.results.accept(fixture.executor, new MaintenanceResult(result.getTaskId(),
                    "00000000-0000-0000-0000-000000000000", Outcome.FAILED_SAFE, null))).isFalse();
            sql(db, "UPDATE tasks SET task_state='QUEUED'");
            assertThat(fixture.results.accept(fixture.executor, result)).isFalse();
            sql(db, "UPDATE tasks SET task_state='DISPATCHED'");
            sql(db, "DELETE FROM maintenance_resource_locks");
            assertThat(fixture.results.accept(fixture.executor, result)).isFalse();
            assertCount(db, "maintenance_task_results", 0);
            assertCount(db, "account_active_tasks", 1);
            sql(db, "INSERT INTO maintenance_resource_locks (node_id,resource_id,task_id) "
                    + "SELECT node_id,resource_id,task_id FROM maintenance_tasks");
            sql(db, "DELETE FROM account_active_tasks");
            assertThat(fixture.results.accept(fixture.executor, result)).isFalse();
            assertCount(db, "maintenance_task_results", 0);
            assertCount(db, "maintenance_resource_locks", 1);
        }
    }

    @Test void auditFailureRollsBackTheTaskResultAndReleasesOnlyAfterRetry() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db);
            MaintenanceResult result = fixture.result(Outcome.FAILED_SAFE, null);
            assertThat(fixture.accounts.disable(fixture.admin, fixture.account).getState())
                    .isEqualTo(AccountState.PENDING_DISABLE);
            sql(db, "ALTER TABLE audit_events ADD CONSTRAINT reject_result "
                    + "CHECK (event_type <> 'MAINTENANCE_TASK_RESULT_RECORDED')");
            assertThatThrownBy(() -> fixture.results.accept(fixture.executor, result))
                    .isInstanceOf(IllegalStateException.class);
            assertCount(db, "maintenance_task_results", 0);
            assertCount(db, "tasks WHERE task_state='DISPATCHED'", 1);
            assertCount(db, "task_events WHERE event_type='FAILED_SAFE'", 0);
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);
            assertThat(fixture.accounts.get(fixture.account).getState()).isEqualTo(AccountState.PENDING_DISABLE);

            sql(db, "ALTER TABLE audit_events DROP CONSTRAINT reject_result");
            assertThat(fixture.results.accept(fixture.executor, result)).isTrue();
            assertThat(fixture.accounts.get(fixture.account).getState()).isEqualTo(AccountState.DISABLED);
            assertCount(db, "tasks WHERE task_state='FAILED_SAFE'", 1);
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);
        }
    }

    private static void sql(ToolkitDatabase db, String sql) throws SQLException {
        try (Connection c = db.openConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static void assertCount(ToolkitDatabase db, String tableAndCondition, int count) throws SQLException {
        try (Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + tableAndCondition)) {
            assertThat(r.next()).isTrue();
            assertThat(r.getInt(1)).as(tableAndCondition).isEqualTo(count);
        }
    }

    private static final class Fixture {
        private final NodeRegistrationService registration;
        private final AccountService accounts;
        private final MaintenanceResultStore results;
        private final String entry;
        private final String executor;
        private final String admin;
        private final String account;
        private final MaintenanceClaimStore.Claim dispatch;

        private Fixture(ToolkitDatabase db) throws Exception {
            registration = new NodeRegistrationService(db);
            entry = pair("entry");
            executor = pair("executor");
            MaintenanceTargets targets = new MaintenanceTargets(db);
            Operation operation = Operation.RELATIONS_OVERVIEW;
            targets.publishExecution(executor, 0, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("database", operation, "resource")));
            targets.publishEntry(entry, 0, Collections.singletonList(
                    new MaintenanceTargets.EntryTarget("database", operation, executor, 1, "database")));

            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            results = new MaintenanceResultStore(accounts, repository);
            String initial = "fixture-initial-password";
            String password = "fixture-login-password";
            String secondary = "fixture-secondary-password";
            admin = accounts.initializeAdministrator("administrator", initial).getId();
            accounts.changeLoginPassword(admin, initial, password);
            accounts.setSecondaryPassword(admin, password, secondary);
            account = accounts.createOperator(admin, "operator", initial, Collections.singleton(entry),
                    Collections.singleton("db.relations")).getId();
            accounts.changeLoginPassword(account, initial, password);
            accounts.setSecondaryPassword(account, password, secondary);
            MaintenanceTaskStore tasks = new MaintenanceTaskStore(accounts, repository);
            tasks.admit(accounts.authenticateForSession("operator", password),
                    new MaintenanceTaskRequest(entry, "database", 1, "request", operation));
            dispatch = new MaintenanceClaimStore(db).claim(executor, "old-epoch", () -> true).get();
        }

        private String pair(String name) throws SQLException {
            Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(5));
            registration.pair(invitation.getNodeId(), invitation.getCode());
            return invitation.getNodeId();
        }

        private MaintenanceResult result(Outcome outcome, Integer tableCount) {
            return new MaintenanceResult(dispatch.getTaskId(), dispatch.getDispatchId(), outcome, tableCount);
        }
    }
}
