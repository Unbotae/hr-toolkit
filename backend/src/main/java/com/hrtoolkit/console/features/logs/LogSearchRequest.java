package com.hrtoolkit.console.features.logs;

public final class LogSearchRequest {
    private String type;
    private String dateFrom;
    private String dateTo;
    private String keyword;
    private boolean caseSensitive;
    private boolean exact;

    public LogSearchRequest() { }

    public LogSearchRequest(String type, String dateFrom, String dateTo, String keyword,
                            boolean caseSensitive, boolean exact) {
        this.type = type;
        this.dateFrom = dateFrom;
        this.dateTo = dateTo;
        this.keyword = keyword;
        this.caseSensitive = caseSensitive;
        this.exact = exact;
    }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public String getDateFrom() { return dateFrom; }
    public void setDateFrom(String dateFrom) { this.dateFrom = dateFrom; }
    public String getDateTo() { return dateTo; }
    public void setDateTo(String dateTo) { this.dateTo = dateTo; }
    public String getKeyword() { return keyword; }
    public void setKeyword(String keyword) { this.keyword = keyword; }
    public boolean isCaseSensitive() { return caseSensitive; }
    public void setCaseSensitive(boolean caseSensitive) { this.caseSensitive = caseSensitive; }
    public boolean isExact() { return exact; }
    public void setExact(boolean exact) { this.exact = exact; }
}
