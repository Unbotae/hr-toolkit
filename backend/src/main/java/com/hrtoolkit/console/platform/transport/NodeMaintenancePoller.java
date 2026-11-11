package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Claims one typed task and records acceptance. The window supplier belongs to one local
 * maintenance window and must stay closed after that window ends. A later adapter must still
 * authorize the actual start.
 */
public final class NodeMaintenancePoller {
    private static final String SCOPE_FINGERPRINT = "scopeFingerprint";

    private final NodeConnector connector;
    private final NodeMaintenanceJournal journal;
    private final MaintenanceNodeScope scope;
    private final BooleanSupplier windowOpen;
    private final AtomicBoolean polling = new AtomicBoolean();

    public NodeMaintenancePoller(NodeConnector connector, RuntimeEdition edition, NodeMaintenanceJournal journal,
                                 MaintenanceNodeScope scope, BooleanSupplier windowOpen) {
        this.connector = Objects.requireNonNull(connector, "connector");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.scope = Objects.requireNonNull(scope, "scope");
        this.windowOpen = Objects.requireNonNull(windowOpen, "windowOpen");
        if (edition != RuntimeEdition.MAINTENANCE || !connector.nodeId().equals(scope.getNodeId())
                || !connector.nodeId().equals(journal.getNodeId())) {
            throw new IllegalArgumentException("Maintenance polling requires a matching local maintenance identity");
        }
    }

    public Optional<MaintenanceDispatch> pollOnce() throws IOException, SQLException {
        return pollOnce(() -> Long.MAX_VALUE);
    }

    public Optional<MaintenanceDispatch> pollOnce(LongSupplier remainingNanos) throws IOException, SQLException {
        if (!windowOpen.getAsBoolean() || !polling.compareAndSet(false, true)) return Optional.empty();
        try {
            Optional<NodeConnector.LeaseReceipt> lease = connector.currentLeaseReceipt();
            if (!lease.isPresent() || !windowOpen.getAsBoolean()) return Optional.empty();
            NodeConnector.LeaseReceipt receipt = lease.get();
            Optional<JsonNode> reply = connector.postLeased(receipt, MaintenanceClaimEndpoint.PATH, null, remainingNanos);
            if (!reply.isPresent()) return Optional.empty();
            MaintenanceDispatch dispatch = parse(reply.get(), receipt);
            if (dispatch == null || !connector.nodeId().equals(dispatch.getExecutorNodeId()) || !canAccept(receipt)) {
                return Optional.empty();
            }
            BooleanSupplier stillEligible = () -> canAccept(receipt);
            if (!scope.allows(dispatch)) {
                journal.refuseScopeMismatch(dispatch, stillEligible);
                return Optional.empty();
            }
            if (journal.record(dispatch, stillEligible) != NodeMaintenanceJournal.Acceptance.NEW) {
                return Optional.empty();
            }
            // An accepted backup needs a terminal result even if eligibility expires before execution.
            return dispatch.getOperation().isBackup() || stillEligible.getAsBoolean()
                    ? Optional.of(dispatch) : Optional.empty();
        } finally {
            polling.set(false);
        }
    }

    private boolean canAccept(NodeConnector.LeaseReceipt receipt) {
        return windowOpen.getAsBoolean() && connector.isCurrent(receipt);
    }

    private static MaintenanceDispatch parse(JsonNode response, NodeConnector.LeaseReceipt receipt) throws IOException {
        if (!response.isObject() || response.size() != 2 || !response.has("claim")
                || number(response, "leaseSequence") != receipt.sequence) {
            throw new IOException("Invalid maintenance lease response");
        }
        JsonNode claim = response.get("claim");
        if (claim.isNull()) return null;
        boolean pinned = claim.has(SCOPE_FINGERPRINT);
        if (!claim.isObject() || !receipt.centerEpoch.equals(text(claim, "centerEpoch"))) {
            throw new IOException("Invalid maintenance dispatch response");
        }
        try {
            Operation operation = Operation.valueOf(text(claim, "operation"));
            boolean updating = operation == Operation.BACKUP_PLAN_UPDATE;
            if (claim.size() != 8 + (pinned ? 1 : 0) + (updating ? 1 : 0) || claim.has("update") != updating) {
                throw new IOException("Invalid maintenance dispatch response");
            }
            return new MaintenanceDispatch(text(claim, "taskId"), text(claim, "dispatchId"),
                    text(claim, "executorNodeId"), number(claim, "executorRevision"),
                    text(claim, "executorTargetId"), text(claim, "resourceId"),
                    operation, receipt.centerEpoch, receipt.sequence,
                    pinned ? text(claim, SCOPE_FINGERPRINT) : null, claim.get("update"));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid maintenance dispatch response");
        }
    }

    private static String text(JsonNode node, String key) throws IOException {
        JsonNode value = node.path(key);
        if (!value.isTextual()) throw new IOException("Invalid maintenance dispatch field");
        return value.textValue();
    }

    private static long number(JsonNode node, String key) throws IOException {
        JsonNode value = node.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) {
            throw new IOException("Invalid maintenance dispatch field");
        }
        return value.longValue();
    }
}
