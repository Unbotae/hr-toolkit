package com.hrtoolkit.console.features.notifications;

public final class ResourceAlertThresholds {
    private final Threshold cpu;
    private final Threshold memory;
    private final Threshold disk;

    public ResourceAlertThresholds(Threshold cpu, Threshold memory, Threshold disk) {
        this.cpu = required(cpu);
        this.memory = required(memory);
        this.disk = required(disk);
    }

    public static ResourceAlertThresholds defaults() {
        return new ResourceAlertThresholds(new Threshold(80.0d, 95.0d),
                new Threshold(80.0d, 95.0d), new Threshold(80.0d, 90.0d));
    }

    private static Threshold required(Threshold threshold) {
        if (threshold == null) throw new IllegalArgumentException("资源阈值不能为空");
        return threshold;
    }

    public Threshold getCpu() { return cpu; }
    public Threshold getMemory() { return memory; }
    public Threshold getDisk() { return disk; }

    public static final class Threshold {
        private final double reminder;
        private final double warning;

        public Threshold(double reminder, double warning) {
            if (reminder < 0.0d || warning > 100.0d || reminder >= warning) {
                throw new IllegalArgumentException("提醒阈值必须低于警告阈值");
            }
            this.reminder = reminder;
            this.warning = warning;
        }

        public double getReminder() { return reminder; }
        public double getWarning() { return warning; }
    }
}
