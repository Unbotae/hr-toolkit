package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountState;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.EntryTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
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

    @Test void databaseUpgradeRequiresWindowScopedAdmission() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            MaintenanceTaskRequest upgrade = new MaintenanceTaskRequest(f.nodeId, "primary", 1, "upgrade",
                    Operation.DATABASE_UPGRADE, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("sha256", String.join("", Collections.nCopies(64, "a")))
                    .put("sizeBytes", 3).put("begin", "2026-11-01 00:00:00")
                    .put("end", "2026-11-14 00:00:00").put("dryRun", true));
            assertThatThrownBy(() -> f.store.admit(f.login, upgrade))
                    .isInstanceOf(IllegalStateException.class).hasMessage("TARGET_UNAVAILABLE");
            assertRecords(db, 0);
        }
    }

    @Test void invalidatedUnlockEvidenceCannotAuthorizeOrSurviveAdmission() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String account = f.login.getAccountId();
            long priorRevision = f.accounts.get(account).getSecurityRevision();
            f.accounts.resetSecondaryPassword(f.admin, account);
            f.accounts.setSecondaryPassword(account, LOGIN, SECONDARY);
            long currentRevision = f.accounts.get(account).getSecurityRevision();
            assertThat(currentRevision).isGreaterThan(priorRevision);

            MaintenanceTaskRequest request = request(f.nodeId, "primary", 1, "unlock-race");
            assertThatThrownBy(() -> f.store.admit(f.login, request, () -> true, priorRevision, () -> true, null))
                    .isInstanceOf(SecurityException.class);
            java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
            assertThatThrownBy(() -> f.store.admit(f.login, request, () -> true,
                    currentRevision, () -> checks.incrementAndGet() == 1, null))
                    .isInstanceOf(IllegalStateException.class).hasMessage("UNLOCK_DENIED");
            assertThat(checks).hasValue(2);
            assertRecords(db, 0);
        }
    }

    @Test void backendPublicationRequiresWindowScopedAdmissionEvenWithARegisteredTarget() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            MaintenanceTargets targets = new MaintenanceTargets(db);
            String fingerprint = String.join("", Collections.nCopies(64, "a"));
            long executionRevision = targets.publishExecution(f.nodeId, 1, Arrays.asList(
                    new ExecutionTarget("backend", Operation.WAR_PUBLISH, "service-a", fingerprint),
                    new ExecutionTarget("backend", Operation.INTERFACE_PUBLISH, "service-a", fingerprint)));
            long entryRevision = targets.publishEntry(f.nodeId, 1, Arrays.asList(
                    new EntryTarget("backend", Operation.WAR_PUBLISH, f.nodeId, executionRevision, "backend"),
                    new EntryTarget("backend", Operation.INTERFACE_PUBLISH, f.nodeId, executionRevision, "backend")));
            for (Operation operation : Arrays.asList(Operation.WAR_PUBLISH, Operation.INTERFACE_PUBLISH)) {
                MaintenanceTaskRequest request = new MaintenanceTaskRequest(f.nodeId, "backend", entryRevision,
                        operation.name(), operation, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                        .objectNode().put("sha256", fingerprint).put("sizeBytes", 3));
                assertThatThrownBy(() -> f.store.admit(f.login, request))
                        .isInstanceOf(IllegalStateException.class).hasMessage("TARGET_UNAVAILABLE");
            }
            assertRecords(db, 0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = MaintenanceResult.Outcome.class, names = {"FAILED_SAFE", "UNKNOWN"})
    void batchPublishesOneStepAtATimeAndStopsAfterFailure(MaintenanceResult.Outcome failure) throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            Operation kind = Operation.WAR_PUBLISH;
            MaintenancePackageStore packages = MaintenancePackageStore.openPrivate(directory.resolve("batch-sources"));
            String hash = packages.receive(new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), 3, () -> true);
            String newest = packages.receive(new java.io.ByteArrayInputStream(new byte[] {4, 5, 6}), 3, () -> true);
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            views.recordPackageVersion(kind, hash, 3, "rollout.war");
            views.recordPackageVersion(kind, newest, 3, "other.war");
            markOlderPackage(db, hash);
            Invitation invitation = f.registration.createInvitation("second batch executor", Duration.ofMinutes(5));
            String executorB = invitation.getNodeId();
            f.registration.pair(executorB, invitation.getCode());
            long execB = f.targets.publishExecution(executorB, 0,
                    Collections.singletonList(new ExecutionTarget("b", kind, "wal-b", hash)));
            long exec = f.targets.publishExecution(f.nodeId, 1, Arrays.asList(
                    new ExecutionTarget("a", kind, "wal-a", hash),
                    new ExecutionTarget("c", kind, "wal-c", hash)));
            long revision = f.targets.publishEntry(f.nodeId, 1, Arrays.asList(
                    new EntryTarget("a", kind, f.nodeId, exec, "a"),
                    new EntryTarget("alias", kind, f.nodeId, exec, "a"),
                    new EntryTarget("b", kind, executorB, execB, "b"),
                    new EntryTarget("c", kind, f.nodeId, exec, "c")));
            String account = publisher(f, "batch-owner");
            AccountService.SessionAuthorization login = f.accounts.authenticateForSession("batch-owner", LOGIN);
            long security = f.accounts.get(account).getSecurityRevision();
            String window = java.util.UUID.randomUUID().toString();
            String id = java.util.UUID.randomUUID().toString();
            MaintenanceBatchStore batch = new MaintenanceBatchStore(f.accounts, f.repository, packages);
            MaintenanceBatchStore.Target first = new MaintenanceBatchStore.Target(f.nodeId, revision, "a");
            MaintenanceBatchStore.Target second = new MaintenanceBatchStore.Target(f.nodeId, revision, "b");
            MaintenanceBatchStore.Target third = new MaintenanceBatchStore.Target(f.nodeId, revision, "c");
            assertThatThrownBy(() -> batch.create(login, id, kind, hash, 3, Arrays.asList(first,
                    new MaintenanceBatchStore.Target(f.nodeId, revision, "alias")), () -> true, security, () -> true))
                    .hasMessage("DUPLICATE_BATCH_RESOURCE");
            assertThatThrownBy(() -> batch.create(login, id, kind, hash, 3, Arrays.asList(first,
                    new MaintenanceBatchStore.Target(executorB, 1, "b")), () -> true, security, () -> true))
                    .isInstanceOf(SecurityException.class);
            batch.create(login, id, kind, hash, 3, Arrays.asList(first, second, third), () -> true, security, () -> true);
            batch.create(login, id, kind, hash, 3, Arrays.asList(first, second, third), () -> true, security, () -> true);
            assertThat(views.prunePackageSources(packages, 1).path("removed").asInt()).isZero();
            assertThatThrownBy(() -> batch.create(login, id, kind, hash, 3, Arrays.asList(second, first, third),
                    () -> true, security, () -> true)).hasMessage("BATCH_REQUEST_CONFLICT");
            assertThatThrownBy(() -> batch.submit(login, id, 0, f.nodeId, kind, window, () -> false, security, () -> true))
                    .hasMessage("MAINTENANCE_WINDOW_CLOSED");
            assertThatThrownBy(() -> batch.submit(login, id, 1, f.nodeId, kind, window, () -> true, security, () -> true))
                    .hasMessage("BATCH_WAITING");
            assertThatThrownBy(() -> batch.submit(login, id, 0, f.nodeId, kind, window, () -> true, security, () -> false))
                    .hasMessage("UNLOCK_DENIED");

            MaintenanceOfferEndpoint offer = new MaintenanceOfferEndpoint(new MaintenanceClaimStore(db, window),
                    () -> true, null, packages);
            MaintenanceResultStore results = new MaintenanceResultStore(f.accounts, f.repository);
            MaintenanceResultEndpoint endpoint = new MaintenanceResultEndpoint(results);
            String epoch = java.util.UUID.randomUUID().toString();
            String lease = java.util.UUID.randomUUID().toString();
            for (int i = 0; i < 2; i++) {
                final int step = i;
                java.util.concurrent.ExecutorService requests = java.util.concurrent.Executors.newFixedThreadPool(2);
                String task;
                try {
                    java.util.concurrent.Callable<MaintenanceTaskStore.Admission> submit = () ->
                            batch.submit(login, id, step, f.nodeId, kind, window, () -> true, security, () -> true);
                    java.util.concurrent.Future<MaintenanceTaskStore.Admission> aRequest = requests.submit(submit);
                    java.util.concurrent.Future<MaintenanceTaskStore.Admission> bRequest = requests.submit(submit);
                    MaintenanceTaskStore.Admission firstAdmission = aRequest.get(10, java.util.concurrent.TimeUnit.SECONDS);
                    MaintenanceTaskStore.Admission secondAdmission = bRequest.get(10, java.util.concurrent.TimeUnit.SECONDS);
                    assertThat(firstAdmission.isNewlyQueued()).isNotEqualTo(secondAdmission.isNewlyQueued());
                    task = firstAdmission.getTaskId();
                    assertThat(secondAdmission.getTaskId()).isEqualTo(task);
                } finally {
                    requests.shutdownNow();
                }
                assertThatThrownBy(() -> batch.submit(login, id, step + 1, f.nodeId, kind, window, () -> true, security, () -> true))
                        .hasMessage("BATCH_WAITING");
                com.fasterxml.jackson.databind.node.ObjectNode poll = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                        .objectNode().put("receiverId", java.util.UUID.randomUUID().toString()).put("backendPackageReady", true);
                String executor = step == 0 ? f.nodeId : executorB;
                com.fasterxml.jackson.databind.JsonNode selected = offer.poll(executor, epoch, lease, poll, () -> true);
                String dispatch = selected.path("dispatchId").asText();
                assertThat(selected.path("taskId").asText()).isEqualTo(task);
                poll.put("taskId", task).put("dispatchId", dispatch);
                assertThat(offer.poll(executor, epoch, lease, poll, () -> true).asBoolean()).isTrue();
                MaintenanceResult result = MaintenanceResult.publication(task, dispatch, kind,
                        step == 0 ? MaintenanceResult.Outcome.SUCCEEDED : failure, null, null);
                assertThat(endpoint.submit(executor, MaintenanceResultEndpoint.payload(result), () -> true)).isTrue();
                if (step == 1 && failure == MaintenanceResult.Outcome.UNKNOWN) {
                    assertThat(views.packageBatch(id, account, kind).path("steps").get(step).has("reviewed")).isFalse();
                    com.fasterxml.jackson.databind.node.ObjectNode review = poll.objectNode().put("taskId", task)
                            .put("dispatchId", dispatch).put("executorNodeId", executor).put("operation", kind.name())
                            .put("inspectionReference", "lab/sa6-original-file-checked");
                    assertThat(results.reconcileBackendPublication(review)).isTrue();
                    com.fasterxml.jackson.databind.JsonNode reviewed = views.packageBatch(id, account, kind);
                    assertThat(reviewed.path("status").asText()).isEqualTo("PAUSED");
                    assertThat(reviewed.path("steps").get(step).path("status").asText()).isEqualTo("UNKNOWN");
                    assertThat(reviewed.path("steps").get(step).path("reviewed").asBoolean()).isTrue();
                }
            }
            assertThatThrownBy(() -> batch.submit(login, id, 2, f.nodeId, kind, window, () -> true, security, () -> true))
                    .hasMessage("BATCH_PAUSED");
            assertThat(views.prunePackageSources(packages, 1).path("removed").asInt()).isZero();
            assertThat(packages.contains(hash, 3)).isTrue();
            try (java.sql.Connection c = db.openConnection(); java.sql.PreparedStatement q = c.prepareStatement(
                    "SELECT COUNT(*) FROM maintenance_batch_steps WHERE batch_id=? AND task_id IS NOT NULL")) {
                q.setString(1, id);
                try (java.sql.ResultSet rs = q.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).isEqualTo(2);
                }
            }
        }
    }

    @Test void retainedPackageDeletionRequiresOwnedSuccessfulPublicationAndSharesItsLock() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            MaintenancePackageStore packages = MaintenancePackageStore.openPrivate(directory.resolve("fixture-sources"));
            String digest = packages.receive(new java.io.ByteArrayInputStream(new byte[]{1, 2, 3}), 3, () -> true);
            long executor = f.targets.publishExecution(f.nodeId, 1, Collections.singletonList(
                    new ExecutionTarget("war", Operation.WAR_PUBLISH, "service-a", digest)));
            long revision = f.targets.publishEntry(f.nodeId, 1, Collections.singletonList(
                    new EntryTarget("app", Operation.WAR_PUBLISH, f.nodeId, executor, "war")));
            String account = publisher(f, "release-owner");
            String other = publisher(f, "other-publisher");
            AccountService.SessionAuthorization owner = f.accounts.authenticateForSession("release-owner", LOGIN);
            AccountService.SessionAuthorization stranger = f.accounts.authenticateForSession("other-publisher", LOGIN);
            String window = java.util.UUID.randomUUID().toString();
            long security = f.accounts.get(account).getSecurityRevision();
            long otherSecurity = f.accounts.get(other).getSecurityRevision();
            com.fasterxml.jackson.databind.node.JsonNodeFactory json = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
            MaintenanceTaskRequest publish = new MaintenanceTaskRequest(f.nodeId, "app", revision, "publish",
                    Operation.WAR_PUBLISH, json.objectNode().put("sha256", digest).put("sizeBytes", 3));
            String original = f.store.admit(owner, publish, () -> true, security, () -> true, window).getTaskId();
            MaintenanceTaskViews retention = new MaintenanceTaskViews(db);
            String newer = packages.receive(new java.io.ByteArrayInputStream(new byte[]{4, 5, 6}), 3, () -> true);
            retention.recordPackageVersion(Operation.WAR_PUBLISH, digest, 3, "queued.war");
            retention.recordPackageVersion(Operation.WAR_PUBLISH, newer, 3, "newest.war");
            markOlderPackage(db, digest);
            assertThat(retention.prunePackageSources(packages, 1).path("removed").asInt()).isZero();
            assertThat(packages.contains(digest, 3)).isTrue();
            MaintenanceTaskRequest delete = new MaintenanceTaskRequest(f.nodeId, "app", revision, "remove",
                    Operation.WAR_PREVIOUS_DELETE, json.objectNode().put("publicationTaskId", original));
            MaintenanceTaskRequest rollback = new MaintenanceTaskRequest(f.nodeId, "app", revision, "rollback",
                    Operation.WAR_PREVIOUS_ROLLBACK, json.objectNode().put("publicationTaskId", original));
            assertThatThrownBy(() -> f.store.admit(owner, rollback)).hasMessage("TARGET_UNAVAILABLE");
            assertThatThrownBy(() -> f.store.admit(owner, rollback, () -> true, security, () -> true, window))
                    .hasMessage("TARGET_UNAVAILABLE");
            assertThatThrownBy(() -> f.store.admit(owner, delete)).hasMessage("TARGET_UNAVAILABLE");
            assertThatThrownBy(() -> f.store.admit(owner, delete, () -> true, security, () -> true, window))
                    .hasMessage("TARGET_UNAVAILABLE");

            String epoch = java.util.UUID.randomUUID().toString();
            String lease = java.util.UUID.randomUUID().toString();
            MaintenanceOfferEndpoint offer = new MaintenanceOfferEndpoint(new MaintenanceClaimStore(db, window), () -> true,
                    null, packages);
            com.fasterxml.jackson.databind.node.ObjectNode poll = json.objectNode()
                    .put("receiverId", java.util.UUID.randomUUID().toString()).put("backendPackageReady", true);
            com.fasterxml.jackson.databind.JsonNode action = offer.poll(f.nodeId, epoch, lease, poll, () -> true);
            assertThat(action.path("taskId").asText()).isEqualTo(original);
            String dispatch = action.path("dispatchId").asText();
            poll.put("taskId", original).put("dispatchId", dispatch);
            assertThat(offer.poll(f.nodeId, epoch, lease, poll, () -> true).booleanValue()).isTrue();
            MaintenanceResultStore results = new MaintenanceResultStore(f.accounts, f.repository);
            MaintenanceResultEndpoint endpoint = new MaintenanceResultEndpoint(results);
            assertThat(retention.prunePackageSources(packages, 1).path("removed").asInt()).isZero();
            MaintenanceResult result = MaintenanceResult.publication(original, dispatch, Operation.WAR_PUBLISH,
                    MaintenanceResult.Outcome.SUCCEEDED, json.objectNode().put("retained", true).put("sizeBytes", 3), null);
            assertThat(endpoint.submit(f.nodeId, MaintenanceResultEndpoint.payload(result), () -> true)).isTrue();
            assertThat(retention.prunePackageSources(packages, 1).path("removed").asInt()).isEqualTo(1);
            assertThat(packages.contains(digest, 3)).isFalse();

            assertThatThrownBy(() -> f.store.admit(stranger, delete, () -> true, otherSecurity, () -> true, window))
                    .hasMessage("TARGET_UNAVAILABLE");
            assertThatThrownBy(() -> f.store.admit(owner, delete, () -> true, security, () -> false, window))
                    .hasMessage("UNLOCK_DENIED");
            assertThatThrownBy(() -> new MaintenanceTaskRequest(f.nodeId, "app", revision, "bad",
                    Operation.WAR_PREVIOUS_DELETE, json.objectNode().put("publicationTaskId", original).put("path", "other")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> f.store.admit(stranger, rollback, () -> true, otherSecurity, () -> true, window))
                    .hasMessage("TARGET_UNAVAILABLE");
            assertThatThrownBy(() -> f.store.admit(owner, rollback, () -> true, security, () -> false, window))
                    .hasMessage("UNLOCK_DENIED");
            MaintenanceTaskStore.Admission admitted = f.store.admit(owner, delete, () -> true, security, () -> true, window);
            assertThatThrownBy(() -> f.store.admit(owner, rollback, () -> true, security, () -> true, window))
                    .hasMessage("TARGET_BUSY");
            assertThat(admitted.isNewlyQueued()).isTrue();
            assertThat(f.store.admit(owner, delete, () -> true, security, () -> true, window).getTaskId())
                    .isEqualTo(admitted.getTaskId());
            assertThatThrownBy(() -> f.store.admit(owner, new MaintenanceTaskRequest(f.nodeId, "app", revision, "publish-next",
                    Operation.WAR_PUBLISH, publish.getUpdate()), () -> true, security, () -> true, window)).hasMessage("TARGET_BUSY");
            com.fasterxml.jackson.databind.node.ObjectNode receiver = json.objectNode()
                    .put("receiverId", java.util.UUID.randomUUID().toString());
            assertThat(offer.poll(f.nodeId, epoch, lease, receiver, () -> true).isNull()).isTrue();
            assertThat(new MaintenanceClaimStore(db, window).claim(f.nodeId, epoch, () -> true)).isEmpty();
            receiver.put("previousPackageDeleteReady", true);
            com.fasterxml.jackson.databind.JsonNode deletion = offer.poll(f.nodeId, epoch, lease, receiver, () -> true);
            assertThat(deletion.path("taskId").asText()).isEqualTo(admitted.getTaskId());
            assertThat(deletion.path("operation").asText()).isEqualTo("WAR_PREVIOUS_DELETE");
            assertThat(deletion.path("update").path("publicationTaskId").asText()).isEqualTo(original);
            String deleteDispatch = deletion.path("dispatchId").asText();
            receiver.put("taskId", admitted.getTaskId()).put("dispatchId", deleteDispatch);
            receiver.remove("previousPackageDeleteReady");
            assertThat(offer.poll(f.nodeId, epoch, lease, receiver, () -> true).booleanValue()).isFalse();
            receiver.put("previousPackageDeleteReady", true);
            assertThat(offer.poll(f.nodeId, epoch, lease, receiver, () -> true).booleanValue()).isTrue();
            MaintenanceResult unknown = MaintenanceResult.previousPackageDeletion(admitted.getTaskId(), deleteDispatch,
                    Operation.WAR_PREVIOUS_DELETE, MaintenanceResult.Outcome.UNKNOWN, null);
            assertThat(endpoint.submit(f.nodeId, MaintenanceResultEndpoint.payload(unknown), () -> false)).isFalse();
            assertThat(endpoint.submit(f.nodeId, MaintenanceResultEndpoint.payload(unknown), () -> true)).isTrue();
            assertThat(endpoint.submit(f.nodeId, MaintenanceResultEndpoint.payload(unknown), () -> true)).isTrue();
            assertThat(new MaintenanceTaskViews(db).findJob(f.nodeId, account, admitted.getTaskId(),
                    Operation.WAR_PREVIOUS_DELETE).path("outcome").asText()).isEqualTo("UNKNOWN");
            assertThat(offer.poll(f.nodeId, epoch, lease, json.objectNode()
                    .put("receiverId", java.util.UUID.randomUUID().toString()).put("previousPackageDeleteReady", true),
                    () -> true).isNull()).isTrue();
            try (Connection c = db.openConnection(); PreparedStatement q = c.prepareStatement(
                    "SELECT resource_id,details_json FROM maintenance_resource_locks l "
                    + "JOIN task_events e ON e.task_id=l.task_id WHERE l.task_id=?")) {
                q.setString(1, admitted.getTaskId());
                try (ResultSet rows = q.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("service-a");
                    assertThat(rows.getString(2)).contains(original);
                }
            }
            com.fasterxml.jackson.databind.node.ObjectNode review = json.objectNode()
                    .put("taskId", admitted.getTaskId()).put("dispatchId", deleteDispatch).put("executorNodeId", f.nodeId)
                    .put("operation", "WAR_PREVIOUS_DELETE").put("inspectionReference", "fixture/old-war-verified")
                    .put("publicationTaskId", java.util.UUID.randomUUID().toString()).put("verifiedOutcome", "FAILED_SAFE");
            assertThat(results.reconcilePreviousPackageDeletion(review)).isFalse();
            review.put("publicationTaskId", original);
            assertThat(results.reconcilePreviousPackageDeletion(review)).isTrue();
            assertThat(results.reconcilePreviousPackageDeletion(review)).isTrue();
            assertThat(results.reconcilePreviousPackageDeletion(review.deepCopy().put("verifiedOutcome", "SUCCEEDED"))).isFalse();
            MaintenanceTaskViews views = new MaintenanceTaskViews(db);
            assertThat(views.findJob(f.nodeId, account, admitted.getTaskId(), Operation.WAR_PREVIOUS_DELETE)
                    .path("outcome").asText()).isEqualTo("UNKNOWN");
            assertThat(views.sourceHistory(f.nodeId, account, Operation.WAR_PUBLISH).path("jobs").path(0)
                    .path("previousDeletion").path("status").asText()).isEqualTo("FAILED_SAFE");
            MaintenanceTaskStore.Admission restored = f.store.admit(owner, rollback, () -> true, security, () -> true, window);
            assertThat(restored.isNewlyQueued()).isTrue();
            assertThat(f.store.admit(owner, rollback, () -> true, security, () -> true, window).getTaskId())
                    .isEqualTo(restored.getTaskId());
            assertThatThrownBy(() -> f.store.admit(owner, new MaintenanceTaskRequest(f.nodeId, "app", revision, "publish-next",
                    Operation.WAR_PUBLISH, publish.getUpdate()), () -> true, security, () -> true, window))
                    .hasMessage("TARGET_BUSY");
            MaintenanceTaskRequest anotherDelete = new MaintenanceTaskRequest(f.nodeId, "app", revision, "remove-next",
                    Operation.WAR_PREVIOUS_DELETE, json.objectNode().put("publicationTaskId", original));
            assertThatThrownBy(() -> f.store.admit(owner, anotherDelete, () -> true, security, () -> true, window))
                    .hasMessage("TARGET_BUSY");

            com.fasterxml.jackson.databind.node.ObjectNode rollbackReceiver = json.objectNode()
                    .put("receiverId", java.util.UUID.randomUUID().toString()).put("previousPackageDeleteReady", true);
            assertThat(offer.poll(f.nodeId, epoch, lease, rollbackReceiver, () -> true).isNull()).isTrue();
            rollbackReceiver.put("previousPackageRollbackReady", true);
            com.fasterxml.jackson.databind.JsonNode rollbackOffer = offer.poll(f.nodeId, epoch, lease, rollbackReceiver, () -> true);
            assertThat(rollbackOffer.path("taskId").asText()).isEqualTo(restored.getTaskId());
            assertThat(rollbackOffer.path("update").path("publicationTaskId").asText()).isEqualTo(original);
            String rollbackDispatch = rollbackOffer.path("dispatchId").asText();
            rollbackReceiver.put("taskId", restored.getTaskId()).put("dispatchId", rollbackDispatch)
                    .remove("previousPackageRollbackReady");
            assertThat(offer.poll(f.nodeId, epoch, lease, rollbackReceiver, () -> true).booleanValue()).isFalse();
            rollbackReceiver.put("previousPackageRollbackReady", true);
            assertThat(offer.poll(f.nodeId, epoch, lease, rollbackReceiver, () -> true).booleanValue()).isTrue();
            MaintenanceResult rollbackResult = MaintenanceResult.previousPackageRollback(restored.getTaskId(), rollbackDispatch,
                    Operation.WAR_PREVIOUS_ROLLBACK, MaintenanceResult.Outcome.SUCCEEDED,
                    json.objectNode().put("retained", true).put("sizeBytes", 12), null);
            assertThat(endpoint.submit(f.nodeId, MaintenanceResultEndpoint.payload(rollbackResult), () -> true)).isTrue();
            assertThat(endpoint.submit(f.nodeId, MaintenanceResultEndpoint.payload(rollbackResult), () -> true)).isTrue();
            assertThat(views.findJob(f.nodeId, account, restored.getTaskId(), Operation.WAR_PREVIOUS_ROLLBACK)
                    .path("previousPackage").path("sizeBytes").asInt()).isEqualTo(12);
            assertThat(views.currentPreviousPackageTarget(f.nodeId, account, Operation.WAR_PUBLISH,
                    restored.getTaskId())).isPresent();
            assertThat(views.currentPreviousPackageTarget(f.nodeId, other, Operation.WAR_PUBLISH,
                    restored.getTaskId())).isEmpty();
            com.fasterxml.jackson.databind.JsonNode rollbackHistory = views.sourceHistory(f.nodeId, account,
                    Operation.WAR_PUBLISH).path("jobs").path(0);
            assertThat(rollbackHistory.path("taskId").asText()).isEqualTo(restored.getTaskId());
            assertThat(rollbackHistory.path("publicationTaskId").asText()).isEqualTo(original);
            assertThat(rollbackHistory.path("previousPackage").path("sizeBytes").asInt()).isEqualTo(12);
            assertThat(rollbackHistory.has("sha256")).isFalse();
            assertThat(f.store.admit(owner, new MaintenanceTaskRequest(f.nodeId, "app", revision, "rollback-retire",
                    Operation.WAR_PREVIOUS_ROLLBACK, json.objectNode().put("publicationTaskId", restored.getTaskId())),
                    () -> true, security, () -> true, window).isNewlyQueued()).isTrue();
            assertThat(new MaintenanceQueueRetirement(f.accounts, f.repository).retireCurrent(window)).isEqualTo(1);
            String interrupted = f.store.admit(owner, new MaintenanceTaskRequest(f.nodeId, "app", revision,
                    "interrupted-rollback", Operation.WAR_PREVIOUS_ROLLBACK, rollback.getUpdate()),
                    () -> true, security, () -> true, window).getTaskId();
            com.fasterxml.jackson.databind.node.ObjectNode interruptedReceiver = json.objectNode()
                    .put("receiverId", java.util.UUID.randomUUID().toString()).put("previousPackageRollbackReady", true);
            com.fasterxml.jackson.databind.JsonNode interruptedOffer = offer.poll(f.nodeId, epoch, lease, interruptedReceiver, () -> true);
            assertThat(interruptedOffer.path("taskId").asText()).isEqualTo(interrupted);
            String interruptedDispatch = interruptedOffer.path("dispatchId").asText();
            interruptedReceiver.put("taskId", interrupted).put("dispatchId", interruptedDispatch);
            assertThat(offer.poll(f.nodeId, epoch, lease, interruptedReceiver, () -> true).booleanValue()).isTrue();
            MaintenanceResult unknownRollback = MaintenanceResult.previousPackageRollback(interrupted, interruptedDispatch,
                    Operation.WAR_PREVIOUS_ROLLBACK, MaintenanceResult.Outcome.UNKNOWN, null, null);
            assertThat(endpoint.submit(f.nodeId, MaintenanceResultEndpoint.payload(unknownRollback), () -> true)).isTrue();
            assertThatThrownBy(() -> f.store.admit(owner, anotherDelete, () -> true, security, () -> true, window))
                    .isInstanceOf(IllegalStateException.class);
            com.fasterxml.jackson.databind.node.ObjectNode rollbackReview = json.objectNode()
                    .put("taskId", interrupted).put("dispatchId", interruptedDispatch).put("executorNodeId", f.nodeId)
                    .put("operation", "WAR_PREVIOUS_ROLLBACK").put("publicationTaskId", restored.getTaskId())
                    .put("inspectionReference", "inspection/rollback-1").put("verifiedOutcome", "FAILED_SAFE");
            assertThat(results.reconcilePreviousPackageRollback(rollbackReview)).isFalse();
            rollbackReview.put("publicationTaskId", original);
            assertThat(results.reconcilePreviousPackageRollback(rollbackReview)).isTrue();
            assertThat(results.reconcilePreviousPackageRollback(rollbackReview)).isTrue();
            assertThat(results.reconcilePreviousPackageRollback(rollbackReview.deepCopy().put("verifiedOutcome", "SUCCEEDED"))).isFalse();
            com.fasterxml.jackson.databind.JsonNode inspected = views.findJob(f.nodeId, account, interrupted,
                    Operation.WAR_PREVIOUS_ROLLBACK);
            assertThat(inspected.path("outcome").asText()).isEqualTo("UNKNOWN");
            assertThat(inspected.path("reviewed").asBoolean()).isTrue();
            assertThat(inspected.path("verifiedOutcome").asText()).isEqualTo("FAILED_SAFE");
            assertThat(views.sourceHistory(f.nodeId, account, Operation.WAR_PUBLISH).path("jobs").path(0)
                    .path("verifiedOutcome").asText()).isEqualTo("FAILED_SAFE");
            String finalDeletion = f.store.admit(owner, anotherDelete, () -> true, security, () -> true, window).getTaskId();
            com.fasterxml.jackson.databind.node.ObjectNode newReceiver = json.objectNode()
                    .put("receiverId", java.util.UUID.randomUUID().toString()).put("previousPackageDeleteReady", true);
            com.fasterxml.jackson.databind.JsonNode selected = offer.poll(f.nodeId, epoch, lease, newReceiver, () -> true);
            assertThat(selected.path("taskId").asText()).isEqualTo(finalDeletion);
            String finalDispatch = selected.path("dispatchId").asText();
            newReceiver.put("taskId", finalDeletion).put("dispatchId", finalDispatch);
            assertThat(offer.poll(f.nodeId, epoch, lease, newReceiver, () -> true).booleanValue()).isTrue();
            MaintenanceResult removed = MaintenanceResult.previousPackageDeletion(finalDeletion, finalDispatch,
                    Operation.WAR_PREVIOUS_DELETE, MaintenanceResult.Outcome.SUCCEEDED, null);
            assertThat(endpoint.submit(f.nodeId, MaintenanceResultEndpoint.payload(removed), () -> true)).isTrue();
            MaintenanceTaskRequest unavailable = new MaintenanceTaskRequest(f.nodeId, "app", revision, "rollback-after-delete",
                    Operation.WAR_PREVIOUS_ROLLBACK, rollback.getUpdate());
            assertThatThrownBy(() -> f.store.admit(owner, unavailable, () -> true, security, () -> true, window))
                    .hasMessage("TARGET_UNAVAILABLE");
        }
    }

    private static void markOlderPackage(ToolkitDatabase db, String digest) throws SQLException {
        // The fixture requires an older package even when adjacent writes share a clock tick.
        try (Connection c = db.openConnection(); PreparedStatement update = c.prepareStatement(
                "UPDATE maintenance_package_versions SET uploaded_at=DATEADD('DAY',-1,uploaded_at) WHERE sha256=?")) {
            update.setString(1, digest);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }
    private static String publisher(Fixture f, String name) {
        String account = f.accounts.createOperator(f.admin, name, INITIAL, Collections.singleton(f.nodeId),
                Collections.singleton("package.war")).getId();
        f.accounts.changeLoginPassword(account, INITIAL, LOGIN);
        f.accounts.setSecondaryPassword(account, LOGIN, SECONDARY);
        return account;
    }

    @Test void warWithRedisCleanupRequiresBothPermissions() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String fingerprint = String.join("", Collections.nCopies(64, "a"));
            long execution = f.targets.publishExecution(f.nodeId, 1, Collections.singletonList(
                    new ExecutionTarget("backend", Operation.WAR_PUBLISH, "service-a", fingerprint)));
            long revision = f.targets.publishEntry(f.nodeId, 1, Collections.singletonList(
                    new EntryTarget("backend", Operation.WAR_PUBLISH, f.nodeId, execution, "backend")));
            String generation = java.util.UUID.randomUUID().toString();
            MaintenanceTaskRequest request = new MaintenanceTaskRequest(f.nodeId, "backend", revision,
                    "with-cleanup", Operation.WAR_PUBLISH, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                    .objectNode().put("sha256", fingerprint).put("sizeBytes", 3).put("clearRedis", true));
            for (java.util.List<String> permissions : Arrays.asList(
                    Collections.singletonList("package.war"), Collections.singletonList("redis.flushdb"),
                    Arrays.asList("package.war", "redis.flushdb"))) {
                String username = "publisher-" + String.join("-", permissions);
                String account = f.accounts.createOperator(f.admin, username, INITIAL, Collections.singleton(f.nodeId),
                        new HashSet<>(permissions)).getId();
                f.accounts.changeLoginPassword(account, INITIAL, LOGIN);
                f.accounts.setSecondaryPassword(account, LOGIN, SECONDARY);
                AccountService.SessionAuthorization session = f.accounts.authenticateForSession(username, LOGIN);
                long security = f.accounts.get(account).getSecurityRevision();
                if (permissions.size() == 1) {
                    assertThatThrownBy(() -> f.store.admit(session, request, () -> true, security, () -> true, generation))
                            .isInstanceOf(SecurityException.class);
                    assertRecords(db, 0);
                } else {
                    assertThat(f.store.admit(session, request, () -> true, security, () -> true, generation)
                            .isNewlyQueued()).isTrue();
                    assertRecords(db, 1);
                    assertThat(new MaintenanceTaskViews(db).sourceHistory(f.nodeId, account, Operation.WAR_PUBLISH)
                            .path("jobs").path(0).path("clearRedis").booleanValue()).isTrue();
                }
            }
        }
    }

    @Test void windowExpirationDuringAdmissionRollsBackEveryRecord() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            MaintenanceTaskRequest request = request(f.nodeId, "primary", 1, "window");
            java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
            assertThatThrownBy(() -> f.store.admit(f.login, request, () -> checks.incrementAndGet() == 1))
                    .isInstanceOf(IllegalStateException.class).hasMessage("MAINTENANCE_WINDOW_CLOSED");
            assertThat(checks).hasValue(2);
            assertRecords(db, 0);
            assertThat(f.store.admit(f.login, request, () -> true).isNewlyQueued()).isTrue();
            assertThatThrownBy(() -> f.store.admit(f.login, request, () -> false))
                    .isInstanceOf(IllegalStateException.class).hasMessage("MAINTENANCE_WINDOW_CLOSED");
            assertRecords(db, 1);
        }
    }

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
            assertThat(f.targets.publishEntry(f.nodeId, 1, Collections.emptyList())).isEqualTo(2);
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
            f.targets.publishEntry(secondNode.getNodeId(), 0, Collections.singletonList(
                    entry("alias", f.nodeId, 1, "primary")));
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
        int version;
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            version = db.schemaVersion();
            Fixture f = new Fixture(db);
            accountId = f.login.getAccountId();
            nodeId = f.nodeId;
            db.transaction(c -> {
                try (Statement s = c.createStatement()) {
                    s.executeUpdate("DELETE FROM schema_migrations WHERE version=" + version);
                    s.executeUpdate("UPDATE migration_journal SET migration_state='STARTED' WHERE version=" + version);
                }
                return null;
            });
        }
        assertThatThrownBy(() -> MaintenanceDatabase.open(directory)).isInstanceOf(SQLException.class)
                .hasMessageContaining("explicit recovery required");
        try (ToolkitDatabase db = MaintenanceDatabase.recover(directory)) {
            assertThat(db.schemaVersion()).isEqualTo(version);
            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            AccountService.SessionAuthorization login = accounts.authenticateForSession("operator", LOGIN);
            assertThat(login.getAccountId()).isEqualTo(accountId);
            assertThat(new MaintenanceTaskStore(accounts, repository).admit(login,
                    request(nodeId, "primary", 1, "request-a")).isNewlyQueued()).isTrue();
            assertRecords(db, 1);
        }
    }

    @Test void entryGrantAllowsOnlyTheConfiguredExecutorTargetAndPersistsBothRevisions() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String executor = pairedNode(f.registration);
            f.targets.publishExecution(executor, 0, Collections.singletonList(execution("db", "primary-db")));
            f.targets.publishEntry(executor, 0, Collections.singletonList(entry("db", executor, 1, "db")));
            f.targets.publishEntry(f.nodeId, 1, Collections.singletonList(entry("business-db", executor, 1, "db")));

            assertThatThrownBy(() -> f.store.admit(f.login, request(executor, "db", 1, "direct")))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> f.store.admit(f.login, request(f.nodeId, "db", 2, "unlisted")))
                    .hasMessage("TARGET_UNAVAILABLE");
            String taskId = f.store.admit(f.login, request(f.nodeId, "business-db", 2, "associated")).getTaskId();
            f.targets.publishEntry(f.nodeId, 2,
                    Collections.singletonList(entry("business-db", f.nodeId, 1, "primary")));
            try (Connection c = db.openConnection(); PreparedStatement s = c.prepareStatement(
                    "SELECT t.node_id,t.settings_revision,b.executor_node_id,b.executor_revision,b.executor_target_id "
                    + "FROM maintenance_tasks t JOIN maintenance_task_bindings b ON b.task_id=t.task_id "
                    + "WHERE t.task_id=?")) {
                s.setString(1, taskId);
                try (ResultSet r = s.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getString(1)).isEqualTo(f.nodeId);
                    assertThat(r.getLong(2)).isEqualTo(2);
                    assertThat(r.getString(3)).isEqualTo(executor);
                    assertThat(r.getLong(4)).isEqualTo(1);
                    assertThat(r.getString(5)).isEqualTo("db");
                }
            }
            assertRecords(db, 1);
        }
    }

    @Test void staleOrRevokedExecutorBlocksAdmissionAndPartialPublicationRollsBack() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(directory)) {
            Fixture f = new Fixture(db);
            String executor = pairedNode(f.registration);
            f.targets.publishExecution(executor, 0, Collections.singletonList(execution("db", "primary-db")));
            assertThatThrownBy(() -> f.targets.publishEntry(f.nodeId, 1, Arrays.asList(
                    entry("valid", executor, 1, "db"), entry("invalid", executor, 1, "missing"))))
                    .hasMessage("TARGET_UNAVAILABLE");
            assertThat(f.targets.publishEntry(f.nodeId, 1,
                    Collections.singletonList(entry("db", executor, 1, "db")))).isEqualTo(2);
            assertThatThrownBy(() -> f.targets.publishExecution(executor, 0, Collections.emptyList()))
                    .hasMessage("REVISION_CONFLICT");

            f.targets.publishExecution(executor, 1, Collections.singletonList(execution("db", "primary-db")));
            assertThatThrownBy(() -> f.store.admit(f.login, request(f.nodeId, "db", 2, "old")))
                    .hasMessage("TARGET_UNAVAILABLE");
            f.targets.publishEntry(f.nodeId, 2, Collections.singletonList(entry("db", executor, 2, "db")));
            f.registration.revoke(executor);
            assertThatThrownBy(() -> f.store.admit(f.login, request(f.nodeId, "db", 3, "revoked")))
                    .hasMessage("NODE_UNAVAILABLE");
            assertRecords(db, 0);
        }
    }

    private static String pairedNode(NodeRegistrationService registration) throws Exception {
        Invitation invitation = registration.createInvitation("executor", Duration.ofMinutes(5));
        registration.pair(invitation.getNodeId(), invitation.getCode());
        return invitation.getNodeId();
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
                    "maintenance_tasks", "maintenance_resource_locks", "maintenance_task_bindings", "maintenance_task_outbox" }) {
                String scope = "audit_events".equals(table) ? " WHERE event_type LIKE 'MAINTENANCE_TASK_%'" : "";
                try (ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + table + scope)) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getInt(1)).as(table).isEqualTo(expected);
                }
            }
        }
    }

    private static ExecutionTarget execution(String target, String resource) {
        return new ExecutionTarget(target, Operation.RELATIONS_OVERVIEW, resource);
    }

    private static EntryTarget entry(String target, String executor, long revision, String localTarget) {
        return new EntryTarget(target, Operation.RELATIONS_OVERVIEW, executor, revision, localTarget);
    }

    private static final class Fixture {
        final NodeRegistrationService registration;
        final String nodeId;
        final AccountService accounts;
        final JdbcAccountRepository repository;
        final String admin;
        final AccountService.SessionAuthorization login;
        final MaintenanceTaskStore store;
        final MaintenanceTargets targets;

        Fixture(ToolkitDatabase db) throws Exception {
            registration = new NodeRegistrationService(db);
            Invitation invitation = registration.createInvitation("fixture", Duration.ofMinutes(5));
            nodeId = invitation.getNodeId();
            registration.pair(nodeId, invitation.getCode());
            targets = new MaintenanceTargets(db);
            targets.publishExecution(nodeId, 0, Arrays.asList(execution("primary", "primary-db"),
                    execution("other", "other-db")));
            targets.publishEntry(nodeId, 0, Arrays.asList(entry("primary", nodeId, 1, "primary"),
                    entry("alias", nodeId, 1, "primary"), entry("other", nodeId, 1, "other")));
            repository = new JdbcAccountRepository(db);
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
