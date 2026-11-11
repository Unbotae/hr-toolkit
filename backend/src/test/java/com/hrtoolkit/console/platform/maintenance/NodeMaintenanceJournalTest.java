package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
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
    private static final String NODE = "node-a";
    private static final String TARGET = "target-a";
    private static final String RESOURCE = "resource-a";
    private static final String TASK = "a2345678-abcd-1234-9876-abcdef123456";
    private static final String DISPATCH = "b2345678-abcd-1234-9876-abcdef123456";
    private static final String EPOCH = "c2345678-abcd-1234-9876-abcdef123456";

    @TempDir Path directory;

    @Test void recognizesExactReplayAcrossRestart() throws Exception {
        try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(journal.record(dispatch())).isEqualTo(NEW);
            assertThat(journal.record(dispatch())).isEqualTo(DUPLICATE);
        }
        try (NodeMaintenanceJournal reopened = NodeMaintenanceJournal.open(directory, NODE)) {
            assertThat(reopened.record(dispatch())).isEqualTo(DUPLICATE);
        }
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
