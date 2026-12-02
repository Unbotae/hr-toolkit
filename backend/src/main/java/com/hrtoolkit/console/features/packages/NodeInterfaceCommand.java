package com.hrtoolkit.console.features.packages;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class NodeInterfaceCommand {
    private static final Pattern OUTPUT = Pattern.compile("\\s+>>?\\s*[^\\s<>|;&]+\\s+2>&1\\s*&?\\s*$");
    private static final Pattern WORD = Pattern.compile("(?:[^\\s\"']|\"[^\"\\r\\n]*\"|'[^'\\r\\n]*')+");
    private static final Pattern JVM_OPTION = Pattern.compile("-X(?:ms|mx|ss)[0-9]+[kKmMgG]?"
            + "|-XX:(?:[+-](?:UseG1GC|UseParallelGC|UseSerialGC)|(?:Initial|Max)RAMPercentage=[0-9.]+)"
            + "|-Dfile\\.encoding=[A-Za-z0-9_-]+|-Duser\\.timezone=[A-Za-z0-9_+/-]+");

    private NodeInterfaceCommand() { }

    static List<String> arguments(ToolkitConfig.InterfacePackage config) {
        validateHealth(config);
        List<String> supplied = words(config.getStartCommand());
        if (!supplied.isEmpty() && "nohup".equals(supplied.get(0))) supplied.remove(0);
        if (supplied.isEmpty() || config.getJarPath() == null || config.getConfigPath() == null) throw invalid();
        Path jar = Paths.get(config.getJarPath()).toAbsolutePath().normalize();
        Path configuration = Paths.get(config.getConfigPath()).toAbsolutePath().normalize();
        Path directory = jar.getParent();
        if (directory == null) throw invalid();
        List<String> result = new ArrayList<>();
        result.add(launcher(supplied.get(0)));
        int index = 1;
        boolean external = false;
        for (; index < supplied.size() && !"-jar".equals(supplied.get(index)); index++) {
            String option = supplied.get(index);
            if (option.startsWith("-Dspring.config.location=")) {
                if (external || !configuration.equals(configPath(option, directory))) throw invalid();
                external = true;
                option = option.substring(0, option.indexOf('=') + 1) + configuration;
            } else if (!JVM_OPTION.matcher(option).matches()) {
                throw invalid();
            }
            result.add(option);
        }
        if (index + 1 >= supplied.size() || !"-jar".equals(supplied.get(index))) throw invalid();
        Path namedJar = directory.resolve(supplied.get(index + 1)).normalize();
        if (!jar.equals(namedJar)) throw invalid();
        result.add("-jar");
        result.add(jar.toString());
        for (index += 2; index < supplied.size(); index++) {
            String option = supplied.get(index);
            if (option.startsWith("--spring.config.location=")) {
                if (external || !configuration.equals(configPath(option, directory))) throw invalid();
                external = true;
                option = option.substring(0, option.indexOf('=') + 1) + configuration;
            } else if (!option.equals("--server.port=" + config.getPort())
                    && !option.matches("--spring.profiles.active=[A-Za-z0-9_,.-]+")) {
                throw invalid();
            }
            result.add(option);
        }

        if (!external && !conventionalConfig(directory, configuration)) throw invalid();
        return result;
    }

    private static void validateHealth(ToolkitConfig.InterfacePackage config) {
        String address = config.getHealthUrl();
        if (address == null || address.trim().isEmpty()) return;
        java.net.URI uri;
        try { uri = java.net.URI.create(address); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("接口健康地址无效"); }
        String host = uri.getHost();
        Integer port = config.getPort();
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || host == null || !("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host))
                || port == null || uri.getPort() != port || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("接口健康地址须使用本机地址和已配置的接口端口");
        }
    }

    private static String launcher(String value) {
        Path installed = Paths.get(System.getProperty("java.home"), "bin", "java").toAbsolutePath().normalize();
        if ("java".equals(value)) return installed.toString();
        Path supplied = Paths.get(value);
        if (!supplied.isAbsolute() || supplied.getFileName() == null || !"java".equals(supplied.getFileName().toString())) {
            throw invalid();
        }
        try {
            Path file = supplied.toRealPath();
            if (file.equals(installed.toRealPath())) return file.toString();
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
            if (Files.isRegularFile(file) && Files.isExecutable(file) && "root".equals(Files.getOwner(file).getName())
                    && !Files.isWritable(file) && !permissions.contains(PosixFilePermission.GROUP_WRITE)
                    && !permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                return file.toString();
            }
        } catch (IOException | UnsupportedOperationException unavailable) {
            // Other supported launchers are the current JVM and a locally installed Linux Java.
        }
        throw invalid();
    }

    private static boolean conventionalConfig(Path directory, Path configuration) {
        Path parent = configuration.getParent();
        return (directory.equals(parent) || directory.resolve("config").equals(parent))
                && configuration.getFileName().toString().matches("application\\.(?:yml|yaml|properties)");
    }

    private static Path configPath(String option, Path directory) {
        String path = option.substring(option.indexOf('=') + 1);
        if (path.startsWith("file:")) path = path.substring("file:".length());
        if (path.contains(",")) throw invalid();
        return directory.resolve(path).normalize();
    }

    private static List<String> words(String command) {
        if (command == null || command.length() > 4096 || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) throw invalid();
        String plain = OUTPUT.matcher(command.trim()).replaceFirst("").replaceFirst("\\s+&$", "");
        if (plain.matches(".*[<>|&;\\x60$\\\\].*")) throw invalid();
        List<String> tokens = new ArrayList<>();
        Matcher matcher = WORD.matcher(plain);
        int end = 0;
        while (matcher.find()) {
            if (!plain.substring(end, matcher.start()).trim().isEmpty()) throw invalid();
            tokens.add(matcher.group().replace("\"", "").replace("'", ""));
            end = matcher.end();
        }
        if (!plain.substring(end).trim().isEmpty()) throw invalid();
        return tokens;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("请使用 java -jar 启动已配置的接口 JAR，可设置 JVM 内存和已验证的配置路径");
    }
}
