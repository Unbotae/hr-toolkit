package com.hrtoolkit.console.platform.center;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class RegisteredTerminalsTest {
    @Test void cancelsOnlyTargetAccountAndRetainsUnconfirmedClosures() {
        RegisteredTerminals registry = new RegisteredTerminals();
        AtomicInteger other = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        registry.register("alice", "shell-a", () -> { closed.incrementAndGet(); return true; });
        registry.register("alice", "shell-b", () -> false);
        registry.register("bob", "shell-c", () -> { other.incrementAndGet(); return true; });
        assertThatThrownBy(() -> registry.cancelForAccount("alice")).isInstanceOf(IllegalStateException.class);
        assertThat(closed.get()).isEqualTo(1);
        assertThat(other.get()).isZero();
        registry.unregister("alice", "shell-b");
        registry.cancelForAccount("alice");
        assertThat(closed.get()).isEqualTo(1);
        registry.cancelForAccount("bob");
        assertThat(other.get()).isEqualTo(1);
    }
}
