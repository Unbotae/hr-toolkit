package com.hrtoolkit.console.features.middleware;

import java.util.regex.Pattern;

/** Catalina scripts reinterpret JVM options, so only a single plain path may be supplied. */
public final class TomcatConfigPath {
    private static final Pattern SAFE = Pattern.compile("(?:[A-Za-z]:)?/[\\p{L}\\p{N}_.+@/-]+");
    private TomcatConfigPath() {}

    public static String check(String value) {
        if (value == null) throw new IllegalArgumentException("缺少 Tomcat 外置配置路径");
        String path = java.io.File.separatorChar == '\\' ? value.replace('\\', '/') : value;
        if (!SAFE.matcher(path).matches() || path.contains("/../") || path.contains("/./")
                || path.endsWith("/.") || path.endsWith("/..") || path.endsWith("/")
                || (java.io.File.separatorChar == '/' && !path.startsWith("/"))) {
            throw new IllegalArgumentException("Tomcat 外置配置请使用绝对路径，目录名不能包含空格、引号或命令符号");
        }
        return path;
    }
}
