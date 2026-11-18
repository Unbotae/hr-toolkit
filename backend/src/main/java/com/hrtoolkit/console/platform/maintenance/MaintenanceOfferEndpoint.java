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
    public static final int SOURCE_CHUNK_BYTES = 32768;
    public static final int SOURCE_BLOCK_BYTES = 256 * 1024;

    private final MaintenanceClaimStore store;
    private final BooleanSupplier windowOpen;
    private final BackupDownloadBroker downloads;
    private final MaintenancePackageStore packages;

    public MaintenanceOfferEndpoint(MaintenanceClaimStore store, BooleanSupplier windowOpen) {
        this(store, windowOpen, null);
    }

    MaintenanceOfferEndpoint(MaintenanceClaimStore store, BooleanSupplier windowOpen, BackupDownloadBroker downloads) {
        this(store, windowOpen, downloads, null);
    }

    public MaintenanceOfferEndpoint(MaintenanceClaimStore store, BooleanSupplier windowOpen, BackupDownloadBroker downloads,
                             MaintenancePackageStore packages) {
        this.downloads = downloads;
        this.packages = packages;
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
        BooleanSupplier eligible = () -> windowOpen.getAsBoolean() && leaseCurrent.getAsBoolean();
        if (payload.has("sourceOffset")) return sourceChunk(nodeId, centerEpoch, leaseId, payload, eligible);
        String receiver = id(payload, "receiverId");
        boolean advertisesFrontend = payload.has("frontendReady");
        if (advertisesFrontend && !BooleanNode.TRUE.equals(payload.get("frontendReady"))) {
            throw new IllegalArgumentException("Invalid frontend capability");
        }
        boolean frontendEnabled = packages != null && advertisesFrontend;
        boolean advertisesDatabaseUpgrade = payload.has("databaseUpgradeReady");
        if (advertisesDatabaseUpgrade && !BooleanNode.TRUE.equals(payload.get("databaseUpgradeReady"))) {
            throw new IllegalArgumentException("Invalid database upgrade capability");
        }
        boolean databaseUpgradeEnabled = packages != null && advertisesDatabaseUpgrade;
        boolean advertisesBackendPackage = payload.has("backendPackageReady");
        if (advertisesBackendPackage && !BooleanNode.TRUE.equals(payload.get("backendPackageReady"))) {
            throw new IllegalArgumentException("Invalid backend publication capability");
        }
        boolean backendPackageEnabled = packages != null && advertisesBackendPackage;
        boolean relationAnalysisEnabled = payload.has("relationAnalysisReady");
        if (relationAnalysisEnabled && !BooleanNode.TRUE.equals(payload.get("relationAnalysisReady"))) {
            throw new IllegalArgumentException("Invalid relation analysis capability");
        }
        boolean relationSourceEnabled = payload.has("relationSourceReady");
        if (relationSourceEnabled && !BooleanNode.TRUE.equals(payload.get("relationSourceReady"))) {
            throw new IllegalArgumentException("Invalid relation source capability");
        }
        boolean previousDeletionEnabled = payload.has("previousPackageDeleteReady");
        if (previousDeletionEnabled && !BooleanNode.TRUE.equals(payload.get("previousPackageDeleteReady"))) {
            throw new IllegalArgumentException("Invalid retained package deletion capability");
        }
        boolean previousRollbackEnabled = payload.has("previousPackageRollbackReady");
        if (previousRollbackEnabled && !BooleanNode.TRUE.equals(payload.get("previousPackageRollbackReady"))) {
            throw new IllegalArgumentException("Invalid retained package rollback capability");
        }
        int baseFields = 1 + (advertisesFrontend ? 1 : 0) + (advertisesDatabaseUpgrade ? 1 : 0)
                + (advertisesBackendPackage ? 1 : 0) + (relationAnalysisEnabled ? 1 : 0) + (relationSourceEnabled ? 1 : 0)
                + (previousDeletionEnabled ? 1 : 0) + (previousRollbackEnabled ? 1 : 0);
        if (payload.size() == baseFields) {
            if (!eligible.getAsBoolean()) return NullNode.getInstance();
            return store.offer(nodeId, centerEpoch, leaseId, receiver, eligible,
                            task -> downloads == null || downloads.isWaiting(task), frontendEnabled, databaseUpgradeEnabled,
                            backendPackageEnabled, relationAnalysisEnabled, relationSourceEnabled, previousDeletionEnabled, previousRollbackEnabled)
                    .<JsonNode>map(MaintenanceClaimStore.Claim::dispatchEnvelope)
                    .orElseGet(NullNode::getInstance);
        }
        if (payload.size() != baseFields + 2) throw new IllegalArgumentException("Invalid maintenance offer payload");
        String task = id(payload, "taskId");
        String dispatch = id(payload, "dispatchId");
        boolean[] stream = {false};
        boolean accepted = eligible.getAsBoolean()
                && store.authorize(nodeId, centerEpoch, leaseId, receiver, task, dispatch, eligible, claim -> {
                    if (claim.getOperation() == MaintenanceTaskRequest.Operation.FRONTEND_PUBLISH && !frontendEnabled) return false;
                    if (claim.getOperation() == MaintenanceTaskRequest.Operation.DATABASE_UPGRADE
                            && !databaseUpgradeEnabled) return false;
                    if (claim.getOperation().isBackendPublication() && !backendPackageEnabled) return false;
                    if (claim.getOperation() == MaintenanceTaskRequest.Operation.RELATIONS_ANALYSIS
                            && !relationAnalysisEnabled) return false;
                    if (claim.getOperation() == MaintenanceTaskRequest.Operation.RELATIONS_SOURCE
                            && !relationSourceEnabled) return false;
                    if (claim.getOperation().isPreviousPackageDeletion() && !previousDeletionEnabled) return false;
                    if (claim.getOperation().isPreviousPackageRollback() && !previousRollbackEnabled) return false;
                    stream[0] = downloads != null
                            && claim.getOperation() == MaintenanceTaskRequest.Operation.BACKUP_ARTIFACT_DOWNLOAD;
                    return !stream[0] || downloads.bind(claim.streamDispatch());
                });
        return BooleanNode.valueOf(accepted && (!stream[0] || downloads.activate(task, dispatch)));
    }

    private JsonNode sourceChunk(String nodeId, String epoch, String lease, JsonNode payload, BooleanSupplier eligible)
            throws SQLException {
        JsonNode offset = payload.path("sourceOffset");
        boolean largeBlock = payload.has("sourceBlockBytes");
        JsonNode requested = payload.path("sourceBlockBytes");
        int blockBytes = largeBlock ? SOURCE_BLOCK_BYTES : SOURCE_CHUNK_BYTES;
        if (payload.size() != (largeBlock ? 4 : 3)
                || (largeBlock && (!requested.isIntegralNumber() || !requested.canConvertToInt()
                    || requested.intValue() != SOURCE_BLOCK_BYTES))
                || !offset.isIntegralNumber() || !offset.canConvertToLong()
                || offset.longValue() < 0 || offset.longValue() % blockBytes != 0) {
            throw new IllegalArgumentException("Invalid maintenance source request");
        }
        String task = id(payload, "taskId");
        String dispatch = id(payload, "dispatchId");
        if (packages == null) return NullNode.getInstance();
        java.util.Optional<com.fasterxml.jackson.databind.node.ObjectNode> source =
                store.dispatchSource(nodeId, epoch, lease, task, dispatch, eligible);
        if (!source.isPresent()) return NullNode.getInstance();
        long start = offset.longValue();
        long size = source.get().path("sizeBytes").longValue();
        if (start >= size) return NullNode.getInstance();
        try {
            byte[] bytes = packages.readChunk(source.get().path("sha256").textValue(), size, start, blockBytes);
            return eligible.getAsBoolean() ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("offset", start).put("bytes", bytes) : NullNode.getInstance();
        } catch (java.io.IOException unavailable) {
            return NullNode.getInstance();
        }
    }

    private static String id(JsonNode value, String field) {
        return MaintenanceDispatch.canonicalUuid(value.path(field).textValue(), field);
    }
}
