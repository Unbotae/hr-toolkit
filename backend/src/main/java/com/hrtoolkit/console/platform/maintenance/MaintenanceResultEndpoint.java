package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.transport.MachineControlServer;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Accepts only bounded, typed evidence from the authenticated execution node. */
public final class MaintenanceResultEndpoint implements MachineControlServer.LeasedSubmission {
    public static final String PATH = "/v1/maintenance/result";

    private final MaintenanceResultStore store;

    public MaintenanceResultEndpoint(MaintenanceResultStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    @Override public String path() { return PATH; }

    @Override public boolean submit(String nodeId, JsonNode payload, BooleanSupplier leaseCurrent) {
        return store.accept(nodeId, decode(payload), leaseCurrent);
    }

    static MaintenanceResult decode(JsonNode payload) {
        if (payload == null || !payload.isObject()) throw new IllegalArgumentException("Invalid maintenance result");
        boolean hasReason = payload.has("reason");
        Reason reason = hasReason ? Reason.valueOf(text(payload, "reason")) : null;
        String task = text(payload, "taskId");
        String dispatch = text(payload, "dispatchId");
        MaintenanceResult.Outcome outcome = MaintenanceResult.Outcome.valueOf(text(payload, "outcome"));
        if (payload.has("operation")) {
            Operation operation = Operation.valueOf(text(payload, "operation"));
            if (operation.isMiddleware() || operation.usesSourcePackage() || operation.isPreviousPackageMutation()) {
                boolean hasEvidence = (operation.isPackagePublication() || operation.isPreviousPackageRollback()) && payload.has("data");
                if (payload.size() != 4 + (hasReason ? 1 : 0) + (hasEvidence ? 1 : 0)) {
                    throw new IllegalArgumentException("Invalid operation result");
                }
                if (operation.isPreviousPackageDeletion()) {
                    return MaintenanceResult.previousPackageDeletion(task, dispatch, operation, outcome, reason);
                }
                if (operation.isPreviousPackageRollback()) {
                    return MaintenanceResult.previousPackageRollback(task, dispatch, operation, outcome,
                            hasEvidence ? payload.get("data") : null, reason);
                }
                if (hasEvidence) return MaintenanceResult.publication(task, dispatch, operation, outcome,
                        payload.get("data"), reason);
                if (operation == Operation.DATABASE_UPGRADE) {
                    return MaintenanceResult.databaseUpgrade(task, dispatch, outcome, reason);
                }
                if (operation.isBackendPublication()) {
                    return MaintenanceResult.backendPublication(task, dispatch, operation, outcome, reason);
                }
                return operation == Operation.FRONTEND_PUBLISH ? MaintenanceResult.frontend(task, dispatch, outcome, reason)
                        : MaintenanceResult.middleware(task, dispatch, operation, outcome, reason);
            }
            if (payload.size() != (hasReason ? 6 : 5) || !payload.has("data") || payload.has("tableCount")) {
                throw new IllegalArgumentException("Invalid structured maintenance result");
            }
            JsonNode data = payload.get("data");
            if (operation.isRelationDetail()) {
                return MaintenanceResult.relationDetail(task, dispatch, operation, outcome, data.isNull() ? null : data, reason);
            }
            return MaintenanceResult.backup(task, dispatch, operation, outcome, data.isNull() ? null : data, reason);
        }
        JsonNode count = payload.path("tableCount");
        if (payload.size() != (hasReason ? 5 : 4) || !payload.has("tableCount")
                || !(count.isNull() || (count.isIntegralNumber() && count.canConvertToInt()))) {
            throw new IllegalArgumentException("Invalid maintenance result");
        }
        return new MaintenanceResult(task, dispatch, outcome, count.isNull() ? null : count.intValue(), reason);
    }

    public static ObjectNode payload(MaintenanceResult result) {
        ObjectNode payload = JsonNodeFactory.instance.objectNode()
                .put("taskId", result.getTaskId()).put("dispatchId", result.getDispatchId())
                .put("outcome", result.getOutcome().name());
        if (result.getOperation().isBackup() || result.getOperation().isRelationDetail()) {
            payload.put("operation", result.getOperation().name());
            payload.set("data", result.getData());
        } else if (result.getOperation().isMiddleware() || result.getOperation().usesSourcePackage()
                || result.getOperation().isPreviousPackageMutation()) {
            payload.put("operation", result.getOperation().name());
            if (result.getData() != null) payload.set("data", result.getData());
        } else if (result.getTableCount() == null) payload.putNull("tableCount");
        else payload.put("tableCount", result.getTableCount().intValue());
        if (result.getReason() != null) payload.put("reason", result.getReason().name());
        return payload;
    }

    private static String text(JsonNode payload, String key) {
        JsonNode value = payload.path(key);
        if (!value.isTextual()) throw new IllegalArgumentException("Invalid maintenance result field");
        return value.textValue();
    }
}
