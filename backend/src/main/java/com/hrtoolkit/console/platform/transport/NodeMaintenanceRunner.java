package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.BackendPackagePublication;
import com.hrtoolkit.console.platform.maintenance.JdbcRelationOverview;
import com.hrtoolkit.console.platform.maintenance.FrontendPackagePublication;
import com.hrtoolkit.console.platform.maintenance.UpdTabNodeRuntime;
import com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore;
import com.hrtoolkit.console.platform.maintenance.JdbcRelationOverview.ConfirmedReadFailure;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.maintenance.SystemdMiddlewareControl;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import java.io.IOException;
import java.io.OutputStream;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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

/** Executes accepted maintenance tasks against the provisioned local scope. */
public final class NodeMaintenanceRunner implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration DEFAULT_READ_DEADLINE = Duration.ofSeconds(10);
    private enum ReadState { WAITING, READING, ENDED, PREVENTED }
    private interface Attempt extends NodeLeaseCoordinator.CancellationHandle {
        @Override boolean cancel();
    }

    private final NodeConnector connector;
    private final NodeBackupStreamSender downloadSender;
    private final NodeMaintenanceJournal journal;
    private final MaintenanceNodeScope scope;
    private final BooleanSupplier windowOpen;
    private final Map<String, JdbcRelationOverview> readers;
    private final Map<String, NodeBackupMailbox> backupMailboxes;
    private final Map<String, SystemdMiddlewareControl> middlewareControls;
    private final Map<String, FrontendPackagePublication> frontendTargets;
    private final Map<Operation, Map<String, BackendPackagePublication>> backendTargets;
    private final NodeMaintenanceSourceReceiver sourceReceiver;
    private final Map<String, UpdTabNodeRuntime.Target> upgradeTargets;
    private final java.nio.file.Path upgradeJobs;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<Attempt> active = new AtomicReference<>();
    private final ThreadPoolExecutor worker;
    private final long deadlineNanos;

    public NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                 BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers) {
        this(connector, journal, scope, windowOpen, readers, Collections.emptyMap());
    }

    public NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                 BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers,
                                 Map<String, NodeBackupMailbox> backupMailboxes) {
        this(connector, journal, scope, windowOpen, readers, backupMailboxes, Collections.emptyMap());
    }

    public NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                 BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers,
                                 Map<String, NodeBackupMailbox> backupMailboxes,
                                 Map<String, SystemdMiddlewareControl> middlewareControls) {
        this(connector, journal, scope, windowOpen, readers, backupMailboxes, middlewareControls, DEFAULT_READ_DEADLINE);
    }

    public NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                 BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers,
                                 Map<String, NodeBackupMailbox> backupMailboxes,
                                 Map<String, SystemdMiddlewareControl> middlewareControls,
                                 Map<String, FrontendPackagePublication> frontendTargets, MaintenancePackageStore packages) {
        this(connector, journal, scope, windowOpen, readers, backupMailboxes, middlewareControls, DEFAULT_READ_DEADLINE,
                frontendTargets, Objects.requireNonNull(packages));
    }

    public NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                 BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers,
                                 Map<String, NodeBackupMailbox> backupMailboxes,
                                 Map<String, SystemdMiddlewareControl> middlewareControls,
                                 Map<String, FrontendPackagePublication> frontendTargets, MaintenancePackageStore packages,
                                 Map<String, UpdTabNodeRuntime.Target> upgradeTargets, java.nio.file.Path upgradeJobs,
                                 Map<Operation, Map<String, BackendPackagePublication>> backendTargets) {
        this(connector, journal, scope, windowOpen, readers, backupMailboxes, middlewareControls, DEFAULT_READ_DEADLINE,
                frontendTargets, Objects.requireNonNull(packages), upgradeTargets, upgradeJobs, backendTargets);
    }

    NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                          BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers, Duration deadline) {
        this(connector, journal, scope, windowOpen, readers, Collections.emptyMap(), Collections.emptyMap(), deadline);
    }

    private NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                  BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers,
                                  Map<String, NodeBackupMailbox> backupMailboxes,
                                  Map<String, SystemdMiddlewareControl> middlewareControls, Duration deadline) {
        this(connector, journal, scope, windowOpen, readers, backupMailboxes, middlewareControls, deadline,
                Collections.emptyMap(), null);
    }

    private NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                  BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers,
                                  Map<String, NodeBackupMailbox> backupMailboxes,
                                  Map<String, SystemdMiddlewareControl> middlewareControls, Duration deadline,
                                  Map<String, FrontendPackagePublication> frontendTargets, MaintenancePackageStore packages) {
        this(connector, journal, scope, windowOpen, readers, backupMailboxes, middlewareControls, deadline,
                frontendTargets, packages, Collections.emptyMap(), null, Collections.emptyMap());
    }

    private NodeMaintenanceRunner(NodeConnector connector, NodeMaintenanceJournal journal, MaintenanceNodeScope scope,
                                  BooleanSupplier windowOpen, Map<String, JdbcRelationOverview> readers,
                                  Map<String, NodeBackupMailbox> backupMailboxes,
                                  Map<String, SystemdMiddlewareControl> middlewareControls, Duration deadline,
                                  Map<String, FrontendPackagePublication> frontendTargets, MaintenancePackageStore packages,
                                  Map<String, UpdTabNodeRuntime.Target> upgradeTargets, java.nio.file.Path upgradeJobs,
                                  Map<Operation, Map<String, BackendPackagePublication>> backendTargets) {
        this.connector = Objects.requireNonNull(connector, "connector");
        this.downloadSender = new NodeBackupStreamSender(connector);
        this.journal = Objects.requireNonNull(journal, "journal");
        this.scope = Objects.requireNonNull(scope, "scope");
        this.windowOpen = Objects.requireNonNull(windowOpen, "windowOpen");
        this.readers = new HashMap<>(readers);
        this.backupMailboxes = new HashMap<>(backupMailboxes);
        this.middlewareControls = new HashMap<>(middlewareControls);
        this.frontendTargets = new HashMap<>(frontendTargets);
        this.backendTargets = new EnumMap<>(Operation.class);
        backendTargets.forEach((operation, targets) -> this.backendTargets.put(operation, new HashMap<>(targets)));
        this.sourceReceiver = packages == null ? null : new NodeMaintenanceSourceReceiver(connector, packages);
        this.upgradeTargets = new HashMap<>(upgradeTargets);
        this.upgradeJobs = upgradeTargets.isEmpty() ? null : Objects.requireNonNull(upgradeJobs);
        if (!connector.nodeId().equals(scope.getNodeId()) || !connector.nodeId().equals(journal.getNodeId())) {
            throw new IllegalArgumentException("Maintenance execution requires a matching local identity");
        }
        Objects.requireNonNull(deadline, "deadline");
        if (deadline.isNegative() || deadline.isZero() || deadline.compareTo(DEFAULT_READ_DEADLINE) > 0) {
            throw new IllegalArgumentException("Invalid maintenance read deadline");
        }
        deadlineNanos = deadline.toNanos();
        worker = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new SynchronousQueue<>(), work -> {
            Thread thread = new Thread(work, "maintenance-operation");
            thread.setDaemon(true);
            return thread;
        });
        worker.allowCoreThreadTimeOut(true);
    }

    /** A detached driver must finish before the runtime claims more work. */
    public boolean isAvailable() {
        return !closed.get() && !running.get() && worker.getActiveCount() == 0;
    }

    /** Only locally provisioned executors with a startup probe may be offered backend publication. */
    public Map<Operation, Set<String>> readyBackendTargets() {
        Map<Operation, Set<String>> ready = new EnumMap<>(Operation.class);
        backendTargets.forEach((operation, targets) -> {
            Set<String> resources = new HashSet<>();
            targets.forEach((id, target) -> {
                if (target.hasStartupProbe()) resources.add(id);
            });
            if (!resources.isEmpty()) ready.put(operation, resources);
        });
        return ready;
    }

    public Optional<MaintenanceResult> execute(MaintenanceDispatch dispatch) throws SQLException {
        return execute(dispatch, () -> Long.MAX_VALUE);
    }

    public Optional<MaintenanceResult> execute(MaintenanceDispatch dispatch, LongSupplier remainingNanos)
            throws SQLException {
        return execute(dispatch, remainingNanos, null);
    }

    @FunctionalInterface
    public interface PreviousPackageMutation {
        MaintenanceResult run(MaintenanceDispatch dispatch, BooleanSupplier eligible) throws SQLException;
    }

    @FunctionalInterface
    public interface PublicationRetention {
        void apply(MaintenanceDispatch dispatch, MaintenanceResult result, BooleanSupplier eligible);
    }

    public Optional<MaintenanceResult> execute(MaintenanceDispatch dispatch, LongSupplier remainingNanos,
                                               PreviousPackageMutation historyOperation) throws SQLException {
        return execute(dispatch, remainingNanos, historyOperation, null);
    }

    public Optional<MaintenanceResult> execute(MaintenanceDispatch dispatch, LongSupplier remainingNanos,
                                               PreviousPackageMutation historyOperation, PublicationRetention retention)
            throws SQLException {
        if ((dispatch.getOperation() == Operation.BACKUP_ARTIFACT_DOWNLOAD || dispatch.getOperation().isMiddleware()
                || dispatch.getOperation().usesSourcePackage() || dispatch.getOperation().isPreviousPackageMutation())
                && dispatch.getLeaseGeneration() == 0) {
            return failBeforeStart(dispatch);
        }
        return execute(dispatch, remainingNanos, null, historyOperation, retention);
    }

    /** The transport owns the destination and must bound writes and abort it on unsuccessful completion. */
    Optional<MaintenanceResult> executeDownload(MaintenanceDispatch dispatch, LongSupplier remainingNanos,
                                                OutputStream destination) throws SQLException {
        if (dispatch.getOperation() != Operation.BACKUP_ARTIFACT_DOWNLOAD || dispatch.getLeaseGeneration() == 0) {
            return failBeforeStart(dispatch);
        }
        return execute(dispatch, remainingNanos, Objects.requireNonNull(destination), null, null);
    }

    private Optional<MaintenanceResult> execute(MaintenanceDispatch dispatch, LongSupplier remainingNanos,
                                                 OutputStream destination, PreviousPackageMutation historyOperation,
                                                 PublicationRetention retention)
            throws SQLException {
        Operation operation = dispatch.getOperation();
        JdbcRelationOverview reader = operation == Operation.RELATIONS_OVERVIEW || operation.isRelationDetail()
                ? readers.get(dispatch.getResourceId()) : null;
        NodeBackupMailbox mailbox = operation.isBackup() ? backupMailboxes.get(dispatch.getResourceId()) : null;
        SystemdMiddlewareControl middleware = operation.isMiddleware() ? middlewareControls.get(dispatch.getResourceId()) : null;
        FrontendPackagePublication frontend = operation == Operation.FRONTEND_PUBLISH
                ? frontendTargets.get(dispatch.getResourceId()) : null;
        BackendPackagePublication backend = operation.isBackendPublication()
                ? backendTargets.getOrDefault(operation, Collections.emptyMap()).get(dispatch.getResourceId()) : null;
        UpdTabNodeRuntime.Target upgrade = operation == Operation.DATABASE_UPGRADE
                ? upgradeTargets.get(dispatch.getResourceId()) : null;
        boolean mutatingHistory = operation.isPreviousPackageMutation() && historyOperation != null;
        if (closed.get() || remainingNanos.getAsLong() <= 0 || !windowOpen.getAsBoolean() || !scope.allows(dispatch)
                || (backend != null && !backend.hasStartupProbe())
                || (!mutatingHistory && reader == null && mailbox == null && middleware == null
                    && frontend == null && upgrade == null && backend == null)) {
            return failBeforeStart(dispatch);
        }
        if (!running.compareAndSet(false, true)) return Optional.empty();
        boolean interrupted = false;
        try {
            Optional<NodeConnector.LeaseReceipt> current = connector.currentLeaseReceipt();
            if (!current.isPresent()) return failBeforeStart(dispatch);
            NodeConnector.LeaseReceipt receipt = current.get();
            boolean offered = dispatch.getLeaseGeneration() != 0;
            BooleanSupplier eligible = () -> !closed.get() && remainingNanos.getAsLong() > 0
                    && windowOpen.getAsBoolean()
                    && (offered ? connector.isContinuous(receipt) : connector.isCurrent(receipt));
            boolean matchingLease = offered ? dispatch.getLeaseGeneration() == receipt.lease.getGeneration()
                    : dispatch.getLeaseSequence() == receipt.sequence;
            if (!dispatch.getCenterEpoch().equals(receipt.centerEpoch) || !matchingLease
                    || !journal.begin(dispatch, eligible)) return failBeforeStart(dispatch);
            BackupAttempt backup = mailbox == null ? null : new BackupAttempt(dispatch, mailbox, receipt, remainingNanos, destination);
            MaintenanceResult result;
            try {
                if (mutatingHistory) result = historyOperation.run(dispatch, eligible);
                else if (frontend != null) result = runFrontend(dispatch, frontend, eligible, remainingNanos);
                else if (backend != null) result = runBackend(dispatch, backend, eligible, remainingNanos);
                else if (upgrade != null) result = runUpgrade(dispatch, upgrade, eligible, remainingNanos);
                else if (middleware != null) result = runMiddleware(dispatch, middleware, eligible);
                else result = backup == null ? run(dispatch, reader, receipt, remainingNanos) : backup.run();
            } catch (InterruptedException stop) {
                interrupted = true;
                result = backup == null ? result(dispatch, Outcome.UNKNOWN, null) : backup.unavailable();
            }
            if (!journal.finish(dispatch, result)) throw new SQLException("Maintenance result could not be recorded");
            if (retention != null && result.getOutcome() == Outcome.SUCCEEDED
                    && (operation.isPackagePublication() || operation.isPreviousPackageRollback())) {
                // The center still holds the publication resource until it receives this terminal result.
                retention.apply(dispatch, result, eligible);
            }
            return Optional.of(result);
        } finally {
            running.set(false);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private MaintenanceResult runBackend(MaintenanceDispatch dispatch, BackendPackagePublication backend,
                                          BooleanSupplier eligible, LongSupplier remainingNanos) {
        java.nio.file.Path source;
        try {
            source = sourceReceiver.receive(dispatch, eligible, remainingNanos);
        } catch (IOException | RuntimeException unavailable) {
            return MaintenanceResult.backendPublication(dispatch.getTaskId(), dispatch.getDispatchId(),
                    dispatch.getOperation(), Outcome.FAILED_SAFE, null);
        }
        return backend.execute(dispatch, source, journal, eligible);
    }

    private MaintenanceResult runUpgrade(MaintenanceDispatch dispatch, UpdTabNodeRuntime.Target upgrade,
                                         BooleanSupplier eligible, LongSupplier remainingNanos) {
        java.nio.file.Path source;
        try {
            source = sourceReceiver.receive(dispatch, eligible, remainingNanos);
        } catch (IOException | RuntimeException unavailable) {
            return MaintenanceResult.databaseUpgrade(dispatch.getTaskId(), dispatch.getDispatchId(), Outcome.FAILED_SAFE, null);
        }
        return upgrade.execute(dispatch, source, upgradeJobs, eligible);
    }

    private MaintenanceResult runFrontend(MaintenanceDispatch dispatch, FrontendPackagePublication publication,
                                          BooleanSupplier eligible, LongSupplier remainingNanos) {
        boolean[] atExchange = {false};
        Outcome outcome;
        ObjectNode previous = null;
        try {
            java.nio.file.Path archive = sourceReceiver.receive(dispatch, eligible, remainingNanos);
            publication.publish(archive, java.util.UUID.fromString(dispatch.getTaskId()), eligible, () -> atExchange[0] = true);
            outcome = Outcome.SUCCEEDED;
            // The successful exchange fsynced the retained directory before it returned.
            previous = JsonNodeFactory.instance.objectNode().put("retained", true);
        } catch (IOException | RuntimeException failed) {
            outcome = atExchange[0] ? Outcome.UNKNOWN : Outcome.FAILED_SAFE;
        }
        return MaintenanceResult.publication(dispatch.getTaskId(), dispatch.getDispatchId(),
                dispatch.getOperation(), outcome, previous, null);
    }

    private static MaintenanceResult runMiddleware(MaintenanceDispatch dispatch, SystemdMiddlewareControl middleware,
                                                   BooleanSupplier eligible) {
        SystemdMiddlewareControl.Action action;
        switch (dispatch.getOperation()) {
            case MIDDLEWARE_START: action = SystemdMiddlewareControl.Action.START; break;
            case MIDDLEWARE_STOP: action = SystemdMiddlewareControl.Action.STOP; break;
            case MIDDLEWARE_RESTART: action = SystemdMiddlewareControl.Action.RESTART; break;
            default: throw new IllegalArgumentException("Expected a middleware action");
        }
        // After handoff systemd owns the action. Let its client finish within the configured timeout.
        SystemdMiddlewareControl.Outcome observed = middleware.execute(action, eligible);
        Outcome outcome = observed == SystemdMiddlewareControl.Outcome.COMPLETED ? Outcome.SUCCEEDED
                : observed == SystemdMiddlewareControl.Outcome.NOT_STARTED ? Outcome.FAILED_SAFE : Outcome.UNKNOWN;
        return MaintenanceResult.middleware(dispatch.getTaskId(), dispatch.getDispatchId(), dispatch.getOperation(),
                outcome, null);
    }

    private Optional<MaintenanceResult> failBeforeStart(MaintenanceDispatch dispatch) throws SQLException {
        if (!journal.getNodeId().equals(dispatch.getExecutorNodeId())) {
            return Optional.empty();
        }
        if (dispatch.getLeaseGeneration() != 0) return journal.failUnstartedOffer(dispatch);
        return dispatch.getOperation().isBackup() ? journal.failUnstartedBackup(dispatch) : Optional.empty();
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
                gate.register(receipt.lease, id, attempt);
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

    private final class ReadAttempt implements Attempt {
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
                boolean leaseValid = dispatch.getLeaseGeneration() != 0
                        ? connector.isContinuous(receipt) : connector.isCurrent(receipt);
                if (stopped.get() || closed.get() || !windowOpen.getAsBoolean() || !leaseValid) {
                    return result(dispatch, Outcome.FAILED_SAFE, null);
                }
                Operation operation = dispatch.getOperation();
                if (operation.isRelationDetail()) {
                    ObjectNode request = dispatch.getUpdate();
                    Map<String, Object> data = operation == Operation.RELATIONS_SOURCE
                            ? reader.objectSource(request.path("name").textValue(), request.path("type").textValue(),
                                    request.path("line").intValue(), request.path("offset").intValue(),
                                    request.path("sourceVersion").textValue(), this::eligibleDuringRead)
                            : reader.analyze(request.path("query").textValue(),
                            request.path("direction").textValue(), request.path("depth").intValue(),
                            request.path("candidates").booleanValue(), request.path("analysis").textValue(),
                            this::eligibleDuringRead);
                    if (!eligibleDuringRead()) return result(dispatch, Outcome.UNKNOWN, null);
                    try {
                        ObjectNode payload = JSON.valueToTree(data);
                        if (operation == Operation.RELATIONS_ANALYSIS) {
                            return MaintenanceResult.relationAnalysisForTransfer(dispatch.getTaskId(), dispatch.getDispatchId(), payload);
                        }
                        return MaintenanceResult.relationDetail(dispatch.getTaskId(), dispatch.getDispatchId(), operation,
                                Outcome.SUCCEEDED, payload, null);
                    } catch (IllegalArgumentException invalidResult) {
                        // The read and connection cleanup already completed. No result was sent.
                        return result(dispatch, Outcome.FAILED_SAFE, null);
                    }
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

        @Override public boolean cancel() {
            stopped.set(true);
            state.compareAndSet(ReadState.WAITING, ReadState.PREVENTED);
            future.cancel(true);
            return noReadInProgress();
        }

        private boolean noReadInProgress() {
            return state.get() != ReadState.READING;
        }
    }

    private final class BackupAttempt implements Attempt {
        private final MaintenanceDispatch dispatch;
        private final NodeBackupMailbox mailbox;
        private final NodeLeaseCoordinator.Lease lease;
        private final LongSupplier remainingNanos;
        private final OutputStream destination;
        private final NodeLeaseCoordinator gate = connector.gate();
        private final FutureTask<MaintenanceResult> future = new FutureTask<>(this::exchange);
        private volatile boolean stopped;
        private boolean mayHaveWritten;

        private BackupAttempt(MaintenanceDispatch dispatch, NodeBackupMailbox mailbox,
                              NodeConnector.LeaseReceipt receipt, LongSupplier hardRemaining, OutputStream destination) {
            this.dispatch = dispatch;
            this.mailbox = mailbox;
            this.destination = destination;
            lease = receipt.lease;
            long start = System.nanoTime();
            remainingNanos = () -> Math.min(NodeBackupMailbox.MAX_REQUEST_NANOS - (System.nanoTime() - start),
                    hardRemaining.getAsLong());
        }

        private MaintenanceResult run() throws InterruptedException {
            String id = dispatch.getDispatchId();
            active.set(this);
            boolean registered = false;
            boolean completed = false;
            try {
                gate.register(lease, id, this);
                registered = true;
                worker.execute(future);
                MaintenanceResult result = future.get(Math.max(0, remainingNanos.getAsLong()), TimeUnit.NANOSECONDS);
                if (result.getOutcome() == Outcome.SUCCEEDED) {
                    boolean eligible = dispatch.getOperation() == Operation.BACKUP_ARTIFACT_DOWNLOAD
                            ? downloadActive() : leaseActive();
                    completed = eligible && remainingNanos.getAsLong() > 0 && gate.complete(lease, id);
                    return completed ? result : unavailable();
                }
                if (result.getReason() != null && (!leaseActive() || remainingNanos.getAsLong() <= 0)) {
                    return unavailable();
                }
                return result;
            } catch (InterruptedException stop) {
                cancel();
                throw stop;
            } catch (IllegalStateException | IllegalArgumentException | RejectedExecutionException
                     | ExecutionException | TimeoutException failure) {
                cancel();
                return unavailable();
            } finally {
                if (registered && !completed) gate.fail(lease, id);
                active.compareAndSet(this, null);
            }
        }

        private MaintenanceResult exchange() throws SQLException {
            if (dispatch.getOperation() != Operation.BACKUP_ARTIFACT_DOWNLOAD) {
                return mailbox.exchange(dispatch, this::authorizeHandoff, this::leaseActive, remainingNanos);
            }
            ObjectNode artifact = dispatch.getUpdate();
            long size = artifact.remove("sizeBytes").longValue();
            try {
                NodeBackupStreamSender.BackupProducer producer = output -> {
                    mailbox.download(dispatch.getTaskId(), artifact, size, output,
                            this::authorizeHandoff, this::downloadActive, remainingNanos);
                    return downloadActive();
                };
                boolean transferred = destination == null
                        ? downloadSender.send(dispatch, () -> downloadActive() ? remainingNanos.getAsLong() : 0, producer)
                        : producer.writeTo(destination);
                if (!transferred) return unavailable();
                artifact.remove("artifactToken");
                return MaintenanceResult.backup(dispatch.getTaskId(), dispatch.getDispatchId(), dispatch.getOperation(),
                        Outcome.SUCCEEDED, artifact.put("sizeBytes", size), null);
            } catch (IOException unavailable) {
                return unavailable();
            }
        }

        private synchronized boolean authorizeHandoff() {
            if (!windowOpen.getAsBoolean() || remainingNanos.getAsLong() <= 0 || !leaseActive()) return false;
            mayHaveWritten = true;
            return true;
        }

        private boolean leaseActive() {
            return !stopped && !closed.get() && gate.isActive(lease);
        }

        private boolean downloadActive() {
            return windowOpen.getAsBoolean() && leaseActive();
        }

        private synchronized MaintenanceResult unavailable() {
            return NodeBackupMailbox.unavailable(dispatch, mayHaveWritten);
        }

        @Override public synchronized boolean cancel() {
            stopped = true;
            future.cancel(true);
            return !mayHaveWritten || !dispatch.getOperation().isMutation();
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Attempt attempt = active.get();
        if (attempt != null) attempt.cancel();
        downloadSender.close();
        worker.shutdownNow();
    }

    private static MaintenanceResult result(MaintenanceDispatch dispatch, Outcome outcome, Integer count) {
        if (dispatch.getOperation().isRelationDetail()) {
            return MaintenanceResult.relationDetail(dispatch.getTaskId(), dispatch.getDispatchId(), dispatch.getOperation(),
                    outcome, null, null);
        }
        return new MaintenanceResult(dispatch.getTaskId(), dispatch.getDispatchId(), outcome, count);
    }
}
