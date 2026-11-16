package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceOfferEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Receives the source for an authorized maintenance dispatch over the pinned machine channel. */
final class NodeMaintenanceSourceReceiver {
    private final NodeConnector connector;
    private final MaintenancePackageStore store;

    NodeMaintenanceSourceReceiver(NodeConnector connector, MaintenancePackageStore store) {
        this.connector = connector;
        this.store = store;
    }

    Path receive(MaintenanceDispatch dispatch, BooleanSupplier eligible, LongSupplier remainingNanos) throws IOException {
        Optional<NodeConnector.LeaseReceipt> current = connector.currentLeaseReceipt();
        if (!dispatch.getOperation().usesSourcePackage() || !current.isPresent()
                || !connector.nodeId().equals(dispatch.getExecutorNodeId())) {
            throw new IOException("Maintenance source transfer requires a current dispatch");
        }
        NodeConnector.LeaseReceipt receipt = current.get();
        if (receipt.serverLeaseId == null || !dispatch.getCenterEpoch().equals(receipt.centerEpoch)
                || dispatch.getLeaseGeneration() != receipt.lease.getGeneration()) {
            throw new IOException("Maintenance source transfer requires its original lease");
        }
        BooleanSupplier active = () -> eligible.getAsBoolean() && remainingNanos.getAsLong() > 0
                && connector.isContinuous(receipt);
        ObjectNode source = dispatch.getUpdate();
        long size = source.path("sizeBytes").longValue();
        ObjectNode request = JsonNodeFactory.instance.objectNode()
                .put("taskId", dispatch.getTaskId()).put("dispatchId", dispatch.getDispatchId())
                .put("sourceBlockBytes", MaintenanceOfferEndpoint.SOURCE_BLOCK_BYTES);
        try (MaintenancePackageStore.Upload upload = store.begin(size, active)) {
            for (long offset = 0; offset < size;) {
                if (!active.getAsBoolean()) throw new IOException("Maintenance source transfer expired");
                request.put("sourceOffset", offset);
                JsonNode response = connector.postMaintenanceSource(receipt,
                        request, remainingNanos).orElseThrow(() -> new IOException("Maintenance source transfer unavailable"));
                JsonNode sequence = response.path("leaseSequence");
                JsonNode chunk = response.path("claim");
                JsonNode position = chunk.path("offset");
                if (response.size() != 2 || !sequence.isIntegralNumber() || !sequence.canConvertToLong()
                        || sequence.longValue() != receipt.sequence || !chunk.isObject() || chunk.size() != 2
                        || !position.isIntegralNumber() || !position.canConvertToLong() || position.longValue() != offset
                        || !chunk.path("bytes").isTextual()) throw new IOException("Invalid maintenance source transfer block");
                byte[] bytes = chunk.path("bytes").binaryValue();
                if (bytes.length != Math.min(size - offset, MaintenanceOfferEndpoint.SOURCE_BLOCK_BYTES)) {
                    throw new IOException("Invalid maintenance source transfer length");
                }
                upload.write(bytes, 0, bytes.length);
                offset += bytes.length;
            }
            return upload.finishVerified(source.path("sha256").textValue());
        }
    }
}
