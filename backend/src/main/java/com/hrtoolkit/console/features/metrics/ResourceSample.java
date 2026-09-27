package com.hrtoolkit.console.features.metrics;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public final class ResourceSample {
    private final long timestamp;
    private final Double cpuPercent;
    private final Double memoryPercent;
    private final Long memoryUsedBytes;
    private final Long memoryTotalBytes;
    private final String cpuError;
    private final String memoryError;

    @JsonCreator
    public ResourceSample(@JsonProperty("timestamp") long timestamp,
                          @JsonProperty("cpuPercent") Double cpuPercent,
                          @JsonProperty("memoryPercent") Double memoryPercent,
                          @JsonProperty("memoryUsedBytes") Long memoryUsedBytes,
                          @JsonProperty("memoryTotalBytes") Long memoryTotalBytes,
                          @JsonProperty("cpuError") String cpuError,
                          @JsonProperty("memoryError") String memoryError) {
        this.timestamp = timestamp;
        this.cpuPercent = cpuPercent;
        this.memoryPercent = memoryPercent;
        this.memoryUsedBytes = memoryUsedBytes;
        this.memoryTotalBytes = memoryTotalBytes;
        this.cpuError = cpuError;
        this.memoryError = memoryError;
    }

    public long getTimestamp() { return timestamp; }
    public Double getCpuPercent() { return cpuPercent; }
    public Double getMemoryPercent() { return memoryPercent; }
    public Long getMemoryUsedBytes() { return memoryUsedBytes; }
    public Long getMemoryTotalBytes() { return memoryTotalBytes; }
    public String getCpuError() { return cpuError; }
    public String getMemoryError() { return memoryError; }
}
