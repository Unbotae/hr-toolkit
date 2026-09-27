package com.hrtoolkit.console.features.logs;

public final class LogCleanupRule {
    private boolean enabled;
    private int retentionDays;
    private String dailyTime;

    public LogCleanupRule() { }

    public LogCleanupRule(boolean enabled, int retentionDays, String dailyTime) {
        this.enabled = enabled;
        this.retentionDays = retentionDays;
        this.dailyTime = dailyTime;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getRetentionDays() { return retentionDays; }
    public void setRetentionDays(int retentionDays) { this.retentionDays = retentionDays; }
    public String getDailyTime() { return dailyTime; }
    public void setDailyTime(String dailyTime) { this.dailyTime = dailyTime; }
}
