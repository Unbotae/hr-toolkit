package com.hrtoolkit.console.features.database.upgrade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

public final class EmbeddedUpdTabRuntime implements UpdTabRuntime {
    private static final String RESOURCE = "/embedded/updtab-runner-runtime.tar.gz";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path runtimeRoot;

    public EmbeddedUpdTabRuntime(Path workDirectory) {
        this.runtimeRoot = workDirectory.resolve("database-upgrade").resolve("runtime");
    }

    @Override public Inspection inspect(Path file) throws Exception {
        Path runtime = ensureRuntime();
        List<String> command = baseCommand(runtime);
        command.add("--db"); command.add(file.toAbsolutePath().normalize().toString()); command.add("--inspect");
        Process process = new ProcessBuilder(command).directory(runtimeRoot.getParent().toFile()).redirectErrorStream(true).start();
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledExecutorService deadline = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread timer = new Thread(task, "hr-toolkit-upgrade-inspection-deadline");
            timer.setDaemon(true);
            return timer;
        });
        deadline.schedule(() -> {
            if (process.isAlive()) {
                timedOut.set(true);
                process.destroyForcibly();
            }
        }, 60L, TimeUnit.SECONDS);
        List<String> lines;
        try {
            lines = readLines(process.getInputStream(), null);
            process.waitFor();
        } catch (IOException failure) {
            if (timedOut.get()) throw new IOException("升级文件检测超时", failure);
            throw failure;
        } finally {
            deadline.shutdownNow();
            closeRunner(process);
        }
        if (timedOut.get()) throw new IOException("升级文件检测超时");
        if (process.exitValue() != 0) throw new IOException(join(lines));
        List<ScriptGroup> groups = new ArrayList<ScriptGroup>();
        for (String line : lines) {
            String[] parts = line.split("\\t", -1);
            if (parts.length < 4) continue;
            try { groups.add(new ScriptGroup(parts[0].trim(), Integer.parseInt(parts[1].trim()), empty(parts[2]), empty(parts[3]))); }
            catch (NumberFormatException ignored) { }
        }
        if (groups.isEmpty()) throw new IOException("UpdTabSql.db 中未识别到升级脚本");
        return new Inspection(groups);
    }

    @Override public RunResult run(RunRequest request, LineListener listener) throws Exception {
        Path runtime = ensureRuntime(); Files.createDirectories(request.getJobDirectory());
        Path config = request.getJobDirectory().resolve("runner-database.json");
        try {
            writeDatabaseConfig(config, request.getDatabase());
            List<String> command = baseCommand(runtime);
            command.add("--db"); command.add(request.getUpdTabFile().toAbsolutePath().normalize().toString());
            command.add("--config"); command.add(config.toAbsolutePath().normalize().toString());
            command.add("--type"); command.add(request.getDatabaseType());
            if (!blank(request.getBegin())) { command.add("--begin"); command.add(request.getBegin()); }
            if (!blank(request.getEnd())) { command.add("--end"); command.add(request.getEnd()); }
            if (request.isDryRun()) command.add("--dry-run");
            else { command.add("--ignore-existing-object-errors"); command.add("--continue-on-error"); }
            Process process = new ProcessBuilder(command).directory(request.getJobDirectory().toFile())
                    .redirectErrorStream(true).start();
            try {
                readLines(process.getInputStream(), listener);
                int exit = process.waitFor();
                Path failure = request.getJobDirectory().resolve("DBUpdateLog.txt");
                return new RunResult(exit, Files.isRegularFile(failure) ? failure : null);
            } finally {
                closeRunner(process);
            }
        } finally {
            Files.deleteIfExists(config);
        }
    }

    private synchronized Path ensureRuntime() throws Exception {
        Files.createDirectories(runtimeRoot.getParent());
        Path archive = runtimeRoot.getParent().resolve("updtab-runner-runtime.tar.gz");
        String sha = copyResource(archive);
        Path marker = runtimeRoot.resolve(".runtime-ready");
        Path runner = runtimeRoot.resolve("app").resolve("updtab-runner.jar");
        if (Files.isRegularFile(marker) && Files.isRegularFile(runner)
                && new String(Files.readAllBytes(marker), StandardCharsets.UTF_8).trim().equals(sha)) return runtimeRoot;
        Path staging = runtimeRoot.resolveSibling("runtime-staging");
        deleteTree(staging); Files.createDirectories(staging);
        extractTarGz(archive, staging);
        if (!Files.isRegularFile(staging.resolve("app").resolve("updtab-runner.jar")))
            throw new IOException("内置数据库升级运行时不完整");
        deleteTree(runtimeRoot);
        Files.move(staging, runtimeRoot, StandardCopyOption.REPLACE_EXISTING);
        Files.write(marker, sha.getBytes(StandardCharsets.UTF_8));
        return runtimeRoot;
    }

    private static List<String> baseCommand(Path runtime) throws Exception {
        String executable = System.getProperty("java.home") + java.io.File.separator + "bin" + java.io.File.separator
                + (System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
        String owner = java.nio.file.Paths.get(OwnedUpdTabRunner.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).toString();
        String classpath = runtime.resolve("app").resolve("updtab-runner.jar") + java.io.File.pathSeparator
                + runtime.resolve("lib").resolve("*") + java.io.File.pathSeparator + owner;
        return new ArrayList<String>(Arrays.asList(executable, "-Dfile.encoding=UTF-8", "-cp", classpath,
                OwnedUpdTabRunner.class.getName()));
    }

    private static void closeRunner(Process process) throws IOException {
        if (process.isAlive()) process.destroyForcibly();
        process.getOutputStream().close();
    }

    private static void writeDatabaseConfig(Path file, ToolkitConfig.Database database) throws IOException {
        Map<String, Object> datasource = new LinkedHashMap<String, Object>();
        datasource.put("url", database.getUrl()); datasource.put("username", database.getUsername());
        datasource.put("password", database.getPassword());
        datasource.put("driver-class-name", database.getType() != null && database.getType().toLowerCase().contains("mysql")
                ? "com.mysql.cj.jdbc.Driver" : "dm.jdbc.driver.DmDriver");
        Map<String, Object> spring = new LinkedHashMap<String, Object>(); spring.put("datasource", datasource);
        Map<String, Object> root = new LinkedHashMap<String, Object>(); root.put("spring", spring);
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
        } catch (UnsupportedOperationException ignored) {
            Files.createFile(file);
        }
        Files.write(file, JSON.writeValueAsBytes(root));
    }

    private static List<String> readLines(InputStream source, LineListener listener) throws IOException {
        List<String> lines = new ArrayList<String>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8))) {
            String line; while ((line = reader.readLine()) != null) { lines.add(line); if (listener != null) listener.onLine(line); }
        }
        return lines;
    }

    private static String copyResource(Path target) throws Exception {
        InputStream resource = EmbeddedUpdTabRuntime.class.getResourceAsStream(RESOURCE);
        if (resource == null) throw new IOException("未找到内置数据库升级运行时");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new BufferedInputStream(resource); OutputStream output = Files.newOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024]; int read;
            while ((read = input.read(buffer)) >= 0) { digest.update(buffer, 0, read); output.write(buffer, 0, read); }
        }
        StringBuilder value = new StringBuilder(); for (byte part : digest.digest()) value.append(String.format("%02x", part & 0xff)); return value.toString();
    }

    static void extractTarGz(Path archive, Path destination) throws IOException {
        try (InputStream input = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
            byte[] header = new byte[512];
            while (true) {
                readFully(input, header); if (allZero(header)) break;
                String name = text(header, 0, 100); long size = octal(header, 124, 12); int type = header[156] & 0xff;
                Path target = destination.resolve(name).normalize();
                if (!target.startsWith(destination) || name.startsWith("/") || name.startsWith("\\"))
                    throw new IOException("运行时压缩包包含越界路径");
                if (type == '5' || name.endsWith("/")) Files.createDirectories(target);
                else if (type == 0 || type == '0') {
                    Files.createDirectories(target.getParent());
                    try (OutputStream output = Files.newOutputStream(target)) { copyExact(input, output, size); }
                } else { skipExact(input, size); }
                long padding = (512L - (size % 512L)) % 512L; skipExact(input, padding);
            }
        }
    }
    private static void readFully(InputStream input, byte[] bytes) throws IOException {
        int offset = 0; while (offset < bytes.length) { int read = input.read(bytes, offset, bytes.length - offset); if (read < 0) throw new EOFException("运行时压缩包不完整"); offset += read; }
    }
    private static void copyExact(InputStream input, OutputStream output, long remaining) throws IOException {
        byte[] buffer = new byte[8192]; while (remaining > 0L) { int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining)); if (read < 0) throw new EOFException("运行时压缩包不完整"); output.write(buffer, 0, read); remaining -= read; }
    }
    private static void skipExact(InputStream input, long remaining) throws IOException {
        byte[] buffer = new byte[8192]; while (remaining > 0L) { int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining)); if (read < 0) throw new EOFException("运行时压缩包不完整"); remaining -= read; }
    }
    private static boolean allZero(byte[] bytes) { for (byte value : bytes) if (value != 0) return false; return true; }
    private static String text(byte[] bytes, int offset, int length) {
        int end = offset; while (end < offset + length && bytes[end] != 0) end++;
        String value = new String(bytes, offset, end - offset, StandardCharsets.UTF_8);
        while (value.startsWith("./")) value = value.substring(2); return value;
    }
    private static long octal(byte[] bytes, int offset, int length) {
        long value = 0L; for (int i = offset; i < offset + length; i++) { int current = bytes[i] & 0xff; if (current >= '0' && current <= '7') value = (value << 3) + current - '0'; } return value;
    }
    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException { Files.delete(file); return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException exception) throws IOException { if (exception != null) throw exception; Files.delete(directory); return FileVisitResult.CONTINUE; }
        });
    }
    private static String empty(String value) { return blank(value) ? null : value.trim(); }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String join(List<String> lines) { if (lines.isEmpty()) return "数据库升级运行时执行失败"; StringBuilder value = new StringBuilder(); for (String line : lines) { if (value.length() > 0) value.append('\n'); value.append(line); } return value.toString(); }
}
