package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.store.MaintenanceNodeDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal.Acceptance.CONFLICT;
import static com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal.Acceptance.DUPLICATE;
import static com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal.Acceptance.INACTIVE;
import static com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal.Acceptance.NEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeMaintenanceJournalTest {
    @Test void rollbackReceiptsSurviveRestartAndUnfinishedRollbackDoesNotReplay() throws Exception {
        String source = uuid();
        ObjectNode input = JsonNodeFactory.instance.objectNode().put("publicationTaskId", source);
        MaintenanceDispatch completed = new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE,
                Operation.WAR_PREVIOUS_ROLLBACK, EPOCH, 1, FINGERPRINT, input);
        MaintenanceDispatch interrupted = new MaintenanceDispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE,
                Operation.FRONTEND_PREVIOUS_ROLLBACK, EPOCH, 1, FINGERPRINT, input);
        MaintenanceResult success = MaintenanceResult.previousPackageRollback(TASK, DISPATCH, completed.getOperation(),
                Outcome.SUCCEEDED, JsonNodeFactory.instance.objectNode().put("retained", true).put("sizeBytes", 5), null);
        MaintenanceResult unknown = MaintenanceResult.previousPackageRollback(interrupted.getTaskId(),
                interrupted.getDispatchId(), interrupted.getOperation(), Outcome.UNKNOWN, null, null);
        try (NodeMaintenanceJournal first = NodeMaintenanceJournal.open(directory, NODE)) {
            for (MaintenanceDispatch dispatch : new MaintenanceDispatch[]{completed, interrupted}) {
                assertThat(first.recordOffer(dispatch, () -> true)).isEqualTo(NEW);
                assertThat(first.authorizeOffer(dispatch, () -> true)).isTrue();
                assertThat(first.begin(dispatch.withContinuousLease(1), () -> true)).isTrue();
            }
            assertThat(first.finish(completed.withContinuousLease(1), success)).isTrue();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.settleAbandonedRuns()).isEqualTo(1);
            assertThat(reopened.settleAbandonedRuns()).isZero();
            assertThat(reopened.pendingResults(2)).containsExactlyInAnyOrder(success, unknown);
            assertThat(reopened.previousPackageTasks(Operation.WAR_PUBLISH, TARGET, RESOURCE, 1,
                    revision -> FINGERPRINT, 5)).containsExactly(UUID.fromString(TASK));
            assertThat(reopened.previousPackageTasks(Operation.INTERFACE_PUBLISH, TARGET, RESOURCE, 1,
                    revision -> FINGERPRINT, 5)).isEmpty();
            assertThat(reopened.previousPackageTasks(Operation.WAR_PUBLISH, TARGET, RESOURCE, 1,
                    revision -> FINGERPRINT.replace('a','f'), 5)).isEmpty();
            assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(success))).isEqualTo(success);
            assertThat(reopened.recordOffer(interrupted, () -> true)).isEqualTo(DUPLICATE);
            assertThat(reopened.begin(interrupted.withContinuousLease(1), () -> true)).isFalse();
            assertThat(reopened.acknowledge(success)).isTrue();
            assertThat(reopened.pendingResults(2)).containsExactly(unknown);
        }
    }

    @Test void deletionSurvivesRestartWithoutReplayingAnAuthorizedWrite() throws Exception {
        MaintenanceDispatch dispatch = new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE,
                Operation.WAR_PREVIOUS_DELETE, EPOCH, 1, FINGERPRINT,
                JsonNodeFactory.instance.objectNode().put("publicationTaskId", UUID.randomUUID().toString()));
        try (NodeMaintenanceJournal first = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(first.recordOffer(dispatch, () -> true)).isEqualTo(NEW);
            assertThat(first.authorizeOffer(dispatch, () -> true)).isTrue();
            assertThat(first.begin(dispatch.withContinuousLease(1), () -> true)).isTrue();
        }
        MaintenanceResult unknown = MaintenanceResult.previousPackageDeletion(TASK, DISPATCH,
                Operation.WAR_PREVIOUS_DELETE, Outcome.UNKNOWN, null);
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.settleAbandonedRuns()).isEqualTo(1);
            assertThat(reopened.settleAbandonedRuns()).isZero();
            assertThat(reopened.recordOffer(dispatch, () -> true)).isEqualTo(DUPLICATE);
            assertThat(reopened.begin(dispatch.withContinuousLease(1), () -> true)).isFalse();
            assertThat(reopened.pendingResults(1)).containsExactly(unknown);
            assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(unknown))).isEqualTo(unknown);
            assertThat(reopened.acknowledge(unknown)).isTrue();
            assertThat(reopened.pendingResults(1)).isEmpty();
        }
    }


    private static final String NODE = "node-a";
    private static final String TARGET = "target-a";
    private static final String RESOURCE = "resource-a";
    private static final String TASK = "a2345678-abcd-1234-9876-abcdef123456";
    private static final String DISPATCH = "b2345678-abcd-1234-9876-abcdef123456";
    private static final String EPOCH = "c2345678-abcd-1234-9876-abcdef123456";
    private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @TempDir Path directory;

    @Test void backendRecoveryDistinguishesPreparationFromARecordedStopIntent() throws Exception {
        MaintenanceDispatch preparing = backendOffer(Operation.WAR_PUBLISH);
        MaintenanceDispatch stopping = backendOffer(Operation.INTERFACE_PUBLISH);
        MaintenanceResult safe = MaintenanceResult.backendPublication(preparing.getTaskId(), preparing.getDispatchId(),
                preparing.getOperation(), Outcome.FAILED_SAFE, null);
        MaintenanceResult unknown = MaintenanceResult.backendPublication(stopping.getTaskId(), stopping.getDispatchId(),
                stopping.getOperation(), Outcome.UNKNOWN, null);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            for (MaintenanceDispatch task : new MaintenanceDispatch[]{preparing, stopping}) {
                assertThat(journal.recordOffer(task, () -> true)).isEqualTo(NEW);
                assertThat(journal.recordBackendStopIntent(task)).isFalse();
                assertThat(journal.authorizeOffer(task, () -> true)).isTrue();
                assertThat(journal.begin(task.withContinuousLease(1), () -> true)).isTrue();
            }
            assertThat(journal.recordBackendStopIntent(stopping)).isTrue();
            assertThat(journal.recordBackendStopIntent(stopping)).isFalse();
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.settleAbandonedRuns()).isEqualTo(2);
            assertThat(journal.settleAbandonedRuns()).isZero();
            assertThat(journal.pendingResults(10)).containsExactlyInAnyOrder(safe, unknown);
            for (MaintenanceResult result : new MaintenanceResult[]{safe, unknown}) {
                assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(result))).isEqualTo(result);
                assertThat(journal.acknowledge(result)).isTrue();
            }
            assertThat(journal.pendingResults(10)).isEmpty();
            assertThat(journal.begin(stopping.withContinuousLease(1), () -> true)).isFalse();
        }
    }

    private static MaintenanceDispatch backendOffer(Operation operation) {
        return new MaintenanceDispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, operation, EPOCH, 1, FINGERPRINT,
                JsonNodeFactory.instance.objectNode().put("sha256", FINGERPRINT).put("sizeBytes", 4096));
    }

    @Test void backendCompletionRequiresStopIntentAndKeepsItsResultAcrossRestart() throws Exception {
        MaintenanceDispatch task = backendOffer(Operation.WAR_PUBLISH);
        MaintenanceResult success = MaintenanceResult.backendPublication(task.getTaskId(), task.getDispatchId(),
                task.getOperation(), Outcome.SUCCEEDED, null);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.recordOffer(task, () -> true)).isEqualTo(NEW);
            assertThat(journal.authorizeOffer(task, () -> true)).isTrue();
            assertThat(journal.begin(task.withContinuousLease(1), () -> true)).isTrue();
            assertThat(journal.finish(task, success)).isFalse();
            assertThat(journal.recordBackendStopIntent(task)).isTrue();
            assertThat(journal.finish(task, success)).isTrue();
            assertThat(journal.finish(task, success)).isTrue();
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.settleAbandonedRuns()).isZero();
            assertThat(journal.pendingResults(10)).containsExactly(success);
        }
    }

    @Test void databaseUpgradeRecoversAnInterruptedRunAsUnknownWithoutReplayingIt() throws Exception {
        MaintenanceDispatch dispatch = new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE,
                Operation.DATABASE_UPGRADE, EPOCH, 1, FINGERPRINT, JsonNodeFactory.instance.objectNode()
                .put("sha256", FINGERPRINT).put("sizeBytes", 4096).put("begin", "2026-11-01 00:00:00")
                .put("end", "2026-11-14 00:00:00").put("dryRun", false));
        MaintenanceResult unknown = MaintenanceResult.databaseUpgrade(TASK, DISPATCH, Outcome.UNKNOWN, null);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NEW);
            assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
            assertThat(journal.begin(dispatch.withContinuousLease(1), () -> true)).isTrue();
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.settleAbandonedRuns()).isEqualTo(1);
            assertThat(journal.settleAbandonedRuns()).isZero();
            assertThat(journal.pendingResults(10)).containsExactly(unknown);
            assertThat(journal.findUnknownDatabaseUpgrade(TASK).get().getDispatchId()).isEqualTo(DISPATCH);
            assertThat(journal.begin(dispatch.withContinuousLease(1), () -> true)).isFalse();
            assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(unknown))).isEqualTo(unknown);
            assertThat(journal.acknowledge(unknown)).isTrue();
            assertThat(journal.pendingResults(10)).isEmpty();
        }
    }

    @Test void frontendResultsSurviveRestartWithoutReexecutingPublication() throws Exception {
        MaintenanceDispatch done = frontendOffer(TASK, DISPATCH);
        MaintenanceDispatch started = frontendOffer(uuid(), uuid());
        MaintenanceDispatch unstarted = frontendOffer(uuid(), uuid());
        MaintenanceResult success = MaintenanceResult.publication(TASK, DISPATCH, Operation.FRONTEND_PUBLISH,
                Outcome.SUCCEEDED, JsonNodeFactory.instance.objectNode().put("retained", true), null);
        MaintenanceResult unknown = MaintenanceResult.frontend(started.getTaskId(), started.getDispatchId(), Outcome.UNKNOWN, null);
        MaintenanceResult safe = MaintenanceResult.frontend(unstarted.getTaskId(), unstarted.getDispatchId(), Outcome.FAILED_SAFE, null);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            for (MaintenanceDispatch dispatch : new MaintenanceDispatch[]{done, started, unstarted}) {
                assertThat(journal.recordOffer(dispatch, () -> true)).isEqualTo(NEW);
                assertThat(journal.authorizeOffer(dispatch, () -> true)).isTrue();
            }
            assertThat(journal.begin(done.withContinuousLease(1), () -> true)).isTrue();
            assertThat(journal.finish(done, success)).isTrue();
            assertThat(journal.finish(done, success)).isTrue();
            assertThat(journal.begin(started.withContinuousLease(1), () -> true)).isTrue();
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.settleAbandonedRuns()).isEqualTo(2);
            assertThat(journal.settleAbandonedRuns()).isZero();
            assertThat(journal.pendingResults(10)).containsExactlyInAnyOrder(success, unknown, safe);
            assertThat(journal.begin(started.withContinuousLease(1), () -> true)).isFalse();
            assertThat(journal.acknowledge(unknown)).isTrue();
            assertThat(journal.pendingResults(10)).containsExactlyInAnyOrder(success, safe);
        }
    }

    private static MaintenanceDispatch frontendOffer(String task, String dispatch) {
        return new MaintenanceDispatch(task, dispatch, NODE, 1, TARGET, RESOURCE, Operation.FRONTEND_PUBLISH,
                EPOCH, 1, FINGERPRINT, JsonNodeFactory.instance.objectNode().put("sha256", FINGERPRINT).put("sizeBytes", 4096));
    }

    @Test void keepsTypedMiddlewareResultsAcrossRestartAndNeverReplaysAnInterruptedAction() throws Exception {
        MaintenanceDispatch completed = middlewareOffer(TASK, DISPATCH);
        MaintenanceDispatch interrupted = middlewareOffer(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        MaintenanceResult success = MaintenanceResult.middleware(TASK, DISPATCH, Operation.MIDDLEWARE_RESTART,
                Outcome.SUCCEEDED, null);
        MaintenanceResult unknown = MaintenanceResult.middleware(interrupted.getTaskId(), interrupted.getDispatchId(),
                Operation.MIDDLEWARE_RESTART, Outcome.UNKNOWN, null);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.recordOffer(completed, () -> true)).isEqualTo(NEW);
            assertThat(journal.begin(completed.withContinuousLease(1), () -> true)).isFalse();
            assertThat(journal.authorizeOffer(completed, () -> true)).isTrue();
            assertThat(journal.begin(completed.withContinuousLease(1), () -> true)).isTrue();
            assertThat(journal.finish(completed, success)).isTrue();
            assertThat(journal.recordOffer(interrupted, () -> true)).isEqualTo(NEW);
            assertThat(journal.authorizeOffer(interrupted, () -> true)).isTrue();
            assertThat(journal.begin(interrupted.withContinuousLease(1), () -> true)).isTrue();
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.settleAbandonedRuns()).isEqualTo(1);
            assertThat(journal.settleAbandonedRuns()).isZero();
            assertThat(journal.pendingResults(10)).containsExactlyInAnyOrder(success, unknown);
            assertThat(journal.recordOffer(interrupted, () -> true)).isEqualTo(DUPLICATE);
            assertThat(journal.begin(interrupted.withContinuousLease(1), () -> true)).isFalse();
            assertThat(journal.acknowledge(unknown)).isTrue();
            assertThat(journal.pendingResults(10)).containsExactly(success);
        }
    }

    private static MaintenanceDispatch middlewareOffer(String task, String dispatch) {
        return new MaintenanceDispatch(task, dispatch, NODE, 1, TARGET, RESOURCE,
                Operation.MIDDLEWARE_RESTART, EPOCH, 1, FINGERPRINT, null);
    }

    @Test void recognizesExactReplayAcrossRestart() throws Exception {
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(dispatch())).isEqualTo(NEW);
            assertThat(journal.record(dispatch())).isEqualTo(DUPLICATE);
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.record(dispatch())).isEqualTo(DUPLICATE);
        }
    }

    @Test void persistsBackupUpdateIdentityAndRejectsChangedReplayAfterRestart() throws Exception {
        MaintenanceDispatch first = backupUpdate(0);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(first)).isEqualTo(NEW);
            assertThat(journal.begin(backupUpdate(1), () -> true)).isFalse();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.record(first)).isEqualTo(DUPLICATE);
            assertThat(reopened.record(backupUpdate(1))).isEqualTo(CONFLICT);
            assertThat(reopened.begin(first, () -> true)).isFalse();
        }
    }

    @Test void onlyTheOwningHandleCanSettleTheExactUnstartedBackup() throws Exception {
        MaintenanceDispatch accepted = backupUpdate(0);
        MaintenanceResult safe = backupResult(accepted, Outcome.FAILED_SAFE);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE);
             NodeMaintenanceJournal other = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(accepted)).isEqualTo(NEW);
            assertThat(other.failUnstartedBackup(accepted)).isEmpty();
            assertThat(journal.failUnstartedBackup(backupUpdate(1))).isEmpty();
            assertThat(journal.failUnstartedBackup(accepted)).contains(safe);
            assertThat(journal.begin(accepted, () -> true)).isFalse();
            assertThat(journal.failUnstartedBackup(accepted)).isEmpty();
            assertThat(journal.pendingResults(1)).containsExactly(safe);
        }
    }

    @Test void anOfferCanStartOnlyAfterTheExactOwnerPersistsAuthorization() throws Exception {
        MaintenanceDispatch offer = dispatch();
        MaintenanceDispatch changedScope = new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE,
                Operation.RELATIONS_OVERVIEW, EPOCH, 1, FINGERPRINT);
        AtomicInteger checks = new AtomicInteger();
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE);
             NodeMaintenanceJournal other = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.recordOffer(offer, () -> true)).isEqualTo(NEW);
            assertThat(journal.record(offer)).isEqualTo(DUPLICATE);
            assertThat(journal.recordOffer(changedScope, () -> true)).isEqualTo(CONFLICT);
            assertThat(journal.begin(offer, () -> true)).isFalse();
            assertThat(journal.authorizeOffer(changedScope, () -> true)).isFalse();
            assertThat(other.authorizeOffer(offer, () -> true)).isFalse();
            assertThat(journal.authorizeOffer(offer, () -> checks.incrementAndGet() == 1)).isFalse();
            assertThat(checks).hasValue(2);
            assertThat(journal.begin(offer, () -> true)).isFalse();
            assertThat(journal.authorizeOffer(offer, () -> true)).isTrue();
            assertThat(journal.authorizeOffer(offer, () -> true)).isTrue();
            assertThat(other.begin(offer, () -> true)).isFalse();
            assertThat(journal.begin(offer, () -> true)).isTrue();
            assertThat(journal.begin(offer, () -> true)).isFalse();
            assertThat(journal.authorizeOffer(offer, () -> true)).isFalse();
            assertThat(journal.failUnstartedOffer(offer)).isEmpty();
            assertThat(journal.pendingResults(1)).isEmpty();
        }
    }

    @Test void settlesAnUnstartedOfferDurablyWithoutRecordingAStart() throws Exception {
        MaintenanceDispatch offer = dispatch();
        MaintenanceDispatch changedScope = new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE,
                Operation.RELATIONS_OVERVIEW, EPOCH, 1, FINGERPRINT);
        MaintenanceResult safe = new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null);
        MaintenanceResult unknown = new MaintenanceResult(TASK, DISPATCH, Outcome.UNKNOWN, null);
        AtomicInteger checks = new AtomicInteger();
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE);
             NodeMaintenanceJournal other = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.recordOffer(offer, () -> checks.incrementAndGet() == 1)).isEqualTo(INACTIVE);
            assertThat(checks).hasValue(2);
            assertThat(journal.recordOffer(offer, () -> true)).isEqualTo(NEW);
            assertThat(other.failUnstartedOffer(offer)).isEmpty();
            assertThat(journal.failUnstartedOffer(changedScope)).isEmpty();
            assertThat(journal.authorizeOffer(offer, () -> true)).isTrue();
            assertThat(journal.failUnstartedOffer(offer)).contains(safe);
            assertThat(journal.failUnstartedOffer(offer)).isEmpty();
            assertThat(journal.authorizeOffer(offer, () -> true)).isFalse();
            assertThat(journal.begin(offer, () -> true)).isFalse();
            assertThat(journal.finish(offer, safe)).isFalse();
        }
        try (ToolkitDatabase database = MaintenanceNodeDatabase.open(directory);
             Connection c = database.openConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT started_at FROM maintenance_node_run")) {
            assertThat(r.next()).isTrue();
            assertThat(r.getObject(1)).isNull();
            assertThat(r.next()).isFalse();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.recordOffer(offer, () -> true)).isEqualTo(DUPLICATE);
            assertThat(reopened.pendingResults(1)).containsExactly(safe);
            assertThat(reopened.acknowledge(unknown)).isFalse();
            assertThat(reopened.acknowledge(safe)).isTrue();
            assertThat(reopened.acknowledge(safe)).isTrue();
            assertThat(reopened.pendingResults(1)).isEmpty();
        }
    }

    @Test void settlesAbandonedOffersOfEitherTypeWhilePreservingOtherRuns() throws Exception {
        MaintenanceDispatch relation = dispatch();
        MaintenanceDispatch backup = new MaintenanceDispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE,
                Operation.BACKUP_PLAN_READ, EPOCH, 1, FINGERPRINT);
        MaintenanceDispatch legacy = dispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, EPOCH, 1);
        MaintenanceDispatch current = dispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, EPOCH, 1);
        MaintenanceResult failedRelation = new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null);
        MaintenanceResult failedBackup = backupResult(backup, Outcome.FAILED_SAFE);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.recordOffer(relation, () -> true)).isEqualTo(NEW);
            assertThat(journal.authorizeOffer(relation, () -> true)).isTrue();
            assertThat(journal.recordOffer(backup, () -> true)).isEqualTo(NEW);
            assertThat(journal.record(legacy)).isEqualTo(NEW);
            assertThat(journal.failUnstartedOffer(legacy)).isEmpty();
            assertThat(journal.begin(legacy, () -> true)).isTrue();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.recordOffer(current, () -> true)).isEqualTo(NEW);
            assertThat(reopened.settleAbandonedRuns()).isEqualTo(2);
            assertThat(reopened.settleAbandonedRuns()).isZero();
            assertThat(reopened.pendingResults(8)).containsExactlyInAnyOrder(failedRelation, failedBackup);
            assertThat(reopened.acknowledge(failedBackup)).isTrue();
            assertThat(reopened.pendingResults(8)).containsExactly(failedRelation);
            assertThat(reopened.authorizeOffer(relation, () -> true)).isFalse();
            assertThat(reopened.begin(relation, () -> true)).isFalse();
            assertThat(reopened.begin(backup, () -> true)).isFalse();
            assertThat(reopened.authorizeOffer(current, () -> true)).isTrue();
            assertThat(reopened.begin(current, () -> true)).isTrue();
        }
    }

    @Test void persistsTypedBackupSuccessAndRequiresTheExactAcknowledgement() throws Exception {
        MaintenanceDispatch dispatch = backupUpdate(0);
        MaintenanceResult success = backupSuccess(1);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(dispatch)).isEqualTo(NEW);
            assertThat(journal.begin(dispatch, () -> true)).isTrue();
            assertThat(journal.finish(dispatch, new MaintenanceResult(TASK, DISPATCH, Outcome.SUCCEEDED, 1)))
                    .isFalse();
            assertThat(journal.finish(dispatch, success)).isTrue();
            assertThat(journal.finish(dispatch, success)).isTrue();
            assertThat(journal.finish(dispatch, backupSuccess(2))).isFalse();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.pendingResults(8)).containsExactly(success);
            assertThat(reopened.acknowledge(backupSuccess(2))).isFalse();
            assertThat(reopened.acknowledge(success)).isTrue();
            assertThat(reopened.acknowledge(success)).isTrue();
            assertThat(reopened.pendingResults(8)).isEmpty();
        }
    }

    @Test void storesRevisionConflictAsTypedResultWithoutConfusingItWithScopeRefusal() throws Exception {
        MaintenanceDispatch dispatch = backupUpdate(1);
        MaintenanceResult conflict = MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_UPDATE,
                Outcome.FAILED_SAFE, null, Reason.REVISION_CONFLICT);
        MaintenanceResult refusal = MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_UPDATE,
                Outcome.FAILED_SAFE, null, Reason.SCOPE_MISMATCH);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(dispatch)).isEqualTo(NEW);
            assertThat(journal.begin(dispatch, () -> true)).isTrue();
            assertThat(journal.finish(dispatch, refusal)).isFalse();
            assertThat(journal.finish(dispatch, conflict)).isTrue();
            assertThat(journal.pendingResults(8)).containsExactly(conflict);
            assertThat(journal.acknowledge(refusal)).isFalse();
            assertThat(journal.acknowledge(conflict)).isTrue();
        }
    }

    @Test void storesScopeRefusalWithTheBackupOperationWithoutAllowingExecution() throws Exception {
        MaintenanceDispatch dispatch = backupUpdate(1);
        MaintenanceResult refusal = MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_UPDATE,
                Outcome.FAILED_SAFE, null, Reason.SCOPE_MISMATCH);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.refuseScopeMismatch(dispatch, () -> true)).isEqualTo(NEW);
            assertThat(journal.begin(dispatch, () -> true)).isFalse();
            assertThat(journal.pendingResults(8)).containsExactly(refusal);
            assertThat(journal.acknowledge(new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null,
                    Reason.SCOPE_MISMATCH))).isFalse();
            assertThat(journal.acknowledge(refusal)).isTrue();
        }
    }

    @Test void startupSettlesAbandonedBackupRunsWithoutRepeatingHandoffsOrReplacingEvidence() throws Exception {
        MaintenanceDispatch possibleWrite = backupUpdate(0);
        MaintenanceDispatch neverStarted = otherBackup(Operation.BACKUP_PLAN_UPDATE);
        MaintenanceDispatch read = otherBackup(Operation.BACKUP_HISTORY);
        MaintenanceDispatch terminal = otherBackup(Operation.BACKUP_PLAN_READ);
        MaintenanceResult recorded = MaintenanceResult.backup(terminal.getTaskId(), terminal.getDispatchId(),
                terminal.getOperation(), Outcome.FAILED_SAFE, null, null);
        MaintenanceDispatch relation = dispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, EPOCH, 1);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(possibleWrite)).isEqualTo(NEW);
            assertThat(journal.begin(possibleWrite, () -> true)).isTrue();
            assertThat(journal.record(neverStarted)).isEqualTo(NEW);
            assertThat(journal.record(read)).isEqualTo(NEW);
            assertThat(journal.begin(read, () -> true)).isTrue();
            assertThat(journal.record(terminal)).isEqualTo(NEW);
            assertThat(journal.begin(terminal, () -> true)).isTrue();
            assertThat(journal.finish(terminal, recorded)).isTrue();
            assertThat(journal.record(relation)).isEqualTo(NEW);
            assertThat(journal.begin(relation, () -> true)).isTrue();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            MaintenanceDispatch current = otherBackup(Operation.BACKUP_PLAN_UPDATE);
            assertThat(reopened.record(current)).isEqualTo(NEW);
            assertThat(reopened.settleAbandonedRuns()).isEqualTo(3);
            assertThat(reopened.settleAbandonedRuns()).isZero();
            assertThat(reopened.pendingResults(8)).containsExactlyInAnyOrder(recorded,
                    backupResult(possibleWrite, Outcome.UNKNOWN), backupResult(neverStarted, Outcome.FAILED_SAFE),
                    backupResult(read, Outcome.FAILED_SAFE));
            assertThat(reopened.begin(possibleWrite, () -> true)).isFalse();
            assertThat(reopened.begin(neverStarted, () -> true)).isFalse();
            assertThat(reopened.begin(current, () -> true)).isTrue();
        }
    }

    @Test void restartDoesNotRepeatAStartedDeletionAndKeepsAnExactSafeRefusal() throws Exception {
        Operation operation = Operation.BACKUP_ARTIFACT_DELETE;
        ObjectNode artifact = JsonNodeFactory.instance.objectNode().put("attemptId", uuid())
                .put("artifactToken", FINGERPRINT);
        MaintenanceDispatch started = new MaintenanceDispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, operation,
                EPOCH, 1, FINGERPRINT, artifact);
        MaintenanceDispatch refused = new MaintenanceDispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, operation,
                EPOCH, 1, FINGERPRINT, artifact);
        MaintenanceResult busy = MaintenanceResult.backup(refused.getTaskId(), refused.getDispatchId(), operation,
                Outcome.FAILED_SAFE, null, Reason.ARTIFACT_BUSY);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.recordOffer(started, () -> true)).isEqualTo(NEW);
            assertThat(journal.authorizeOffer(started, () -> true)).isTrue();
            assertThat(journal.begin(started.withContinuousLease(1), () -> true)).isTrue();
            assertThat(journal.record(refused)).isEqualTo(NEW);
            assertThat(journal.begin(refused, () -> true)).isTrue();
            MaintenanceResult wrongAttempt = MaintenanceResult.backup(refused.getTaskId(), refused.getDispatchId(),
                    operation, Outcome.SUCCEEDED, JsonNodeFactory.instance.objectNode()
                    .put("attemptId", uuid()).put("removed", true), null);
            assertThat(journal.finish(refused, wrongAttempt)).isFalse();
            assertThat(journal.finish(refused, busy)).isTrue();
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.settleAbandonedRuns()).isEqualTo(1);
            assertThat(journal.pendingResults(8)).containsExactlyInAnyOrder(backupResult(started, Outcome.UNKNOWN), busy);
            assertThat(journal.recordOffer(started, () -> true)).isEqualTo(DUPLICATE);
            assertThat(journal.begin(started.withContinuousLease(1), () -> true)).isFalse();
        }
    }

    @Test void restartSettlesInterruptedDownloadWithoutReplayingIt() throws Exception {
        Operation operation = Operation.BACKUP_ARTIFACT_DOWNLOAD;
        ObjectNode parameters = JsonNodeFactory.instance.objectNode().put("attemptId", uuid())
                .put("artifactToken", FINGERPRINT).put("sizeBytes", 8192);
        MaintenanceDispatch download = new MaintenanceDispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, operation,
                EPOCH, 1, FINGERPRINT, parameters);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(download)).isEqualTo(NEW);
            assertThat(journal.begin(download, () -> true)).isTrue();
            ObjectNode wrongLength = JsonNodeFactory.instance.objectNode()
                    .put("attemptId", parameters.path("attemptId").textValue()).put("sizeBytes", 1);
            assertThat(journal.finish(download, MaintenanceResult.backup(download.getTaskId(),
                    download.getDispatchId(), operation, Outcome.SUCCEEDED, wrongLength, null))).isFalse();
        }
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.settleAbandonedRuns()).isEqualTo(1);
            assertThat(journal.pendingResults(8)).containsExactly(backupResult(download, Outcome.FAILED_SAFE));
            assertThat(journal.begin(download, () -> true)).isFalse();
        }
    }

    private static MaintenanceDispatch otherBackup(Operation operation) {
        return new MaintenanceDispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, operation,
                EPOCH, 1, FINGERPRINT, operation == Operation.BACKUP_PLAN_UPDATE ? backupUpdate(0).getUpdate() : null);
    }

    private static MaintenanceResult backupResult(MaintenanceDispatch dispatch, Outcome outcome) {
        return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), dispatch.getOperation(), outcome, null, null);
    }

    private static MaintenanceDispatch backupUpdate(long revision) {
        return new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE, Operation.BACKUP_PLAN_UPDATE,
                EPOCH, 1, FINGERPRINT, JsonNodeFactory.instance.objectNode().put("expectedRevision", revision)
                        .put("enabled", true).put("zone", "UTC").put("time", "01:00"));
    }

    private static MaintenanceResult backupSuccess(long revision) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.putObject("plan").put("revision", revision).put("enabled", true).put("zone", "UTC").put("time", "01:00");
        return MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_UPDATE, Outcome.SUCCEEDED, data, null);
    }

    @Test void rejectsAnyChangedFieldForAnAcceptedTask() throws Exception {
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(dispatch())).isEqualTo(NEW);
            assertThat(journal.record(dispatch(TASK, uuid(), NODE, 1, TARGET, RESOURCE, EPOCH, 1))).isEqualTo(CONFLICT);
            assertThat(journal.record(dispatch(TASK, DISPATCH, NODE, 2, TARGET, RESOURCE, EPOCH, 1))).isEqualTo(CONFLICT);
            assertThat(journal.record(dispatch(TASK, DISPATCH, NODE, 1, "target-b", RESOURCE, EPOCH, 1))).isEqualTo(CONFLICT);
            assertThat(journal.record(dispatch(TASK, DISPATCH, NODE, 1, TARGET, "resource-b", EPOCH, 1))).isEqualTo(CONFLICT);
            assertThat(journal.record(dispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE, uuid(), 1))).isEqualTo(CONFLICT);
            assertThat(journal.record(dispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE, EPOCH, 2))).isEqualTo(CONFLICT);
            assertThat(journal.record(dispatch())).isEqualTo(DUPLICATE);
        }
    }

    @Test void rejectsReuseOfADispatchIdForAnotherTask() throws Exception {
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            String secondTask = uuid();
            assertThat(journal.record(dispatch())).isEqualTo(NEW);
            assertThat(journal.record(dispatch(secondTask, DISPATCH, NODE, 1, TARGET, RESOURCE, EPOCH, 1)))
                    .isEqualTo(CONFLICT);
            assertThat(journal.record(dispatch(secondTask, uuid(), NODE, 1, TARGET, RESOURCE, EPOCH, 1)))
                    .isEqualTo(NEW);
        }
    }

    @Test void includesTheScopeFingerprintInDispatchIdentityAcrossRestart() throws Exception {
        MaintenanceDispatch pinned = new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE,
                Operation.RELATIONS_OVERVIEW, EPOCH, 1, FINGERPRINT);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(pinned)).isEqualTo(NEW);
            assertThat(journal.begin(dispatch(), () -> true)).isFalse();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.record(pinned)).isEqualTo(DUPLICATE);
            assertThat(reopened.record(dispatch())).isEqualTo(CONFLICT);
        }
    }

    @Test void rejectsDispatchesAddressedToAnotherNode() throws Exception {
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThatThrownBy(() -> journal.record(dispatch(TASK, DISPATCH, "node-b", 1, TARGET, RESOURCE, EPOCH, 1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(journal.record(dispatch())).isEqualTo(NEW);
        }
    }

    @Test void bindsTheDirectoryToTheFirstNodeEvenBeforeAnyDispatch() throws Exception {
        try (NodeMaintenanceJournal ignored = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThatThrownBy(() -> NodeMaintenanceJournal.open(directory, "node-b")).isInstanceOf(SQLException.class);
        }
        assertThatThrownBy(() -> NodeMaintenanceJournal.open(directory, "node-b")).isInstanceOf(SQLException.class);
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.record(dispatch())).isEqualTo(NEW);
        }
    }

    @Test void acceptsOnlyOneCopyAcrossIndependentHandles() throws Exception {
        try (NodeMaintenanceJournal first = NodeMaintenanceJournal.open(directory, NODE);
             NodeMaintenanceJournal second = NodeMaintenanceJournal.open(directory, NODE)) {
            ExecutorService workers = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            try {
                Future<NodeMaintenanceJournal.Acceptance> a = workers.submit(() -> raceRecord(first, ready, start));
                Future<NodeMaintenanceJournal.Acceptance> b = workers.submit(() -> raceRecord(second, ready, start));
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                assertThat(new NodeMaintenanceJournal.Acceptance[]{a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)})
                        .containsExactlyInAnyOrder(NEW, DUPLICATE);
            } finally {
                workers.shutdownNow();
            }
        }
    }

    @Test void rollsBackAcceptanceWhenEligibilityExpiresBeforeCommit() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(dispatch(), () -> checks.incrementAndGet() == 1)).isEqualTo(INACTIVE);
            assertThat(checks).hasValue(2);
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.record(dispatch())).isEqualTo(NEW);
        }
    }

    @Test void checksEligibilityBeforeReturningAReplayDecision() throws Exception {
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(dispatch())).isEqualTo(NEW);
            assertThat(journal.record(dispatch(), () -> false)).isEqualTo(INACTIVE);
            assertThat(journal.record(dispatch())).isEqualTo(DUPLICATE);
        }
    }

    @Test void refusalSurvivesRestartAndNeverGetsAnExecutionHandle() throws Exception {
        MaintenanceDispatch refused = new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE,
                Operation.RELATIONS_OVERVIEW, EPOCH, 1, FINGERPRINT);
        MaintenanceResult refusal = new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null, Reason.SCOPE_MISMATCH);
        MaintenanceResult ordinaryFailure = new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null);
        MaintenanceDispatch second = dispatch("d2345678-abcd-1234-9876-abcdef123456", uuid(), NODE, 1,
                TARGET, RESOURCE, EPOCH, 1);
        MaintenanceResult completed = new MaintenanceResult(second.getTaskId(), second.getDispatchId(), Outcome.SUCCEEDED, 4);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.refuseScopeMismatch(refused, () -> true)).isEqualTo(NEW);
            assertThat(journal.begin(refused, () -> true)).isFalse();
            assertThat(journal.finish(refused, ordinaryFailure)).isFalse();
            assertThat(journal.record(second)).isEqualTo(NEW);
            assertThat(journal.begin(second, () -> true)).isTrue();
            assertThat(journal.finish(second, completed)).isTrue();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.refuseScopeMismatch(refused, () -> true)).isEqualTo(DUPLICATE);
            assertThat(reopened.refuseScopeMismatch(dispatch(), () -> true)).isEqualTo(CONFLICT);
            assertThat(reopened.record(refused)).isEqualTo(DUPLICATE);
            assertThat(reopened.begin(refused, () -> true)).isFalse();
            assertThat(reopened.pendingResults(2)).containsExactly(refusal, completed);
            assertThat(reopened.pendingResultsAfter(TASK, 1)).containsExactly(completed);
            assertThat(reopened.acknowledge(ordinaryFailure)).isFalse();
            assertThat(reopened.acknowledge(refusal)).isTrue();
            assertThat(reopened.acknowledge(refusal)).isTrue();
            assertThat(reopened.refuseScopeMismatch(refused, () -> true)).isEqualTo(DUPLICATE);
            assertThat(reopened.pendingResults(2)).containsExactly(completed);
        }
    }

    @Test void scopeRefusalCannotReplaceAnExistingAcceptanceOrUnknownResult() throws Exception {
        MaintenanceDispatch accepted = dispatch();
        MaintenanceDispatch changed = new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE,
                Operation.RELATIONS_OVERVIEW, EPOCH, 1, FINGERPRINT);
        MaintenanceResult unknown = new MaintenanceResult(TASK, DISPATCH, Outcome.UNKNOWN, null);
        MaintenanceResult refusal = new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null, Reason.SCOPE_MISMATCH);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(accepted)).isEqualTo(NEW);
            assertThat(journal.refuseScopeMismatch(accepted, () -> true)).isEqualTo(DUPLICATE);
            assertThat(journal.refuseScopeMismatch(changed, () -> true)).isEqualTo(CONFLICT);
            assertThat(journal.begin(accepted, () -> true)).isTrue();
            assertThat(journal.refuseScopeMismatch(accepted, () -> true)).isEqualTo(DUPLICATE);
            assertThat(journal.pendingResults(1)).isEmpty();
            assertThat(journal.finish(accepted, refusal)).isFalse();
            assertThat(journal.finish(accepted, unknown)).isTrue();
            assertThat(journal.refuseScopeMismatch(accepted, () -> true)).isEqualTo(DUPLICATE);
            assertThat(journal.acknowledge(refusal)).isFalse();
            assertThat(journal.pendingResults(1)).containsExactly(unknown);
        }
    }

    @Test void rollsBackTheRefusalAndItsIdentityWhenEligibilityExpiresBeforeCommit() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.refuseScopeMismatch(dispatch(), () -> false)).isEqualTo(INACTIVE);
            assertThat(journal.refuseScopeMismatch(dispatch(), () -> checks.incrementAndGet() == 1)).isEqualTo(INACTIVE);
            assertThat(checks).hasValue(2);
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.pendingResults(1)).isEmpty();
            assertThat(reopened.record(dispatch())).isEqualTo(NEW);
        }
    }

    @Test void startsTheExactAcceptanceOnceAndKeepsItsFirstResult() throws Exception {
        MaintenanceDispatch accepted = dispatch();
        MaintenanceDispatch changed = dispatch(TASK, DISPATCH, NODE, 2, TARGET, RESOURCE, EPOCH, 1);
        MaintenanceResult result = new MaintenanceResult(TASK, DISPATCH, Outcome.SUCCEEDED, 7);
        MaintenanceResult conflict = new MaintenanceResult(TASK, DISPATCH, Outcome.SUCCEEDED, 8);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.begin(accepted, () -> true)).isFalse();
            assertThat(journal.record(accepted)).isEqualTo(NEW);
            assertThat(journal.finish(accepted, result)).isFalse();
            assertThat(journal.begin(changed, () -> true)).isFalse();
            assertThat(journal.begin(accepted, () -> true)).isTrue();
            assertThat(journal.begin(accepted, () -> true)).isFalse();
            assertThat(journal.finish(changed, result)).isFalse();
            assertThat(journal.finish(accepted, new MaintenanceResult(uuid(), DISPATCH, Outcome.SUCCEEDED, 7))).isFalse();
            assertThat(journal.finish(accepted, result)).isTrue();
            assertThat(journal.finish(accepted, result)).isTrue();
            assertThat(journal.finish(accepted, conflict)).isFalse();
            assertThat(journal.pendingResults(1)).containsExactly(result);
        }
    }

    @Test void rollsBackStartWhenEligibilityExpiresBeforeCommit() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        MaintenanceDispatch accepted = dispatch();
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(accepted)).isEqualTo(NEW);
            assertThat(journal.begin(accepted, () -> false)).isFalse();
            assertThat(journal.begin(accepted, () -> checks.incrementAndGet() == 1)).isFalse();
            assertThat(checks).hasValue(2);
            assertThat(journal.finish(accepted, new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null))).isFalse();
            assertThat(journal.begin(accepted, () -> true)).isTrue();
        }
    }

    @Test void keepsUnfinishedRunsBoundToTheirOriginalHandle() throws Exception {
        MaintenanceDispatch accepted = dispatch();
        MaintenanceDispatch running = dispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, EPOCH, 1);
        MaintenanceResult result = new MaintenanceResult(running.getTaskId(), running.getDispatchId(), Outcome.UNKNOWN, null);
        try (NodeMaintenanceJournal original = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(original.record(accepted)).isEqualTo(NEW);
            assertThat(original.record(running)).isEqualTo(NEW);
            try (NodeMaintenanceJournal other = NodeMaintenanceJournal.open(directory, NODE)) {
                assertThat(other.record(running)).isEqualTo(DUPLICATE);
                assertThat(other.begin(running, () -> true)).isFalse();
                assertThat(original.begin(running, () -> true)).isTrue();
                assertThat(other.finish(running, result)).isFalse();
                assertThat(other.pendingResults(1)).isEmpty();
            }
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.record(accepted)).isEqualTo(DUPLICATE);
            assertThat(reopened.record(running)).isEqualTo(DUPLICATE);
            assertThat(reopened.begin(accepted, () -> true)).isFalse();
            assertThat(reopened.begin(running, () -> true)).isFalse();
            assertThat(reopened.finish(running, result)).isFalse();
            assertThat(reopened.pendingResults(1)).isEmpty();
        }
    }

    @Test void retainsTheResultAcrossReopenUntilItsExactAcknowledgement() throws Exception {
        MaintenanceDispatch accepted = dispatch();
        MaintenanceResult result = new MaintenanceResult(TASK, DISPATCH, Outcome.SUCCEEDED, 0);
        MaintenanceResult conflict = new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null);
        try (NodeMaintenanceJournal original = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(original.record(accepted)).isEqualTo(NEW);
            assertThat(original.begin(accepted, () -> true)).isTrue();
            assertThat(original.finish(accepted, result)).isTrue();
            try (NodeMaintenanceJournal other = NodeMaintenanceJournal.open(directory, NODE)) {
                assertThat(other.pendingResults(1)).containsExactly(result);
                assertThat(other.acknowledge(conflict)).isFalse();
                assertThat(other.acknowledge(new MaintenanceResult(TASK, DISPATCH, Outcome.SUCCEEDED, 1))).isFalse();
                assertThat(other.pendingResults(1)).containsExactly(result);
                assertThat(other.acknowledge(result)).isTrue();
            }
            assertThat(original.finish(accepted, result)).isTrue();
            assertThat(original.pendingResults(1)).isEmpty();
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.pendingResults(1)).isEmpty();
            assertThat(reopened.acknowledge(result)).isTrue();
            assertThat(reopened.acknowledge(conflict)).isFalse();
            assertThat(reopened.record(accepted)).isEqualTo(DUPLICATE);
        }
    }

    @Test void limitsPendingResultsAndPreservesNullCounts() throws Exception {
        MaintenanceDispatch first = dispatch();
        MaintenanceDispatch second = dispatch("d2345678-abcd-1234-9876-abcdef123456", uuid(), NODE, 1,
                TARGET, RESOURCE, EPOCH, 1);
        MaintenanceResult firstResult = new MaintenanceResult(TASK, DISPATCH, Outcome.FAILED_SAFE, null);
        MaintenanceResult secondResult = new MaintenanceResult(second.getTaskId(), second.getDispatchId(), Outcome.UNKNOWN, null);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(first)).isEqualTo(NEW);
            assertThat(journal.begin(first, () -> true)).isTrue();
            assertThat(journal.finish(first, firstResult)).isTrue();
            assertThat(journal.record(second)).isEqualTo(NEW);
            assertThat(journal.begin(second, () -> true)).isTrue();
            assertThat(journal.finish(second, secondResult)).isTrue();
            assertThat(journal.pendingResults(1)).containsExactly(firstResult);
            assertThat(journal.pendingResults(2)).containsExactly(firstResult, secondResult);
            assertThat(journal.pendingResultsAfter(firstResult.getTaskId(), 1)).containsExactly(secondResult);
            assertThat(journal.pendingResultsAfter(secondResult.getTaskId(), 1)).isEmpty();
            assertThatThrownBy(() -> journal.pendingResults(0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> journal.pendingResults(65)).isInstanceOf(IllegalArgumentException.class);
            assertThat(journal.acknowledge(firstResult)).isTrue();
            assertThat(journal.pendingResults(1)).containsExactly(secondResult);
        }
    }

    @Test void upgradesVersionOneWithoutMakingOldAcceptancesExecutable() throws Exception {
        MaintenanceDispatch legacy = dispatch();
        MaintenanceDispatch fresh = dispatch(uuid(), uuid(), NODE, 1, TARGET, RESOURCE, EPOCH, 1);
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(legacy)).isEqualTo(NEW);
        }
        try (ToolkitDatabase database = MaintenanceNodeDatabase.open(directory);
             Connection c = database.openConnection(); Statement s = c.createStatement()) {
            try (ResultSet r = s.executeQuery("SELECT fingerprint FROM schema_migrations WHERE version = 1")) {
                assertThat(r.next()).isTrue();
                assertThat(r.getString(1)).isEqualTo("cc479100401bf125519db17454b3f6862764d0111a9d854d61f83c9a2700351e");
            }
            // Recreate a version-one file by removing the additive schema and its history from this fixture.
            s.executeUpdate("DROP TABLE maintenance_node_previous_rollback_result");
            s.executeUpdate("DROP TABLE maintenance_node_previous_delete_result");
            s.executeUpdate("DROP TABLE maintenance_node_relation_result");
            s.executeUpdate("DROP TABLE maintenance_node_backend_result");
            s.executeUpdate("DROP TABLE maintenance_node_upgrade_result");
            s.executeUpdate("DROP TABLE maintenance_node_frontend_result");
            s.executeUpdate("DROP TABLE maintenance_node_middleware_result");
            s.executeUpdate("DROP TABLE maintenance_node_offer");
            s.executeUpdate("DROP TABLE maintenance_node_backup_result");
            s.executeUpdate("ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT maintenance_node_previous_rollback_parameters");
            s.executeUpdate("ALTER TABLE maintenance_node_acceptance DROP COLUMN update_json");
            s.executeUpdate("DROP TABLE maintenance_node_refusal");
            s.executeUpdate("ALTER TABLE maintenance_node_acceptance DROP CONSTRAINT maintenance_node_scope_fingerprint");
            s.executeUpdate("ALTER TABLE maintenance_node_acceptance DROP COLUMN scope_fingerprint");
            s.executeUpdate("DROP TABLE maintenance_node_run");
            int additiveMigrations = database.schemaVersion() - 1;
            assertThat(s.executeUpdate("DELETE FROM schema_migrations WHERE version > 1")).isEqualTo(additiveMigrations);
            assertThat(s.executeUpdate("DELETE FROM migration_journal WHERE version > 1")).isEqualTo(additiveMigrations);
            assertThat(database.schemaVersion()).isEqualTo(1);
        }
        try (NodeMaintenanceJournal upgraded = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(upgraded.record(legacy)).isEqualTo(DUPLICATE);
            assertThat(upgraded.begin(legacy, () -> true)).isFalse();
            assertThat(upgraded.pendingResults(1)).isEmpty();
            assertThat(upgraded.record(fresh)).isEqualTo(NEW);
            assertThat(upgraded.begin(fresh, () -> true)).isTrue();
        }
    }

    @Test void validatesCanonicalIdentifiersAndPositiveRevisions() {
        assertThatThrownBy(() -> dispatch("1-1-1-1-1", DISPATCH, NODE, 1, TARGET, RESOURCE, EPOCH, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatch(TASK, DISPATCH.toUpperCase(java.util.Locale.ROOT), NODE, 1, TARGET, RESOURCE, EPOCH, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE, "epoch-one", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatch(TASK, DISPATCH, "../node", 1, TARGET, RESOURCE, EPOCH, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatch(TASK, DISPATCH, NODE, 1, "target/a", RESOURCE, EPOCH, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatch(TASK, DISPATCH, NODE, 1, TARGET, "resource a", EPOCH, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatch(TASK, DISPATCH, NODE, 0, TARGET, RESOURCE, EPOCH, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE, EPOCH, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MaintenanceDispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE, null, EPOCH, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static NodeMaintenanceJournal.Acceptance raceRecord(NodeMaintenanceJournal journal, CountDownLatch ready,
                                                                 CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Record calls did not start");
        return journal.record(dispatch());
    }

    private static MaintenanceDispatch dispatch() {
        return dispatch(TASK, DISPATCH, NODE, 1, TARGET, RESOURCE, EPOCH, 1);
    }

    private static MaintenanceDispatch dispatch(String task, String dispatch, String node, long revision, String target,
                                                String resource, String epoch, long leaseSequence) {
        return new MaintenanceDispatch(task, dispatch, node, revision, target, resource,
                Operation.RELATIONS_OVERVIEW, epoch, leaseSequence);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
