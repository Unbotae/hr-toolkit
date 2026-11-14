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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/** Short-lived center ownership and dispatch for read-only SQL observation. */
public final class CenterSqlObservations {
    private static final long LIFETIME = Duration.ofMinutes(6).toNanos();
    private final Map<String, Observation> active = new LinkedHashMap<>();
    private final ToolkitDatabase database;
    private final MachineControlServer machine;
    private final SqlObservationEndpoint endpoint;
    private final MaintenanceTaskViews views;

    CenterSqlObservations(ToolkitDatabase database, MachineControlServer machine, SqlObservationEndpoint endpoint) {
        this.database = database;
        this.machine = machine;
        this.endpoint = endpoint;
        this.views = new MaintenanceTaskViews(database);
    }

    public synchronized Pending request(String login, String account, String window, String entry, String target,
                                        long revision, String sessionId, SqlObservationAction action, JsonNode arguments,
                                        BooleanSupplier authorized) throws SQLException {
        active.values().removeIf(s -> System.nanoTime() - s.created >= LIFETIME || !s.lease.current.getAsBoolean());
        if (!authorized.getAsBoolean()) throw new SecurityException();
        boolean start = action == SqlObservationAction.START;
        if (start) {
            if (active.size() >= 64) throw new IllegalStateException();
            sessionId = UUID.randomUUID().toString();
        } else {
            Observation previous = active.get(sessionId);
            if (previous == null || previous.busy || !previous.login.equals(login) || !previous.window.equals(window)
                    || !previous.entry.equals(entry) || !previous.target.equals(target) || previous.revision != revision) {
                throw new SecurityException();
            }
        }
        ObservationTarget binding = views.currentObservationTarget(entry, target, revision)
                .orElseThrow(IllegalStateException::new);
        Observation observation;
        if (start) {
            ObservationLease lease = machine.observationLease(binding.getNodeId()).orElseThrow(IllegalStateException::new);
            observation = new Observation(login, window, entry, target, revision, lease);
        } else {
            observation = active.get(sessionId);
        }
        String id = sessionId;
        BooleanSupplier current = () -> authorized.getAsBoolean() && observation.lease.current.getAsBoolean();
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
                if (action == SqlObservationAction.STOP || error != null || value.has("error")) active.remove(id, observation);
            }
        });
        return new Pending(id, result, current);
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
        final long created = System.nanoTime();
        boolean busy;

        Observation(String login, String window, String entry, String target, long revision, ObservationLease lease) {
            this.login = login;
            this.window = window;
            this.entry = entry;
            this.target = target;
            this.revision = revision;
            this.lease = lease;
        }
    }
}
