package com.hrtoolkit.console.features.records;

public final class ExecutionStep {
    private String name;
    private String status;
    private String occurredAt;
    private String message;

    public ExecutionStep() { }
    public ExecutionStep(String name, String status, String occurredAt, String message) {
        this.name = name; this.status = status; this.occurredAt = occurredAt; this.message = message;
    }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getOccurredAt() { return occurredAt; }
    public void setOccurredAt(String occurredAt) { this.occurredAt = occurredAt; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
}
