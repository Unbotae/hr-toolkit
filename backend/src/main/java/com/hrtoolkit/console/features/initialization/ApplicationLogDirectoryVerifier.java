package com.hrtoolkit.console.features.initialization;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Accepts the standard HR log layout, or existing flat log files, without writing logs. */
final class ApplicationLogDirectoryVerifier {
    private static final int MAX_ENTRIES = 20000;
    private static final int MAX_DIRECTORIES = 256;

    static String verify(String rawPath, String prefix) throws IOException {
        if (rawPath == null || rawPath.trim().isEmpty()) throw new IllegalArgumentException("应用日志目录不能为空");
        Path root = Paths.get(rawPath).normalize();
        if (!root.isAbsolute()) throw new IllegalArgumentException("应用日志目录必须使用绝对路径");
        if (!Files.isDirectory(root) || !Files.isReadable(root)) throw new IllegalArgumentException("应用日志目录不存在或不可读取");
        List<String> categories = new ArrayList<String>();
        for (String name : new String[]{"error", "info", "api", "druid", "metrics", "performance", "sql", "sqlerror"}) {
            Path category = root.resolve(name);
            if (Files.isDirectory(category, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(category)) categories.add(name);
        }
        if (!categories.isEmpty()) return "已识别日志分类目录：" + String.join("、", categories);
        if (prefix == null || prefix.trim().isEmpty() || prefix.contains("/") || prefix.contains("\\")
                || prefix.contains("${") || prefix.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("配置中的 logging.name 无法识别，请检查应用配置中的日志名称");
        }
        Pattern pattern = Pattern.compile("^" + Pattern.quote(prefix) + "\\.[A-Za-z0-9_-]+(?:\\.(\\d{4}-\\d{2}-\\d{2})\\.\\d+)?\\.log$");
        List<Path> directories = new ArrayList<Path>(); directories.add(root);
        int entries = 0;
        boolean unreadable = false;
        for (int index = 0; index < directories.size(); index++) {
            Path directory = directories.get(index);
            if (!Files.isReadable(directory)) { unreadable = true; continue; }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
                for (Path item : stream) {
                    if (++entries > MAX_ENTRIES) throw new IllegalArgumentException("日志目录文件过多，未能完成识别；请指定直接包含应用日志的目录");
                    if (Files.isSymbolicLink(item)) continue;
                    if (index == 0 && Files.isDirectory(item, LinkOption.NOFOLLOW_LINKS)) {
                        if (directories.size() >= MAX_DIRECTORIES) throw new IllegalArgumentException("日志子目录过多，请指定直接包含应用日志的目录");
                        directories.add(item);
                    }
                    Matcher match = pattern.matcher(item.getFileName().toString());
                    if (!match.matches() || !validDate(match.group(1))) continue;
                    if (Files.isRegularFile(item, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(item)) {
                        return "已识别应用日志：" + root.relativize(item).toString().replace('\\', '/');
                    }
                    unreadable = true;
                }
            } catch (java.nio.file.AccessDeniedException denied) { unreadable = true; }
        }
        throw new IllegalArgumentException("目录可访问，未找到可读取的应用日志（" + prefix
                + ".类型.log 或日期分卷）；请检查路径、日志名称及读取权限" + (unreadable ? "，部分文件或子目录无法读取" : ""));
    }

    private static boolean validDate(String raw) {
        if (raw == null) return true;
        try { LocalDate.parse(raw); return true; }
        catch (DateTimeParseException invalid) { return false; }
    }
}
