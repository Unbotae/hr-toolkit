package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore.Claim;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.EntryTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackupMaintenanceStoreTest {
    private static final String ENTRY_TARGET = "configured-plan";
    private static final String EXECUTOR_TARGET = "local-plan";
    private static final String SCOPE = String.join("", Collections.nCopies(64, "a"));

    @TempDir Path directory;

    @Test void oneTimeExportUsesAuthorizedDispatchAndPersistsDistinctAcceptanceAndOutcome() throws Exception {
        Operation start = Operation.BACKUP_EXPORT_START;
        Operation status = Operation.BACKUP_EXPORT_STATUS;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db, start, status);
            MaintenanceClaimStore claims = new MaintenanceClaimStore(db);
            MaintenanceOfferEndpoint endpoint = new MaintenanceOfferEndpoint(claims, () -> true);
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            ObjectNode poll = object().put("receiverId", UUID.randomUUID().toString());
            String attempt = fixture.admit("start", start, object().put("volumeSize", "128M"));
            assertThat(claims.claim(fixture.executor, epoch, () -> true)).isEmpty();
            JsonNode offer = endpoint.poll(fixture.executor, epoch, lease, poll, () -> true);
            assertThat(offer.path("taskId").asText()).isEqualTo(attempt);
            String dispatch = offer.path("dispatchId").asText();
            assertThat(endpoint.poll(fixture.executor, epoch, lease,
                    poll.deepCopy().put("taskId", attempt).put("dispatchId", dispatch), () -> true).booleanValue()).isTrue();
            ObjectNode accepted = object().put("attemptId", attempt).put("exportState", "ACCEPTED");
            assertThat(fixture.results.accept(fixture.executor, MaintenanceResult.backup(
                    attempt, dispatch, start, Outcome.SUCCEEDED, accepted.deepCopy().put("attemptId", dispatch), null))).isFalse();
            assertThat(fixture.results.accept(fixture.executor, MaintenanceResult.backup(
                    attempt, dispatch, start, Outcome.SUCCEEDED, accepted, null))).isTrue();
            assertCount(db, "maintenance_resource_locks", 0);
            String query = fixture.admit("query", status, object().put("attemptId", attempt));
            JsonNode queryOffer = endpoint.poll(fixture.executor, epoch, lease, poll, () -> true);
            String queryDispatch = queryOffer.path("dispatchId").asText();
            assertThat(endpoint.poll(fixture.executor, epoch, lease,
                    poll.deepCopy().put("taskId", query).put("dispatchId", queryDispatch), () -> true).booleanValue()).isTrue();
            ObjectNode exported = accepted.deepCopy().put("exportState", "EXPORTED");
            assertThat(fixture.results.accept(fixture.executor, MaintenanceResult.backup(
                    query, queryDispatch, status, Outcome.SUCCEEDED, exported, null))).isTrue();
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            assertThat(views.findJob(fixture.entry, fixture.login.getAccountId(), attempt, start).path("data")).isEqualTo(accepted);
            assertThat(views.findJob(fixture.entry, fixture.login.getAccountId(), query, status).path("data")).isEqualTo(exported);
        }
    }

    @Test void downloadCannotBeOfferedOrAuthorizedWithoutAWaitingDestination() throws Exception {
        Operation op = Operation.BACKUP_ARTIFACT_DOWNLOAD;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory);
             com.hrtoolkit.console.platform.transport.BackupDownloadBroker broker =
                     new com.hrtoolkit.console.platform.transport.BackupDownloadBroker()) {
            Fixture fixture = new Fixture(db, op);
            String task = fixture.admit("download", op,
                    object().put("attemptId", UUID.randomUUID().toString()).put("artifactToken", SCOPE).put("sizeBytes", 3));
            MaintenanceOfferEndpoint endpoint = new MaintenanceOfferEndpoint(new MaintenanceClaimStore(db), () -> true, broker);
            String epoch = UUID.randomUUID().toString();
            String lease = UUID.randomUUID().toString();
            ObjectNode poll = object().put("receiverId", UUID.randomUUID().toString());
            assertThat(endpoint.poll(fixture.executor, epoch, lease, poll, () -> true).isNull()).isTrue();
            assertCount(db, "maintenance_task_offers", 0);
            ObjectNode authorize;
            try (com.hrtoolkit.console.platform.transport.BackupDownloadBroker.WaitingDownload waiting =
                         broker.awaitDispatch(task, new java.io.ByteArrayOutputStream(),
                                 System.nanoTime() + Duration.ofSeconds(20).toNanos(), () -> true)) {
                JsonNode offer = endpoint.poll(fixture.executor, epoch, lease, poll, () -> true);
                assertThat(offer.path("taskId").textValue()).isEqualTo(task);
                authorize = poll.deepCopy().put("taskId", task).put("dispatchId", offer.path("dispatchId").textValue());
            }
            assertThat(endpoint.poll(fixture.executor, epoch, lease, authorize, () -> true).booleanValue()).isFalse();
            assertCount(db, "maintenance_task_dispatches", 0);
            try (com.hrtoolkit.console.platform.transport.BackupDownloadBroker.WaitingDownload waiting =
                         broker.awaitDispatch(task, new java.io.ByteArrayOutputStream(),
                                 System.nanoTime() + Duration.ofSeconds(20).toNanos(), () -> true)) {
                assertThat(endpoint.poll(fixture.executor, epoch, lease, authorize, () -> true).booleanValue()).isTrue();
                assertCount(db, "maintenance_task_dispatches", 1);
            }
        }
    }

    @Test void downloadDispatchRetainsTargetAndRejectsCompletionForDifferentBytes() throws Exception {
        Operation op = Operation.BACKUP_ARTIFACT_DOWNLOAD;
        String attempt = UUID.randomUUID().toString();
        String token = String.join("", Collections.nCopies(64, "d"));
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture fixture = new Fixture(db, op);
            ObjectNode parameters = object().put("attemptId", attempt).put("artifactToken", token).put("sizeBytes", 2048L);
            String task = fixture.admit("download", op, parameters);
            Claim claim = fixture.claim();
            assertThat(claim.getTaskId()).isEqualTo(task);
            assertThat(BackupTaskPayload.download(claim.dispatchEnvelope().path("update"))).isEqualTo(parameters);
            ObjectNode metadata = object().put("attemptId", attempt).put("sizeBytes", 2048L);
            assertThat(fixture.results.accept(fixture.executor, success(claim, op,
                    metadata.deepCopy().put("sizeBytes", 2047L)))).isFalse();
            assertCount(db, "maintenance_resource_locks", 1);
            assertThat(fixture.results.accept(fixture.executor, success(claim, op, metadata))).isTrue();
            assertCount(db, "maintenance_resource_locks", 0);
            assertAuditHasNoPayload(db, token);
        }
    }

    @Test void reconcilesAnExactBackupReceiptOnceWithoutReplacingTheUnknownResult() throws Exception {
        Operation operation = Operation.BACKUP_ARTIFACT_DELETE;
        String attempt = "383339ee-71ca-4ea0-b46b-33918507b034";
        String token = String.join("", Collections.nCopies(64, "d"));
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db, operation);
            ObjectNode artifact = object().put("attemptId", attempt).put("artifactToken", token);
            String task = f.admit("recovery", operation, artifact);
            String epoch = UUID.randomUUID().toString();
            Claim claim = new MaintenanceClaimStore(db).claim(f.executor, epoch, () -> true).get();
            MaintenanceDispatch dispatch = new MaintenanceDispatch(task, claim.getDispatchId(), f.executor, 1,
                    EXECUTOR_TARGET, claim.getResourceId(), operation, epoch, 1, SCOPE, artifact);
            MaintenanceResult removed = success(claim, operation, object().put("attemptId", attempt).put("removed", true));
            Instant expired = Instant.now().minusSeconds(1);
            String digest = BackupRecoveryEvidence.digest(BackupTaskPayload.mailboxRequest(operation, task, expired, artifact)
                    .toString().getBytes(StandardCharsets.UTF_8));
            ObjectNode evidence = BackupRecoveryEvidence.fromNode(dispatch, expired, digest, removed);
            assertThat(f.results.recoverBackup(evidence)).isFalse();
            MaintenanceResult unknown = MaintenanceResult.backup(task, claim.getDispatchId(), operation, Outcome.UNKNOWN, null, null);
            assertThat(f.results.accept(f.executor, unknown)).isTrue();
            assertThat(f.results.recoverBackup(evidence.deepCopy().put("executorNodeId", f.entry))).isFalse();
            assertThat(f.results.recoverBackup(evidence.deepCopy().put("scopeFingerprint", token))).isFalse();
            assertThat(f.results.recoverBackup(evidence.deepCopy().put("parametersSha256", token))).isFalse();
            assertThat(f.results.recoverBackup(evidence.deepCopy().put("requestExpiresAt", Instant.now().plusSeconds(120).toString()))).isFalse();
            ObjectNode wrongAttempt = evidence.deepCopy();
            ((ObjectNode) wrongAttempt.path("data")).put("attemptId", UUID.randomUUID().toString());
            assertThat(f.results.recoverBackup(wrongAttempt)).isFalse();
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);
            assertThat(f.results.recoverBackup(evidence)).isTrue();
            assertThat(f.results.recoverBackup(evidence)).isTrue();
            assertThat(f.results.recoverBackup(evidence.deepCopy().put("requestSha256", token))).isFalse();
            assertThat(f.results.accept(f.executor, unknown)).isTrue();
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_BACKUP_RECONCILED'", 1);
            assertAuditHasNoPayload(db, token);
            ObjectNode view = new MaintenanceTaskViews(db).findJob(f.entry, f.login.getAccountId(), task, operation);
            assertThat(view.path("status").asText()).isEqualTo("UNKNOWN");
            assertThat(view.path("verifiedOutcome").asText()).isEqualTo("SUCCEEDED");
            assertThat(view.path("data").isNull()).isTrue();
        }
    }

    @Test void dispatchesCanonicalUpdateOnlyToTheBoundExecutorAndKeepsPayloadOutOfAudit() throws Exception {
        String entry;
        String executor;
        String id;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            entry = f.entry;
            executor = f.executor;
            id = f.admit("write", Operation.BACKUP_PLAN_UPDATE, update("05:17"));
            assertThat(f.admit("write", Operation.BACKUP_PLAN_UPDATE, update("05:17"))).isEqualTo(id);
            assertThatThrownBy(() -> f.admit("write", Operation.BACKUP_PLAN_UPDATE, update("12:00")))
                    .hasMessage("IDEMPOTENCY_CONFLICT");
            assertThatThrownBy(() -> f.admit("history", Operation.BACKUP_HISTORY, null))
                    .hasMessage("TARGET_BUSY");
            assertThat(new MaintenanceClaimStore(db).claim(entry, "epoch", () -> true)).isEmpty();
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Claim claim = new MaintenanceClaimStore(db).claim(executor, "epoch", () -> true).get();
            ObjectNode envelope = claim.dispatchEnvelope();
            assertThat(claim.getTaskId()).isEqualTo(id);
            assertThat(claim.getOperation()).isEqualTo(Operation.BACKUP_PLAN_UPDATE);
            assertThat(envelope.path("executorTargetId").asText()).isEqualTo(EXECUTOR_TARGET);
            assertThat(envelope.path("scopeFingerprint").asText()).isEqualTo(SCOPE);
            assertThat(envelope.path("update")).isEqualTo(update("05:17"));
            assertThat(new MaintenanceClaimStore(db).claim(executor, "epoch", () -> true)).isEmpty();
            assertAuditHasNoPayload(db, "05:17");
        }
    }

    @Test void verifiesTheAdmittedUpdateAndReplaysOnlyTheSameTypedCompletion() throws Exception {
        MaintenanceResult result;
        String entry;
        String executor;
        String account;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            entry = f.entry;
            executor = f.executor;
            account = f.login.getAccountId();
            String id = f.admit("write", Operation.BACKUP_PLAN_UPDATE, update("05:17"));
            Claim claim = f.claim();
            ObjectNode plan = plan(3, "05:17");
            result = success(claim, Operation.BACKUP_PLAN_UPDATE, plan);
            assertThat(f.results.accept(entry, result)).isFalse();
            assertThat(f.results.accept(executor, success(claim, Operation.BACKUP_PLAN_READ, plan))).isFalse();
            assertThat(f.results.accept(executor, new MaintenanceResult(id, claim.getDispatchId(),
                    Outcome.SUCCEEDED, 5))).isFalse();
            assertThat(f.results.accept(executor, success(claim, Operation.BACKUP_PLAN_UPDATE, plan(4, "05:17"))))
                    .isFalse();
            assertThat(f.results.accept(executor, success(claim, Operation.BACKUP_PLAN_UPDATE, plan(3, "05:18"))))
                    .isFalse();
            ((ObjectNode) plan.path("plan")).put("enabled", false);
            assertThat(f.results.accept(executor, success(claim, Operation.BACKUP_PLAN_UPDATE, plan))).isFalse();
            ((ObjectNode) plan.path("plan")).put("enabled", true).put("zone", "Asia/Tokyo");
            assertThat(f.results.accept(executor, success(claim, Operation.BACKUP_PLAN_UPDATE, plan))).isFalse();
            assertCount(db, "maintenance_backup_task_results", 0);
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);
            assertThat(f.results.accept(executor, result)).isTrue();
            assertCount(db, "maintenance_task_results", 0);
            assertCount(db, "maintenance_backup_task_results", 1);
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);
            assertAuditHasNoPayload(db, "05:17");
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            MaintenanceResultStore results = results(db);
            assertThat(results.accept(executor, result)).isTrue();
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            assertThat(views.findJob(entry, account, result.getTaskId(), Operation.BACKUP_PLAN_UPDATE).path("data"))
                    .isEqualTo(plan(3, "05:17"));
            assertThat(views.findJob(entry, account, result.getTaskId(), Operation.BACKUP_PLAN_READ)).isNull();
            assertThat(views.findJob(executor, account, result.getTaskId(), Operation.BACKUP_PLAN_UPDATE)).isNull();
            assertThat(views.findJob(entry, "other-account", result.getTaskId(), Operation.BACKUP_PLAN_UPDATE)).isNull();
            assertThat(views.findRelationsJob(entry, account, result.getTaskId())).isNull();
            assertCount(db, "audit_events WHERE event_type='MAINTENANCE_TASK_RESULT_RECORDED'", 1);
        }
    }

    @Test void historyIsBoundToItsFeatureAndRejectsAReplayWithDifferentData() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String id = f.admit("history", Operation.BACKUP_HISTORY, null);
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            JsonNode targets = views.currentTargets(f.entry, Operation.BACKUP_HISTORY).path("targets");
            assertThat(targets).hasSize(1);
            assertThat(targets.get(0).path("targetId").asText()).isEqualTo(ENTRY_TARGET);
            assertThat(views.currentRelationsTargets(f.entry).path("targets")).isEmpty();
            assertThat(views.findJob(f.entry, f.login.getAccountId(), id, Operation.BACKUP_HISTORY).path("data").isNull())
                    .isTrue();
            sql(db, "UPDATE tasks SET feature_id='db.backup.schedule'");
            assertThat(new MaintenanceClaimStore(db).claim(f.executor, "epoch", () -> true)).isEmpty();
            assertThat(views.findJob(f.entry, f.login.getAccountId(), id, Operation.BACKUP_HISTORY)).isNull();
            sql(db, "UPDATE tasks SET feature_id='db.backup.mode'");
            Claim claim = f.claim();
            assertThat(claim.dispatchEnvelope().has("update")).isFalse();
            MaintenanceResult empty = success(claim, Operation.BACKUP_HISTORY, history());
            assertThat(f.results.accept(f.executor, empty)).isTrue();
            ObjectNode changed = history();
            changed.withArray("attempts").addObject().put("attemptId", "383339ee-71ca-4ea0-b46b-33918507b034")
                    .put("state", "ARTIFACT_UNVERIFIED").put("reason", "DEXP_EXIT_ZERO")
                    .put("startedAt", "2026-11-11T05:00:00Z").put("finishedAt", "2026-11-11T05:00:10Z")
                    .put("sizeBytes", 256);
            assertThat(f.results.accept(f.executor, success(claim, Operation.BACKUP_HISTORY, changed))).isFalse();
            assertThat(f.results.accept(f.executor, empty)).isTrue();
        }
    }

    @Test void revisionConflictReleasesHoldsAndAnUncertainUpdateKeepsThem() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            f.admit("conflict", Operation.BACKUP_PLAN_UPDATE, update("05:17"));
            Claim first = f.claim();
            MaintenanceResult conflict = MaintenanceResult.backup(first.getTaskId(), first.getDispatchId(),
                    Operation.BACKUP_PLAN_UPDATE, Outcome.FAILED_SAFE, null, Reason.REVISION_CONFLICT);
            assertThat(f.results.accept(f.executor, conflict)).isTrue();
            ObjectNode view = new MaintenanceTaskViews(db).findJob(f.entry, f.login.getAccountId(),
                    first.getTaskId(), Operation.BACKUP_PLAN_UPDATE);
            assertThat(view.path("reason").asText()).isEqualTo("REVISION_CONFLICT");
            assertThat(view.path("data").isNull()).isTrue();
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);

            f.admit("unsupported-zone", Operation.BACKUP_PLAN_UPDATE, update("05:17").put("zone", "Example/Future"));
            Claim invalid = f.claim();
            assertThat(f.results.accept(f.executor, MaintenanceResult.backup(invalid.getTaskId(), invalid.getDispatchId(),
                    Operation.BACKUP_PLAN_UPDATE, Outcome.FAILED_SAFE, null, Reason.INVALID_ZONE))).isTrue();
            assertThat(new MaintenanceTaskViews(db).findJob(f.entry, f.login.getAccountId(), invalid.getTaskId(),
                    Operation.BACKUP_PLAN_UPDATE).path("reason").asText()).isEqualTo("INVALID_ZONE");
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);

            f.admit("uncertain", Operation.BACKUP_PLAN_UPDATE, update("05:17"));
            Claim second = f.claim();
            MaintenanceResult unknown = MaintenanceResult.backup(second.getTaskId(), second.getDispatchId(),
                    Operation.BACKUP_PLAN_UPDATE, Outcome.UNKNOWN, null, null);
            assertThat(f.results.accept(f.executor, unknown)).isTrue();
            assertThat(f.results.accept(f.executor, unknown)).isTrue();
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);
        }
    }

    @Test void matchesDeletionReceiptsToTheAdmittedAttemptAndRetainsUnknownHolds() throws Exception {
        Operation operation = Operation.BACKUP_ARTIFACT_DELETE;
        String attempt = "383339ee-71ca-4ea0-b46b-33918507b034";
        String token = String.join("", Collections.nCopies(64, "d"));
        ObjectNode artifact = object().put("attemptId", attempt).put("artifactToken", token);
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db, operation);
            String taskId = f.admit("remove", operation, artifact);
            assertThat(f.admit("remove", operation, artifact)).isEqualTo(taskId);
            ObjectNode changedProof = artifact.deepCopy().put("artifactToken", String.join("", Collections.nCopies(64, "b")));
            assertThatThrownBy(() -> f.admit("remove", operation, changedProof)).hasMessage("IDEMPOTENCY_CONFLICT");
            assertThat(new MaintenanceClaimStore(db).claim(f.entry, "epoch", () -> true)).isEmpty();
            Claim claim = f.claim();
            assertThat(claim.dispatchEnvelope().path("update")).isEqualTo(artifact);
            ObjectNode removed = object().put("attemptId", attempt).put("removed", true);
            MaintenanceResult result = success(claim, operation, removed);
            assertThat(f.results.accept(f.entry, result)).isFalse();
            assertThat(f.results.accept(f.executor, success(claim, operation,
                    removed.deepCopy().put("attemptId", "383339ee-71ca-4ea0-b46b-33918507b035")))).isFalse();
            assertThatThrownBy(() -> success(claim, operation, removed.deepCopy().put("removed", false)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertCount(db, "maintenance_resource_locks", 1);
            assertThat(f.results.accept(f.executor, result)).isTrue();
            assertThat(f.results.accept(f.executor, result)).isTrue();
            assertCount(db, "maintenance_resource_locks", 0);
            assertThat(new MaintenanceTaskViews(db).findJob(f.entry, f.login.getAccountId(), taskId, operation).path("data"))
                    .isEqualTo(removed);
            assertAuditHasNoPayload(db, token);

            f.admit("stale", operation, artifact);
            Claim stale = f.claim();
            MaintenanceResult refused = MaintenanceResult.backup(stale.getTaskId(), stale.getDispatchId(),
                    operation, Outcome.FAILED_SAFE, null, Reason.ARTIFACT_UNAVAILABLE);
            assertThat(f.results.accept(f.executor, refused)).isTrue();
            assertCount(db, "maintenance_resource_locks", 0);
            assertCount(db, "account_active_tasks", 0);

            f.admit("unknown", operation, artifact);
            Claim unknown = f.claim();
            assertThat(f.results.accept(f.executor, MaintenanceResult.backup(unknown.getTaskId(), unknown.getDispatchId(),
                    operation, Outcome.UNKNOWN, null, null))).isTrue();
            assertThat(f.results.accept(f.executor, success(unknown, operation, removed))).isFalse();
            assertCount(db, "maintenance_resource_locks", 1);
            assertCount(db, "account_active_tasks", 1);
            assertAuditHasNoPayload(db, token);
            try (Connection c = db.openConnection(); Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT details_json FROM audit_events "
                         + "WHERE event_type='MAINTENANCE_TASK_RESULT_RECORDED'")) {
                ObjectMapper json = new ObjectMapper();
                List<String> outcomes = new ArrayList<>();
                while (r.next()) {
                    JsonNode details = json.readTree(r.getString(1));
                    assertThat(details.path("attemptId").asText()).isEqualTo(attempt);
                    outcomes.add(details.path("outcome").asText());
                }
                assertThat(outcomes).containsExactlyInAnyOrder("SUCCEEDED", "FAILED_SAFE", "UNKNOWN");
            }
        }
    }

    private static ObjectNode update(String time) {
        return object().put("expectedRevision", 2L).put("enabled", true).put("zone", "UTC").put("time", time);
    }

    private static ObjectNode plan(long revision, String time) {
        return object().set("plan", object().put("revision", revision).put("enabled", true)
                .put("zone", "UTC").put("time", time));
    }

    private static ObjectNode history() {
        ObjectNode data = object().put("limit", 30);
        data.putArray("attempts");
        return data;
    }

    private static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }

    private static MaintenanceResult success(Claim claim, Operation operation, ObjectNode data) {
        return MaintenanceResult.backup(claim.getTaskId(), claim.getDispatchId(), operation, Outcome.SUCCEEDED, data, null);
    }

    private static MaintenanceResultStore results(ToolkitDatabase db) {
        JdbcAccountRepository repository = new JdbcAccountRepository(db);
        return new MaintenanceResultStore(new AccountService(repository, new SecretHasher(), ignored -> { }), repository);
    }

    private static void sql(ToolkitDatabase db, String sql) throws SQLException {
        try (Connection c = db.openConnection(); Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }

    private static void assertCount(ToolkitDatabase db, String tableAndCondition, int count) throws SQLException {
        try (Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + tableAndCondition)) {
            assertThat(r.next()).isTrue();
            assertThat(r.getInt(1)).as(tableAndCondition).isEqualTo(count);
        }
    }

    private static void assertAuditHasNoPayload(ToolkitDatabase db, String time) throws SQLException {
        for (String table : Arrays.asList("task_events", "audit_events WHERE event_type LIKE 'MAINTENANCE_TASK_%'")) {
            try (Connection c = db.openConnection(); Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT details_json FROM " + table)) {
                assertThat(r.next()).isTrue();
                do {
                    assertThat(r.getString(1)).doesNotContain(time, "\"update\"", "\"data\"");
                } while (r.next());
            }
        }
    }

    private static final class Fixture {
        final ToolkitDatabase db;
        final String entry;
        final String executor;
        final AccountService.SessionAuthorization login;
        final MaintenanceTaskStore tasks;
        final MaintenanceResultStore results;

        Fixture(ToolkitDatabase db, Operation... additionalOperations) throws Exception {
            this.db = db;
            NodeRegistrationService registration = new NodeRegistrationService(db);
            entry = pair(registration, "entry");
            executor = pair(registration, "executor");
            List<ExecutionTarget> executionTargets = new ArrayList<>();
            List<EntryTarget> entryTargets = new ArrayList<>();
            List<Operation> operations = new ArrayList<>(Arrays.asList(Operation.BACKUP_PLAN_READ,
                    Operation.BACKUP_PLAN_UPDATE, Operation.BACKUP_HISTORY));
            operations.addAll(Arrays.asList(additionalOperations));
            for (Operation operation : operations) {
                executionTargets.add(new ExecutionTarget(EXECUTOR_TARGET, operation, "db-resource", SCOPE));
                entryTargets.add(new EntryTarget(ENTRY_TARGET, operation, executor, 1, EXECUTOR_TARGET));
            }
            MaintenanceTargets targets = new MaintenanceTargets(db);
            targets.publishExecution(executor, 0, executionTargets);
            targets.publishEntry(entry, 0, entryTargets);

            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            String initial = "fixture-initial-password";
            String password = "fixture-login-password";
            String secondary = "fixture-secondary-password";
            String admin = accounts.initializeAdministrator("administrator", initial).getId();
            accounts.changeLoginPassword(admin, initial, password);
            accounts.setSecondaryPassword(admin, password, secondary);
            HashSet<String> grants = new HashSet<>();
            for (Operation operation : operations) grants.add(operation.getFeature());
            String operator = accounts.createOperator(admin, "operator", initial, Collections.singleton(entry), grants).getId();
            accounts.changeLoginPassword(operator, initial, password);
            accounts.setSecondaryPassword(operator, password, secondary);
            login = accounts.authenticateForSession("operator", password);
            tasks = new MaintenanceTaskStore(accounts, repository);
            results = new MaintenanceResultStore(accounts, repository);
        }

        String admit(String key, Operation operation, ObjectNode update) {
            return tasks.admit(login, new MaintenanceTaskRequest(entry, ENTRY_TARGET, 1, key, operation, update)).getTaskId();
        }

        Claim claim() throws SQLException {
            return new MaintenanceClaimStore(db).claim(executor, "epoch", () -> true).get();
        }

        private static String pair(NodeRegistrationService registration, String name) throws SQLException {
            Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(5));
            registration.pair(invitation.getNodeId(), invitation.getCode());
            return invitation.getNodeId();
        }
    }
}
