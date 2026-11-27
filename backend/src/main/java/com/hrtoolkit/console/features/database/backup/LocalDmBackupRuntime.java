package com.hrtoolkit.console.features.database.backup;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Runs the planned dexp on the database server, under the database backup system account. */
public final class LocalDmBackupRuntime implements DmBackupRuntime {
    private static final Pattern FINISHED_WITH_WARNINGS = Pattern.compile(
            "(?i)terminate export success with [1-9][0-9]* warnings?\\.?");
    private final Path workDirectory;

    public LocalDmBackupRuntime(Path workDirectory) {
        this.workDirectory = workDirectory;
    }
    @Override
    public RunResult execute(BackupCommand command, Path localTarget, LineListener listener) throws Exception {
        Path tool = Paths.get(command.getArguments().get(0));
        if (!tool.isAbsolute() || !"dexp".equals(tool.getFileName().toString()) || !Files.isExecutable(tool)) {
            throw new IOException("无法执行已验证的达梦 dexp");
        }
        Path stagingDmp = Paths.get(command.getRemoteDmp());
        Path stagingLog = Paths.get(command.getRemoteLog());
        Path staging = stagingDmp.getParent();
        List<String> arguments = new ArrayList<>(command.getArguments());
        String credentials = arguments.get(1).substring("USERID=".length());
        if (credentials.chars().anyMatch(Character::isISOControl)) throw new IOException("达梦连接参数包含控制字符");
        Path connectionFile = workDirectory.resolve("connection.conf");
        arguments.set(1, "CONFIG_FILE=" + connectionFile);
        Files.createDirectories(localTarget.getParent());
        Files.createDirectory(staging, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        ProcessBuilder builder = new ProcessBuilder(arguments)
                .directory(staging.toFile()).redirectErrorStream(true);
        Map<String, String> environment = builder.environment();
        String libraries = environment.get("LD_LIBRARY_PATH");
        environment.put("LD_LIBRARY_PATH", tool.getParent() + (libraries == null || libraries.isEmpty() ? "" : ":" + libraries));
        Process child;
        boolean createdConnectionFile = false;
        try {
            try (SeekableByteChannel configuration = Files.newByteChannel(connectionFile,
                    EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                createdConnectionFile = true;
                ByteBuffer content = StandardCharsets.UTF_8.encode("DUMP_CONN_STR=(" + credentials + ")\n");
                while (content.hasRemaining()) configuration.write(content);
            }
            child = builder.start();
        } catch (IOException failure) {
            if (createdConnectionFile) removeConnectionFile(connectionFile);
            try {
                Files.delete(staging);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        int exitCode;
        String finalLine = "";
        try (BufferedReader output = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
            child.getOutputStream().close();
            String line;
            while ((line = output.readLine()) != null) {
                listener.onLine(line);
                if (!line.trim().isEmpty()) finalLine = line.trim();
            }
            exitCode = child.waitFor();
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new OperationUnconfirmedException(failure);
        }
        // The native process has exited. Remove its credentials even if publishing the DMP fails.
        removeConnectionFile(connectionFile);
        try {
            long size = Files.isRegularFile(stagingDmp, LinkOption.NOFOLLOW_LINKS) ? Files.size(stagingDmp) : 0L;
            boolean completedWithWarnings = exitCode > 0 && exitCode < 128
                    && FINISHED_WITH_WARNINGS.matcher(finalLine).matches();
            boolean complete = size > 0 && (exitCode == 0 || completedWithWarnings);
            if (complete) {
                Files.setPosixFilePermissions(stagingDmp, PosixFilePermissions.fromString("rw-------"));
                Files.move(stagingDmp, localTarget, StandardCopyOption.ATOMIC_MOVE);
            }
            return new RunResult(complete ? 0 : exitCode == 0 ? 1 : exitCode, size);
        } finally {
            cleanStaging(stagingDmp, stagingLog, staging, listener);
        }
    }

    private static void removeConnectionFile(Path connectionFile) throws OperationUnconfirmedException {
        try { Files.deleteIfExists(connectionFile); }
        catch (IOException cleanupFailure) { throw new OperationUnconfirmedException(cleanupFailure); }
    }

    private static void cleanStaging(Path stagingDmp, Path stagingLog, Path staging, LineListener listener) throws IOException {
        try {
            Files.deleteIfExists(stagingDmp);
            Files.deleteIfExists(stagingLog);
            Files.delete(staging);
        } catch (DirectoryNotEmptyException ignored) {
            // Native tools can leave auxiliary files, which remain in the private task directory.
        } catch (IOException cleanupFailure) {
            listener.onLine("导出临时目录清理失败，请检查数据库服务器备份目录");
        }
    }

    @Override
    public Verification verifyAndInstallKey(VerificationRequest request) {
        throw new UnsupportedOperationException("定时导出不配置 SSH");
    }

    @Override
    public RunResult restore(RestoreCommand command, LineListener listener) {
        throw new UnsupportedOperationException("定时导出不执行还原");
    }
}
