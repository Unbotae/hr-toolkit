package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.platform.transport.MachineControlServer;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Serializes only the fixed task dispatch envelope on the authenticated machine listener. */
public final class MaintenanceClaimEndpoint implements MachineControlServer.LeasedEndpoint {
    public static final String PATH = "/v1/maintenance/claim";

    private final MaintenanceClaimStore store;

    public MaintenanceClaimEndpoint(MaintenanceClaimStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    @Override public String path() {
        return PATH;
    }

    @Override public JsonNode poll(String nodeId, String centerEpoch, BooleanSupplier leaseCurrent) throws SQLException {
        return store.claim(nodeId, centerEpoch, leaseCurrent).<JsonNode>map(claim ->
                JsonNodeFactory.instance.objectNode()
                        .put("taskId", claim.getTaskId())
                        .put("dispatchId", claim.getDispatchId())
                        .put("executorNodeId", claim.getExecutorNodeId())
                        .put("executorRevision", claim.getExecutorRevision())
                        .put("executorTargetId", claim.getExecutorTargetId())
                        .put("resourceId", claim.getResourceId())
                        .put("operation", claim.getOperation().name())
                        .put("centerEpoch", claim.getCenterEpoch()))
                .orElseGet(JsonNodeFactory.instance::nullNode);
    }
}
