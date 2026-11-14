package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;

import java.util.UUID;

/** Immutable dispatch issued to a specific maintenance executor and lease. */
public final class MaintenanceDispatch {

    private final String taskId;
    private final String dispatchId;
    private final String executorNodeId;
    private final long executorRevision;
    private final String executorTargetId;
    private final String resourceId;
    private final Operation operation;
    private final String centerEpoch;
    private final long leaseSequence;
    private final long leaseGeneration;
    private final String scopeFingerprint;
    private final ObjectNode update;

    public MaintenanceDispatch(String taskId, String dispatchId, String executorNodeId, long executorRevision,
                               String executorTargetId, String resourceId, Operation operation, String centerEpoch,
                               long leaseSequence) {
        this(taskId, dispatchId, executorNodeId, executorRevision, executorTargetId, resourceId, operation,
                centerEpoch, leaseSequence, null);
    }

    public MaintenanceDispatch(String taskId, String dispatchId, String executorNodeId, long executorRevision,
                               String executorTargetId, String resourceId, Operation operation, String centerEpoch,
                               long leaseSequence, String scopeFingerprint) {
        this(taskId, dispatchId, executorNodeId, executorRevision, executorTargetId, resourceId, operation,
                centerEpoch, leaseSequence, scopeFingerprint, null);
    }

    public MaintenanceDispatch(String taskId, String dispatchId, String executorNodeId, long executorRevision,
                               String executorTargetId, String resourceId, Operation operation, String centerEpoch,
                               long leaseSequence, String scopeFingerprint, JsonNode update) {
        this(taskId, dispatchId, executorNodeId, executorRevision, executorTargetId, resourceId, operation,
                centerEpoch, leaseSequence, scopeFingerprint, update, 0);
    }

    private MaintenanceDispatch(String taskId, String dispatchId, String executorNodeId, long executorRevision,
                                String executorTargetId, String resourceId, Operation operation, String centerEpoch,
                                long leaseSequence, String scopeFingerprint, JsonNode update, long leaseGeneration) {
        this.taskId = canonicalUuid(taskId, "task ID");
        this.dispatchId = canonicalUuid(dispatchId, "dispatch ID");
        this.executorNodeId = MaintenanceTaskRequest.identifier(executorNodeId);
        if (executorRevision < 1) throw new IllegalArgumentException("Invalid executor revision");
        this.executorRevision = executorRevision;
        this.executorTargetId = MaintenanceTaskRequest.identifier(executorTargetId);
        this.resourceId = MaintenanceTaskRequest.identifier(resourceId);
        if (operation == null) throw new IllegalArgumentException("Missing maintenance operation");
        this.operation = operation;
        this.centerEpoch = canonicalUuid(centerEpoch, "center epoch");
        if (leaseSequence < 1) throw new IllegalArgumentException("Invalid lease sequence");
        this.leaseSequence = leaseSequence;
        this.leaseGeneration = leaseGeneration;
        this.scopeFingerprint = canonicalScopeFingerprint(scopeFingerprint);
        if (operation.requiresScopeFingerprint() && this.scopeFingerprint == null) {
            throw new IllegalArgumentException("Maintenance dispatch requires a bound scope");
        }
        this.update = MaintenanceTaskRequest.canonicalUpdate(operation, update);
    }

    /** Adds the local continuity proof after the center grants execution. */
    public MaintenanceDispatch withContinuousLease(long generation) {
        if (generation < 1 || leaseGeneration != 0) throw new IllegalArgumentException("Invalid local lease generation");
        return new MaintenanceDispatch(taskId, dispatchId, executorNodeId, executorRevision, executorTargetId,
                resourceId, operation, centerEpoch, leaseSequence, scopeFingerprint, update, generation);
    }

    static String canonicalUuid(String value, String field) {
        if (value == null || value.length() != 36 || !UUID.fromString(value).toString().equals(value)) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value;
    }

    static String canonicalScopeFingerprint(String value) {
        if (value != null && !MaintenanceTargets.isScopeFingerprint(value)) {
            throw new IllegalArgumentException("Invalid maintenance scope fingerprint");
        }
        return value;
    }

    public String getTaskId() { return taskId; }
    public String getDispatchId() { return dispatchId; }
    public String getExecutorNodeId() { return executorNodeId; }
    public long getExecutorRevision() { return executorRevision; }
    public String getExecutorTargetId() { return executorTargetId; }
    public String getResourceId() { return resourceId; }
    public Operation getOperation() { return operation; }
    public String getCenterEpoch() { return centerEpoch; }
    public long getLeaseSequence() { return leaseSequence; }
    public long getLeaseGeneration() { return leaseGeneration; }
    public String getScopeFingerprint() { return scopeFingerprint; }
    public ObjectNode getUpdate() { return update == null ? null : update.deepCopy(); }
}
