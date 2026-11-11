package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Locally provisioned target inventory. It carries no path or secret from the center. */
public final class MaintenanceNodeScope {
    private final String nodeId;
    private final long revision;
    private final List<ExecutionTarget> targets;
    private final Map<String, String> resources = new HashMap<>();

    public MaintenanceNodeScope(String nodeId, long revision, List<ExecutionTarget> targets) {
        this.nodeId = MaintenanceTaskRequest.identifier(nodeId);
        if (revision < 1 || targets == null || targets.size() > 256) {
            throw new IllegalArgumentException("Invalid local maintenance target inventory");
        }
        this.revision = revision;
        this.targets = Collections.unmodifiableList(new ArrayList<>(targets));
        for (ExecutionTarget target : this.targets) {
            if (target == null || resources.putIfAbsent(key(target.targetId, target.operation), target.resourceId) != null) {
                throw new IllegalArgumentException("Invalid or duplicate local maintenance target");
            }
        }
    }

    public String getNodeId() { return nodeId; }
    public long getRevision() { return revision; }
    public List<ExecutionTarget> getTargets() { return targets; }

    public boolean allows(MaintenanceDispatch dispatch) {
        return nodeId.equals(dispatch.getExecutorNodeId()) && revision == dispatch.getExecutorRevision()
                && dispatch.getResourceId().equals(resources.get(
                        key(dispatch.getExecutorTargetId(), dispatch.getOperation())));
    }

    private static String key(String target, MaintenanceTaskRequest.Operation operation) {
        return target + ":" + operation.name();
    }
}
