package com.hrtoolkit.console.bootstrap;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

public final class RuntimeOptions {
    public enum Role { STANDALONE, CENTER, NODE, NODE_RESET, DATABASE_BACKUP_TICK, DATABASE_BACKUP_PLAN }

    private static final Pattern SAFE_BASE_PATH = Pattern.compile("/(?:[A-Za-z0-9._~-]+)(?:/[A-Za-z0-9._~-]+)*");

    private final String host;
    private final int port;
    private final String basePath;
    private final Path configPath;
    private final Path workDir;
    private final Role role;
    private final Path httpsKeystore;
    private final Path httpsPasswordFile;

    private RuntimeOptions(String host, int port, String basePath, Path configPath, Path workDir, Role role,
                           Path httpsKeystore, Path httpsPasswordFile) {
        this.host = host;
        this.port = port;
        this.basePath = basePath;
        this.configPath = configPath;
        this.workDir = workDir;
        this.role = role;
        this.httpsKeystore = httpsKeystore;
        this.httpsPasswordFile = httpsPasswordFile;
    }

    public static RuntimeOptions parse(String[] args, Path applicationDirectory) {
        return parse(args, applicationDirectory, null);
    }

    static RuntimeOptions parse(String[] args, Path applicationDirectory, String releaseRole) {
        Map<String, String> values = new HashMap<String, String>();
        for (String argument : args) {
            if (!argument.startsWith("--") || argument.indexOf('=') < 3) {
                throw new IllegalArgumentException("invalid runtime option: " + argument);
            }
            int separator = argument.indexOf('=');
            String name = argument.substring(2, separator);
            if (!isSupported(name)) {
                throw new IllegalArgumentException("unsupported runtime option: " + name);
            }
            values.put(name, argument.substring(separator + 1));
        }

        String host = valueOrDefault(values, "host", "127.0.0.1").trim();
        if (host.isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        if (releaseRole != null && !"center".equals(releaseRole) && !"node".equals(releaseRole)) {
            throw new IllegalArgumentException("invalid release role");
        }
        Role role = parseRole(valueOrDefault(values, "role", releaseRole == null ? "standalone" : releaseRole));
        if (("center".equals(releaseRole) && role != Role.CENTER)
                || ("node".equals(releaseRole) && role != Role.NODE && role != Role.DATABASE_BACKUP_TICK)) {
            throw new IllegalArgumentException("this " + releaseRole + " release does not support the requested runtime role");
        }
        boolean databaseTick = role == Role.DATABASE_BACKUP_TICK || role == Role.DATABASE_BACKUP_PLAN;
        boolean node = role == Role.NODE || role == Role.NODE_RESET;
        int port = parsePort(valueOrDefault(values, "port", node ? "18443" : "18080"));
        String basePath = normalizeBasePath(valueOrDefault(values, "base-path", ""));
        if (databaseTick && (values.containsKey("host") || values.containsKey("port") || values.containsKey("base-path"))) {
            throw new IllegalArgumentException("database backup tick does not listen on a network address");
        }
        if (databaseTick && values.containsKey("config")) {
            throw new IllegalArgumentException("database backup tick uses plan.vault in its own work directory");
        }
        if (node && !basePath.isEmpty()) {
            throw new IllegalArgumentException("base-path is only supported in browser-facing mode");
        }
        Path base = applicationDirectory.toAbsolutePath().normalize();
        String defaultWork = databaseTick ? "database-schedule" : node ? "node-work" : role == Role.CENTER ? "center-work" : "work";
        Path workDir = resolve(base, valueOrDefault(values, "work-dir", defaultWork));
        String defaultConfig = databaseTick ? workDir.resolve("plan.vault").toString()
                : node ? workDir.resolve("node.vault").toString() : role == Role.CENTER ? "center.vault" : "hr-toolkit.yml";
        Path configPath = resolve(base, valueOrDefault(values, "config", defaultConfig));
        if (releaseRole != null && !configPath.getFileName().toString().endsWith(".vault")) {
            throw new IllegalArgumentException("标准版需要使用内部 .vault 配置文件");
        }
        String keystore = values.get("https-keystore");
        String passwordFile = values.get("https-password-file");
        if (keystore != null || passwordFile != null) {
            if (role != Role.CENTER) {
                throw new IllegalArgumentException("https-keystore and https-password-file require the center role");
            }
            if (keystore == null || keystore.trim().isEmpty() || passwordFile == null || passwordFile.trim().isEmpty()) {
                throw new IllegalArgumentException("https-keystore and https-password-file are both required for HTTPS");
            }
        }
        return new RuntimeOptions(host, port, basePath, configPath, workDir, role,
                keystore == null ? null : resolve(base, keystore),
                passwordFile == null ? null : resolve(base, passwordFile));
    }

    private static boolean isSupported(String name) {
        return "host".equals(name) || "port".equals(name) || "base-path".equals(name)
                || "config".equals(name) || "work-dir".equals(name) || "role".equals(name)
                || "https-keystore".equals(name) || "https-password-file".equals(name);
    }

    private static Role parseRole(String raw) {
        switch (raw) {
            case "standalone": return Role.STANDALONE;
            case "center": return Role.CENTER;
            case "node": return Role.NODE;
            case "node-reset": return Role.NODE_RESET;
            case "database-backup-tick": return Role.DATABASE_BACKUP_TICK;
            case "database-backup-plan": return Role.DATABASE_BACKUP_PLAN;
            default: throw new IllegalArgumentException("unsupported runtime role: " + raw);
        }
    }

    private static String valueOrDefault(Map<String, String> values, String key, String fallback) {
        String value = values.get(key);
        return value == null ? fallback : value;
    }

    private static int parsePort(String raw) {
        try {
            int port = Integer.parseInt(raw);
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("port must be between 1 and 65535");
            }
            return port;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("port must be a number", exception);
        }
    }

    private static String normalizeBasePath(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || "/".equals(value)) {
            return "";
        }
        if (!value.startsWith("/")) {
            value = "/" + value;
        }
        while (value.endsWith("/") && value.length() > 1) {
            value = value.substring(0, value.length() - 1);
        }
        if (!SAFE_BASE_PATH.matcher(value).matches() || containsTraversalSegment(value)) {
            throw new IllegalArgumentException("base-path contains unsafe characters");
        }
        return value;
    }

    private static boolean containsTraversalSegment(String value) {
        for (String segment : value.substring(1).split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private static Path resolve(Path base, String raw) {
        Path candidate = java.nio.file.Paths.get(raw);
        return (candidate.isAbsolute() ? candidate : base.resolve(candidate)).toAbsolutePath().normalize();
    }

    public String getHost() { return host; }
    public int getPort() { return port; }
    public String getBasePath() { return basePath; }
    public Path getConfigPath() { return configPath; }
    public Path getWorkDir() { return workDir; }
    public Role getRole() { return role; }
    Path getHttpsKeystore() { return httpsKeystore; }
    Path getHttpsPasswordFile() { return httpsPasswordFile; }
}
