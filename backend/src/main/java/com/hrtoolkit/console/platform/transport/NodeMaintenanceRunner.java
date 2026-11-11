package com.hrtoolkit.console.platform.transport;

import com.hrtoolkit.console.platform.maintenance.JdbcRelationOverview;
import com.hrtoolkit.console.platform.maintenance.JdbcRelationOverview.ConfirmedReadFailure;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Local execution of the fixed metadata read. No caller-provided SQL or path is accepted. */
public final class NodeMaintenanceRunner implements AutoCloseable {
    private static final Duration DEFAULT_READ_DEADLINE = Duration.ofSeconds(10);
    private enum ReadState { WAITING, READING, ENDED, PREVENTED }

    private final NodeConnector connector;
    private final NodeMaintenanceJournal journal;
    private final MaintenanceNodeScope scope;
    private final BooleanSupplier windowOpen;
    private final Map<String, JdbcRelationOverview> readers;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<ReadAttempt> active = new AtomicReference<>();
    private final ThreadPoolExecutor worker;
    private final long deadlineNanos;

    public NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                 BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers) {
        this(connector, journal, scope, windowOpen, readers, DEFAULT_READ_DEADLINE);
    }

    NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                          BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers, Duration deadline) {
        this.connector = Objects.requireNonNull(connector, "connector");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.scope = Objects.requireNonNull(scope, "scope");
        this.windowOpen = Objects.requireNonNull(windowOpen, "windowOpen");
        this.readers = new HashMap<>(readers);
        if (!connector.nodeId().equals(scope.getNodeId()) || !connector.nodeId().equals(journal.getNodeId())) {
            throw new IllegalArgumentException("Maintenance execution requires a matching local identity");
        }
        Objects.requireNonNull(deadline, "deadline");
        if (deadline.isNegative() || deadline.isZero() || deadline.compareTo(DEFAULT_READ_DEADLINE) > 0) {
            throw new IllegalArgumentException("Invalid maintenance read deadline");
        }
        deadlineNanos = deadline.toNanos();
        worker = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new SynchronousQueue<>(), work -> {
            Thread thread = new Thread(work, "maintenance-relation-read");
            thread.setDaemon(true);
            return thread;
        });
        worker.allowCoreThreadTimeOut(true);
    }

    /** A detached driver must finish before the runtime claims more work. */
    public boolean isAvailable() {
        return !closed.get() && !running.get() && worker.getActiveCount() == 0;
    }

    public Optional<MaintenanceResult> execute(MaintenanceDispatch dispatch) throws SQLException {
        return execute(dispatch, () -> Long.MAX_VALUE);
    }

    public Optional<MaintenanceResult> execute(MaintenanceDispatch dispatch, LongSupplier remainingNanos)
            throws SQLException {
        JdbcRelationOverview reader = readers.get(dispatch.getResourceId());
        if (closed.get() || remainingNanos.getAsLong() <= 0 || !windowOpen.getAsBoolean() || !scope.allows(dispatch)
                || dispatch.getOperation() != Operation.RELATIONS_OVERVIEW || reader == null
                || !running.compareAndSet(false, true)) return Optional.empty();
        boolean interrupted = false;
        try {
            Optional<NodeConnector.LeaseReceipt> current = connector.currentLeaseReceipt();
            if (!current.isPresent()) return Optional.empty();
            NodeConnector.LeaseReceipt receipt = current.get();
            BooleanSupplier eligible = () -> !closed.get() && remainingNanos.getAsLong() > 0
                    && windowOpen.getAsBoolean() && connector.isCurrent(receipt);
            if (!dispatch.getCenterEpoch().equals(receipt.centerEpoch) || dispatch.getLeaseSequence() != receipt.sequence
                    || !journal.begin(dispatch, eligible)) return Optional.empty();
            MaintenanceResult result;
            try {
                result = run(dispatch, reader, receipt, remainingNanos);
            } catch (InterruptedException stop) {
                interrupted = true;
                result = result(dispatch, Outcome.UNKNOWN, null);
            }
            if (!journal.finish(dispatch, result)) throw new SQLException("Maintenance result could not be recorded");
            return Optional.of(result);
        } finally {
            running.set(false);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private MaintenanceResult run(MaintenanceDispatch dispatch, JdbcRelationOverview reader,
                                  NodeConnector.LeaseReceipt receipt, LongSupplier remainingNanos)
            throws InterruptedException {
        NodeLeaseCoordinator gate = connector.gate();
        String id = dispatch.getDispatchId();
        ReadAttempt attempt = new ReadAttempt(dispatch, reader, receipt, gate);
        active.set(attempt);
        boolean registered = false;
        boolean terminalRecorded = false;
        try {
            if (closed.get() || remainingNanos.getAsLong() <= 0) return result(dispatch, Outcome.FAILED_SAFE, null);
            try {
                gate.register(receipt.lease, id, attempt::cancel);
                registered = true;
                worker.execute(attempt.future);
            } catch (IllegalStateException | IllegalArgumentException | RejectedExecutionException rejected) {
                attempt.cancel();
                return result(dispatch, Outcome.FAILED_SAFE, null);
            }
            try {
                long wait = Math.min(deadlineNanos, Math.max(0, remainingNanos.getAsLong()));
                MaintenanceResult observed = attempt.future.get(wait, TimeUnit.NANOSECONDS);
                if (observed.getOutcome() != Outcome.SUCCEEDED) return observed;
                terminalRecorded = attempt.eligibleDuringRead() && gate.complete(receipt.lease, id);
                return terminalRecorded ? observed : result(dispatch, Outcome.UNKNOWN, null);
            } catch (InterruptedException stop) {
                attempt.cancel();
                throw stop;
            } catch (ExecutionException failure) {
                terminalRecorded = failure.getCause() instanceof ConfirmedReadFailure
                        && remainingNanos.getAsLong() > 0 && attempt.eligibleDuringRead()
                        && gate.fail(receipt.lease, id);
                if (terminalRecorded) return result(dispatch, Outcome.FAILED_SAFE, null);
                attempt.cancel();
                return result(dispatch, Outcome.UNKNOWN, null);
            } catch (TimeoutException | CancellationException uncertain) {
                attempt.cancel();
                return result(dispatch, Outcome.UNKNOWN, null);
            }
        } finally {
            if (registered && !terminalRecorded && attempt.noReadInProgress()) gate.fail(receipt.lease, id);
            active.compareAndSet(attempt, null);
        }
    }

    private final class ReadAttempt {
        private final MaintenanceDispatch dispatch;
        private final JdbcRelationOverview reader;
        private final NodeConnector.LeaseReceipt receipt;
        private final NodeLeaseCoordinator gate;
        private final AtomicBoolean stopped = new AtomicBoolean();
        private final AtomicReference<ReadState> state = new AtomicReference<>(ReadState.WAITING);
        private final FutureTask<MaintenanceResult> future = new FutureTask<>(this::read);

        private ReadAttempt(MaintenanceDispatch dispatch, JdbcRelationOverview reader,
                            NodeConnector.LeaseReceipt receipt, NodeLeaseCoordinator gate) {
            this.dispatch = dispatch;
            this.reader = reader;
            this.receipt = receipt;
            this.gate = gate;
        }

        private MaintenanceResult read() throws SQLException {
            if (!state.compareAndSet(ReadState.WAITING, ReadState.READING)) {
                return result(dispatch, Outcome.FAILED_SAFE, null);
            }
            try {
                if (stopped.get() || closed.get() || !windowOpen.getAsBoolean() || !connector.isCurrent(receipt)) {
                    return result(dispatch, Outcome.FAILED_SAFE, null);
                }
                int count = reader.countTables(this::eligibleDuringRead);
                return eligibleDuringRead() ? result(dispatch, Outcome.SUCCEEDED, count)
                        : result(dispatch, Outcome.UNKNOWN, null);
            } finally {
                state.set(ReadState.ENDED);
                if (stopped.get()) gate.fail(receipt.lease, dispatch.getDispatchId());
            }
        }

        private boolean eligibleDuringRead() {
            return !stopped.get() && !closed.get() && windowOpen.getAsBoolean() && gate.isActive(receipt.lease);
        }

        private boolean cancel() {
            stopped.set(true);
            state.compareAndSet(ReadState.WAITING, ReadState.PREVENTED);
            future.cancel(true);
            return noReadInProgress();
        }

        private boolean noReadInProgress() {
            return state.get() != ReadState.READING;
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ReadAttempt attempt = active.get();
        if (attempt != null) attempt.cancel();
        worker.shutdownNow();
    }

    private static MaintenanceResult result(MaintenanceDispatch dispatch, Outcome outcome, Integer count) {
        return new MaintenanceResult(dispatch.getTaskId(), dispatch.getDispatchId(), outcome, count);
    }
}
