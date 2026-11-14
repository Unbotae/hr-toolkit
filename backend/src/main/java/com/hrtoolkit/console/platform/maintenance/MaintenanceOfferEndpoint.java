package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.hrtoolkit.console.platform.transport.BackupDownloadBroker;
import com.hrtoolkit.console.platform.transport.MachineControlServer;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Offers a task first and grants execution only after the paired node reports durable receipt. */
public final class MaintenanceOfferEndpoint implements MachineControlServer.LeasedEndpoint {
    public static final String PATH = "/v1/maintenance/offer";

    private final MaintenanceClaimStore store;
    private final BooleanSupplier windowOpen;
    private final BackupDownloadBroker downloads;

    public MaintenanceOfferEndpoint(MaintenanceClaimStore store, BooleanSupplier windowOpen) {
        this(store, windowOpen, null);
    }

    MaintenanceOfferEndpoint(MaintenanceClaimStore store, BooleanSupplier windowOpen, BackupDownloadBroker downloads) {
        this.downloads = downloads;
        this.store = Objects.requireNonNull(store);
        this.windowOpen = Objects.requireNonNull(windowOpen);
    }

    @Override public String path() { return PATH; }
    @Override public boolean requiresPayload() { return true; }
    @Override public boolean permitsRenewal() { return true; }

    @Override public JsonNode poll(String nodeId, String centerEpoch, BooleanSupplier leaseCurrent) {
        throw new IllegalArgumentException("Maintenance offer requires a payload");
    }

    @Override public JsonNode poll(String nodeId, String centerEpoch, String leaseId, JsonNode payload,
                                  BooleanSupplier leaseCurrent) throws SQLException {
        if (payload == null || !payload.isObject()) throw new IllegalArgumentException("Invalid maintenance offer payload");
        String receiver = id(payload, "receiverId");
        BooleanSupplier eligible = () -> windowOpen.getAsBoolean() && leaseCurrent.getAsBoolean();
        if (payload.size() == 1) {
            if (!eligible.getAsBoolean()) return NullNode.getInstance();
            return store.offer(nodeId, centerEpoch, leaseId, receiver, eligible,
                            task -> downloads == null || downloads.isWaiting(task), false)
                    .<JsonNode>map(MaintenanceClaimStore.Claim::dispatchEnvelope)
                    .orElseGet(NullNode::getInstance);
        }
        if (payload.size() != 3) throw new IllegalArgumentException("Invalid maintenance offer payload");
        String task = id(payload, "taskId");
        String dispatch = id(payload, "dispatchId");
        boolean[] stream = {false};
        boolean accepted = eligible.getAsBoolean()
                && store.authorize(nodeId, centerEpoch, leaseId, receiver, task, dispatch, eligible, claim -> {
                    if (claim.getOperation() == MaintenanceTaskRequest.Operation.FRONTEND_PUBLISH) return false;
                    stream[0] = downloads != null
                            && claim.getOperation() == MaintenanceTaskRequest.Operation.BACKUP_ARTIFACT_DOWNLOAD;
                    return !stream[0] || downloads.bind(claim.streamDispatch());
                });
        return BooleanNode.valueOf(accepted && (!stream[0] || downloads.activate(task, dispatch)));
    }

    private static String id(JsonNode value, String field) {
        return MaintenanceDispatch.canonicalUuid(value.path(field).textValue(), field);
    }
}
