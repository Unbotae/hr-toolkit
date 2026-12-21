package com.hrtoolkit.console.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class BundledCenterLauncherTest {
    @TempDir Path root;

    @Test void createsTheDefaultOnlyOnceAndPreservesTheInstallersPort() throws Exception {
        Path config = root.resolve("center.conf");
        byte[] defaults = "PORT=18080\n".getBytes(StandardCharsets.UTF_8);
        BundledCenterLauncher.configure(config, new ByteArrayInputStream(defaults));
        assertArrayEquals(defaults, Files.readAllBytes(config));
        byte[] custom = "PORT=90\n".getBytes(StandardCharsets.UTF_8);
        Files.write(config, custom);
        BundledCenterLauncher.configure(config, new ByteArrayInputStream(defaults));
        assertArrayEquals(custom, Files.readAllBytes(config));
    }

    @Test void refusesADirectoryInsteadOfConfiguration() {
        assertThrows(IOException.class, () -> BundledCenterLauncher.configure(root, new ByteArrayInputStream(new byte[0])));
    }
}
