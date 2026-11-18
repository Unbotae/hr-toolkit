package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceOfferEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator.Lease;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
    private final boolean confirmedOffers;
    private final boolean frontendReady;
    private final boolean databaseUpgradeReady;
    private final Map<Operation, Set<String>> readyBackendTargets;
    private final AtomicBoolean polling = new AtomicBoolean();
    private Lease receiverLease;
    private String receiverId;

    public NodeMaintenancePoller(NodeConnector connector, RuntimeEdition edition, NodeMaintenanceJournal journal,
                                 MaintenanceNodeScope scope, BooleanSupplier windowOpen) {
        this(connector, edition, journal, scope, windowOpen, false);
    }

    public NodeMaintenancePoller(NodeConnector connector, RuntimeEdition edition, NodeMaintenanceJournal journal,
                                 MaintenanceNodeScope scope, BooleanSupplier windowOpen, boolean confirmedOffers) {
        this(connector, edition, journal, scope, windowOpen, confirmedOffers, false);
    }

    public NodeMaintenancePoller(NodeConnector connector, RuntimeEdition edition, NodeMaintenanceJournal journal,
                                 MaintenanceNodeScope scope, BooleanSupplier windowOpen, boolean confirmedOffers,
                                 boolean frontendReady) {
        this(connector, edition, journal, scope, windowOpen, confirmedOffers, frontendReady, false);
    }

    public NodeMaintenancePoller(NodeConnector connector, RuntimeEdition edition, NodeMaintenanceJournal journal,
                                 MaintenanceNodeScope scope, BooleanSupplier windowOpen, boolean confirmedOffers,
                                 boolean frontendReady, boolean databaseUpgradeReady) {
        this(connector, edition, journal, scope, windowOpen, confirmedOffers, frontendReady, databaseUpgradeReady,
                Collections.emptyMap());
    }

    public NodeMaintenancePoller(NodeConnector connector, RuntimeEdition edition, NodeMaintenanceJournal journal,
                                 MaintenanceNodeScope scope, BooleanSupplier windowOpen, boolean confirmedOffers,
                                 boolean frontendReady, boolean databaseUpgradeReady,
                                 Map<Operation, Set<String>> readyBackendTargets) {
        this.connector = Objects.requireNonNull(connector, "connector");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.scope = Objects.requireNonNull(scope, "scope");
        this.windowOpen = Objects.requireNonNull(windowOpen, "windowOpen");
        this.confirmedOffers = confirmedOffers;
        this.frontendReady = frontendReady;
        this.databaseUpgradeReady = databaseUpgradeReady;
        this.readyBackendTargets = new EnumMap<>(Operation.class);
        readyBackendTargets.forEach((operation, resources) -> {
            if (!operation.isBackendPublication()) throw new IllegalArgumentException("Invalid backend operation");
            if (!resources.isEmpty()) this.readyBackendTargets.put(operation, new HashSet<>(resources));
        });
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
            if (confirmedOffers) return pollOffered(receipt, remainingNanos);
            Optional<JsonNode> reply = connector.postLeased(receipt, MaintenanceClaimEndpoint.PATH, null, remainingNanos);
            if (!reply.isPresent()) return Optional.empty();
            MaintenanceDispatch dispatch = parse(reply.get(), receipt);
            if (dispatch == null || !connector.nodeId().equals(dispatch.getExecutorNodeId()) || !canAccept(receipt)) {
                return Optional.empty();
            }
            BooleanSupplier stillEligible = () -> canAccept(receipt);
            if (!scope.allows(dispatch) || dispatch.getOperation().isBackendPublication()) {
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

    private Optional<MaintenanceDispatch> pollOffered(NodeConnector.LeaseReceipt receipt, LongSupplier remainingNanos)
            throws IOException, SQLException {
        if (receipt.serverLeaseId == null) return Optional.empty();
        if (receiverLease != receipt.lease) {
            receiverLease = receipt.lease;
            receiverId = UUID.randomUUID().toString();
        }
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("receiverId", receiverId);
        if (frontendReady) request.put("frontendReady", true);
        if (scope.getTargets().stream().anyMatch(target -> target.getOperation().isPackagePublication())) {
            request.put("previousPackageDeleteReady", true);
        }
        if (frontendReady || !readyBackendTargets.isEmpty()) request.put("previousPackageRollbackReady", true);
        if (databaseUpgradeReady) request.put("databaseUpgradeReady", true);
        if (!readyBackendTargets.isEmpty()) request.put("backendPackageReady", true);
        if (scope.getTargets().stream().anyMatch(target -> target.getOperation() == Operation.RELATIONS_ANALYSIS)) {
            request.put("relationAnalysisReady", true);
        }
        if (scope.getTargets().stream().anyMatch(target -> target.getOperation() == Operation.RELATIONS_SOURCE)) {
            request.put("relationSourceReady", true);
        }
        Optional<JsonNode> reply = connector.postContinuouslyLeased(receipt, MaintenanceOfferEndpoint.PATH, request,
                remainingNanos);
        if (!reply.isPresent()) return Optional.empty();
        MaintenanceDispatch dispatch = parse(reply.get(), receipt);
        BooleanSupplier eligible = () -> windowOpen.getAsBoolean() && remainingNanos.getAsLong() > 0
                && connector.isContinuous(receipt);
        if (dispatch == null || !connector.nodeId().equals(dispatch.getExecutorNodeId()) || !eligible.getAsBoolean()) {
            return Optional.empty();
        }
        Operation operation = dispatch.getOperation();
        Operation targetOperation = operation.isPreviousPackageRollback() ? operation.publicationForHistoryMutation() : operation;
        if (!scope.allows(dispatch) || (targetOperation.isBackendPublication()
                && !readyBackendTargets.getOrDefault(targetOperation, Collections.emptySet()).contains(dispatch.getResourceId()))
                || (operation.isPreviousPackageRollback() && targetOperation == Operation.FRONTEND_PUBLISH && !frontendReady)
                || (operation == Operation.DATABASE_UPGRADE && !databaseUpgradeReady)) {
            journal.refuseScopeMismatch(dispatch, eligible);
            return Optional.empty();
        }
        if (journal.recordOffer(dispatch, eligible) != NodeMaintenanceJournal.Acceptance.NEW) return Optional.empty();

        boolean granted = false;
        try {
            Optional<NodeConnector.LeaseReceipt> current = connector.currentLeaseReceipt();
            if (!current.isPresent() || current.get().lease != receipt.lease || !eligible.getAsBoolean()) {
                return Optional.empty();
            }
            request.put("taskId", dispatch.getTaskId()).put("dispatchId", dispatch.getDispatchId());
            Optional<JsonNode> authorization = connector.postContinuouslyLeased(current.get(), MaintenanceOfferEndpoint.PATH,
                    request, remainingNanos);
            if (!authorization.isPresent()) return Optional.empty();
            JsonNode permission = responseValue(authorization.get(), current.get());
            if (!permission.isBoolean()) throw new IOException("Invalid maintenance execution permission");
            if (!permission.booleanValue() || !journal.authorizeOffer(dispatch, eligible)) return Optional.empty();
            granted = true;
            return Optional.of(dispatch.withContinuousLease(receipt.lease.getGeneration()));
        } finally {
            if (!granted) journal.failUnstartedOffer(dispatch);
        }
    }

    private boolean canAccept(NodeConnector.LeaseReceipt receipt) {
        return windowOpen.getAsBoolean() && connector.isCurrent(receipt);
    }

    private static MaintenanceDispatch parse(JsonNode response, NodeConnector.LeaseReceipt receipt) throws IOException {
        JsonNode claim = responseValue(response, receipt);
        if (claim.isNull()) return null;
        boolean pinned = claim.has(SCOPE_FINGERPRINT);
        if (!claim.isObject() || !receipt.centerEpoch.equals(text(claim, "centerEpoch"))) {
            throw new IOException("Invalid maintenance dispatch response");
        }
        try {
            Operation operation = Operation.valueOf(text(claim, "operation"));
            boolean hasParameters = operation.hasParameters();
            if (claim.size() != 8 + (pinned ? 1 : 0) + (hasParameters ? 1 : 0)
                    || claim.has("update") != hasParameters) {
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

    private static JsonNode responseValue(JsonNode response, NodeConnector.LeaseReceipt receipt) throws IOException {
        if (!response.isObject() || response.size() != 2 || !response.has("claim")
                || number(response, "leaseSequence") != receipt.sequence) {
            throw new IOException("Invalid maintenance lease response");
        }
        return response.get("claim");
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
