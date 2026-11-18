package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Owns node-local observers for one continuous maintenance lease. */
final class NodeSqlObservationWorker implements AutoCloseable {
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
    private volatile boolean closed;
    private NodeLeaseCoordinator.Lease current;

    NodeSqlObservationWorker(NodeConnector connector, MaintenanceNodeConfig config, MaintenanceWindow window,
                             NodeMaintenanceJournal journal, MaintenanceNodeConfig.PackageHistoryScopes history) {
        this.connector = connector;
        this.exchange = new NodeObservationExchange(connector);
        this.config = config;
        this.window = window;
        this.journal = journal;
        this.history = history;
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
            if ("PACKAGE_PREVIOUS".equals(action.path("action").textValue())) return previousPackage(action);
            if (lease != current) {
                clear();
                current = lease;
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

    private JsonNode previousPackage(JsonNode action) throws IOException, SQLException {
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
                return config.previousPackageEvidence(journal, history, target, task)
                        .orElseGet(() -> JsonNodeFactory.instance.objectNode().put("taskId", taskId).put("available", false));
            }
        }
        throw new IllegalArgumentException("Invalid previous package target");
    }

    private synchronized void expire() {
        long now = System.nanoTime();
        sessions.values().removeIf(session -> {
            if (now - session.created < SESSION_NANOS) return false;
            session.observer.close();
            return true;
        });
    }

    private synchronized void clear() {
        sessions.values().forEach(session -> session.observer.close());
        sessions.clear();
    }

    @Override public void close() {
        closed = true;
        worker.shutdownNow();
        clear();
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
