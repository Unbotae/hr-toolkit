package com.hrtoolkit.console.features.metrics;

public enum MetricRange {
    SIXTY_SECONDS("60s", 60_000L, 0L, 15_000L),
    TEN_MINUTES("10m", 600_000L, 0L, 15_000L),
    ONE_HOUR("1h", 3_600_000L, 60_000L, 150_000L),
    TWENTY_FOUR_HOURS("24h", 86_400_000L, 300_000L, 750_000L);

    private final String value;
    private final long durationMillis;
    private final long bucketMillis;
    private final long gapThresholdMillis;

    MetricRange(String value, long durationMillis, long bucketMillis, long gapThresholdMillis) {
        this.value = value;
        this.durationMillis = durationMillis;
        this.bucketMillis = bucketMillis;
        this.gapThresholdMillis = gapThresholdMillis;
    }

    public String getValue() { return value; }
    public long getDurationMillis() { return durationMillis; }
    public long getBucketMillis() { return bucketMillis; }
    public long getGapThresholdMillis() { return gapThresholdMillis; }

    public static MetricRange parse(String value) {
        for (MetricRange range : values()) {
            if (range.value.equalsIgnoreCase(value)) {
                return range;
            }
        }
        throw new IllegalArgumentException("不支持的资源时间范围");
    }
}
