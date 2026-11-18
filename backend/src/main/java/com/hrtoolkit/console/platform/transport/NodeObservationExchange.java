package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import com.hrtoolkit.console.platform.maintenance.PreviousPackageSnapshot;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.bouncycastle.util.encoders.Hex;

/** Exchanges one observation action using the same continuous lease for its reply. */
public final class NodeObservationExchange implements AutoCloseable {
    @FunctionalInterface
    public interface Handler {
        JsonNode execute(JsonNode action, NodeLeaseCoordinator.Lease lease, long sequence) throws IOException;
    }

    private final NodeConnector connector;
    private final NodeBackupStreamSender sender;

    public NodeObservationExchange(NodeConnector connector) {
        this.connector = connector;
        this.sender = new NodeBackupStreamSender(connector);
    }

    public boolean sendPreviousPackage(String ticket, NodeLeaseCoordinator.Lease lease,
                                       PreviousPackageSnapshot snapshot, LongSupplier remaining) throws SQLException {
        NodeConnector.LeaseReceipt receipt = connector.currentLeaseReceipt().orElse(null);
        if (receipt == null || receipt.lease != lease) return false;
        return sender.sendPreviousPackage(ticket, snapshot.sizeBytes(), Hex.decode(snapshot.sha256()), receipt,
                remaining, stream -> {
                    snapshot.transferTo(stream, () -> remaining.getAsLong() > 0 && connector.isContinuous(receipt));
                    return true;
                });
    }

    @Override public void close() { sender.close(); }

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
