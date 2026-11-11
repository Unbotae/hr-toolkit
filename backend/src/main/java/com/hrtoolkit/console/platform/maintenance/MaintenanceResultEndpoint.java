package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
        if (!payload.isObject() || payload.size() != 4 || !payload.has("tableCount")
                || !(count.isNull() || (count.isIntegralNumber() && count.canConvertToInt()))) {
            throw new IllegalArgumentException("Invalid maintenance result");
        }
        MaintenanceResult result = new MaintenanceResult(text(payload, "taskId"), text(payload, "dispatchId"),
                MaintenanceResult.Outcome.valueOf(text(payload, "outcome")), count.isNull() ? null : count.intValue());
        return store.accept(nodeId, result, leaseCurrent);
    }

    public static ObjectNode payload(MaintenanceResult result) {
        ObjectNode payload = JsonNodeFactory.instance.objectNode()
                .put("taskId", result.getTaskId()).put("dispatchId", result.getDispatchId())
                .put("outcome", result.getOutcome().name());
        if (result.getTableCount() == null) return payload.putNull("tableCount");
        return payload.put("tableCount", result.getTableCount().intValue());
    }

    private static String text(JsonNode payload, String key) {
        JsonNode value = payload.path(key);
        if (!value.isTextual()) throw new IllegalArgumentException("Invalid maintenance result field");
        return value.textValue();
    }
}
