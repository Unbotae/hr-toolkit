package com.hrtoolkit.console.features.middleware;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Reads one historical window, only when the current installation still belongs to the recorded unit. */
public final class TomcatJournal {
    private TomcatJournal() { }

    public static String read(Path home, String unit, Instant start, Instant finish) throws Exception {
        String text = readEntries(home, unit, start, finish);
        return text.isEmpty() ? "本次尝试时段没有可见日志，请检查该服务日志的保留时间和工具台账号的 journal 读取权限。" : text;
    }

    static String readEntries(Path home, String unit, Instant start, Instant finish) throws Exception {
        TomcatLifecycle.NativePlatform platform = new TomcatLifecycle.NativePlatform();
        String active = new TomcatLifecycle(home, platform).managedUnit();
        List<String> args = arguments(unit, active, start, finish);
        ProcessBuilder builder = new ProcessBuilder(args);
        builder.environment().put("LC_ALL", "C");
        String text = TomcatLifecycle.NativePlatform.execute(builder);
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("permission denied") || lower.contains("not seeing messages from other users")) {
            throw new IOException("工具台账号没有完整读取该服务 journal 的权限");
        }
        return text.trim().isEmpty() || text.trim().equals("-- No entries --")
                ? "" : text;
    }

    static List<String> arguments(String recorded, String actual, Instant start, Instant finish) throws IOException {
        if (recorded == null || !recorded.matches("[A-Za-z0-9_@.:-]+\\.service") || !recorded.equals(actual))
            throw new IOException("本次记录中的 systemd 服务与当前 Tomcat 归属未能核对");
        if (start == null || finish == null || start.isAfter(finish) || start.isBefore(Instant.EPOCH))
            throw new IOException("本次任务缺少有效的起止时间");
        return Arrays.asList("journalctl", "--no-pager", "--output=short-iso", "--lines=500", "--unit=" + recorded,
                "--since=" + journalTime(start), "--until=" + journalTime(finish));
    }

    private static String journalTime(Instant value) {
        return String.format(Locale.ROOT, "@%d.%06d", value.getEpochSecond(), value.getNano() / 1000);
    }
}
