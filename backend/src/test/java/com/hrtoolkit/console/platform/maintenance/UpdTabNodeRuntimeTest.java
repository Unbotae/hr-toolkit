package com.hrtoolkit.console.platform.maintenance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UpdTabNodeRuntimeTest {
    @TempDir Path work;

    @Test
    void removesOnlyTheTaskCopyEvenWhenStagingExceedsTheDeclaredSize() throws IOException {
        Path source = Files.write(work.resolve("original.pkg"), new byte[]{1, 2, 3});
        Path job = Files.createDirectory(work.resolve("job"));
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(job).supportsFileAttributeView("posix"));
        assertThatThrownBy(() -> UpdTabNodeRuntime.withStagedRelease(source, job, 2, () -> true, file -> 0, () -> true))
                .isInstanceOf(IOException.class);
        assertThat(job.resolve("UpdTabSql.db")).doesNotExist();
        assertThat(UpdTabNodeRuntime.withStagedRelease(source, job, 3, () -> true, file -> {
            assertThat(Files.readAllBytes(file)).containsExactly((byte) 1, (byte) 2, (byte) 3);
            Files.write(job.resolve("updtab.exit"), new byte[]{'0'});
            return 0;
        }, () -> true)).isZero();
        assertThat(job.resolve("UpdTabSql.db")).doesNotExist();
        assertThat(job.resolve("updtab.exit")).exists();
        assertThat(Files.readAllBytes(source)).containsExactly((byte) 1, (byte) 2, (byte) 3);
        assertThatThrownBy(() -> UpdTabNodeRuntime.withStagedRelease(source, job, 3, () -> true, file -> {
            throw new IOException("Outcome unknown");
        }, () -> false)).hasMessage("Outcome unknown");
        assertThat(job.resolve("UpdTabSql.db")).exists();
    }

    @Test
    void retainsABoundedPrefixAndConsumesTheRestOfTheOutput() throws IOException {
        byte[] bytes = "abcdefghijkl".getBytes(StandardCharsets.US_ASCII);
        java.io.ByteArrayInputStream input = new java.io.ByteArrayInputStream(bytes);
        Path log = work.resolve("output");
        try (java.nio.channels.FileChannel output = java.nio.channels.FileChannel.open(log,
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)) {
            UpdTabNodeRuntime.captureOutput(input, output, 5);
        }
        assertThat(input.available()).isZero();
        assertThat(new String(Files.readAllBytes(log), StandardCharsets.US_ASCII))
                .startsWith("abcde").contains("truncated").doesNotContain("fghijkl");
    }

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

    @Test
    void checksClaimedReleaseSizeDigestAndEligibilityBeforeExecution() throws IOException {
        Path release = Files.write(work.resolve("release.pkg"), "abc".getBytes(StandardCharsets.US_ASCII));
        String digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        UpdTabNodeRuntime.verifyRelease(release, 3, digest, () -> true);
        assertThatThrownBy(() -> UpdTabNodeRuntime.verifyRelease(release, 2, digest, () -> true))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> UpdTabNodeRuntime.verifyRelease(release, 3, digest, () -> false))
                .isInstanceOf(IOException.class);
        Files.write(release, "abd".getBytes(StandardCharsets.US_ASCII));
        assertThatThrownBy(() -> UpdTabNodeRuntime.verifyRelease(release, 3, digest, () -> true))
                .isInstanceOf(IOException.class);
    }
}
