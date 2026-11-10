package com.hrtoolkit.console.platform.registration;

/** Secret response returned only by successful pairing. The center cannot retrieve it later. */
public final class NodeCredential {
    private final String nodeId;
    private final String credential;

    NodeCredential(String nodeId, String credential) { this.nodeId = nodeId; this.credential = credential; }
    public String getNodeId() { return nodeId; }
    public String getCredential() { return credential; }
    @Override public String toString() { return "NodeCredential[secret redacted]"; }
}
