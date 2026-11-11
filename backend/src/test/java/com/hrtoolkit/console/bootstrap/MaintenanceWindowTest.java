package com.hrtoolkit.console.bootstrap;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MaintenanceWindowTest {
    @Test void onlyAcceptedActivityExtendsIdleAndNeverPastTheAbsoluteDeadline() {
        AtomicLong clock = new AtomicLong();
        MaintenanceWindow window = new MaintenanceWindow(10, 4, 2, clock::get);
        assertThat(window.isOpen()).isFalse();
        assertThat(window.remainingNanos()).isZero();
        window.arm();
        clock.set(nanos(3));
        assertThat(window.recordAcceptedActivity()).isTrue();
        clock.set(nanos(6));
        assertThat(window.recordAcceptedActivity()).isTrue();
        clock.set(nanos(9));
        assertThat(window.recordAcceptedActivity()).isTrue();
        clock.set(nanos(10));
        assertThat(window.isOpen()).isFalse();
        assertThat(window.recordAcceptedActivity()).isFalse();
        assertThat(window.remainingNanos()).isEqualTo(nanos(2));
        clock.set(nanos(12));
        assertThat(window.remainingNanos()).isZero();
    }

    @Test void checkingTheWindowDoesNotRefreshIdleAndLateObservationDoesNotExtendDrain() {
        AtomicLong clock = new AtomicLong();
        MaintenanceWindow window = new MaintenanceWindow(20, 3, 2, clock::get);
        window.arm();
        clock.set(nanos(1));
        assertThat(window.isOpen()).isTrue();
        assertThat(window.remainingNanos()).isEqualTo(nanos(4));
        clock.set(nanos(2));
        assertThat(window.isOpen()).isTrue();
        clock.set(nanos(4));
        assertThat(window.isOpen()).isFalse();
        assertThat(window.recordAcceptedActivity()).isFalse();
        assertThat(window.remainingNanos()).isEqualTo(nanos(1));
        clock.set(nanos(5));
        assertThat(window.remainingNanos()).isZero();
    }

    private static long nanos(long seconds) { return TimeUnit.SECONDS.toNanos(seconds); }
}
