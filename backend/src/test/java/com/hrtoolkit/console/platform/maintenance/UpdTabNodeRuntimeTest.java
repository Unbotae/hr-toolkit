package com.hrtoolkit.console.platform.maintenance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UpdTabNodeRuntimeTest {
    @TempDir Path work;

    @Test
    void constructsAFixedDamengCommandWithoutCredentialsOrWildcardClasspath() {
        Path runtime = work.resolve("runtime");
        ProcessBuilder command = new UpdTabNodeRuntime(runtime).command(work,
                work.resolve("release.pkg"), LocalDateTime.of(2026, 11, 1, 0, 0),
                LocalDateTime.of(2026, 11, 14, 23, 59), false);
        assertThat(command.command()).containsSubsequence("com.longshine.updtab.UpdTabRunner",
                "--db", work.resolve("release.pkg").toString(),
                "--config", work.resolve("runner-database.json").toString(),
                "--type", "dm", "--begin", "2026-11-01 00:00:00", "--end", "2026-11-14 23:59:00",
                "--ignore-existing-object-errors", "--continue-on-error");
        assertThat(command.command().get(3)).doesNotContain("*", "kingbase", "mysql");
        assertThat(command.environment()).isEmpty();
    }

    @Test
    void rejectsMissingRuntimeBeforeStartingAnUpgrade() {
        assertThatThrownBy(() -> new UpdTabNodeRuntime(work.resolve("missing")).verifyRuntime())
                .isInstanceOf(IOException.class);
    }
}
