package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.regex.Pattern;

/** Exact typed request to a revision of the node's registered target inventory. */
public final class MaintenanceTaskRequest {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    public enum Operation {
        RELATIONS_OVERVIEW("db.relations"),
        SQL_OBSERVATION("db.debug"),
        BACKUP_PLAN_READ("db.backup.schedule"),
        BACKUP_PLAN_UPDATE("db.backup.schedule"),
        BACKUP_HISTORY("db.backup.mode"),
        BACKUP_ARTIFACT_DELETE("db.backup.delete"),
        BACKUP_ARTIFACT_DOWNLOAD("db.backup.download"),
        MIDDLEWARE_START("tomcat.control"),
        MIDDLEWARE_STOP("tomcat.control"),
        MIDDLEWARE_RESTART("tomcat.control"),
        FRONTEND_PUBLISH("package.frontend");

        final String feature;
        Operation(String feature) { this.feature = feature; }
        public String getFeature() { return feature; }
        public boolean isBackup() {
            return this == BACKUP_PLAN_READ || this == BACKUP_PLAN_UPDATE || this == BACKUP_HISTORY
                    || this == BACKUP_ARTIFACT_DELETE || this == BACKUP_ARTIFACT_DOWNLOAD;
        }
        public boolean isMiddleware() {
            return this == MIDDLEWARE_START || this == MIDDLEWARE_STOP || this == MIDDLEWARE_RESTART;
        }
        boolean requiresScopeFingerprint() { return isBackup() || isMiddleware() || this == FRONTEND_PUBLISH || this == SQL_OBSERVATION; }
        public boolean isMutation() { return this == BACKUP_PLAN_UPDATE || this == BACKUP_ARTIFACT_DELETE; }
        public boolean hasParameters() { return isMutation() || this == BACKUP_ARTIFACT_DOWNLOAD || this == FRONTEND_PUBLISH; }
    }

    final String nodeId;
    final String targetId;
    final long settingsRevision;
    final String requestKey;
    final Operation operation;
    private final ObjectNode update;

    public MaintenanceTaskRequest(String nodeId, String targetId, long settingsRevision, String requestKey,
                                  Operation operation) {
        this(nodeId, targetId, settingsRevision, requestKey, operation, null);
    }

    public MaintenanceTaskRequest(String nodeId, String targetId, long settingsRevision, String requestKey,
                                  Operation operation, JsonNode update) {
        this.nodeId = identifier(nodeId);
        this.targetId = identifier(targetId);
        if (settingsRevision < 1) throw new IllegalArgumentException("Invalid settings revision");
        this.settingsRevision = settingsRevision;
        this.requestKey = identifier(requestKey);
        this.operation = Objects.requireNonNull(operation, "operation");
        this.update = canonicalUpdate(operation, update);
    }

    public ObjectNode getUpdate() { return update == null ? null : update.deepCopy(); }

    static ObjectNode canonicalUpdate(Operation operation, JsonNode value) {
        if (operation == Operation.BACKUP_PLAN_UPDATE) return BackupTaskPayload.update(value);
        if (operation == Operation.BACKUP_ARTIFACT_DELETE) return BackupTaskPayload.artifact(value);
        if (operation == Operation.BACKUP_ARTIFACT_DOWNLOAD) return BackupTaskPayload.download(value);
        if (operation == Operation.FRONTEND_PUBLISH) {
            if (value == null || !value.isObject() || value.size() != 2) {
                throw new IllegalArgumentException("Frontend publication requires a package identity");
            }
            JsonNode digest = value.path("sha256");
            JsonNode size = value.path("sizeBytes");
            if (!digest.isTextual() || !MaintenanceTargets.isScopeFingerprint(digest.textValue())
                    || !size.isIntegralNumber() || !size.canConvertToLong() || size.longValue() < 1
                    || size.longValue() > 9007199254740991L) {
                throw new IllegalArgumentException("Invalid frontend package identity");
            }
            return JsonNodeFactory.instance.objectNode().put("sha256", digest.textValue()).put("sizeBytes", size.longValue());
        }
        if (value != null) throw new IllegalArgumentException("Operation does not accept maintenance parameters");
        return null;
    }

    byte[] digest() {
        String canonical = "maintenance-request-v1\n" + nodeId + "\n" + targetId + "\n"
                + settingsRevision + "\n" + operation.name();
        if (update != null) canonical += "\n" + update.toString();
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    static String identifier(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid maintenance identifier");
        }
        return value;
    }
}
