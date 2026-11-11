package com.hrtoolkit.console.bootstrap;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import com.hrtoolkit.console.platform.security.RuntimeEdition;

public final class RuntimeOptions {
    private static final Pattern SAFE_BASE_PATH = Pattern.compile("/(?:[A-Za-z0-9._~-]+)(?:/[A-Za-z0-9._~-]+)*");

    private final String host;
    private final int port;
    private final String basePath;
    private final Path configPath;
    private final Path workDir;
    private final RuntimeRole role;
    private final String nodeHost;
    private final int nodePort;
    private final RuntimeEdition edition;
    private final Path scopeConfigPath;

    private RuntimeOptions(String host, int port, String basePath, Path configPath, Path workDir, RuntimeRole role,
                           String nodeHost, int nodePort, RuntimeEdition edition, Path scopeConfigPath) {
        this.host = host;
        this.port = port;
        this.basePath = basePath;
        this.configPath = configPath;
        this.workDir = workDir;
        this.role = role;
        this.nodeHost = nodeHost;
        this.nodePort = nodePort;
        this.edition = edition;
        this.scopeConfigPath = scopeConfigPath;
    }

    public static RuntimeOptions parse(String[] args, Path applicationDirectory) {
        return parse(args, applicationDirectory, null, "0.0.0.0");
    }

    static RuntimeOptions parseRegular(String[] args, Path applicationDirectory) {
        return parse(args, applicationDirectory, RuntimeEdition.REGULAR, "127.0.0.1");
    }

    static RuntimeOptions parseMaintenance(String[] args, Path applicationDirectory) {
        return parse(args, applicationDirectory, RuntimeEdition.MAINTENANCE, "127.0.0.1");
    }

    private static RuntimeOptions parse(String[] args, Path applicationDirectory, RuntimeEdition fixedEdition,
                                        String defaultNodeHost) {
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
            if (values.put(name, argument.substring(separator + 1)) != null)
                throw new IllegalArgumentException("duplicate runtime option: " + name);
        }

        String host = valueOrDefault(values, "host", "127.0.0.1").trim();
        if (host.isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        int port = parsePort(valueOrDefault(values, "port", "18080"));
        String basePath = normalizeBasePath(valueOrDefault(values, "base-path", ""));
        Path base = applicationDirectory.toAbsolutePath().normalize();
        RuntimeRole role = RuntimeRole.parse(valueOrDefault(values, "role", "center"));
        if (role == RuntimeRole.LEGACY)
            throw new IllegalArgumentException("legacy role is not available in the security experiment");
        RuntimeEdition edition = RuntimeEdition.parse(valueOrDefault(values, "edition", "regular"));
        if (fixedEdition != null && edition != fixedEdition)
            throw new IllegalArgumentException("this distribution supports only the " + fixedEdition.name().toLowerCase(java.util.Locale.ROOT) + " edition");
        String nodeHost = valueOrDefault(values, "node-host", defaultNodeHost).trim();
        if (nodeHost.isEmpty()) throw new IllegalArgumentException("node-host must not be empty");
        int nodePort = parsePort(valueOrDefault(values, "node-port", "18081"));
        if (role == RuntimeRole.CENTER && nodePort == port)
            throw new IllegalArgumentException("browser port and node port must be different");
        String suffix = role.name().toLowerCase(java.util.Locale.ROOT);
        String mode = edition.name().toLowerCase(java.util.Locale.ROOT);
        String defaultConfig = "hr-toolkit-" + mode + "-" + suffix + ".yml";
        String defaultWork = "work/" + mode + "/" + suffix;
        Path configPath = resolve(base, valueOrDefault(values, "config", defaultConfig));
        Path workDir = resolve(base, valueOrDefault(values, "work-dir", defaultWork));
        if (values.containsKey("scope-config") && (role != RuntimeRole.NODE || values.get("scope-config").trim().isEmpty()))
            throw new IllegalArgumentException("scope-config requires node role and a local configuration path");
        Path scope = values.containsKey("scope-config") ? resolve(base, values.get("scope-config")) : null;
        return new RuntimeOptions(host, port, basePath, configPath, workDir, role, nodeHost, nodePort, edition, scope);
    }

    private static boolean isSupported(String name) {
        return "host".equals(name) || "port".equals(name) || "base-path".equals(name)
                || "config".equals(name) || "work-dir".equals(name) || "role".equals(name)
                || "node-host".equals(name) || "node-port".equals(name) || "edition".equals(name) || "scope-config".equals(name);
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
    public RuntimeRole getRole() { return role; }
    public String getNodeHost() { return nodeHost; }
    public int getNodePort() { return nodePort; }
    public RuntimeEdition getEdition() { return edition; }
    public Path getScopeConfigPath() { return scopeConfigPath; }
}
