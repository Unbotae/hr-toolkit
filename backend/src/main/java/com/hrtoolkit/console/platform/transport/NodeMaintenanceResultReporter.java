package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResultEndpoint;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Retries already durable results while the machine channel is authenticated. */
public final class NodeMaintenanceResultReporter {
    private static final int BATCH_SIZE = 8;

    private final NodeConnector connector;
    private final NodeMaintenanceJournal journal;
    private final AtomicBoolean flushing = new AtomicBoolean();
    private String cursor;

    public NodeMaintenanceResultReporter(NodeConnector connector, NodeMaintenanceJournal journal) {
        this.connector = Objects.requireNonNull(connector, "connector");
        this.journal = Objects.requireNonNull(journal, "journal");
        if (!connector.nodeId().equals(journal.getNodeId())) {
            throw new IllegalArgumentException("Result reporting requires a matching local identity");
        }
    }

    public int flushOnce() throws IOException, SQLException {
        return flushOnce(() -> Long.MAX_VALUE);
    }

    public int flushOnce(LongSupplier remainingNanos) throws IOException, SQLException {
        if (remainingNanos.getAsLong() <= 0) return 0;
        if (!flushing.compareAndSet(false, true)) return 0;
        try {
            int acknowledged = 0;
            List<MaintenanceResult> pending = journal.pendingResultsAfter(cursor, BATCH_SIZE);
            if (pending.isEmpty()) cursor = null;
            for (MaintenanceResult result : pending) {
                if (remainingNanos.getAsLong() <= 0) break;
                Optional<NodeConnector.LeaseReceipt> active = connector.currentLeaseReceipt();
                if (!active.isPresent()) break;
                NodeConnector.LeaseReceipt receipt = active.get();
                Optional<JsonNode> response = connector.postLeased(receipt, MaintenanceResultEndpoint.PATH,
                        MaintenanceResultEndpoint.payload(result), remainingNanos);
                if (!response.isPresent()) break;
                JsonNode body = response.get();
                JsonNode sequence = body.path("leaseSequence");
                JsonNode ack = body.path("acknowledged");
                if (!body.isObject() || body.size() != 2 || !sequence.isIntegralNumber()
                        || !sequence.canConvertToLong() || sequence.longValue() != receipt.sequence || !ack.isBoolean()) {
                    throw new IOException("Invalid maintenance result acknowledgement");
                }
                if (ack.booleanValue()) {
                    if (!journal.acknowledge(result)) throw new SQLException("Maintenance acknowledgement was not recorded");
                    acknowledged++;
                }
                cursor = result.getTaskId();
            }
            return acknowledged;
        } finally {
            flushing.set(false);
        }
    }
}
