package com.hrtoolkit.console.platform.registration;

import java.time.Instant;
import java.time.Duration;
import java.util.Objects;

/** Immutable non-secret inventory snapshot; an expired invitation remains PENDING, not paired. */
public final class NodeInventoryEntry {
    private final String nodeId;
    private final String name;
    private final NodeLifecycle lifecycle;
    private final Instant createdAt;
    private final Instant invitationExpiresAt;
    private final Instant pairedAt;
    private final Instant revokedAt;
    private final Instant lastSeenAt;

    NodeInventoryEntry(String nodeId, String name, NodeLifecycle lifecycle, Instant createdAt,
                       Instant invitationExpiresAt, Instant pairedAt, Instant revokedAt, Instant lastSeenAt) {
        this.nodeId = nodeId;
        this.name = name;
        this.lifecycle = lifecycle;
        this.createdAt = createdAt;
        this.invitationExpiresAt = invitationExpiresAt;
        this.pairedAt = pairedAt;
        this.revokedAt = revokedAt;
        this.lastSeenAt = lastSeenAt;
    }
    public String getNodeId() { return nodeId; }
    public String getName() { return name; }
    public NodeLifecycle getLifecycle() { return lifecycle; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getInvitationExpiresAt() { return invitationExpiresAt; }
    public Instant getPairedAt() { return pairedAt; }
    public Instant getRevokedAt() { return revokedAt; }
    public Instant getLastSeenAt() { return lastSeenAt; }

    /** Snapshot projection, not a transport lease: no heartbeat or age >= 30 seconds means offline. */
    public boolean isOnline(Instant at) {
        Objects.requireNonNull(at, "at");
        return lifecycle == NodeLifecycle.PAIRED && lastSeenAt != null && !at.isBefore(lastSeenAt)
                && Duration.between(lastSeenAt, at).compareTo(Duration.ofSeconds(30)) < 0;
    }
}
