package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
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
        JsonNode count = payload.path("tableCount");
        boolean hasReason = payload.has("reason");
        if (!payload.isObject() || payload.size() != (hasReason ? 5 : 4) || !payload.has("tableCount")
                || !(count.isNull() || (count.isIntegralNumber() && count.canConvertToInt()))) {
            throw new IllegalArgumentException("Invalid maintenance result");
        }
        Reason reason = hasReason ? Reason.valueOf(text(payload, "reason")) : null;
        MaintenanceResult result = new MaintenanceResult(text(payload, "taskId"), text(payload, "dispatchId"),
                MaintenanceResult.Outcome.valueOf(text(payload, "outcome")), count.isNull() ? null : count.intValue(),
                reason);
        return store.accept(nodeId, result, leaseCurrent);
    }

    public static ObjectNode payload(MaintenanceResult result) {
        ObjectNode payload = JsonNodeFactory.instance.objectNode()
                .put("taskId", result.getTaskId()).put("dispatchId", result.getDispatchId())
                .put("outcome", result.getOutcome().name());
        if (result.getTableCount() == null) payload.putNull("tableCount");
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
