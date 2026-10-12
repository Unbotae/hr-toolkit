package com.hrtoolkit.console.features.initialization;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatCode;

class TerminalAvailabilityProbeTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void verifiesAnInteractiveShellThroughItsPty() {
        assertThatCode(() -> TerminalAvailabilityProbe.verify(temporaryDirectory))
                .doesNotThrowAnyException();
    }
}
