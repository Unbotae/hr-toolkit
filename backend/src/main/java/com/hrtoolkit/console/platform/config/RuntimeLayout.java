package com.hrtoolkit.console.platform.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class RuntimeLayout {
    private static final String DEFAULT_CONFIG =
            "version: 1\n" +
            "login:\n" +
            "  username: admin\n" +
            "  password: admin\n" +
            "initializationState: UNINITIALIZED\n" +
            "sessionIdleMinutes: 30\n";

    private final Path configPath;
    private final List<Path> requiredDirectories;

    public RuntimeLayout(Path configPath, Path workDirectory) {
        this.configPath = configPath.toAbsolutePath().normalize();
        Path work = workDirectory.toAbsolutePath().normalize();
        Path parent = this.configPath.getParent();
        this.requiredDirectories = Collections.unmodifiableList(Arrays.asList(
                work,
                work.resolve("metrics"),
                work.resolve("operations"),
                work.resolve("uploads"),
                work.resolve("backups"),
                work.resolve("packages"),
                work.resolve("temp"),
                work.resolve("state"),
                parent.resolve("logs")
        ));
    }

    public void initialize() throws IOException {
        Path parent = configPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        for (Path directory : requiredDirectories) {
            Files.createDirectories(directory);
        }
        if (YamlConfigStore.isVault(configPath)) {
            new YamlConfigStore(configPath).initializeVault();
            return;
        }
        if (!Files.exists(configPath)) {
            Path temporary = configPath.resolveSibling(configPath.getFileName().toString() + ".tmp");
            Files.write(temporary, (DEFAULT_CONFIG + "instanceId: "
                    + java.util.UUID.randomUUID().toString() + "\n").getBytes(StandardCharsets.UTF_8));
            try {
                Files.setPosixFilePermissions(temporary, EnumSet.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // Windows and non-POSIX file systems rely on their native ACLs.
            }
            try {
                Files.move(temporary, configPath, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, configPath);
            }
        }
    }

    public List<Path> requiredDirectories() {
        return requiredDirectories;
    }
}
