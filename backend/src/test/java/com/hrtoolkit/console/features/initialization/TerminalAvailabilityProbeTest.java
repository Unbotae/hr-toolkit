package com.hrtoolkit.console.features.initialization;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class TerminalAvailabilityProbeTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void inputEchoAloneCannotSatisfyTheExecutionProbe() throws Exception {
        String nonce = "23abcd";
        String marker = "HR_TOOLKIT_" + nonce;
        for (boolean windows : new boolean[] { false, true }) {
            String echo = TerminalAvailabilityProbe.command(nonce, windows);
            assertThat(TerminalAvailabilityProbe.containsMarker(stream(echo), marker)).isFalse();
            assertThat(TerminalAvailabilityProbe.containsMarker(stream(echo + marker + "\r\n"), marker)).isTrue();
        }
    }

    private static ByteArrayInputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void verifiesAnInteractiveShellThroughItsPty() {
        assertThatCode(() -> TerminalAvailabilityProbe.verify(temporaryDirectory))
                .doesNotThrowAnyException();
    }
}
