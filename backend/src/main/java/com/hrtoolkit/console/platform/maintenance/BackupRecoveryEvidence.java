package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;

/** Receipt exported on the stopped execution node for trusted, local operator transfer. */
public final class BackupRecoveryEvidence {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private BackupRecoveryEvidence() { }

    public static ObjectNode fromNode(MaintenanceDispatch dispatch, Instant expiresAt, String requestDigest,
                                      MaintenanceResult result) {
        if (!dispatch.getTaskId().equals(result.getTaskId()) || !dispatch.getDispatchId().equals(result.getDispatchId())
                || dispatch.getOperation() != result.getOperation()) throw invalid();
        ObjectNode evidence = JSON.objectNode().put("version", 1).put("taskId", result.getTaskId())
                .put("dispatchId", result.getDispatchId()).put("executorNodeId", dispatch.getExecutorNodeId())
                .put("executorRevision", dispatch.getExecutorRevision()).put("executorTargetId", dispatch.getExecutorTargetId())
                .put("resourceId", dispatch.getResourceId()).put("operation", result.getOperation().name())
                .put("centerEpoch", dispatch.getCenterEpoch()).put("scopeFingerprint", dispatch.getScopeFingerprint())
                .put("parametersSha256", digest(dispatch.getUpdate().toString().getBytes(StandardCharsets.UTF_8)))
                .put("requestSha256", requestDigest).put("requestExpiresAt", expiresAt.toString())
                .put("verifiedOutcome", result.getOutcome().name());
        if (result.getData() != null) evidence.set("data", result.getData());
        return canonical(evidence);
    }

    static ObjectNode canonical(JsonNode value) {
        if (value == null || !value.isObject() || !value.path("version").isInt() || value.path("version").intValue() != 1) {
            throw invalid();
        }
        MaintenanceResult result = result(value);
        if (!result.getOperation().isMutation() || result.getOutcome() != Outcome.SUCCEEDED || value.size() != 15) throw invalid();
        JsonNode revision = value.path("executorRevision");
        if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1) throw invalid();
        String expiry = text(value, "requestExpiresAt");
        if (!Instant.parse(expiry).toString().equals(expiry)) throw invalid();
        ObjectNode canonical = JSON.objectNode().put("version", 1).put("taskId", result.getTaskId())
                .put("dispatchId", result.getDispatchId())
                .put("executorNodeId", MaintenanceTaskRequest.identifier(text(value, "executorNodeId")))
                .put("executorRevision", revision.longValue())
                .put("executorTargetId", MaintenanceTaskRequest.identifier(text(value, "executorTargetId")))
                .put("resourceId", MaintenanceTaskRequest.identifier(text(value, "resourceId")))
                .put("operation", result.getOperation().name())
                .put("centerEpoch", MaintenanceDispatch.canonicalUuid(text(value, "centerEpoch"), "center epoch"))
                .put("scopeFingerprint", requiredDigest(value, "scopeFingerprint"))
                .put("parametersSha256", requiredDigest(value, "parametersSha256"))
                .put("requestSha256", requiredDigest(value, "requestSha256"))
                .put("requestExpiresAt", expiry).put("verifiedOutcome", result.getOutcome().name());
        canonical.set("data", result.getData());
        return canonical;
    }

    static MaintenanceResult result(JsonNode value) {
        return MaintenanceResult.backup(text(value, "taskId"), text(value, "dispatchId"),
                Operation.valueOf(text(value, "operation")), Outcome.valueOf(text(value, "verifiedOutcome")),
                value.get("data"), null);
    }

    private static String requiredDigest(JsonNode value, String key) {
        String digest = text(value, key);
        if (!MaintenanceTargets.isScopeFingerprint(digest)) throw invalid();
        return digest;
    }

    private static String text(JsonNode value, String key) {
        String text = value.path(key).textValue();
        if (text == null || text.length() > 128) throw invalid();
        return text;
    }

    public static String digest(byte[] bytes) {
        try {
            StringBuilder digest = new StringBuilder(64);
            for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                digest.append(Character.forDigit((value & 0xff) >>> 4, 16));
                digest.append(Character.forDigit(value & 0xf, 16));
            }
            return digest.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid backup reconciliation evidence");
    }
}
