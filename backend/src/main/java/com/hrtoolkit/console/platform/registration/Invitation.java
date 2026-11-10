package com.hrtoolkit.console.platform.registration;

import java.time.Instant;

/** Secret response returned only when an invitation is created; never log or put in inventory. */
public final class Invitation {
    private final String nodeId;
    private final String code;
    private final Instant expiresAt;

    Invitation(String nodeId, String code, Instant expiresAt) {
        this.nodeId = nodeId;
        this.code = code;
        this.expiresAt = expiresAt;
    }
    public String getNodeId() { return nodeId; }
    public String getCode() { return code; }
    public Instant getExpiresAt() { return expiresAt; }
    @Override public String toString() { return "Invitation[secret redacted]"; }
}
