package com.hrtoolkit.console.features.records;

import java.util.Collections;
import java.util.List;

public final class ExecutionRecordPage {
    private final List<ExecutionRecord> records;
    private final int total, page, pageSize;
    private final List<String> modules, operations, executors;
    public ExecutionRecordPage(List<ExecutionRecord> records, int total, int page, int pageSize,
                               List<String> modules, List<String> operations, List<String> executors) {
        this.records = Collections.unmodifiableList(records); this.total = total; this.page = page; this.pageSize = pageSize;
        this.modules = Collections.unmodifiableList(modules); this.operations = Collections.unmodifiableList(operations);
        this.executors = Collections.unmodifiableList(executors);
    }
    public List<ExecutionRecord> getRecords() { return records; }
    public int getTotal() { return total; }
    public int getPage() { return page; }
    public int getPageSize() { return pageSize; }
    public List<String> getModules() { return modules; }
    public List<String> getOperations() { return operations; }
    public List<String> getExecutors() { return executors; }
}
