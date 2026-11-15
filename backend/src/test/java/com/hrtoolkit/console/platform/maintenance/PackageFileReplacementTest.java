package com.hrtoolkit.console.platform.maintenance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PackageFileReplacementTest {
    @TempDir Path directory;

    @Test
    void publishesBytesWithoutLeavingAStagedFile() throws IOException {
        Path source = Files.write(directory.resolve("upload"), new byte[]{2, 3});
        Path target = Files.write(directory.resolve("longshine.war"), new byte[]{1});

        try (PackageFileReplacement replacement = PackageFileReplacement.prepare(source, target)) {
            assertThat(Files.readAllBytes(target)).containsExactly(1);
            replacement.publish();
        }

        assertThat(Files.readAllBytes(target)).containsExactly(2, 3);
        assertThat(Files.readAllBytes(source)).containsExactly(2, 3);
        try (Stream<Path> paths = Files.list(directory)) {
            assertThat(paths).containsExactlyInAnyOrder(source, target);
        }
    }

    @Test
    void refusesAnExistingNonFileTarget() throws IOException {
        Path source = Files.write(directory.resolve("upload"), new byte[]{2});
        Path target = Files.createDirectory(directory.resolve("interface.jar"));

        assertThatThrownBy(() -> PackageFileReplacement.prepare(source, target))
                .isInstanceOf(IOException.class);
        assertThat(Files.isDirectory(target)).isTrue();
    }

    @Test
    void missingSourceLeavesTheCurrentPackageIntact() throws IOException {
        Path target = Files.write(directory.resolve("longshine.war"), new byte[]{1});

        assertThatThrownBy(() -> PackageFileReplacement.prepare(directory.resolve("missing"), target))
                .isInstanceOf(IOException.class);
        assertThat(Files.readAllBytes(target)).containsExactly(1);
    }
}
