package com.hrtoolkit.console.bootstrap;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One process window. Observation never extends it, and drain cannot return to admission. */
final class MaintenanceWindow {
    private final long duration;
    private final long idle;
    private final long grace;
    private final LongSupplier nanoTime;
    private boolean armed;
    private boolean draining;
    private long started;
    private long activity;
    private long drainStart;

    MaintenanceWindow(long durationSeconds, long idleSeconds, long graceSeconds, LongSupplier nanoTime) {
        if (durationSeconds < 1 || durationSeconds > 14400 || idleSeconds < 1 || idleSeconds > 14400
                || graceSeconds < 1 || graceSeconds > 60) {
            throw new IllegalArgumentException("Invalid maintenance window duration");
        }
        duration = TimeUnit.SECONDS.toNanos(durationSeconds);
        idle = TimeUnit.SECONDS.toNanos(idleSeconds);
        grace = TimeUnit.SECONDS.toNanos(graceSeconds);
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    synchronized void arm() {
        if (armed) throw new IllegalStateException("Maintenance window already started");
        started = activity = nanoTime.getAsLong();
        armed = true;
    }

    synchronized boolean isOpen() {
        return armed && admissionRemaining(nanoTime.getAsLong()) > 0;
    }

    synchronized boolean recordAcceptedActivity() {
        long now = nanoTime.getAsLong();
        if (!armed || admissionRemaining(now) <= 0) return false;
        activity = now;
        return true;
    }

    synchronized long remainingNanos() {
        if (!armed) return 0;
        long now = nanoTime.getAsLong();
        long remaining = admissionRemaining(now);
        return draining ? Math.max(0, grace - (now - drainStart)) : remaining + grace;
    }

    private long admissionRemaining(long now) {
        if (draining) return 0;
        long remaining = Math.min(duration - (now - started), idle - (now - activity));
        if (remaining > 0) return remaining;
        drainStart = now + remaining;
        draining = true;
        return 0;
    }
}
