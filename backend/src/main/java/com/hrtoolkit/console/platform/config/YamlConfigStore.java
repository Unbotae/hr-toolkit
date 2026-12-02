package com.hrtoolkit.console.platform.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.WeakHashMap;
import java.util.Map;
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
    private static final ObjectMapper JSON = new ObjectMapper();
    private final PrivateStore vault;
    private final Map<ToolkitConfig, JsonNode> originals = new WeakHashMap<>();

    public YamlConfigStore(Path configPath) {
        this.configPath = configPath.toAbsolutePath().normalize();
        this.vault = isVault(configPath) ? new PrivateStore(this.configPath) : null;
        this.mapper = new ObjectMapper(new YAMLFactory());
    }

    public Path path() { return configPath; }

    public static boolean isVault(Path path) { return path.getFileName().toString().endsWith(".vault"); }

    void initializeVault() throws IOException {
        vault.transact(records -> {
            if (!records.containsKey("configuration")) {
                ToolkitConfig initial = new ToolkitConfig();
                initial.setInstanceId(java.util.UUID.randomUUID().toString());
                initial.getLogin().setPassword(null);
                records.put("configuration", JSON.writeValueAsBytes(initial));
            }
            return null;
        });
    }

    public synchronized ToolkitConfig load() throws IOException {
        if (vault != null) {
            return vault.transact(records -> {
                byte[] bytes = records.get("configuration");
                if (bytes == null) throw new IOException("内部配置尚未初始化");
                ToolkitConfig config = JSON.readValue(bytes, ToolkitConfig.class);
                originals.put(config, JSON.valueToTree(config));
                return config;
            });
        }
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
        if (vault != null) {
            JsonNode base = originals.get(config);
            JsonNode proposed = JSON.valueToTree(config);
            vault.transact(records -> {
                byte[] bytes = records.get("configuration");
                JsonNode result = proposed;
                if (bytes != null) {
                    if (base == null) throw new IOException("请重新读取配置后再保存");
                    result = merge(base, proposed, JSON.readTree(bytes));
                    records.put("previous-configuration", bytes);
                }
                records.put("configuration", JSON.writeValueAsBytes(result));
                return null;
            });
            originals.put(config, proposed);
            return;
        }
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

    private static JsonNode merge(JsonNode base, JsonNode proposed, JsonNode current) throws IOException {
        if (java.util.Objects.equals(base, proposed)) return current;
        if (java.util.Objects.equals(base, current) || java.util.Objects.equals(proposed, current)) return proposed;
        if (base != null && proposed != null && current != null && base.isObject() && proposed.isObject() && current.isObject()) {
            ObjectNode merged = ((ObjectNode) current).deepCopy();
            java.util.Set<String> names = new java.util.HashSet<>();
            base.fieldNames().forEachRemaining(names::add);
            proposed.fieldNames().forEachRemaining(names::add);
            for (String field : names) {
                JsonNode value = merge(base.get(field), proposed.get(field), current.get(field));
                if (value == null) merged.remove(field);
                else merged.set(field, value);
            }
            return merged;
        }
        throw new IOException("该设置已被其他操作更新，请刷新后重新保存");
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
