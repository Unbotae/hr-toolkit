package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/** Ephemeral typed read probes. Never use this queue for upgrades or other durable jobs. */
public final class NodeProbeBroker implements AutoCloseable {
    private static final long TIMEOUT = Duration.ofSeconds(10).toNanos();
    public static final class Request {
        private final String id = UUID.randomUUID().toString();
        private final String nodeId;
        private final NodeReadOperation operation;
        private final JsonNode arguments;
        private final long created;
        private boolean claimed;
        private final CompletableFuture<JsonNode> result = new CompletableFuture<>();
        private Request(String nodeId, NodeReadOperation operation, JsonNode arguments, long created) {
            this.nodeId = nodeId; this.operation = operation; this.arguments = arguments; this.created = created;
        }
        public String getId() { return id; }
        public String getNodeId() { return nodeId; }
        public String getOperation() { return operation.wireName(); }
        public JsonNode getArguments() { return arguments.deepCopy(); }
        public CompletableFuture<JsonNode> getResult() { return result; }
    }

    private final Map<String, Request> pending = new LinkedHashMap<>();
    private final LongSupplier nanoTime;
    private boolean closed;
    public NodeProbeBroker(LongSupplier nanoTime) { this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime"); }

    /** Authorization and node-online checks must precede admission. Multiple viewers share one sample. */
    public Request request(String nodeId) {
        return request(nodeId, NodeReadOperation.HOST_ENVIRONMENT, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode());
    }

    public Request request(String nodeId, NodeReadOperation operation, JsonNode arguments) {
        if (nodeId == null || !nodeId.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid node identity");
        JsonNode safeArguments = Objects.requireNonNull(operation, "operation").arguments(arguments);
        expire();
        synchronized (this) {
            if (closed) throw new IllegalStateException("Probe broker is closed");
            for (Request existing : pending.values())
                if (existing.nodeId.equals(nodeId) && existing.operation == operation && existing.arguments.equals(safeArguments)) return existing;
            if (pending.size() >= 256) throw new IllegalStateException("Too many pending server probes");
            Request request = new Request(nodeId, operation, safeArguments, nanoTime.getAsLong());
            pending.put(request.id, request);
            return request;
        }
    }

    public Optional<Request> poll(String nodeId) {
        expire();
        synchronized (this) {
            if (!closed) for (Request request : pending.values())
                if (request.nodeId.equals(nodeId) && !request.claimed) {
                    request.claimed = true;
                    return Optional.of(request);
                }
            return Optional.empty();
        }
    }

    public boolean complete(String nodeId, String requestId, JsonNode result) {
        expire();
        if (result == null || !result.isObject() || result.toString().length() > 65536) return false;
        Request request;
        synchronized (this) {
            request = pending.get(requestId);
            if (closed || request == null || !request.claimed || !request.nodeId.equals(nodeId)) return false;
            pending.remove(requestId);
        }
        request.result.complete(result.deepCopy());
        return true;
    }

    public void expire() {
        long now = nanoTime.getAsLong();
        List<Request> expired = new ArrayList<>();
        synchronized (this) {
            Iterator<Request> values = pending.values().iterator();
            while (values.hasNext()) {
                Request request = values.next();
                if (now - request.created >= TIMEOUT) {
                    values.remove();
                    expired.add(request);
                }
            }
        }
        for (Request request : expired) request.result.completeExceptionally(new TimeoutException("Node probe timed out"));
    }

    @Override public void close() {
        List<Request> abandoned;
        synchronized (this) {
            if (closed) return;
            closed = true;
            abandoned = new ArrayList<>(pending.values());
            pending.clear();
        }
        for (Request request : abandoned) request.result.completeExceptionally(new IllegalStateException("Center stopped"));
    }
}
