package com.hrtoolkit.console.platform.maintenance;

import java.util.Objects;

/** Bounded terminal evidence for the fixed relation overview operation. */
public final class MaintenanceResult {
    public static final int MAX_TABLES = 50000;

    public enum Outcome { SUCCEEDED, FAILED_SAFE, UNKNOWN }

    private final String taskId;
    private final String dispatchId;
    private final Outcome outcome;
    private final Integer tableCount;

    public MaintenanceResult(String taskId, String dispatchId, Outcome outcome, Integer tableCount) {
        this.taskId = MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        this.dispatchId = MaintenanceDispatch.canonicalUuid(dispatchId, "dispatch ID");
        this.outcome = Objects.requireNonNull(outcome, "outcome");
        if (outcome == Outcome.SUCCEEDED ? tableCount == null || tableCount < 0 || tableCount > MAX_TABLES
                : tableCount != null) {
            throw new IllegalArgumentException("Invalid maintenance result payload");
        }
        this.tableCount = tableCount;
    }

    public String getTaskId() { return taskId; }
    public String getDispatchId() { return dispatchId; }
    public Outcome getOutcome() { return outcome; }
    public Integer getTableCount() { return tableCount; }

    @Override public boolean equals(Object other) {
        if (!(other instanceof MaintenanceResult)) return false;
        MaintenanceResult result = (MaintenanceResult) other;
        return taskId.equals(result.taskId) && dispatchId.equals(result.dispatchId) && outcome == result.outcome
                && Objects.equals(tableCount, result.tableCount);
    }

    @Override public int hashCode() {
        return Objects.hash(taskId, dispatchId, outcome, tableCount);
    }
}
