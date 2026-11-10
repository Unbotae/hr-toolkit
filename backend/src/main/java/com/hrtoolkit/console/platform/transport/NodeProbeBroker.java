package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/** Ephemeral read-only host probes. Never use this queue for upgrades or other durable jobs. */
public final class NodeProbeBroker implements AutoCloseable {
    private static final long TIMEOUT = Duration.ofSeconds(10).toNanos();
    public static final class Request {
        private final String id = UUID.randomUUID().toString();
        private final String nodeId;
        private final long created;
        private boolean claimed;
        private final CompletableFuture<JsonNode> result = new CompletableFuture<>();
        private Request(String nodeId, long created) { this.nodeId = nodeId; this.created = created; }
        public String getId() { return id; }
        public String getNodeId() { return nodeId; }
        public String getOperation() { return "host.environment"; }
        public CompletableFuture<JsonNode> getResult() { return result; }
    }

    private final Map<String, Request> pending = new LinkedHashMap<>();
    private final LongSupplier nanoTime;
    private boolean closed;
    public NodeProbeBroker(LongSupplier nanoTime) { this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime"); }

    /** Authorization and node-online checks must precede admission. Multiple viewers share one sample. */
    public Request request(String nodeId) {
        if (nodeId == null || !nodeId.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid node identity");
        expire();
        synchronized (this) {
            if (closed) throw new IllegalStateException("Probe broker is closed");
            Request existing = pending.get(nodeId);
            if (existing != null) return existing;
            if (pending.size() >= 256) throw new IllegalStateException("Too many pending server probes");
            Request request = new Request(nodeId, nanoTime.getAsLong());
            pending.put(nodeId, request);
            return request;
        }
    }

    public Optional<Request> poll(String nodeId) {
        expire();
        synchronized (this) {
            Request request = pending.get(nodeId);
            if (closed || request == null || request.claimed) return Optional.empty();
            request.claimed = true;
            return Optional.of(request);
        }
    }

    public boolean complete(String nodeId, String requestId, JsonNode result) {
        expire();
        if (result == null || !result.isObject() || result.toString().length() > 65536) return false;
        Request request;
        synchronized (this) {
            request = pending.get(nodeId);
            if (closed || request == null || !request.claimed || !request.id.equals(requestId)) return false;
            pending.remove(nodeId);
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
