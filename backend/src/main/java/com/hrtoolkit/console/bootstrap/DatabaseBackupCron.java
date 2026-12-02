package com.hrtoolkit.console.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class DatabaseBackupCron {
    private static final int MAX_BYTES = 1024 * 1024;

    private DatabaseBackupCron() { }

    static String replaceEntry(String existing, String marker, String replacement) {
        return replaceEntries(existing, marker, replacement == null ? java.util.Collections.<String>emptyList()
                : java.util.Collections.singletonList(replacement));
    }

    private static String replaceEntries(String existing, String marker, List<String> replacements) {
        StringBuilder table = new StringBuilder();
        int begin = 0;
        boolean replaced = false;
        while (begin < existing.length()) {
            int newline = existing.indexOf('\n', begin);
            int end = newline < 0 ? existing.length() : newline;
            String line = existing.substring(begin, end);
            if (!owned(line, marker)) {
                table.append(line);
                if (newline >= 0) table.append('\n');
            } else if (!replaced && !replacements.isEmpty()) {
                for (String replacement : replacements) table.append(replacement).append('\n');
                replaced = true;
            }
            begin = end + 1;
        }
        if (!replacements.isEmpty() && !replaced) {
            if (table.length() > 0 && table.charAt(table.length() - 1) != '\n') table.append('\n');
            for (String replacement : replacements) table.append(replacement).append('\n');
        }
        return table.toString();
    }

    static void manage(Table cron, String marker, String entry, PlanWrite plan) throws IOException {
        String before = cron.read();
        String desired = replaceEntry(before, marker, entry);
        if (before.equals(desired)) {
            plan.save();
            return;
        }
        if (!before.equals(cron.read())) throw new IOException("当前账号的定时任务已变化，请刷新后再保存");
        try {
            cron.write(desired);
            if (!entries(desired, marker).equals(entries(cron.read(), marker))) {
                throw new IOException("数据库服务器定时任务回读不一致");
            }
            plan.save();
        } catch (IOException | RuntimeException failure) {
            try {
                String current = cron.read();
                List<String> previousEntries = entries(before, marker);
                if (entries(desired, marker).equals(entries(current, marker)) && current.equals(cron.read())) {
                    cron.write(replaceEntries(current, marker, previousEntries));
                    if (!previousEntries.equals(entries(cron.read(), marker))) throw new IOException("定时任务恢复后回读不一致");
                }
            } catch (IOException restoreFailure) {
                failure.addSuppressed(restoreFailure);
            }
            throw failure;
        }
    }

    private static boolean owned(String line, String marker) {
        return line.endsWith(marker) && !line.trim().startsWith("#");
    }

    static List<String> entries(String table, String marker) {
        List<String> entries = new ArrayList<>();
        for (String line : table.split("\\n")) {
            if (owned(line, marker)) entries.add(line);
        }
        return entries;
    }

    static Path accountHome() throws IOException {
        Process process = new ProcessBuilder("/bin/sh", "-c", "getent passwd \"$(id -u)\" | cut -d: -f6")
                .redirectErrorStream(true).start();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("无法确认数据库备份账号的主目录");
            }
            byte[] bytes = new byte[4096];
            int length = process.getInputStream().read(bytes);
            String value = length > 0 ? new String(bytes, 0, length, StandardCharsets.UTF_8).trim() : "";
            if (!value.startsWith("/") || value.chars().anyMatch(Character::isISOControl)) {
                throw new IOException("无法确认数据库备份账号的主目录");
            }
            return java.nio.file.Paths.get(value).toRealPath();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("读取数据库备份账号主目录时中断", interrupted);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    interface Table {
        String read() throws IOException;
        void write(String value) throws IOException;
    }

    interface PlanWrite { void save() throws IOException; }

    static final class NativeTable implements Table {
        private final Path work;

        NativeTable(Path work) { this.work = work; }

        @Override
        public String read() throws IOException {
            Result output = invoke("-l", null);
            if (output.exit == 0) return output.stdout;
            if (output.exit == 1 && output.stderr.trim().startsWith("no crontab for ") && output.stdout.isEmpty()) return "";
            throw new IOException("无法读取当前备份账号的系统定时任务");
        }

        @Override
        public void write(String value) throws IOException {
            if (invoke("-", value).exit != 0) throw new IOException("无法安装当前备份账号的系统定时任务");
        }

        private Result invoke(String operation, String input) throws IOException {
            List<Path> temporary = new ArrayList<>();
            try {
                Path stdout = scratch(temporary);
                Path stderr = scratch(temporary);
                ProcessBuilder builder = new ProcessBuilder(Arrays.asList("crontab", operation))
                        .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
                builder.environment().put("LC_ALL", "C");
                if (input != null) {
                    byte[] bytes = input.getBytes(StandardCharsets.ISO_8859_1);
                    if (bytes.length > MAX_BYTES) throw new IOException("现有系统定时任务太大");
                    Path source = scratch(temporary);
                    Files.write(source, bytes);
                    builder.redirectInput(source.toFile());
                }
                Process process = builder.start();
                try {
                    process.getOutputStream().close();
                    if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IOException("系统定时任务操作超时，请回读确认");
                    return new Result(process.exitValue(), readOutput(stdout), readOutput(stderr));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("系统定时任务操作中断，请回读确认", interrupted);
                } finally {
                    if (process.isAlive()) process.destroyForcibly();
                }
            } finally {
                for (Path file : temporary) {
                    try { Files.deleteIfExists(file); } catch (IOException ignored) { }
                }
            }
        }

        private Path scratch(List<Path> temporary) throws IOException {
            Path file = Files.createTempFile(work, ".cron-", ".tmp");
            temporary.add(file);
            return file;
        }

        private static String readOutput(Path path) throws IOException {
            if (Files.size(path) > MAX_BYTES) throw new IOException("现有系统定时任务太大");
            return new String(Files.readAllBytes(path), StandardCharsets.ISO_8859_1);
        }

        private static final class Result {
            final int exit;
            final String stdout;
            final String stderr;
            Result(int exit, String stdout, String stderr) {
                this.exit = exit; this.stdout = stdout; this.stderr = stderr;
            }
        }
    }
}
