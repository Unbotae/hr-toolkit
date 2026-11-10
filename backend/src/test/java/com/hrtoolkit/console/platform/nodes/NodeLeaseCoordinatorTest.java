package com.hrtoolkit.console.platform.nodes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeLeaseCoordinatorTest {
    private final AtomicLong now = new AtomicLong();
    private final AtomicReference<String> authenticated = new AtomicReference<>("center-a");
    private final ManualExecutor cancellations = new ManualExecutor(64);
    private final NodeCancellationDispatcher dispatcher = new NodeCancellationDispatcher(cancellations);
    private final NodeLeaseCoordinator coordinator = new NodeLeaseCoordinator(Duration.ofSeconds(30),
            Duration.ofSeconds(5), now::get, session -> session.equals(authenticated.get()), dispatcher);

    @AfterEach
    void closeDispatcher() {
        dispatcher.close();
    }

    @Test
    void blockedFirstCancellationDoesNotHoldSecondCancellationOrPoll() throws Exception {
        NodeCancellationDispatcher workers = new NodeCancellationDispatcher(2, 1);
        NodeLeaseCoordinator coordinator = new NodeLeaseCoordinator(Duration.ofSeconds(30),
                Duration.ofSeconds(5), now::get, session -> true, workers);
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondCancelled = new CountDownLatch(1);
        coordinator.register(lease, "blocked", () -> {
            firstEntered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (interrupted) { Thread.currentThread().interrupt(); }
            return true;
        });
        coordinator.register(lease, "independent", () -> { secondCancelled.countDown(); return true; });
        now.set(TimeUnit.SECONDS.toNanos(30));
        ExecutorService control = Executors.newSingleThreadExecutor();
        try {
            Future<?> poll = control.submit(coordinator::poll);
            assertThat(firstEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(coordinator.isActive(lease)).isFalse();
            assertThat(secondCancelled.await(1, TimeUnit.SECONDS)).isTrue();
            poll.get(1, TimeUnit.SECONDS);
            assertThat(release.getCount()).isEqualTo(1);
            now.addAndGet(TimeUnit.SECONDS.toNanos(5));
            coordinator.poll();
            assertThat(coordinator.findJob("blocked").get().isCancellationPending()).isFalse();
            assertThat(coordinator.findJob("blocked").get().getTerminationReason())
                    .isEqualTo("CANCELLATION_DEADLINE_EXCEEDED");
            assertThat(coordinator.findJob("blocked").get().getTerminationStatus())
                    .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
        } finally {
            release.countDown();
            control.shutdownNow();
            assertThat(control.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            workers.close();
        }
    }

    @Test
    void deniesWorkUntilAuthenticatedAndRejectsForeignLease() {
        assertThatThrownBy(() -> coordinator.register(null, "job", () -> true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> coordinator.connect("unknown"))
                .isInstanceOf(SecurityException.class);
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        NodeLeaseCoordinator other = new NodeLeaseCoordinator(now::get, session -> true);
        assertThatThrownBy(() -> other.register(lease, "job", () -> true))
                .isInstanceOf(IllegalStateException.class);
        assertThat(coordinator.register(lease, "job", () -> true).getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.RUNNING);
    }

    @Test
    void expiresAtExactlyThirtySecondsWithoutPollAndCannotBeRevived() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        AtomicInteger calls = new AtomicInteger();
        coordinator.register(lease, "job", () -> { calls.incrementAndGet(); return true; });
        now.set(TimeUnit.SECONDS.toNanos(30));
        assertThat(coordinator.heartbeat(lease, 100)).isFalse();
        assertThat(coordinator.isActive(lease)).isFalse();
        assertThatThrownBy(() -> coordinator.register(lease, "late", () -> true))
                .isInstanceOf(IllegalStateException.class);
        coordinator.poll();
        coordinator.poll();
        cancellations.runAll();
        assertThat(calls).hasValue(1);
        assertThat(coordinator.findJob("job").get().getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
    }

    @Test
    void onlyIncreasingHeartbeatSequenceRenewsLease() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        now.set(TimeUnit.SECONDS.toNanos(20));
        assertThat(coordinator.heartbeat(lease, 1)).isTrue();
        now.set(TimeUnit.SECONDS.toNanos(40));
        assertThat(coordinator.heartbeat(lease, 1)).isFalse();
        assertThat(coordinator.heartbeat(lease, 0)).isFalse();
        now.set(TimeUnit.SECONDS.toNanos(50));
        assertThat(coordinator.heartbeat(lease, 2)).isFalse();
    }

    @Test
    void reconnectStartsNewEpochAndNeverResumesOldJobs() {
        NodeLeaseCoordinator.Lease first = coordinator.connect("center-a");
        AtomicInteger calls = new AtomicInteger();
        coordinator.register(first, "old", () -> { calls.incrementAndGet(); return true; });
        NodeLeaseCoordinator.Lease second = coordinator.connect("center-a");
        assertThat(second.getGeneration()).isGreaterThan(first.getGeneration());
        assertThat(second.getCenterSessionId()).isEqualTo("center-a");
        assertThat(coordinator.heartbeat(first, 99)).isFalse();
        assertThatThrownBy(() -> coordinator.register(first, "stale", () -> true))
                .isInstanceOf(IllegalStateException.class);
        assertThat(coordinator.findJob("old").get().getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
        assertThatThrownBy(() -> coordinator.register(second, "old", () -> true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(coordinator.register(second, "new", () -> false).getGeneration())
                .isEqualTo(second.getGeneration());
        cancellations.runAll();
        assertThat(calls).hasValue(1);
    }

    @Test
    void sessionRevocationClosesGateAndOldSessionCannotRenewNewEpoch() {
        NodeLeaseCoordinator.Lease first = coordinator.connect("center-a");
        coordinator.register(first, "old", () -> true);
        authenticated.set("center-b");
        assertThat(coordinator.heartbeat(first, 1)).isFalse();
        assertThat(coordinator.findJob("old").get().getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
        NodeLeaseCoordinator.Lease second = coordinator.connect("center-b");
        assertThat(coordinator.heartbeat(first, 2)).isFalse();
        assertThat(coordinator.isActive(second)).isTrue();
    }

    @Test
    void cancellationFailuresAreIndependentAndRetainTerminationEvidence() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        coordinator.register(lease, "throws", () -> { throw new Exception("adapter failed"); });
        coordinator.register(lease, "unconfirmed", () -> false);
        coordinator.register(lease, "confirmed", () -> true);
        now.set(TimeUnit.SECONDS.toNanos(30));
        coordinator.poll();
        cancellations.runAll();
        assertThat(coordinator.findJob("throws").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.FAILURE);
        assertThat(coordinator.findJob("throws").get().getTerminationFailure())
                .isEqualTo("java.lang.Exception");
        assertThat(coordinator.findJob("unconfirmed").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
        assertThat(coordinator.findJob("confirmed").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.CONFIRMED);
        for (String id : new String[] {"throws", "unconfirmed", "confirmed"}) {
            assertThat(coordinator.findJob(id).get().getState())
                    .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
            assertThat(coordinator.findJob(id).get().getFailureReason()).isEqualTo("LEASE_EXPIRED");
        }
    }

    @Test
    void cancellationRunsOutsideGateAndFailureIsVisibleBeforeAdapterReturns() throws Exception {
        NodeLeaseCoordinator coordinator = new NodeLeaseCoordinator(now::get, session -> true);
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        coordinator.register(lease, "blocked", () -> {
            entered.countDown();
            return release.await(5, TimeUnit.SECONDS);
        });
        now.set(TimeUnit.SECONDS.toNanos(30));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> poll = executor.submit(coordinator::poll);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(coordinator.isActive(lease)).isFalse();
            assertThat(coordinator.findJob("blocked").get().getState())
                    .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
            assertThat(coordinator.findJob("blocked").get().getTerminationStatus())
                    .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
            coordinator.poll();
            assertThatThrownBy(() -> coordinator.register(lease, "late", () -> true))
                    .isInstanceOf(IllegalStateException.class);
            release.countDown();
            poll.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void registerVersusExpiryHasNoEscapedOrDoubleCancelledJobs() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                now.set(0);
                NodeLeaseCoordinator node = new NodeLeaseCoordinator(Duration.ofSeconds(30),
                        Duration.ofSeconds(5), now::get, session -> true, dispatcher);
                NodeLeaseCoordinator.Lease lease = node.connect("center-a");
                CountDownLatch start = new CountDownLatch(1);
                AtomicInteger calls = new AtomicInteger();
                Future<Boolean> registered = executor.submit(() -> {
                    start.await();
                    try {
                        node.register(lease, "race", () -> { calls.incrementAndGet(); return true; });
                        return true;
                    } catch (IllegalStateException expected) {
                        return false;
                    }
                });
                Future<?> expired = executor.submit(() -> {
                    start.await();
                    now.set(TimeUnit.SECONDS.toNanos(30));
                    node.poll();
                    return null;
                });
                start.countDown();
                boolean accepted = registered.get(5, TimeUnit.SECONDS);
                expired.get(5, TimeUnit.SECONDS);
                node.poll();
                cancellations.runAll();
                assertThat(node.isActive(lease)).isFalse();
                assertThat(calls).hasValue(accepted ? 1 : 0);
                if (accepted) {
                    assertThat(node.findJob("race").get().getState())
                            .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void completedJobsAreNotCancelledAndLateCompletionCannotOverwriteFailure() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        AtomicInteger calls = new AtomicInteger();
        coordinator.register(lease, "done", () -> { calls.incrementAndGet(); return true; });
        coordinator.register(lease, "late", () -> true);
        assertThat(coordinator.complete(lease, "done")).isTrue();
        now.set(TimeUnit.SECONDS.toNanos(30));
        assertThat(coordinator.complete(lease, "late")).isFalse();
        assertThat(coordinator.findJob("done").get().getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.SUCCEEDED);
        assertThat(calls).hasValue(0);
        assertThat(coordinator.findJob("late").get().getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.FAILED);
    }

    @Test
    void monotonicElapsedTimeHandlesNanoTimeWraparoundAndCustomTimeout() {
        now.set(Long.MAX_VALUE - 5);
        NodeLeaseCoordinator node = new NodeLeaseCoordinator(Duration.ofNanos(10), now::get, s -> true);
        NodeLeaseCoordinator.Lease lease = node.connect("session");
        now.addAndGet(9);
        assertThat(node.isActive(lease)).isTrue();
        now.incrementAndGet();
        assertThat(node.isActive(lease)).isFalse();
        assertThatThrownBy(() -> new NodeLeaseCoordinator(Duration.ZERO, now::get, s -> true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failedAuthenticationDoesNotReplaceAnOtherwiseActiveLease() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        assertThatThrownBy(() -> coordinator.connect("center-b")).isInstanceOf(SecurityException.class);
        assertThat(coordinator.isActive(lease)).isTrue();
        assertThatThrownBy(() -> coordinator.connect(null)).isInstanceOf(SecurityException.class);
        assertThat(coordinator.isActive(lease)).isTrue();
    }

    @Test
    void authenticatorFailureFailsClosedAndCancelsAlreadyRegisteredWork() {
        AtomicInteger checks = new AtomicInteger();
        NodeLeaseCoordinator node = new NodeLeaseCoordinator(Duration.ofSeconds(30),
                Duration.ofSeconds(5), now::get, session -> {
            if (checks.incrementAndGet() > 2) {
                throw new IllegalStateException("authentication unavailable");
            }
            return true;
        }, dispatcher);
        NodeLeaseCoordinator.Lease lease = node.connect("center-a");
        AtomicInteger calls = new AtomicInteger();
        node.register(lease, "job", () -> { calls.incrementAndGet(); return true; });
        assertThat(node.heartbeat(lease, 1)).isFalse();
        cancellations.runAll();
        assertThat(calls).hasValue(1);
        assertThat(node.findJob("job").get().getFailureReason()).isEqualTo("SESSION_REVOKED");
        assertThatThrownBy(() -> node.connect("center-a")).isInstanceOf(SecurityException.class);
    }

    @Test
    void adapterErrorDoesNotSkipOtherJobsAndSnapshotsRemainImmutable() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        NodeLeaseCoordinator.JobSnapshot before = coordinator.register(lease, "error", () -> {
            throw new AssertionError("broken adapter");
        });
        AtomicInteger calls = new AtomicInteger();
        coordinator.register(lease, "next", () -> { calls.incrementAndGet(); return true; });
        now.set(TimeUnit.SECONDS.toNanos(30));
        coordinator.poll();
        cancellations.runAll();
        assertThat(before.getState()).isEqualTo(NodeLeaseCoordinator.JobState.RUNNING);
        assertThat(before.getTerminationStatus()).isEqualTo(NodeLeaseCoordinator.TerminationStatus.NOT_REQUESTED);
        assertThat(coordinator.findJob("error").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.FAILURE);
        assertThat(calls).hasValue(1);
    }

    @Test
    void reconnectAfterTimeoutDoesNotResurrectJobsOrAcceptOldCompletion() {
        NodeLeaseCoordinator.Lease first = coordinator.connect("center-a");
        coordinator.register(first, "old", () -> false);
        now.set(TimeUnit.SECONDS.toNanos(30));
        NodeLeaseCoordinator.Lease second = coordinator.connect("center-a");
        assertThat(coordinator.isActive(second)).isTrue();
        assertThat(coordinator.complete(first, "old")).isFalse();
        assertThat(coordinator.complete(second, "old")).isFalse();
        assertThat(coordinator.findJob("old").get().getFailureReason()).isEqualTo("LEASE_EXPIRED");
        assertThat(coordinator.findJob("old").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
    }

    @Test
    void cancellationDeadlinesUseInjectedTimeAndSkipExpiredQueuedHandles() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        AtomicInteger calls = new AtomicInteger();
        coordinator.register(lease, "queued", () -> { calls.incrementAndGet(); return true; });
        now.set(TimeUnit.SECONDS.toNanos(30));
        coordinator.poll();
        assertThat(cancellations.getQueue()).hasSize(1);
        assertThat(coordinator.findJob("queued").get().isCancellationPending()).isTrue();
        now.addAndGet(TimeUnit.SECONDS.toNanos(5));
        coordinator.poll();
        assertThat(cancellations.getQueue()).isEmpty();
        cancellations.runAll();
        assertThat(calls).hasValue(0);
        assertThat(coordinator.findJob("queued").get().getTerminationReason())
                .isEqualTo("CANCELLATION_DEADLINE_EXCEEDED");
        assertThat(coordinator.findJob("queued").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
    }

    @Test
    void deadlinesArePerJobAcrossEpochsRatherThanOneGlobalTimer() {
        NodeLeaseCoordinator.Lease first = coordinator.connect("center-a");
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger secondCalls = new AtomicInteger();
        coordinator.register(first, "first", () -> { firstCalls.incrementAndGet(); return true; });
        now.set(TimeUnit.SECONDS.toNanos(30));
        NodeLeaseCoordinator.Lease second = coordinator.connect("center-a");
        coordinator.register(second, "second", () -> { secondCalls.incrementAndGet(); return true; });
        now.addAndGet(TimeUnit.SECONDS.toNanos(2));
        coordinator.connect("center-a");
        now.addAndGet(TimeUnit.SECONDS.toNanos(3));
        coordinator.poll();
        assertThat(coordinator.findJob("first").get().isCancellationPending()).isFalse();
        assertThat(coordinator.findJob("second").get().isCancellationPending()).isTrue();
        cancellations.runAll();
        assertThat(firstCalls).hasValue(0);
        assertThat(secondCalls).hasValue(1);
        assertThat(coordinator.findJob("second").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.CONFIRMED);
    }

    @Test
    void saturatedDispatcherNeverRunsOnControlThreadOrGrowsQueue() {
        ManualExecutor bounded = new ManualExecutor(1);
        try (NodeCancellationDispatcher workers = new NodeCancellationDispatcher(bounded)) {
            NodeLeaseCoordinator node = new NodeLeaseCoordinator(Duration.ofSeconds(30),
                    Duration.ofSeconds(5), now::get, s -> true, workers);
            NodeLeaseCoordinator.Lease lease = node.connect("center-a");
            AtomicInteger calls = new AtomicInteger();
            node.register(lease, "queued", () -> { calls.incrementAndGet(); return true; });
            node.register(lease, "rejected", () -> { calls.incrementAndGet(); return true; });
            now.set(TimeUnit.SECONDS.toNanos(30));
            node.poll();
            assertThat(calls).hasValue(0);
            assertThat(bounded.getQueue()).hasSize(1);
            assertThat(node.findJob("rejected").get().getTerminationReason())
                    .isEqualTo("CANCELLATION_DISPATCH_REJECTED");
            assertThat(node.findJob("rejected").get().getTerminationStatus())
                    .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
            assertThat(node.findJob("rejected").get().isCancellationPending()).isFalse();
            bounded.runAll();
            node.poll();
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void allWorkerSlotsStuckStillLeavePollResponsiveAndQueueBounded() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(1), new ThreadPoolExecutor.AbortPolicy());
        NodeCancellationDispatcher workers = new NodeCancellationDispatcher(pool);
        NodeLeaseCoordinator node = new NodeLeaseCoordinator(Duration.ofSeconds(30), Duration.ofSeconds(5),
                now::get, s -> true, workers);
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger queuedCalls = new AtomicInteger();
        ExecutorService control = Executors.newSingleThreadExecutor();
        try {
            NodeLeaseCoordinator.Lease lease = node.connect("center-a");
            for (String id : new String[] {"blocked-1", "blocked-2"}) {
                node.register(lease, id, () -> {
                    entered.countDown();
                    for (;;) {
                        try { release.await(); return true; }
                        catch (InterruptedException ignored) { /* Simulates an uncooperative adapter. */ }
                    }
                });
            }
            node.register(lease, "queued", () -> { queuedCalls.incrementAndGet(); return true; });
            node.register(lease, "rejected", () -> { queuedCalls.incrementAndGet(); return true; });
            now.set(TimeUnit.SECONDS.toNanos(30));
            Future<?> poll = control.submit(node::poll);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            poll.get(1, TimeUnit.SECONDS);
            assertThat(pool.getQueue()).hasSize(1);
            assertThat(pool.getLargestPoolSize()).isEqualTo(2);
            assertThat(node.isActive(lease)).isFalse();
            assertThat(node.findJob("rejected").get().getTerminationReason())
                    .isEqualTo("CANCELLATION_DISPATCH_REJECTED");
            now.addAndGet(TimeUnit.SECONDS.toNanos(5));
            control.submit(node::poll).get(1, TimeUnit.SECONDS);
            for (String id : new String[] {"blocked-1", "blocked-2", "queued"}) {
                assertThat(node.findJob(id).get().getTerminationStatus())
                        .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
                assertThat(node.findJob(id).get().isCancellationPending()).isFalse();
            }
            assertThat(pool.getQueue()).isEmpty();
            assertThat(pool.getLargestPoolSize()).isEqualTo(2);
            assertThat(queuedCalls).hasValue(0);
            assertThat(release.getCount()).isEqualTo(1);
        } finally {
            release.countDown();
            workers.close();
            control.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(control.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void lateAdapterResultCannotReplaceDeadlineOrMutateReusedIdAfterPruning() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        AtomicReference<NodeLeaseCoordinator.JobSnapshot> expired = new AtomicReference<>();
        coordinator.register(lease, "old", () -> {
            now.addAndGet(TimeUnit.SECONDS.toNanos(5));
            coordinator.poll();
            expired.set(coordinator.findJob("old").get());
            assertThat(coordinator.pruneTerminalJobs()).isEqualTo(1);
            NodeLeaseCoordinator.Lease next = coordinator.connect("center-a");
            coordinator.register(next, "old", () -> true);
            return true;
        });
        now.set(TimeUnit.SECONDS.toNanos(30));
        coordinator.poll();
        cancellations.runAll();
        assertThat(expired.get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
        assertThat(expired.get().getTerminationReason())
                .isEqualTo("CANCELLATION_DEADLINE_EXCEEDED");
        assertThat(coordinator.findJob("old").get().getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.RUNNING);
        assertThat(coordinator.findJob("old").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.NOT_REQUESTED);
    }

    @Test
    void returningAfterDeadlineCannotConfirmTerminationEvenWithoutAnotherPoll() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        coordinator.register(lease, "late", () -> {
            now.addAndGet(TimeUnit.SECONDS.toNanos(5));
            return true;
        });
        now.set(TimeUnit.SECONDS.toNanos(30));
        coordinator.poll();
        cancellations.runAll();
        assertThat(coordinator.findJob("late").get().getTerminationStatus())
                .isEqualTo(NodeLeaseCoordinator.TerminationStatus.UNCONFIRMED);
        assertThat(coordinator.findJob("late").get().getTerminationReason())
                .isEqualTo("CANCELLATION_DEADLINE_EXCEEDED");
    }

    @Test
    void explicitPruningReleasesRetiredTerminalSnapshotsButNotLiveEpochOrPendingCancellation() {
        NodeLeaseCoordinator.Lease first = coordinator.connect("center-a");
        coordinator.register(first, "completed", () -> true);
        coordinator.register(first, "pending", () -> true);
        coordinator.complete(first, "completed");
        assertThat(coordinator.pruneTerminalJobs()).isZero();
        NodeLeaseCoordinator.Lease second = coordinator.connect("center-a");
        assertThat(coordinator.pruneTerminalJobs()).isEqualTo(1);
        assertThat(coordinator.findJob("completed")).isEmpty();
        assertThat(coordinator.findJob("pending")).isPresent();
        assertThat(coordinator.pruneTerminalJobs()).isZero();
        cancellations.runAll();
        assertThat(coordinator.pruneTerminalJobs()).isEqualTo(1);
        assertThat(coordinator.findJob("pending")).isEmpty();
        coordinator.register(second, "completed", () -> true);
        assertThat(coordinator.complete(first, "completed")).isFalse();
        assertThat(coordinator.findJob("completed").get().getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.RUNNING);
        assertThat(coordinator.pruneTerminalJobs()).isZero();
    }

    @Test
    void explicitPruningKeepsRetainedHistoryBoundedAcrossManyEpochs() {
        for (int i = 0; i < 300; i++) {
            NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
            assertThat(coordinator.pruneTerminalJobs()).isEqualTo(i == 0 ? 0 : 1);
            coordinator.register(lease, "job", () -> true);
            coordinator.complete(lease, "job");
        }
        coordinator.connect("center-a");
        assertThat(coordinator.pruneTerminalJobs()).isEqualTo(1);
        assertThat(coordinator.findJob("job")).isEmpty();
        assertThat(coordinator.pruneTerminalJobs()).isZero();
    }

    @Test
    void retentionLimitBackpressuresRegistrationWithoutSilentlyDiscardingEvidence() {
        NodeLeaseCoordinator.Lease lease = coordinator.connect("center-a");
        for (int i = 0; i < 4096; i++) {
            String id = "retained-" + i;
            coordinator.register(lease, id, () -> true);
            coordinator.complete(lease, id);
        }
        assertThatThrownBy(() -> coordinator.register(lease, "overflow", () -> true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Retained job limit");
        assertThat(coordinator.findJob("retained-0")).isPresent();
        assertThat(coordinator.findJob("retained-4095")).isPresent();
        assertThat(coordinator.findJob("overflow")).isEmpty();
        coordinator.connect("center-a");
        assertThat(coordinator.pruneTerminalJobs()).isEqualTo(4096);
    }

    @Test
    void retentionLimitIsConfigurableAndValidatesPositiveBudgets() {
        NodeLeaseCoordinator node = new NodeLeaseCoordinator(Duration.ofSeconds(30), Duration.ofSeconds(5),
                now::get, s -> true, dispatcher, 1);
        NodeLeaseCoordinator.Lease lease = node.connect("center-a");
        node.register(lease, "one", () -> true);
        assertThatThrownBy(() -> node.register(lease, "two", () -> true)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new NodeLeaseCoordinator(Duration.ofSeconds(30), Duration.ofSeconds(5),
                now::get, s -> true, dispatcher, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NodeLeaseCoordinator(Duration.ofSeconds(30), Duration.ZERO,
                now::get, s -> true, dispatcher)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void capacityIsRecoveredOnlyAfterPendingCancellationSettlesAndIsExplicitlyPruned() {
        NodeLeaseCoordinator node = new NodeLeaseCoordinator(Duration.ofSeconds(30), Duration.ofSeconds(5),
                now::get, s -> true, dispatcher, 1);
        NodeLeaseCoordinator.Lease first = node.connect("center-a");
        node.register(first, "old", () -> true);
        NodeLeaseCoordinator.Lease second = node.connect("center-a");
        assertThat(node.pruneTerminalJobs()).isZero();
        assertThatThrownBy(() -> node.register(second, "new", () -> true))
                .isInstanceOf(IllegalStateException.class);
        now.addAndGet(TimeUnit.SECONDS.toNanos(5));
        node.poll();
        assertThat(node.pruneTerminalJobs()).isEqualTo(1);
        assertThat(node.register(second, "new", () -> true).getState())
                .isEqualTo(NodeLeaseCoordinator.JobState.RUNNING);
        assertThat(node.complete(first, "new")).isFalse();
    }

    private static final class ManualExecutor extends ThreadPoolExecutor {
        private ManualExecutor(int capacity) {
            super(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(capacity),
                    new ThreadPoolExecutor.AbortPolicy());
        }

        @Override
        public void execute(Runnable command) {
            if (isShutdown() || !getQueue().offer(command)) {
                throw new RejectedExecutionException("manual executor saturated");
            }
        }

        private void runAll() {
            Runnable task;
            while ((task = getQueue().poll()) != null) {
                try { task.run(); }
                finally { Thread.interrupted(); }
            }
        }
    }
}
