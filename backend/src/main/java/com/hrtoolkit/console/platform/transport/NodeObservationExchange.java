package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import java.io.IOException;
import java.util.Optional;
import java.util.function.LongSupplier;

/** Exchanges one observation action using the same continuous lease for its reply. */
public final class NodeObservationExchange {
    @FunctionalInterface
    public interface Handler {
        JsonNode execute(JsonNode action, NodeLeaseCoordinator.Lease lease, long sequence) throws IOException;
    }

    private final NodeConnector connector;

    public NodeObservationExchange(NodeConnector connector) {
        this.connector = connector;
    }

    public void poll(Handler handler, LongSupplier remaining) throws IOException {
        Optional<NodeConnector.LeaseReceipt> active = connector.currentLeaseReceipt();
        if (!active.isPresent()) return;
        NodeConnector.LeaseReceipt receipt = active.get();
        Optional<JsonNode> response = connector.postContinuouslyLeased(receipt, MachineControlServer.OBSERVATION_PATH,
                JsonNodeFactory.instance.objectNode(), remaining);
        if (!response.isPresent()) return;
        JsonNode action = response.get().path("claim");
        if (action.isNull()) return;
        if (!action.isObject() || !action.path("requestId").isTextual()) throw new IOException("Invalid observation action");
        if (!connector.isContinuous(receipt) || remaining.getAsLong() <= 0) return;
        JsonNode result = handler.execute(action, receipt.lease, receipt.sequence);
        connector.postContinuouslyLeased(receipt, MachineControlServer.OBSERVATION_PATH,
                JsonNodeFactory.instance.objectNode().put("requestId", action.path("requestId").textValue())
                        .set("result", result), remaining);
    }
}
