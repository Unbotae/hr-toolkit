package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.transport.MachineControlServer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** In-memory request exchange for the authenticated maintenance node channel. */
final class SqlObservationEndpoint implements MachineControlServer.LeasedEndpoint, AutoCloseable {

    private static final long TIMEOUT_NANOS = Duration.ofSeconds(10).toNanos();
    static final long PACKAGE_PREPARE_NANOS = Duration.ofSeconds(60).toNanos();
    private static final int MAX_PENDING = 64;
    private final Map<String, Request> pending = new LinkedHashMap<>();
    private final BooleanSupplier windowOpen;
    private final LongSupplier clock;
    private volatile boolean closed;

    SqlObservationEndpoint(BooleanSupplier windowOpen, LongSupplier clock) {
        this.windowOpen = Objects.requireNonNull(windowOpen);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override public String path() { return MachineControlServer.OBSERVATION_PATH; }
    @Override public boolean requiresPayload() { return true; }
    @Override public boolean permitsRenewal() { return true; }

    CompletableFuture<JsonNode> request(MaintenanceDispatch dispatch, String lease, SqlObservationAction action) {
        return request(dispatch, lease, action, JsonNodeFactory.instance.objectNode());
    }

    CompletableFuture<JsonNode> request(MaintenanceDispatch dispatch, String lease, SqlObservationAction action,
                                         JsonNode arguments) {
        return request(dispatch, lease, action, arguments, () -> true);
    }

    CompletableFuture<JsonNode> request(MaintenanceDispatch dispatch, String lease, SqlObservationAction action,
                                         JsonNode arguments, BooleanSupplier authorized) {
        ObjectNode validated = action.arguments(arguments);
        if (dispatch.getOperation() != MaintenanceTaskRequest.Operation.SQL_OBSERVATION) {
            throw new IllegalArgumentException("Invalid observation operation");
        }
        ObjectNode envelope = JsonNodeFactory.instance.objectNode()
                .put("requestId", dispatch.getDispatchId()).put("sessionId", dispatch.getTaskId())
                .put("targetId", dispatch.getExecutorTargetId()).put("revision", dispatch.getExecutorRevision())
                .put("resourceId", dispatch.getResourceId()).put("scopeFingerprint", dispatch.getScopeFingerprint())
                .put("action", action.name()).set("arguments", validated);
        return request(dispatch.getExecutorNodeId(), dispatch.getCenterEpoch(), lease, envelope, TIMEOUT_NANOS, authorized);
    }

    CompletableFuture<JsonNode> requestPreviousPackage(String node, String epoch, String lease,
            String target, long revision, String resource, String scope, String task,
            MaintenanceTaskRequest.Operation operation, BooleanSupplier authorized) {
        return previousPackage(node, epoch, lease, target, revision, resource, scope, task, operation,
                UUID.randomUUID().toString(), "PACKAGE_PREVIOUS", TIMEOUT_NANOS, authorized);
    }

    CompletableFuture<JsonNode> requestPackageDownload(String node, String epoch, String lease,
            String target, long revision, String resource, String scope, String task,
            MaintenanceTaskRequest.Operation operation, String ticket, boolean send, BooleanSupplier authorized) {
        return previousPackage(node, epoch, lease, target, revision, resource, scope, task, operation,
                ticket, send ? "PACKAGE_SEND" : "PACKAGE_PREPARE", send ? TIMEOUT_NANOS : PACKAGE_PREPARE_NANOS,
                authorized);
    }

    private CompletableFuture<JsonNode> previousPackage(String node, String epoch, String lease,
            String target, long revision, String resource, String scope, String task,
            MaintenanceTaskRequest.Operation operation, String ticket, String action, long timeout,
            BooleanSupplier authorized) {
        MaintenanceDispatch.canonicalUuid(task, "publication task");
        MaintenanceDispatch.canonicalUuid(ticket, "package request");
        if (!operation.isPackagePublication() || revision < 1 || !MaintenanceTargets.isScopeFingerprint(scope)) {
            throw new IllegalArgumentException("Invalid previous package scope");
        }
        ObjectNode envelope = JsonNodeFactory.instance.objectNode().put("requestId", ticket)
                .put("action", action).put("operation", operation.name()).put("taskId", task)
                .put("targetId", MaintenanceTaskRequest.identifier(target)).put("revision", revision)
                .put("resourceId", MaintenanceTaskRequest.identifier(resource)).put("scopeFingerprint", scope);
        return request(node, epoch, lease, envelope, timeout, authorized);
    }

    private CompletableFuture<JsonNode> request(String node, String epoch, String lease, ObjectNode envelope,
                                                 long timeout, BooleanSupplier authorized) {
        MaintenanceDispatch.canonicalUuid(lease, "node lease");
        expire();
        synchronized (this) {
            if (closed || !windowOpen.getAsBoolean() || pending.size() >= MAX_PENDING) {
                throw new IllegalStateException("Observation exchange is unavailable");
            }
            Request request = new Request(node, epoch, lease, envelope, clock.getAsLong(), timeout, authorized);
            if (pending.putIfAbsent(envelope.path("requestId").textValue(), request) != null) {
                throw new IllegalArgumentException("Duplicate observation request");
            }
            return request.result;
        }
    }

    @Override public JsonNode poll(String node, String epoch, BooleanSupplier eligible) {
        throw new IllegalArgumentException("Observation exchange requires a payload");
    }

    @Override public JsonNode poll(String node, String epoch, String lease, JsonNode payload,
                                  BooleanSupplier eligible) {
        if (payload == null || !payload.isObject()) throw new IllegalArgumentException("Invalid observation payload");
        expire();
        if (payload.isEmpty()) return take(node, epoch, lease, eligible);

        JsonNode result = payload.path("result");
        String id = payload.path("requestId").textValue();
        if (payload.size() != 2 || id == null || !result.isObject()) {
            throw new IllegalArgumentException("Invalid observation result");
        }
        MaintenanceDispatch.canonicalUuid(id, "observation request");
        Request request;
        synchronized (this) {
            request = pending.get(id);
            if (!usable(eligible) || request == null || !request.delivered || !request.matches(node, epoch, lease)) {
                return BooleanNode.FALSE;
            }
            pending.remove(id);
        }
        if (!usable(eligible) || !request.authorized.getAsBoolean()) {
            request.result.completeExceptionally(new IllegalStateException("Observation lease expired"));
            return BooleanNode.FALSE;
        }
        return BooleanNode.valueOf(request.result.complete(result.deepCopy()));
    }

    private synchronized JsonNode take(String node, String epoch, String lease, BooleanSupplier eligible) {
        if (usable(eligible)) for (Request request : pending.values()) {
            if (!request.delivered && request.matches(node, epoch, lease) && request.authorized.getAsBoolean()) {
                request.delivered = true;
                return request.envelope.deepCopy();
            }
        }
        return NullNode.getInstance();
    }

    boolean isOpen() { return !closed && windowOpen.getAsBoolean(); }

    private boolean usable(BooleanSupplier eligible) {
        return isOpen() && eligible.getAsBoolean();
    }

    void expire() {
        long now = clock.getAsLong();
        List<Request> expired = new ArrayList<>();
        synchronized (this) {
            pending.values().removeIf(request -> {
                if (now - request.created < request.timeout) return false;
                expired.add(request);
                return true;
            });
        }
        for (Request request : expired) request.result.completeExceptionally(new TimeoutException("Observation request timed out"));
    }

    @Override public void close() {
        List<Request> abandoned;
        synchronized (this) {
            closed = true;
            abandoned = new ArrayList<>(pending.values());
            pending.clear();
        }
        for (Request request : abandoned) request.result.completeExceptionally(new IllegalStateException("Observation exchange closed"));
    }

    private static final class Request {
        final String node;
        final String epoch;
        final String lease;
        final ObjectNode envelope;
        final long created;
        final long timeout;
        final BooleanSupplier authorized;
        final CompletableFuture<JsonNode> result = new CompletableFuture<>();
        boolean delivered;

        Request(String node, String epoch, String lease, ObjectNode envelope, long created, long timeout, BooleanSupplier authorized) {
            this.node = node;
            this.epoch = epoch;
            this.lease = lease;
            this.envelope = envelope;
            this.created = created;
            this.timeout = timeout;
            this.authorized = authorized;
        }

        boolean matches(String node, String epoch, String currentLease) {
            return this.node.equals(node) && this.epoch.equals(epoch) && lease.equals(currentLease);
        }
    }
}
