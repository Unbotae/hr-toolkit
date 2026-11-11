package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountState;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class MaintenanceOfferRetirementTest {
    private static final String SCOPE = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @TempDir Path directory;

    @Test void matchingDeclineRetiresQueuedOfferAndAcknowledgesReplay() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Offer offer = f.admit("one", f.window, Operation.RELATIONS_OVERVIEW, false);
            MaintenanceResult decline = offer.refusal(Reason.SCOPE_MISMATCH);
            assertThat(f.accounts.disable(f.admin, f.account).getState()).isEqualTo(AccountState.PENDING_DISABLE);

            assertThat(f.results.accept(f.executor, decline)).isTrue();
            assertThat(f.results.accept(f.executor, decline)).isTrue();
            assertThat(f.accounts.get(f.account).getState()).isEqualTo(AccountState.DISABLED);
            assertRetired(db, offer, "OFFER_DECLINED");
        }
    }

    @Test void declineWithStaleLeaseRollsBackStateHoldsAndEvents() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Offer offer = f.admit("one", f.window, Operation.RELATIONS_OVERVIEW, false);
            MaintenanceResult decline = offer.refusal(null);
            AtomicInteger checks = new AtomicInteger();

            assertThat(f.results.accept(f.executor, decline, () -> checks.incrementAndGet() == 1)).isFalse();
            assertThat(checks).hasValue(2);
            assertQueued(db, offer);
            assertThat(f.results.accept(f.executor, decline)).isTrue();
            assertRetired(db, offer, "OFFER_DECLINED");
        }
    }

    @Test void onlyBoundPairedExecutorAndExactOfferCanDecline() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Offer offer = f.admit("one", f.window, Operation.RELATIONS_OVERVIEW, false);
            Offer other = f.admit("two", f.window, Operation.RELATIONS_OVERVIEW, false);
            MaintenanceResult decline = offer.refusal(null);

            assertThat(f.results.accept(f.entry, decline)).isFalse();
            assertThat(f.results.accept(f.executor,
                    new MaintenanceResult(other.taskId, offer.dispatchId, Outcome.FAILED_SAFE, null))).isFalse();
            assertThat(f.results.accept(f.executor, MaintenanceResult.backup(offer.taskId, offer.dispatchId,
                    Operation.BACKUP_PLAN_READ, Outcome.FAILED_SAFE, null, null))).isFalse();
            update(db, "UPDATE tasks SET feature_id='db.backup.schedule' WHERE id=?", offer.taskId);
            assertThat(f.results.accept(f.executor, decline)).isFalse();
            update(db, "UPDATE tasks SET feature_id='db.relations' WHERE id=?", offer.taskId);
            assertThat(f.registration.revoke(f.executor)).isTrue();
            assertThat(f.results.accept(f.executor, decline)).isFalse();
            assertQueued(db, offer);
            assertQueued(db, other);
        }
    }

    @Test void ungrantedOfferCannotReportExecutionOrOperationSpecificFailure() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Offer relation = f.admit("one", f.window, Operation.RELATIONS_OVERVIEW, false);
            Offer backup = f.admit("backup", f.window, Operation.BACKUP_PLAN_UPDATE, false);

            assertThat(f.results.accept(f.executor,
                    new MaintenanceResult(relation.taskId, relation.dispatchId, Outcome.SUCCEEDED, 1))).isFalse();
            assertThat(f.results.accept(f.executor,
                    new MaintenanceResult(relation.taskId, relation.dispatchId, Outcome.UNKNOWN, null))).isFalse();
            assertThat(f.results.accept(f.executor, backup.refusal(Reason.REVISION_CONFLICT))).isFalse();
            assertThat(f.results.accept(f.executor, backup.refusal(Reason.INVALID_ZONE))).isFalse();
            assertQueued(db, relation);
            assertQueued(db, backup);
        }
    }

    @Test void retiredOfferAcknowledgesOnlyWhenTheTaskIsFullyReleased() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Offer offer = f.admit("one", f.window, Operation.RELATIONS_OVERVIEW, false);
            assertThat(f.retirement.retireCurrent(f.window)).isEqualTo(1);
            assertRetired(db, offer, "WINDOW_CLOSED");

            MaintenanceResult decline = offer.refusal(Reason.SCOPE_MISMATCH);
            assertThat(f.results.accept(f.executor, decline, () -> false)).isFalse();
            assertThat(f.results.accept(f.executor, decline)).isTrue();
            assertThat(f.results.accept(f.executor,
                    new MaintenanceResult(offer.taskId, offer.dispatchId, Outcome.SUCCEEDED, 1))).isFalse();
            assertThat(f.results.accept(f.executor,
                    new MaintenanceResult(offer.taskId, offer.dispatchId, Outcome.UNKNOWN, null))).isFalse();

            update(db, "INSERT INTO account_active_tasks(account_id,task_id) VALUES (?,?)", f.admin, offer.taskId);
            assertThat(f.results.accept(f.executor, decline)).isFalse();
            update(db, "DELETE FROM account_active_tasks WHERE task_id=?", offer.taskId);
            update(db, "INSERT INTO maintenance_resource_locks(node_id,resource_id,task_id) "
                    + "SELECT node_id,resource_id,task_id FROM maintenance_tasks WHERE task_id=?", offer.taskId);
            assertThat(f.results.accept(f.executor, decline)).isFalse();
            update(db, "DELETE FROM maintenance_resource_locks WHERE task_id=?", offer.taskId);
            update(db, "INSERT INTO maintenance_task_outbox(task_id) VALUES (?)", offer.taskId);
            assertThat(f.results.accept(f.executor, decline)).isFalse();
            update(db, "DELETE FROM maintenance_task_outbox WHERE task_id=?", offer.taskId);
            assertThat(f.results.accept(f.executor, decline)).isTrue();
            assertRetired(db, offer, "WINDOW_CLOSED");
        }
    }

    @Test void declineCannotRetireWhenASeparateDispatchRowAlreadyExists() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Offer offer = f.admit("one", f.window, Operation.RELATIONS_OVERVIEW, false);
            update(db, "INSERT INTO maintenance_task_dispatches(task_id,dispatch_id,center_epoch) VALUES (?,?,?)",
                    offer.taskId, uuid(), f.window);

            assertThat(f.results.accept(f.executor, offer.refusal(null))).isFalse();
            assertQueued(db, offer);
            assertCount(db, "maintenance_task_dispatches WHERE task_id=?", offer.taskId, 1);
        }
    }

    @Test void expiresOnlyUngrantedExpiredOffersInTheCurrentWindow() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Offer expired = f.admit("one", f.window, Operation.RELATIONS_OVERVIEW, true);
            Offer fresh = f.admit("two", f.window, Operation.RELATIONS_OVERVIEW, false);
            Offer prior = f.admit("three", uuid(), Operation.RELATIONS_OVERVIEW, true);
            Offer dispatched = f.admit("four", f.window, Operation.RELATIONS_OVERVIEW, true);
            Offer unoffered = f.admit("five", f.window, Operation.RELATIONS_OVERVIEW, true);
            update(db, "DELETE FROM maintenance_task_offers WHERE task_id=?", unoffered.taskId);
            update(db, "INSERT INTO maintenance_task_dispatches(task_id,dispatch_id,center_epoch) VALUES (?,?,?)",
                    dispatched.taskId, dispatched.dispatchId, f.window);

            assertThat(f.retirement.retireExpiredOffers(f.window)).isEqualTo(1);
            assertThat(f.retirement.retireExpiredOffers(f.window)).isZero();
            assertRetired(db, expired, "OFFER_EXPIRED");
            assertQueued(db, fresh);
            assertQueued(db, prior);
            assertQueued(db, unoffered);
            assertQueued(db, dispatched);
            assertThat(f.retirement.retirePrior(f.window)).isEqualTo(1);
            assertRetired(db, prior, "PRIOR_WINDOW");
            assertThat(f.results.accept(f.executor, expired.refusal(null))).isTrue();
            assertRetired(db, expired, "OFFER_EXPIRED");
        }
    }

    @Test void concurrentTimeoutAndDeclineRetireTheOfferExactlyOnce() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Offer offer = f.admit("one", f.window, Operation.RELATIONS_OVERVIEW, true);
            ExecutorService callers = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            try {
                Future<Integer> expiry = callers.submit(() -> {
                    ready.countDown();
                    assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                    return f.retirement.retireExpiredOffers(f.window);
                });
                Future<Boolean> decline = callers.submit(() -> {
                    ready.countDown();
                    assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                    return f.results.accept(f.executor, offer.refusal(null));
                });
                int timeoutRetired = expiry.get(10, TimeUnit.SECONDS);
                assertThat(timeoutRetired).isBetween(0, 1);
                assertThat(decline.get(10, TimeUnit.SECONDS)).isTrue();
                assertRetired(db, offer, timeoutRetired == 1 ? "OFFER_EXPIRED" : "OFFER_DECLINED");
            } finally {
                callers.shutdownNow();
            }
        }
    }

    private static void assertQueued(ToolkitDatabase db, Offer offer) throws SQLException {
        assertCount(db, "tasks WHERE task_state='QUEUED' AND id=?", offer.taskId, 1);
        assertCount(db, "maintenance_task_outbox WHERE task_id=?", offer.taskId, 1);
        assertCount(db, "account_active_tasks WHERE task_id=?", offer.taskId, 1);
        assertCount(db, "maintenance_resource_locks WHERE task_id=?", offer.taskId, 1);
        assertCount(db, "task_events WHERE event_type='EXPIRED_BEFORE_DISPATCH' AND task_id=?", offer.taskId, 0);
    }

    private static void assertRetired(ToolkitDatabase db, Offer offer, String reason) throws SQLException {
        assertCount(db, "tasks WHERE task_state='EXPIRED_BEFORE_DISPATCH' AND id=?", offer.taskId, 1);
        assertCount(db, "maintenance_task_offers WHERE task_id=?", offer.taskId, 1);
        assertCount(db, "maintenance_task_dispatches WHERE task_id=?", offer.taskId, 0);
        assertCount(db, "maintenance_task_results WHERE task_id=?", offer.taskId, 0);
        assertCount(db, "maintenance_backup_task_results WHERE task_id=?", offer.taskId, 0);
        assertCount(db, "maintenance_task_outbox WHERE task_id=?", offer.taskId, 0);
        assertCount(db, "account_active_tasks WHERE task_id=?", offer.taskId, 0);
        assertCount(db, "maintenance_resource_locks WHERE task_id=?", offer.taskId, 0);
        assertCount(db, "task_events WHERE event_type='EXPIRED_BEFORE_DISPATCH' AND task_id=?", offer.taskId, 1);
        String details = JsonNodeFactory.instance.objectNode().put("taskId", offer.taskId)
                .put("reason", reason).toString();
        assertCount(db, "task_events WHERE event_type='EXPIRED_BEFORE_DISPATCH' AND details_json=?", details, 1);
        assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_EXPIRED_BEFORE_DISPATCH' AND details_json=?",
                details, 1);
    }

    private static void assertCount(ToolkitDatabase db, String tableAndCondition, String value, int count)
            throws SQLException {
        try (Connection c = db.openConnection();
             PreparedStatement s = c.prepareStatement("SELECT COUNT(*) FROM " + tableAndCondition)) {
            s.setString(1, value);
            try (ResultSet r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getInt(1)).as(tableAndCondition).isEqualTo(count);
            }
        }
    }

    private static void update(ToolkitDatabase db, String sql, Object... values) throws SQLException {
        try (Connection c = db.openConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            assertThat(s.executeUpdate()).isEqualTo(1);
        }
    }

    private static String uuid() { return UUID.randomUUID().toString(); }

    private static final class Fixture {
        private final ToolkitDatabase db;
        private final NodeRegistrationService registration;
        private final AccountService accounts;
        private final MaintenanceTaskStore tasks;
        private final MaintenanceResultStore results;
        private final MaintenanceQueueRetirement retirement;
        private final AccountService.SessionAuthorization login;
        private final String window = uuid();
        private final String entry;
        private final String executor;
        private final String admin;
        private final String account;

        private Fixture(ToolkitDatabase db) throws Exception {
            this.db = db;
            registration = new NodeRegistrationService(db);
            entry = pair("entry");
            executor = pair("executor");
            MaintenanceTargets targets = new MaintenanceTargets(db);
            List<MaintenanceTargets.ExecutionTarget> execution = new ArrayList<>();
            List<MaintenanceTargets.EntryTarget> entries = new ArrayList<>();
            for (String target : Arrays.asList("one", "two", "three", "four", "five", "backup")) {
                Operation operation = "backup".equals(target) ? Operation.BACKUP_PLAN_UPDATE : Operation.RELATIONS_OVERVIEW;
                execution.add(new MaintenanceTargets.ExecutionTarget(target, operation, "resource-" + target, SCOPE));
                entries.add(new MaintenanceTargets.EntryTarget(target, operation, executor, 1, target));
            }
            targets.publishExecution(executor, 0, execution);
            targets.publishEntry(entry, 0, entries);

            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            tasks = new MaintenanceTaskStore(accounts, repository);
            results = new MaintenanceResultStore(accounts, repository);
            retirement = new MaintenanceQueueRetirement(accounts, repository);
            String initial = "fixture-initial-password";
            String password = "fixture-login-password";
            String secondary = "fixture-secondary-password";
            admin = accounts.initializeAdministrator("administrator", initial).getId();
            accounts.changeLoginPassword(admin, initial, password);
            accounts.setSecondaryPassword(admin, password, secondary);
            account = accounts.createOperator(admin, "operator", initial, Collections.singleton(entry),
                    new HashSet<>(Arrays.asList("db.relations", "db.backup.schedule"))).getId();
            accounts.changeLoginPassword(account, initial, password);
            accounts.setSecondaryPassword(account, password, secondary);
            login = accounts.authenticateForSession("operator", password);
        }

        private String pair(String name) throws SQLException {
            Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(5));
            registration.pair(invitation.getNodeId(), invitation.getCode());
            return invitation.getNodeId();
        }

        private Offer admit(String target, String windowId, Operation operation, boolean expired) throws SQLException {
            MaintenanceTaskRequest request = new MaintenanceTaskRequest(entry, target, 1, target, operation,
                    operation == Operation.BACKUP_PLAN_UPDATE ? JsonNodeFactory.instance.objectNode()
                            .put("expectedRevision", 2).put("enabled", true).put("zone", "UTC").put("time", "05:17") : null);
            String taskId = tasks.admit(login, request).getTaskId();
            if (windowId != null) update(db,
                    "INSERT INTO maintenance_browser_admissions(task_id,window_id) VALUES (?,?)", taskId, windowId);
            String dispatchId = uuid();
            update(db, "INSERT INTO maintenance_task_offers(task_id,dispatch_id,center_epoch,lease_id,receiver_id,expires_at) "
                    + "VALUES (?,?,?,?,?,?)", taskId, dispatchId, uuid(), uuid(), uuid(),
                    OffsetDateTime.now().plusDays(expired ? -1 : 1));
            return new Offer(taskId, dispatchId, operation);
        }
    }

    private static final class Offer {
        private final String taskId;
        private final String dispatchId;
        private final Operation operation;

        private Offer(String taskId, String dispatchId, Operation operation) {
            this.taskId = taskId;
            this.dispatchId = dispatchId;
            this.operation = operation;
        }

        private MaintenanceResult refusal(Reason reason) {
            if (operation.isBackup())
                return MaintenanceResult.backup(taskId, dispatchId, operation, Outcome.FAILED_SAFE, null, reason);
            return new MaintenanceResult(taskId, dispatchId, Outcome.FAILED_SAFE, null, reason);
        }
    }
}
