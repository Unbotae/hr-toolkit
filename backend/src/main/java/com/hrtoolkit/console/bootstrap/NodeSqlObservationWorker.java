package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore;
import com.hrtoolkit.console.platform.maintenance.PreviousPackageSnapshot;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.SqlObservationAction;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import com.hrtoolkit.console.platform.transport.NodeConnector;
import com.hrtoolkit.console.platform.transport.NodeObservationExchange;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

/** Owns node-local observers for one continuous maintenance lease. */
final class NodeSqlObservationWorker implements AutoCloseable {
    private static final long PREPARE_NANOS = TimeUnit.SECONDS.toNanos(50);
    private static final long PREPARED_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final int MAX_SESSIONS = 8;
    private final Map<String, Session> sessions = new HashMap<>();
    private static final long SESSION_NANOS = TimeUnit.MINUTES.toNanos(6);
    private final NodeConnector connector;
    private final NodeObservationExchange exchange;
    private final MaintenanceNodeConfig config;
    private final MaintenanceWindow window;
    private final NodeMaintenanceJournal journal;
    private final MaintenanceNodeConfig.PackageHistoryScopes history;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "hr-node-sql-observation");
        thread.setDaemon(true);
        return thread;
    });
    private final Path staging;
    private final ExecutorService upload = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "hr-node-previous-package");
        thread.setDaemon(true);
        return thread;
    });
    private PreparedPackage prepared;
    private volatile boolean sending;
    private volatile boolean closed;
    private NodeLeaseCoordinator.Lease current;

    NodeSqlObservationWorker(NodeConnector connector, MaintenanceNodeConfig config, MaintenanceWindow window,
                             NodeMaintenanceJournal journal, MaintenanceNodeConfig.PackageHistoryScopes history, Path staging) {
        this.connector = connector;
        this.exchange = new NodeObservationExchange(connector);
        this.config = config;
        this.window = window;
        this.journal = journal;
        this.history = history;
        this.staging = staging;
    }

    void start() {
        if (!config.getSqlObservationTargets().isEmpty()
                || config.getScope().getTargets().stream().anyMatch(target -> target.getOperation().isPackagePublication())) {
            worker.scheduleWithFixedDelay(this::poll, 0, 500, TimeUnit.MILLISECONDS);
        }
    }

    private void poll() {
        NodeLeaseCoordinator.Lease lease = connector.currentLease().orElse(null);
        if (lease != current || !window.isOpen()) clear();
        current = lease;
        if (closed || lease == null || !window.isOpen()) return;
        try {
            expire();
            exchange.poll(this::execute, window::remainingNanos);
        } catch (IOException | RuntimeException unavailable) {
            // A later poll can recover the channel. Do not log captured SQL or driver errors.
        }
    }

    private synchronized JsonNode execute(JsonNode action, NodeLeaseCoordinator.Lease lease, long sequence) {
        try {
            if (closed || !window.isOpen() || !connector.gate().isActive(lease)
                    || action.size() != 8 || !action.path("revision").isIntegralNumber()
                    || !action.path("revision").canConvertToLong()) throw new IllegalArgumentException();
            if (lease != current) {
                clear();
                current = lease;
            }
            String name = action.path("action").textValue();
            if ("PACKAGE_PREVIOUS".equals(name) || "PACKAGE_PREPARE".equals(name) || "PACKAGE_SEND".equals(name)) {
                return previousPackage(action, name, lease);
            }
            MaintenanceDispatch dispatch = new MaintenanceDispatch(action.path("sessionId").textValue(),
                    action.path("requestId").textValue(), config.getScope().getNodeId(),
                    action.path("revision").longValue(), action.path("targetId").textValue(),
                    action.path("resourceId").textValue(), Operation.SQL_OBSERVATION, lease.getCenterSessionId(),
                    sequence, action.path("scopeFingerprint").textValue()).withContinuousLease(lease.getGeneration());
            if (!config.getScope().allows(dispatch)) throw new IllegalArgumentException();
            String id = dispatch.getTaskId();
            Session existing = sessions.get(id);
            SqlObservationAction operation = SqlObservationAction.valueOf(action.path("action").asText());
            JsonNode arguments = operation.arguments(action.get("arguments"));
            switch (operation) {
                case START:
                    if (existing != null || sessions.size() >= MAX_SESSIONS) throw new IllegalArgumentException();
                    MaintenanceNodeConfig.SqlObservationSession observer =
                            config.openSqlObservation(dispatch, connector.gate(), lease, () -> !closed && window.isOpen());
                    boolean registered = false;
                    try {
                        observer.start();
                        JsonNode first = observer.snapshotPage(null);
                        sessions.put(id, new Session(dispatch.getExecutorTargetId(), observer));
                        registered = true;
                        return first;
                    } finally {
                        if (!registered) observer.close();
                    }
                case SNAPSHOT:
                    if (existing == null || !existing.target.equals(dispatch.getExecutorTargetId())) throw new IllegalArgumentException();
                    return existing.observer.snapshotPage(arguments.path("query").textValue());
                case CONTINUE:
                    if (existing == null || !existing.target.equals(dispatch.getExecutorTargetId())) throw new IllegalArgumentException();
                    return existing.observer.continueSnapshot(arguments.path("snapshotId").textValue(),
                            arguments.path("offset").intValue());
                case STOP:
                    if (existing != null) {
                        if (!existing.target.equals(dispatch.getExecutorTargetId())) throw new IllegalArgumentException();
                        sessions.remove(id);
                        existing.observer.close();
                    }
                    return JsonNodeFactory.instance.objectNode().put("stopped", true);
                default:
                    throw new IllegalArgumentException();
            }
        } catch (IOException | SQLException | RuntimeException unavailable) {
            return JsonNodeFactory.instance.objectNode().put("error", "OBSERVATION_UNAVAILABLE");
        }
    }

    private JsonNode previousPackage(JsonNode action, String name, NodeLeaseCoordinator.Lease lease)
            throws IOException, SQLException {
        Operation operation = Operation.valueOf(action.path("operation").asText());
        String taskId = action.path("taskId").textValue();
        UUID task = UUID.fromString(taskId);
        if (!operation.isPackagePublication() || !task.toString().equals(taskId)
                || action.path("revision").longValue() != config.getScope().getRevision()) {
            throw new IllegalArgumentException("Invalid previous package request");
        }
        for (ExecutionTarget target : config.getScope().getTargets()) {
            if (operation == target.getOperation() && target.getTargetId().equals(action.path("targetId").textValue())
                    && target.getResourceId().equals(action.path("resourceId").textValue())
                    && target.getScopeFingerprint().equals(action.path("scopeFingerprint").textValue())) {
                if ("PACKAGE_PREVIOUS".equals(name)) {
                    return config.previousPackageEvidence(journal, history, target, task)
                            .orElseGet(() -> JsonNodeFactory.instance.objectNode().put("taskId", taskId).put("available", false));
                }
                String ticket = action.path("requestId").textValue();
                if (!UUID.fromString(ticket).toString().equals(ticket)) throw new IllegalArgumentException();
                if ("PACKAGE_PREPARE".equals(name)) return preparePackage(target, task, ticket, lease);
                return sendPackage(target, task, ticket, lease);
            }
        }
        throw new IllegalArgumentException("Invalid previous package target");
    }

    private JsonNode preparePackage(ExecutionTarget target, UUID task, String ticket, NodeLeaseCoordinator.Lease lease)
            throws IOException, SQLException {
        if (prepared != null || sending) throw new IllegalStateException("Retained package channel busy");
        long deadline = System.nanoTime() + PREPARE_NANOS;
        BooleanSupplier eligible = () -> packageLeaseActive(lease) && deadline - System.nanoTime() > 0;
        Optional<PreviousPackageSnapshot> copy = config.preparePreviousPackage(journal, history, target, task,
                staging, eligible);
        if (!copy.isPresent()) return JsonNodeFactory.instance.objectNode().put("taskId", task.toString())
                .put("available", false);
        PreviousPackageSnapshot snapshot = copy.get();
        if (!eligible.getAsBoolean() || snapshot.sizeBytes() <= 0
                || snapshot.sizeBytes() > MaintenancePackageStore.MAX_SOURCE_PACKAGE_BYTES) {
            snapshot.close();
            throw new IOException("Retained package is unavailable");
        }
        prepared = new PreparedPackage(ticket, task, target, lease, snapshot);
        return JsonNodeFactory.instance.objectNode().put("taskId", task.toString()).put("available", true)
                .put("sizeBytes", snapshot.sizeBytes()).put("sha256", snapshot.sha256());
    }

    private JsonNode sendPackage(ExecutionTarget target, UUID task, String ticket, NodeLeaseCoordinator.Lease lease) {
        PreparedPackage selected = prepared;
        if (selected == null || selected.lease != lease || !selected.ticket.equals(ticket) || !selected.task.equals(task)
                || !selected.target.equals(target) || System.nanoTime() - selected.created >= PREPARED_NANOS) {
            throw new IllegalStateException("Retained package is not prepared");
        }
        sending = true;
        try {
            upload.execute(() -> {
                try (PreviousPackageSnapshot snapshot = selected.snapshot) {
                    exchange.sendPreviousPackage(ticket, lease, snapshot,
                            () -> packageLeaseActive(lease) ? window.remainingNanos() : 0L);
                } catch (IOException | SQLException | RuntimeException failed) {
                    // The receiver closes the unfinished stream. Paths and file content stay local.
                } finally {
                    sending = false;
                }
            });
            prepared = null;
            return JsonNodeFactory.instance.objectNode().put("sending", true);
        } catch (java.util.concurrent.RejectedExecutionException closed) {
            sending = false;
            discardPrepared();
            throw closed;
        }
    }

    private boolean packageLeaseActive(NodeLeaseCoordinator.Lease lease) {
        return !closed && window.isOpen() && connector.gate().isActive(lease);
    }

    private void discardPrepared() {
        PreparedPackage selected = prepared;
        prepared = null;
        if (selected != null) {
            try { selected.snapshot.close(); }
            catch (IOException failed) {
                LoggerFactory.getLogger(NodeSqlObservationWorker.class).warn("Unable to remove a retained package snapshot");
            }
        }
    }

    private synchronized void expire() {
        long now = System.nanoTime();
        if (prepared != null && now - prepared.created >= PREPARED_NANOS) discardPrepared();
        sessions.values().removeIf(session -> {
            if (now - session.created < SESSION_NANOS) return false;
            session.observer.close();
            return true;
        });
    }

    private synchronized void clear() {
        discardPrepared();
        sessions.values().forEach(session -> session.observer.close());
        sessions.clear();
    }

    @Override public void close() {
        closed = true;
        worker.shutdownNow();
        exchange.close();
        clear();
        upload.shutdown();
    }

    private static final class PreparedPackage {
        final String ticket;
        final UUID task;
        final ExecutionTarget target;
        final NodeLeaseCoordinator.Lease lease;
        final PreviousPackageSnapshot snapshot;
        final long created = System.nanoTime();

        PreparedPackage(String ticket, UUID task, ExecutionTarget target, NodeLeaseCoordinator.Lease lease,
                        PreviousPackageSnapshot snapshot) {
            this.ticket = ticket;
            this.task = task;
            this.target = target;
            this.lease = lease;
            this.snapshot = snapshot;
        }
    }

    private static final class Session {
        final long created = System.nanoTime();
        final String target;
        final MaintenanceNodeConfig.SqlObservationSession observer;

        Session(String target, MaintenanceNodeConfig.SqlObservationSession observer) {
            this.target = target;
            this.observer = observer;
        }
    }
}
