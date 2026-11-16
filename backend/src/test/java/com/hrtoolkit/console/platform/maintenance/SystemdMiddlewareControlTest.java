package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SystemdMiddlewareControlTest {
    @Test void requiresAllProcessUidsToMatchAnUnprivilegedUid() {
        assertThat(SystemdMiddlewareControl.hasOnlyExpectedUid("Uid:\t1001\t1001\t1001\t1001", 1001)).isTrue();
        assertThat(SystemdMiddlewareControl.hasOnlyExpectedUid("Uid:\t0\t0\t0\t0", 0)).isFalse();
        assertThat(SystemdMiddlewareControl.hasOnlyExpectedUid("Uid:\t1001\t1001\t0\t1001", 1001)).isFalse();
        assertThat(SystemdMiddlewareControl.hasOnlyExpectedUid("Uid:\t1001\t1001", 1001)).isFalse();
    }

    @Test void parsesOnlyOnePositiveMainPid() {
        assertThat(SystemdMiddlewareControl.parseMainPid("123\n")).isEqualTo(123);
        for (String value : Arrays.asList("", "0\n", "-1", "1 2", "1\n2", "MainPID=4", "2147483648")) {
            assertThat(SystemdMiddlewareControl.parseMainPid(value)).isZero();
        }
    }

    @Test void invokesOnlyTheProvisionedUnitWithTheFixedVerb() {
        SystemdMiddlewareControl control = new SystemdMiddlewareControl(
                Paths.get("/usr/bin/systemctl").toAbsolutePath(), "hr2-tomcat.service", Duration.ofSeconds(30),
                (command, timeout) -> {
                    assertThat(command).containsExactly(Paths.get("/usr/bin/systemctl").toAbsolutePath().toString(),
                            "--no-ask-password", "restart", "--", "hr2-tomcat.service");
                    assertThat(timeout).isEqualTo(Duration.ofSeconds(30));
                    return 0;
                });
        assertThat(control.execute(SystemdMiddlewareControl.Action.RESTART, () -> true))
                .isEqualTo(SystemdMiddlewareControl.Outcome.COMPLETED);
    }

    @Test void rejectsPatternsOptionsTemplatesAndPathsAtProvisioning() {
        for (String unit : Arrays.asList("-other.service", "*.service", "other.socket", "hr other.service",
                "../other.service", "a.service\nother.service", "a@.service", "a\\x20b.service")) {
            assertThatThrownBy(() -> controller(unit, (command, timeout) -> 0))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void expiredAdmissionNeverStartsTheCommand() {
        AtomicInteger starts = new AtomicInteger();
        SystemdMiddlewareControl control = controller("hr2-tomcat.service", (command, timeout) -> starts.incrementAndGet());
        assertThat(control.execute(SystemdMiddlewareControl.Action.START, () -> false))
                .isEqualTo(SystemdMiddlewareControl.Outcome.NOT_STARTED);
        assertThat(starts).hasValue(0);
    }

    @Test void launchFailureDiffersFromAnUncertainResultAfterLaunch() {
        assertThat(controller("hr2-tomcat.service", (command, timeout) -> { throw new IOException(); })
                .execute(SystemdMiddlewareControl.Action.STOP, () -> true))
                .isEqualTo(SystemdMiddlewareControl.Outcome.NOT_STARTED);
        for (Integer exitCode : Arrays.asList(1, null)) {
            assertThat(controller("hr2-tomcat.service", (command, timeout) -> exitCode)
                    .execute(SystemdMiddlewareControl.Action.STOP, () -> true))
                    .isEqualTo(SystemdMiddlewareControl.Outcome.UNKNOWN);
        }
    }

    @Test void interruptionPreservesInterruptAndLeavesResultUnknown() {
        try {
            assertThat(controller("hr2-tomcat.service", (command, timeout) -> { throw new InterruptedException(); })
                    .execute(SystemdMiddlewareControl.Action.RESTART, () -> true))
                    .isEqualTo(SystemdMiddlewareControl.Outcome.UNKNOWN);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private static SystemdMiddlewareControl controller(String unit, SystemdMiddlewareControl.CommandRunner runner) {
        return new SystemdMiddlewareControl(Paths.get("/usr/bin/systemctl").toAbsolutePath(), unit,
                Duration.ofSeconds(10), runner);
    }
}
