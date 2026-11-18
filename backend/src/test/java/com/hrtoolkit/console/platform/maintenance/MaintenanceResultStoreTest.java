package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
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

    @Test void recordsScopeMismatchAndReleasesBothHoldsOnce() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db);
            MaintenanceResultEndpoint endpoint = new MaintenanceResultEndpoint(fixture.results);
            MaintenanceResult legacyResult = fixture.result(Outcome.FAILED_SAFE, null);
            ObjectNode legacy = MaintenanceResultEndpoint.payload(legacyResult);
            ObjectNode refusal = legacy.deepCopy().put("reason", "SCOPE_MISMATCH");
            MaintenanceResult typedResult = new MaintenanceResult(legacyResult.getTaskId(),
                    legacyResult.getDispatchId(), Outcome.FAILED_SAFE, null, Reason.SCOPE_MISMATCH);
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);

            assertThat(typedResult).isNotEqualTo(legacyResult);
            assertThat(MaintenanceResultEndpoint.payload(typedResult)).isEqualTo(refusal);
            assertThat(legacy.has("reason")).isFalse();
            assertThat(views.findRelationsJob(fixture.entry, fixture.account, legacyResult.getTaskId()).has("reason"))
                    .isFalse();
            assertThat(endpoint.submit(fixture.entry, refusal, () -> true)).isFalse();
            assertThat(endpoint.submit(fixture.executor, refusal, () -> false)).isFalse();
            assertThat(endpoint.submit(fixture.executor, refusal, () -> true)).isTrue();
            assertThat(endpoint.submit(fixture.executor, refusal, () -> true)).isTrue();
            assertThat(endpoint.submit(fixture.executor, legacy, () -> true)).isFalse();

            assertCount(db, "maintenance_task_results WHERE outcome='FAILED_SAFE' AND table_count IS NULL "
                    + "AND reason='SCOPE_MISMATCH'", 1);
            assertCount(db, "tasks WHERE task_state='FAILED_SAFE'", 1);
            assertCount(db, "task_events WHERE event_type='FAILED_SAFE'", 1);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_RESULT_RECORDED'", 1);
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);

            JsonNode view = views.findRelationsJob(fixture.entry, fixture.account, legacyResult.getTaskId());
            assertThat(view.path("status").textValue()).isEqualTo("FAILED_SAFE");
            assertThat(view.path("outcome").textValue()).isEqualTo("FAILED_SAFE");
            assertThat(view.path("tableCount").isNull()).isTrue();
            assertThat(view.path("reason").textValue()).isEqualTo("SCOPE_MISMATCH");
            assertThat(views.findRelationsJob(fixture.entry, fixture.admin, legacyResult.getTaskId())).isNull();
            assertThat(resultDetails(db, "task_events WHERE event_type='FAILED_SAFE'").path("reason").textValue())
                    .isEqualTo("SCOPE_MISMATCH");
            assertThat(resultDetails(db, "audit_events WHERE event_type='MAINTENANCE_TASK_RESULT_RECORDED'")
                    .path("reason").textValue()).isEqualTo("SCOPE_MISMATCH");
        }
    }

    @Test void rejectsInvalidScopeMismatchPayloadsBeforeCompletingTask() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db);
            MaintenanceResultEndpoint endpoint = new MaintenanceResultEndpoint(fixture.results);
            ObjectNode valid = MaintenanceResultEndpoint.payload(fixture.result(Outcome.FAILED_SAFE, null))
                    .put("reason", "SCOPE_MISMATCH");
            ObjectNode withoutCount = valid.deepCopy();
            withoutCount.remove("tableCount");
            ObjectNode withoutOutcome = valid.deepCopy();
            withoutOutcome.remove("outcome");
            ObjectNode unrelatedField = valid.deepCopy();
            unrelatedField.remove("reason");
            unrelatedField.put("details", "SCOPE_MISMATCH");
            for (ObjectNode payload : new ObjectNode[] {
                    valid.deepCopy().put("reason", "OTHER"),
                    valid.deepCopy().put("reason", 1),
                    valid.deepCopy().putNull("reason"),
                    valid.deepCopy().put("outcome", "SUCCEEDED").put("tableCount", 0),
                    valid.deepCopy().put("outcome", "UNKNOWN"),
                    valid.deepCopy().put("tableCount", 0),
                    valid.deepCopy().put("extra", true),
                    withoutCount, withoutOutcome, unrelatedField
            }) {
                assertThatThrownBy(() -> endpoint.submit(fixture.executor, payload, () -> true))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertCount(db, "maintenance_task_results", 0);
            assertCount(db, "tasks WHERE task_state='DISPATCHED'", 1);
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);

            ObjectNode legacy = valid.deepCopy();
            legacy.remove("reason");
            assertThat(endpoint.submit(fixture.executor, legacy, () -> true)).isTrue();
            assertThat(endpoint.submit(fixture.executor, valid, () -> true)).isFalse();
            assertCount(db, "maintenance_task_results WHERE outcome='FAILED_SAFE' AND reason IS NULL", 1);
            assertThat(new MaintenanceTaskViews(db).findRelationsJob(fixture.entry, fixture.account,
                    legacy.path("taskId").textValue()).has("reason")).isFalse();
        }
    }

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
            assertCount(db, "maintenance_task_results WHERE outcome='UNKNOWN' AND table_count IS NULL "
                    + "AND reason IS NULL", 1);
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

    @Test void recordsMiddlewareReceiptAndAcknowledgesOnlyExactReplay() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db, Operation.MIDDLEWARE_RESTART);
            MaintenanceResult completed = MaintenanceResult.middleware(fixture.dispatch.getTaskId(),
                    fixture.dispatch.getDispatchId(), Operation.MIDDLEWARE_RESTART, Outcome.SUCCEEDED, null);
            ObjectNode payload = MaintenanceResultEndpoint.payload(completed);
            assertThat(payload.has("data")).isFalse();
            assertThat(MaintenanceResultEndpoint.decode(payload)).isEqualTo(completed);
            assertThatThrownBy(() -> MaintenanceResultEndpoint.decode(payload.deepCopy().put("tableCount", 0)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(fixture.results.accept(fixture.executor, completed)).isTrue();
            assertThat(fixture.results.accept(fixture.executor, completed)).isTrue();
            assertThat(fixture.results.accept(fixture.executor, MaintenanceResult.middleware(fixture.dispatch.getTaskId(),
                    fixture.dispatch.getDispatchId(), Operation.MIDDLEWARE_RESTART, Outcome.UNKNOWN, null))).isFalse();
            assertCount(db, "tasks WHERE task_state='SUCCEEDED'", 1);
            assertCount(db, "maintenance_resource_locks", 0);
        }
    }

    @Test void unknownMiddlewareReceiptRetainsResourceAndAccountHolds() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db, Operation.MIDDLEWARE_STOP);
            MaintenanceResult result = MaintenanceResult.middleware(fixture.dispatch.getTaskId(),
                    fixture.dispatch.getDispatchId(), Operation.MIDDLEWARE_STOP, Outcome.UNKNOWN, null);
            assertThat(fixture.results.accept(fixture.executor, result)).isTrue();
            assertCount(db, "tasks WHERE task_state='UNKNOWN'", 1);
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);
        }
    }

    @Test void offlineMiddlewareReviewReleasesOnlyTheExactUnknownTask() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db, Operation.MIDDLEWARE_STOP);
            String task = fixture.dispatch.getTaskId();
            String dispatch = fixture.dispatch.getDispatchId();
            MaintenanceResult unknown = MaintenanceResult.middleware(task, dispatch, Operation.MIDDLEWARE_STOP,
                    Outcome.UNKNOWN, null);
            ObjectNode review = new ObjectMapper().createObjectNode().put("taskId", task).put("dispatchId", dispatch)
                    .put("executorNodeId", fixture.executor).put("operation", "MIDDLEWARE_STOP")
                    .put("inspectionReference", "CHG-2026-007");
            assertThat(fixture.results.reconcileMiddleware(review)).isFalse();
            assertThat(fixture.results.accept(fixture.executor, unknown)).isTrue();
            assertThat(fixture.results.reconcileMiddleware(review.deepCopy().put("operation", "MIDDLEWARE_START"))).isFalse();
            assertThat(fixture.results.reconcileMiddleware(review.deepCopy().put("status", "SUCCEEDED"))).isFalse();
            assertCount(db, "maintenance_resource_locks", 1);
            assertThat(fixture.results.reconcileMiddleware(review)).isTrue();
            assertThat(fixture.results.reconcileMiddleware(review)).isTrue();
            assertThat(fixture.results.reconcileMiddleware(review.deepCopy().put("inspectionReference", "OTHER"))).isFalse();
            assertThat(fixture.results.accept(fixture.executor, unknown)).isTrue();
            assertCount(db, "tasks WHERE task_state='UNKNOWN'", 1);
            assertCount(db, "maintenance_middleware_results WHERE outcome='UNKNOWN'", 1);
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_MIDDLEWARE_RECONCILED'", 1);
            assertThat(new MaintenanceTaskViews(db).findJob(fixture.entry, fixture.account, task, Operation.MIDDLEWARE_STOP)
                    .path("reviewed").asBoolean()).isTrue();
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

    private static JsonNode resultDetails(ToolkitDatabase db, String tableAndCondition) throws Exception {
        try (Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT details_json FROM " + tableAndCondition)) {
            assertThat(r.next()).isTrue();
            return new ObjectMapper().readTree(r.getString(1));
        }
    }

    @Test void retainsTypedPreviousPackageEvidenceInThePublicationHistory() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db, Operation.FRONTEND_PUBLISH);
            assertThat(fixture.results.accept(fixture.executor, MaintenanceResult.frontend(fixture.dispatch.getTaskId(),
                    fixture.dispatch.getDispatchId(), Outcome.SUCCEEDED, null))).isTrue();
            String task = UUID.randomUUID().toString();
            String dispatch = UUID.randomUUID().toString();
            seedBackendTask(db, fixture, task, dispatch, String.join("", Collections.nCopies(64, "a")), 4096);
            MaintenanceResult result = MaintenanceResult.backendPublication(task, dispatch,
                    Operation.WAR_PUBLISH, Outcome.SUCCEEDED, null);
            com.fasterxml.jackson.databind.node.ObjectNode payload = MaintenanceResultEndpoint.payload(result);
            payload.putObject("data").put("retained", true).put("sizeBytes", 42);
            MaintenanceResultEndpoint endpoint = new MaintenanceResultEndpoint(fixture.results);
            assertThat(endpoint.submit(fixture.entry, payload, () -> true)).isFalse();
            com.fasterxml.jackson.databind.node.ObjectNode invalid = payload.deepCopy();
            invalid.putObject("data").put("retained", true).put("path", "/fixture/path");
            assertThatThrownBy(() -> endpoint.submit(fixture.executor, invalid, () -> true))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(endpoint.submit(fixture.executor, payload, () -> true)).isTrue();
            assertThat(endpoint.submit(fixture.executor, payload, () -> true)).isTrue();
            com.fasterxml.jackson.databind.node.ObjectNode altered = payload.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) altered.get("data")).put("sizeBytes", 43);
            assertThat(endpoint.submit(fixture.executor, altered, () -> true)).isFalse();
            JsonNode previous = new MaintenanceTaskViews(db)
                    .sourceHistory(fixture.entry, fixture.account, Operation.WAR_PUBLISH)
                    .path("jobs").path(0).path("previousPackage");
            assertThat(previous.path("retained").booleanValue()).isTrue();
            assertThat(previous.path("sizeBytes").longValue()).isEqualTo(42);
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            assertThat(views.currentPreviousPackageTarget(fixture.entry, fixture.account, Operation.WAR_PUBLISH, task))
                    .hasValueSatisfying(target -> assertThat(target.getNodeId()).isEqualTo(fixture.executor));
            assertThat(views.currentPreviousPackageTarget(fixture.entry, fixture.admin, Operation.WAR_PUBLISH, task)).isEmpty();
            assertThat(views.currentPreviousPackageTarget(fixture.entry, fixture.account, Operation.INTERFACE_PUBLISH, task)).isEmpty();
        }
    }

    @Test void frontendResultIsTypedReplayableAndKeepsAnUnknownResourceHeld() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db, Operation.FRONTEND_PUBLISH);
            MaintenanceResult result = MaintenanceResult.frontend(f.dispatch.getTaskId(), f.dispatch.getDispatchId(),
                    Outcome.UNKNOWN, null);
            MaintenanceResultEndpoint endpoint = new MaintenanceResultEndpoint(f.results);
            com.fasterxml.jackson.databind.node.ObjectNode payload = MaintenanceResultEndpoint.payload(result);
            assertThat(payload.path("operation").asText()).isEqualTo("FRONTEND_PUBLISH");
            assertThat(endpoint.submit(f.entry, payload, () -> true)).isFalse();
            assertThat(endpoint.submit(f.executor, payload, () -> false)).isFalse();
            assertThat(endpoint.submit(f.executor, payload, () -> true)).isTrue();
            assertThat(endpoint.submit(f.executor, payload, () -> true)).isTrue();
            assertThat(endpoint.submit(f.executor, payload.deepCopy().put("outcome", "SUCCEEDED"), () -> true)).isFalse();
            assertThat(new MaintenanceTaskViews(db).findJob(f.entry, f.account, f.dispatch.getTaskId(),
                    Operation.FRONTEND_PUBLISH).path("outcome").asText()).isEqualTo("UNKNOWN");
            try (Connection c = db.openConnection(); java.sql.PreparedStatement s = c.prepareStatement(
                    "SELECT event_type,details_json FROM task_events WHERE task_id=? ORDER BY event_sequence")) {
                s.setString(1, f.dispatch.getTaskId());
                try (ResultSet rows = s.executeQuery()) {
                    for (String type : new String[]{"QUEUED", "DISPATCHED", "UNKNOWN"}) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString(1)).isEqualTo(type);
                        com.fasterxml.jackson.databind.JsonNode source = new com.fasterxml.jackson.databind.ObjectMapper()
                                .readTree(rows.getString(2)).path("source");
                        assertThat(source.path("sha256").asText()).isEqualTo(String.join("", Collections.nCopies(64, "a")));
                        assertThat(source.path("sizeBytes").asLong()).isEqualTo(4096);
                    }
                    assertThat(rows.next()).isFalse();
                }
            }
            try (Connection c = db.openConnection(); Statement s = c.createStatement();
                 ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM maintenance_resource_locks")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(1);
            }
            com.fasterxml.jackson.databind.node.ObjectNode review = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("taskId", f.dispatch.getTaskId()).put("dispatchId", f.dispatch.getDispatchId())
                    .put("executorNodeId", f.executor).put("operation", "FRONTEND_PUBLISH")
                    .put("inspectionReference", "CHG-FRONTEND-001");
            assertThat(f.results.reconcileMiddleware(review)).isFalse();
            assertThat(f.results.reconcileFrontend(review.deepCopy().put("executorNodeId", f.entry))).isFalse();
            assertThat(f.results.reconcileFrontend(review)).isTrue();
            assertThat(f.results.reconcileFrontend(review)).isTrue();
            assertThat(f.results.reconcileFrontend(review.deepCopy().put("inspectionReference", "OTHER"))).isFalse();
            com.fasterxml.jackson.databind.JsonNode reviewed = new MaintenanceTaskViews(db).findJob(
                    f.entry, f.account, f.dispatch.getTaskId(), Operation.FRONTEND_PUBLISH);
            assertThat(reviewed.path("outcome").asText()).isEqualTo("UNKNOWN");
            assertThat(reviewed.path("reviewed").asBoolean()).isTrue();
        }
    }

    @Test void backendResultPreservesUnknownAndReleasesOnlyAfterAnExactReview() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db, Operation.FRONTEND_PUBLISH);
            assertThat(f.results.accept(f.executor, MaintenanceResult.frontend(f.dispatch.getTaskId(),
                    f.dispatch.getDispatchId(), Outcome.SUCCEEDED, null))).isTrue();
            String task = UUID.randomUUID().toString();
            String dispatch = UUID.randomUUID().toString();
            seedBackendTask(db, f, task, dispatch, String.join("", Collections.nCopies(64, "a")), 4096);

            MaintenanceResult result = MaintenanceResult.backendPublication(task, dispatch,
                    Operation.WAR_PUBLISH, Outcome.UNKNOWN, null);
            assertThat(f.results.accept(f.entry, result)).isFalse();
            assertThat(f.results.accept(f.executor, result, () -> false)).isFalse();
            assertThat(f.results.accept(f.executor, result)).isTrue();
            assertThat(f.results.accept(f.executor, result)).isTrue();
            assertThat(f.results.accept(f.executor, MaintenanceResult.backendPublication(
                    task, dispatch, Operation.WAR_PUBLISH, Outcome.SUCCEEDED, null))).isFalse();
            assertCount(db, "maintenance_resource_locks", 1);
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            assertThat(views.findJob(f.entry, f.account, task, Operation.WAR_PUBLISH).path("outcome").asText())
                    .isEqualTo("UNKNOWN");
            com.fasterxml.jackson.databind.node.ObjectNode review = com.fasterxml.jackson.databind.node.JsonNodeFactory
                    .instance.objectNode().put("taskId", task).put("dispatchId", dispatch)
                    .put("executorNodeId", f.executor).put("operation", "WAR_PUBLISH")
                    .put("inspectionReference", "CHG-PACKAGE-001");
            assertThat(f.results.reconcileBackendPublication(review.deepCopy().put("operation", "INTERFACE_PUBLISH")))
                    .isFalse();
            assertThat(f.results.reconcileBackendPublication(review)).isTrue();
            assertThat(f.results.reconcileBackendPublication(review)).isTrue();
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);
            assertThat(views.findJob(f.entry, f.account, task, Operation.WAR_PUBLISH).path("reviewed").asBoolean())
                    .isTrue();
        }
    }

    @Test void backendSourcesRequireAReadyNodeAndTheAuthorizedContinuousLease() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db, Operation.FRONTEND_PUBLISH);
            assertThat(f.results.accept(f.executor, MaintenanceResult.frontend(f.dispatch.getTaskId(),
                    f.dispatch.getDispatchId(), Outcome.SUCCEEDED, null))).isTrue();
            byte[] bytes = {1, 2, 3, 4};
            MaintenancePackageStore packages = MaintenancePackageStore.openPrivate(directory.resolve("sources"));
            String digest = packages.receive(new java.io.ByteArrayInputStream(bytes), bytes.length, () -> true);
            String task = UUID.randomUUID().toString();
            seedBackendTask(db, f, task, null, digest, bytes.length);
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            MaintenanceClaimStore claims = new MaintenanceClaimStore(db);
            MaintenanceOfferEndpoint endpoint = new MaintenanceOfferEndpoint(claims, () -> true, null, packages);
            com.fasterxml.jackson.databind.node.ObjectNode poll = com.fasterxml.jackson.databind.node.JsonNodeFactory
                    .instance.objectNode().put("receiverId", UUID.randomUUID().toString());
            assertThat(claims.claim(f.executor, epoch, () -> true)).isEmpty();
            assertThat(endpoint.poll(f.executor, epoch, lease, poll, () -> true).isNull()).isTrue();
            poll.put("backendPackageReady", true);
            com.fasterxml.jackson.databind.JsonNode offer = endpoint.poll(f.executor, epoch, lease, poll, () -> true);
            assertThat(offer.path("taskId").asText()).isEqualTo(task);
            String dispatch = offer.path("dispatchId").textValue();
            com.fasterxml.jackson.databind.node.ObjectNode source = com.fasterxml.jackson.databind.node.JsonNodeFactory
                    .instance.objectNode().put("taskId", task).put("dispatchId", dispatch).put("sourceOffset", 0);
            assertThat(endpoint.poll(f.executor, epoch, lease, source, () -> true).isNull()).isTrue();
            com.fasterxml.jackson.databind.node.ObjectNode authorization = poll.deepCopy()
                    .put("taskId", task).put("dispatchId", dispatch);
            com.fasterxml.jackson.databind.node.ObjectNode unready = authorization.deepCopy();
            unready.remove("backendPackageReady");
            assertThat(endpoint.poll(f.executor, epoch, lease, unready, () -> true).booleanValue()).isFalse();
            assertThat(endpoint.poll(f.executor, epoch, lease, authorization, () -> true).booleanValue()).isTrue();
            assertThat(endpoint.poll(f.executor, epoch, UUID.randomUUID().toString(), source, () -> true).isNull()).isTrue();
            assertThat(endpoint.poll(f.entry, epoch, lease, source, () -> true).isNull()).isTrue();
            assertThat(endpoint.poll(f.executor, epoch, lease, source, () -> false).isNull()).isTrue();
            assertThat(endpoint.poll(f.executor, epoch, lease, source, () -> true).path("bytes").binaryValue())
                    .containsExactly(bytes);
        }
    }

    // Seed a task while browser admission for backend publication is disabled.
    private static void seedBackendTask(ToolkitDatabase db, Fixture f, String task, String dispatch,
                                        String digest, int size) throws SQLException {
        Operation operation = Operation.WAR_PUBLISH;
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        MaintenanceTargets targets = new MaintenanceTargets(db);
        long executionRevision = targets.publishExecution(f.executor, 1, Collections.singletonList(
                new MaintenanceTargets.ExecutionTarget("database", operation, "resource", fingerprint)));
        long settingsRevision = targets.publishEntry(f.entry, 1, Collections.singletonList(
                new MaintenanceTargets.EntryTarget("database", operation, f.executor, executionRevision, "database")));
        db.transaction(c -> {
            insert(c, "INSERT INTO tasks (id,node_id,account_id,feature_id,task_state) VALUES (?,?,?,?,?)",
                    task, f.entry, f.account, operation.getFeature(), dispatch == null ? "QUEUED" : "DISPATCHED");
            insert(c, "INSERT INTO maintenance_tasks (task_id,account_id,node_id,settings_revision,target_id,"
                            + "operation_id,resource_id,request_key,request_hash,login_revision,update_json) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,1,?)",
                    task, f.account, f.entry, settingsRevision, "database", operation.name(),
                    "resource", "backend-test", new byte[32],
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                            .put("sha256", digest).put("sizeBytes", size).toString());
            insert(c, "INSERT INTO maintenance_task_bindings (task_id,node_id,resource_id,operation_id,"
                            + "executor_node_id,executor_revision,executor_target_id) VALUES (?,?,?,?,?,?,?)",
                    task, f.entry, "resource", operation.name(), f.executor, executionRevision, "database");
            if (dispatch == null) {
                insert(c, "INSERT INTO maintenance_task_outbox (task_id) VALUES (?)", task);
            } else {
                insert(c, "INSERT INTO maintenance_task_dispatches (task_id,dispatch_id,center_epoch) VALUES (?,?,?)",
                        task, dispatch, UUID.randomUUID().toString());
            }
            insert(c, "INSERT INTO maintenance_resource_locks (node_id,resource_id,task_id) VALUES (?,?,?)",
                    f.entry, "resource", task);
            insert(c, "INSERT INTO account_active_tasks (account_id,task_id) VALUES (?,?)", f.account, task);
            return null;
        });
    }

    private static void insert(Connection c, String sql, Object... values) throws SQLException {
        try (java.sql.PreparedStatement statement = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            assertThat(statement.executeUpdate()).isEqualTo(1);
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
            this(db, Operation.RELATIONS_OVERVIEW);
        }

        private Fixture(ToolkitDatabase db, Operation operation) throws Exception {
            registration = new NodeRegistrationService(db);
            entry = pair("entry");
            executor = pair("executor");
            MaintenanceTargets targets = new MaintenanceTargets(db);
            boolean confirmed = operation.isMiddleware() || operation == Operation.FRONTEND_PUBLISH;
            String fingerprint = String.join("", Collections.nCopies(64, "a"));
            targets.publishExecution(executor, 0, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("database", operation, "resource",
                            confirmed ? fingerprint : null)));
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
                    Collections.singleton(operation.getFeature())).getId();
            accounts.changeLoginPassword(account, initial, password);
            accounts.setSecondaryPassword(account, password, secondary);
            MaintenanceTaskStore tasks = new MaintenanceTaskStore(accounts, repository);
            tasks.admit(accounts.authenticateForSession("operator", password),
                    new MaintenanceTaskRequest(entry, "database", 1, "request", operation,
                            operation == Operation.FRONTEND_PUBLISH ? com.fasterxml.jackson.databind.node.JsonNodeFactory
                                    .instance.objectNode().put("sha256", fingerprint).put("sizeBytes", 4096) : null));
            MaintenanceClaimStore claims = new MaintenanceClaimStore(db);
            if (confirmed) {
                assertThat(claims.claim(executor, "old-epoch", () -> true)).isEmpty();
                String epoch = UUID.randomUUID().toString();
                String lease = UUID.randomUUID().toString();
                String receiver = UUID.randomUUID().toString();
                dispatch = claims.offer(executor, epoch, lease, receiver, () -> true).get();
                assertThat(claims.authorize(executor, epoch, lease, receiver, dispatch.getTaskId(),
                        dispatch.getDispatchId(), () -> false)).isFalse();
                assertThat(claims.authorize(executor, epoch, lease, receiver, dispatch.getTaskId(),
                        dispatch.getDispatchId(), () -> true)).isTrue();
            } else {
                dispatch = claims.claim(executor, "old-epoch", () -> true).get();
            }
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
