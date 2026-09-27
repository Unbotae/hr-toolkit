package com.hrtoolkit.console.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeInstanceLockTest {
    @TempDir
    Path tempDir;

    @Test
    void rejectsAnotherProcessUsingTheSameWorkDirectoryAndAllowsRestartAfterRelease() throws Exception {
        RuntimeInstanceLock first = RuntimeInstanceLock.acquire(tempDir);
        try {
            assertThatThrownBy(() -> RuntimeInstanceLock.acquire(tempDir))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(tempDir.toAbsolutePath().normalize().toString())
                    .hasMessageContaining("正在使用");
        } finally {
            first.close();
        }

        try (RuntimeInstanceLock ignored = RuntimeInstanceLock.acquire(tempDir)) {
            // Reacquiring proves a clean shutdown releases the operating-system lock.
        }
    }
}
