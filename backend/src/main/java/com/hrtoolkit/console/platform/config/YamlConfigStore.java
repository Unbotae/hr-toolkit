package com.hrtoolkit.console.platform.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;

public final class YamlConfigStore {
    private final Path configPath;
    private final ObjectMapper mapper;

    public YamlConfigStore(Path configPath) {
        this.configPath = configPath.toAbsolutePath().normalize();
        this.mapper = new ObjectMapper(new YAMLFactory());
    }

    public synchronized ToolkitConfig load() throws IOException {
        try {
            ToolkitConfig config = mapper.readValue(configPath.toFile(), ToolkitConfig.class);
            if (config == null) config = new ToolkitConfig();
            if (config.getInstanceId() == null || config.getInstanceId().trim().isEmpty()) {
                config.setInstanceId(java.util.UUID.nameUUIDFromBytes(configPath.toString()
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
            }
            return config;
        } catch (IOException exception) {
            throw new IOException("无法读取配置文件 " + configPath + "。请修复该文件，或从 "
                    + backupPath() + " 恢复最后一个有效版本。原始错误：" + exception.getMessage(), exception);
        }
    }

    public synchronized void save(ToolkitConfig config) throws IOException {
        Path parent = configPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        backupCurrentConfigurationIfValid();
        Path temporary = configPath.resolveSibling(configPath.getFileName().toString() + ".tmp");
        mapper.writeValue(temporary.toFile(), config);
        applyPrivatePermissions(temporary);
        try {
            Files.move(temporary, configPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporary, configPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void backupCurrentConfigurationIfValid() throws IOException {
        if (!Files.isRegularFile(configPath)) return;
        ToolkitConfig current;
        try {
            current = mapper.readValue(configPath.toFile(), ToolkitConfig.class);
        } catch (IOException ignored) {
            // Preserve the last valid backup when the active file was edited into an invalid state.
            return;
        }
        if (current != null) {
            Files.copy(configPath, backupPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.COPY_ATTRIBUTES);
            applyPrivatePermissions(backupPath());
        }
    }

    private Path backupPath() {
        return configPath.resolveSibling(configPath.getFileName().toString() + ".bak");
    }

    private void applyPrivatePermissions(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Windows and non-POSIX file systems rely on their native ACLs.
        }
    }
}
