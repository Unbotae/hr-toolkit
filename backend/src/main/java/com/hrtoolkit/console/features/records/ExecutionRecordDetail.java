package com.hrtoolkit.console.features.records;

public final class ExecutionRecordDetail {
    private final ExecutionRecord record;
    private final String log;
    public ExecutionRecordDetail(ExecutionRecord record, String log) { this.record = record; this.log = log; }
    public ExecutionRecord getRecord() { return record; }
    public String getLog() { return log; }
}
