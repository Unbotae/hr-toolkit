package com.hrtoolkit.console.platform.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import java.time.Duration;

@EnabledOnOs(OS.LINUX)
class LinuxAnchoredLogFileTest {
    @TempDir Path directory;
    @Test void actualOpenedFileMustMatchOriginalIdentityAndFifoCannotBlockOpen() throws Exception {
        Path original = directory.resolve("original.log"); Files.write(original, new byte[]{1,2,3});
        Object fileKey = Files.readAttributes(original, BasicFileAttributes.class).fileKey();
        Path pipe = directory.resolve("pipe");
        assertThat(new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor()).isZero();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            SecureDirectoryStream<Path> anchor = (SecureDirectoryStream<Path>)stream;
            assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                    assertThatThrownBy(() -> LinuxAnchoredLogFile.read(anchor, pipe.getFileName(), fileKey, 0, 4096))
                            .isInstanceOf(java.io.IOException.class));
            Path other = directory.resolve("other.log"); Files.write(other, new byte[]{9,9});
            assertThatThrownBy(() -> LinuxAnchoredLogFile.read(anchor, other.getFileName(), fileKey, 0, 4096))
                    .isInstanceOf(java.io.IOException.class);
        }
    }
}
