package com.hrtoolkit.console.platform.maintenance;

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

    public MaintenanceDispatch(String taskId, String dispatchId, String executorNodeId, long executorRevision,
                               String executorTargetId, String resourceId, Operation operation, String centerEpoch,
                               long leaseSequence) {
        this.taskId = canonicalUuid(taskId, "task ID");
        this.dispatchId = canonicalUuid(dispatchId, "dispatch ID");
        this.executorNodeId = MaintenanceTaskRequest.identifier(executorNodeId);
        if (executorRevision < 1) throw new IllegalArgumentException("Invalid executor revision");
        this.executorRevision = executorRevision;
        this.executorTargetId = MaintenanceTaskRequest.identifier(executorTargetId);
        this.resourceId = MaintenanceTaskRequest.identifier(resourceId);
        if (operation != Operation.RELATIONS_OVERVIEW) throw new IllegalArgumentException("Unsupported maintenance operation");
        this.operation = operation;
        this.centerEpoch = canonicalUuid(centerEpoch, "center epoch");
        if (leaseSequence < 1) throw new IllegalArgumentException("Invalid lease sequence");
        this.leaseSequence = leaseSequence;
    }

    private static String canonicalUuid(String value, String field) {
        if (value == null || value.length() != 36 || !UUID.fromString(value).toString().equals(value)) {
            throw new IllegalArgumentException("Invalid " + field);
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
}
