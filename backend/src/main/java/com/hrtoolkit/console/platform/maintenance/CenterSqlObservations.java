package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskViews.ObservationTarget;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.MachineControlServer;
import com.hrtoolkit.console.platform.transport.MachineControlServer.ObservationLease;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Short-lived center ownership and dispatch for read-only SQL observation. */
public final class CenterSqlObservations {
    private static final long LIFETIME = Duration.ofMinutes(6).toNanos();
    private final Map<String, Observation> active = new LinkedHashMap<>();
    private final ToolkitDatabase database;
    private final MachineControlServer machine;
    private final SqlObservationEndpoint endpoint;
    private final MaintenanceTaskViews views;
    private final BooleanSupplier windowOpen;

    CenterSqlObservations(ToolkitDatabase database, MachineControlServer machine, SqlObservationEndpoint endpoint) {
        this.database = database;
        this.machine = machine;
        this.endpoint = endpoint;
        this.views = new MaintenanceTaskViews(database);
        this.windowOpen = endpoint::isOpen;
    }

    public boolean isReady(String entry, String target, long revision) throws SQLException {
        if (!windowOpen.getAsBoolean()) return false;
        return views.currentObservationTarget(entry, target, revision)
                .flatMap(binding -> machine.observationLease(binding.getNodeId())).isPresent();
    }

    public CompletableFuture<JsonNode> requestPreviousPackage(String account, String entry,
            MaintenanceTaskRequest.Operation operation, String taskId, BooleanSupplier authorized, Executor completion)
            throws SQLException {
        if (!authorized.getAsBoolean()) throw new SecurityException();
        ObservationTarget target = views.currentPreviousPackageTarget(entry, account, operation, taskId)
                .orElseThrow(IllegalStateException::new);
        ObservationLease lease = machine.observationLease(target.getNodeId()).orElseThrow(IllegalStateException::new);
        BooleanSupplier current = () -> authorized.getAsBoolean() && lease.current.getAsBoolean();
        return endpoint.requestPreviousPackage(target.getNodeId(), lease.epoch, lease.id, target.getTargetId(),
                        target.getRevision(), target.getResourceId(), target.getScopeFingerprint(), taskId, operation, current)
                .thenApplyAsync(reply -> {
                    if (!current.getAsBoolean()) throw new SecurityException();
                    try {
                        ObservationTarget now = views.currentPreviousPackageTarget(entry, account, operation, taskId)
                                .orElseThrow(IllegalStateException::new);
                        if (now.getRevision() != target.getRevision()
                                || !now.getScopeFingerprint().equals(target.getScopeFingerprint())) {
                            throw new IllegalStateException("Previous package target changed");
                        }
                        JsonNode size = reply.path("sizeBytes");
                        boolean expectedSize = operation.isBackendPublication() && reply.path("available").asBoolean();
                        if (reply.size() != (expectedSize ? 3 : 2) || !taskId.equals(reply.path("taskId").textValue())
                                || !reply.path("available").isBoolean() || (expectedSize && (!size.isIntegralNumber()
                                    || !size.canConvertToLong() || size.longValue() < 0 || size.longValue() > 9007199254740991L))) {
                            throw new IllegalArgumentException("Invalid previous package response");
                        }
                        return reply;
                    } catch (SQLException unavailable) {
                        throw new IllegalStateException("Previous package scope unavailable", unavailable);
                    }
                }, completion);
    }

    public synchronized Pending request(String login, String account, String window, String entry, String target,
                                        long revision, String sessionId, SqlObservationAction action, JsonNode arguments,
                                        BooleanSupplier authorized) throws SQLException {
        retireUnauthorized();
        if (!authorized.getAsBoolean()) throw new SecurityException();
        boolean start = action == SqlObservationAction.START;
        if (start) {
            if (active.size() >= 64) throw new IllegalStateException();
            sessionId = UUID.randomUUID().toString();
        } else {
            Observation previous = active.get(sessionId);
            if (previous == null || previous.retiring || previous.busy || !previous.login.equals(login) || !previous.window.equals(window)
                    || !previous.entry.equals(entry) || !previous.target.equals(target) || previous.revision != revision) {
                throw new SecurityException();
            }
        }
        ObservationTarget binding = views.currentObservationTarget(entry, target, revision)
                .orElseThrow(IllegalStateException::new);
        Observation observation;
        if (start) {
            ObservationLease lease = machine.observationLease(binding.getNodeId()).orElseThrow(IllegalStateException::new);
            observation = new Observation(login, window, entry, target, revision, lease, binding, authorized);
        } else {
            observation = active.get(sessionId);
        }
        String id = sessionId;
        BooleanSupplier current = () -> authorized.getAsBoolean() && observation.authorized.getAsBoolean() && observation.lease.current.getAsBoolean();
        if (!current.getAsBoolean()) throw new SecurityException();
        MaintenanceDispatch dispatch = new MaintenanceDispatch(id, UUID.randomUUID().toString(),
                binding.getNodeId(), binding.getRevision(), binding.getTargetId(), binding.getResourceId(),
                MaintenanceTaskRequest.Operation.SQL_OBSERVATION, observation.lease.epoch,
                observation.lease.sequence, binding.getScopeFingerprint());
        if (action == SqlObservationAction.START || action == SqlObservationAction.STOP) {
            audit(account, entry, target, id, action);
        }
        CompletableFuture<JsonNode> result = endpoint.request(dispatch, observation.lease.id, action, arguments, current);
        observation.busy = true;
        if (start) active.put(id, observation);
        result.whenComplete((value, error) -> {
            synchronized (CenterSqlObservations.this) {
                observation.busy = false;
                if (action == SqlObservationAction.STOP && error == null && !value.has("error")) {
                    active.remove(id, observation);
                } else if (error != null || value.has("error")) {
                    observation.retiring = true;
                }
            }
        });
        return new Pending(id, result, current);
    }

    synchronized void retireUnauthorized() {
        for (Map.Entry<String, Observation> entry : new ArrayList<>(active.entrySet())) {
            Observation observation = entry.getValue();
            if (!observation.lease.current.getAsBoolean() || System.nanoTime() - observation.created >= LIFETIME) {
                active.remove(entry.getKey(), observation);
                continue;
            }
            if (!observation.retiring && observation.authorized.getAsBoolean() && targetStillCurrent(observation)) continue;
            observation.retiring = true;
            if (observation.busy) continue;
            ObservationTarget binding = observation.binding;
            MaintenanceDispatch stop = new MaintenanceDispatch(entry.getKey(), UUID.randomUUID().toString(),
                    binding.getNodeId(), binding.getRevision(), binding.getTargetId(), binding.getResourceId(),
                    MaintenanceTaskRequest.Operation.SQL_OBSERVATION, observation.lease.epoch,
                    observation.lease.sequence, binding.getScopeFingerprint());
            try {
                String id = entry.getKey();
                CompletableFuture<JsonNode> result = endpoint.request(stop, observation.lease.id,
                        SqlObservationAction.STOP);
                observation.busy = true;
                result.whenComplete((reply, failure) -> {
                    synchronized (CenterSqlObservations.this) {
                        observation.busy = false;
                        if (failure == null && reply.path("stopped").asBoolean()) active.remove(id, observation);
                    }
                });
            } catch (IllegalStateException unavailable) {
                // A full exchange can retry at the next maintenance tick.
            }
        }
    }

    private boolean targetStillCurrent(Observation observation) {
        try {
            return views.isCurrentTarget(observation.entry, MaintenanceTaskRequest.Operation.SQL_OBSERVATION,
                    observation.target, observation.revision);
        } catch (SQLException unavailable) {
            return false;
        }
    }

    private void audit(String account, String node, String target, String id, SqlObservationAction action) throws SQLException {
        try (Connection c = database.openConnection(); PreparedStatement statement = c.prepareStatement(
                "INSERT INTO audit_events (node_id,event_type,details_json) VALUES (?,?,?)")) {
            statement.setString(1, node);
            statement.setString(2, "SQL_OBSERVATION_" + action.name() + "_REQUESTED");
            statement.setString(3, JsonNodeFactory.instance.objectNode().put("accountId", account)
                    .put("targetId", target).put("sessionId", id).toString());
            statement.executeUpdate();
        }
    }

    public static final class Pending {
        public final String sessionId;
        public final CompletableFuture<JsonNode> result;
        public final BooleanSupplier current;

        private Pending(String sessionId, CompletableFuture<JsonNode> result, BooleanSupplier current) {
            this.sessionId = sessionId;
            this.result = result;
            this.current = current;
        }
    }

    private static final class Observation {
        final String login;
        final String window;
        final String entry;
        final String target;
        final long revision;
        final ObservationLease lease;
        final ObservationTarget binding;
        final BooleanSupplier authorized;
        final long created = System.nanoTime();
        boolean busy;
        boolean retiring;

        Observation(String login, String window, String entry, String target, long revision, ObservationLease lease,
                    ObservationTarget binding, BooleanSupplier authorized) {
            this.login = login;
            this.window = window;
            this.entry = entry;
            this.target = target;
            this.revision = revision;
            this.lease = lease;
            this.binding = binding;
            this.authorized = authorized;
        }
    }
}
