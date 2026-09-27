package com.hrtoolkit.console.features.records;

public final class ExecutionRecordFilter {
    private final String from, to, module, operation, result, executor, keyword;
    private final int page, pageSize;
    public ExecutionRecordFilter(String from, String to, String module, String operation, String result,
                                 String executor, String keyword, int page, int pageSize) {
        this.from = from; this.to = to; this.module = module; this.operation = operation; this.result = result;
        this.executor = executor; this.keyword = keyword; this.page = Math.max(1, page);
        this.pageSize = Math.max(1, Math.min(100, pageSize));
    }
    public String getFrom() { return from; }
    public String getTo() { return to; }
    public String getModule() { return module; }
    public String getOperation() { return operation; }
    public String getResult() { return result; }
    public String getExecutor() { return executor; }
    public String getKeyword() { return keyword; }
    public int getPage() { return page; }
    public int getPageSize() { return pageSize; }
}
