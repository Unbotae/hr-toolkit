package com.hrtoolkit.console.platform.maintenance;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.regex.Pattern;

/** Exact typed request to a revision of the node's registered target inventory. */
public final class MaintenanceTaskRequest {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    public enum Operation {
        RELATIONS_OVERVIEW("db.relations");

        final String feature;
        Operation(String feature) { this.feature = feature; }
    }

    final String nodeId;
    final String targetId;
    final long settingsRevision;
    final String requestKey;
    final Operation operation;

    public MaintenanceTaskRequest(String nodeId, String targetId, long settingsRevision, String requestKey,
                                  Operation operation) {
        this.nodeId = identifier(nodeId);
        this.targetId = identifier(targetId);
        if (settingsRevision < 1) throw new IllegalArgumentException("Invalid settings revision");
        this.settingsRevision = settingsRevision;
        this.requestKey = identifier(requestKey);
        this.operation = Objects.requireNonNull(operation, "operation");
    }

    byte[] digest() {
        String canonical = "maintenance-request-v1\n" + nodeId + "\n" + targetId + "\n"
                + settingsRevision + "\n" + operation.name();
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String identifier(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid maintenance identifier");
        }
        return value;
    }
}
