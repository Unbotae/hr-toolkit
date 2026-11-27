package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.features.initialization.InitializationConnectionDiagnostics;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.KeyPair;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.ChannelSftp.LsEntry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Properties;

public final class JschDmBackupRuntime implements DmBackupRuntime {
    private static final int CONNECT_TIMEOUT = 15_000;
    private static final int CHANNEL_CONNECT_TIMEOUT = 60_000;
    private final Path knownHosts;

    public JschDmBackupRuntime() {
        this(null);
    }

    public JschDmBackupRuntime(Path knownHosts) {
        this.knownHosts = knownHosts;
    }

    @Override
    public Verification verifyAndInstallKey(VerificationRequest request) throws Exception {
        Files.createDirectories(request.getPrivateKeyPath().getParent());
        Files.createDirectories(request.getLocalDirectory());
        if (!Files.isWritable(request.getLocalDirectory())) throw new IllegalArgumentException("应用服务器备份目录不可写");

        JSch passwordClient = new JSch();
        Session passwordSession = session(passwordClient, request.getHost(), request.getPort(), request.getUsername());
        String dexpPath = request.getDexpPath();
        String dimpPath = request.getDimpPath();
        Path temporary = request.getPrivateKeyPath().resolveSibling(request.getPrivateKeyPath().getFileName() + ".tmp");
        boolean ownsTemporary = false;
        try {
            passwordSession.setPassword(request.getPassword());
            passwordSession.connect(CONNECT_TIMEOUT);
            if (blank(dexpPath) || blank(dimpPath)) {
                String[] discovered = discoverNativeTools(passwordSession, request.getInstallationDirectory());
                if (blank(dexpPath)) dexpPath = discovered[0];
                if (blank(dimpPath)) dimpPath = discovered[1];
            }
            String checks = verificationCommand(dexpPath, dimpPath, request.getRemoteDirectory());
            ExecResult checked = exec(passwordSession, checks, null);
            if (checked.exitCode != 0) throw InitializationConnectionDiagnostics.remoteBackupCheck(checked.exitCode, checked.output);

            KeyPair keyPair = KeyPair.genKeyPair(passwordClient, KeyPair.RSA, 3072);
            String publicKey;
            try {
                Files.createFile(temporary);
                ownsTemporary = true;
                setPrivatePermissions(temporary);
                keyPair.writePrivateKey(temporary.toString());
                publicKey = "ssh-rsa " + java.util.Base64.getEncoder().encodeToString(keyPair.getPublicKeyBlob())
                        + " hr-toolkit-database-backup";
            } finally { keyPair.dispose(); }
            String install = "set -e; mkdir -p ~/.ssh; chmod 700 ~/.ssh; touch ~/.ssh/authorized_keys; chmod 600 ~/.ssh/authorized_keys; "
                    + "grep -qxF " + shell(publicKey) + " ~/.ssh/authorized_keys || printf '%s\\n' " + shell(publicKey)
                    + " >> ~/.ssh/authorized_keys";
            ExecResult installed = exec(passwordSession, install, null);
            if (installed.exitCode != 0) throw new IllegalArgumentException("专用 SSH 密钥安装失败：" + installed.output.trim());
            Files.move(temporary, request.getPrivateKeyPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            setPrivatePermissions(request.getPrivateKeyPath());
        } catch (Exception failure) {
            if (ownsTemporary) {
                try { Files.deleteIfExists(temporary); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        } finally { passwordSession.disconnect(); }

        JSch keyClient = new JSch(); keyClient.addIdentity(request.getPrivateKeyPath().toString());
        Session keySession = session(keyClient, request.getHost(), request.getPort(), request.getUsername());
        try {
            keySession.connect(CONNECT_TIMEOUT);
            ExecResult result = exec(keySession, verificationCommand(dexpPath, dimpPath, request.getRemoteDirectory()), null);
            if (result.exitCode != 0) throw InitializationConnectionDiagnostics.remoteBackupCheck(result.exitCode, result.output);
            String first = firstLine(result.output);
            return new Verification(first, result.output.trim(), dexpPath, dimpPath);
        } catch (Exception failure) {
            throw new IllegalArgumentException("专用 SSH 密钥复验失败", failure);
        } finally { keySession.disconnect(); }
    }

    @Override
    public RunResult execute(BackupCommand command, Path localTarget, LineListener listener) throws Exception {
        Session session = keySession(command.getConnection());
        try {
            String remoteDirectory = parent(command.getRemoteDmp());
            String run = "mkdir -p " + shell(remoteDirectory) + "; cd "
                    + shell(remoteDirectory) + "; " + withToolEnvironment(command.getConnection().getDexpPath(), command.getCommand()) + " 2>&1";
            ExecResult result = runOperation(session, run, listener);
            long remoteSize = remoteSize(session, command.getRemoteDmp());
            boolean completed = result.exitCode == 0
                    || remoteSize > 0L && exportCompletedWithWarnings(result.output);
            int normalizedExitCode = completed ? 0 : result.exitCode;
            if (completed && remoteSize > 0L) {
                Files.createDirectories(localTarget.getParent());
                ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
                try { sftp.connect(CHANNEL_CONNECT_TIMEOUT); sftp.get(command.getRemoteDmp(), localTarget.toString()); }
                finally { sftp.disconnect(); }
            }
            removeRemote(session, command.getRemoteDmp(), command.getRemoteLog());
            return new RunResult(normalizedExitCode, remoteSize);
        } finally { session.disconnect(); }
    }

    @Override
    public RunResult restore(RestoreCommand command, LineListener listener) throws Exception {
        Session session = keySession(command.getConnection());
        try {
            exec(session, "mkdir -p " + shell(parent(command.getRemoteDmp())), null);
            ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
            try { sftp.connect(CHANNEL_CONNECT_TIMEOUT); sftp.put(command.getLocalSource().toString(), command.getRemoteDmp()); }
            finally { sftp.disconnect(); }
            ExecResult result = runOperation(session, "cd " + shell(parent(command.getRemoteDmp())) + "; "
                    + withToolEnvironment(command.getConnection().getDimpPath(), command.getCommand()) + " 2>&1", listener);
            removeRemote(session, command.getRemoteDmp(), command.getRemoteLog());
            return new RunResult(result.exitCode, 0L);
        } finally { session.disconnect(); }
    }

    private Session keySession(com.hrtoolkit.console.platform.config.ToolkitConfig.DatabaseBackup connection) throws Exception {
        if (blank(connection.getPrivateKeyPath()) || !Files.isRegularFile(java.nio.file.Paths.get(connection.getPrivateKeyPath())))
            throw new IllegalArgumentException("数据库备份专用 SSH 密钥不存在");
        JSch client = new JSch(); client.addIdentity(connection.getPrivateKeyPath());
        Session session = session(client, connection.getHost(), connection.getSshPort(), connection.getUsername());
        session.connect(CONNECT_TIMEOUT); return session;
    }

    private Session session(JSch client, String host, int port, String username) throws Exception {
        if (knownHosts != null) {
            if (!Files.isRegularFile(knownHosts) || !Files.isReadable(knownHosts)) {
                throw new IllegalArgumentException("请先确认数据库服务器的 SSH 主机身份");
            }
            client.setKnownHosts(knownHosts.toString());
        }
        Session session = client.getSession(username, host, port);
        Properties settings = new Properties(); settings.put("StrictHostKeyChecking", knownHosts == null ? "no" : "yes");
        settings.put("PreferredAuthentications", "publickey,password,keyboard-interactive");
        session.setConfig(settings); session.setServerAliveInterval(15_000); session.setServerAliveCountMax(4);
        return session;
    }

    private ExecResult runOperation(Session session, String command, LineListener listener) throws Exception {
        if (knownHosts == null) return exec(session, command, listener);
        try {
            ExecResult result = exec(session, command, listener);
            if (result.exitCode < 0) throw new java.io.EOFException("Missing native process exit status");
            return result;
        } catch (Exception failure) {
            throw new OperationUnconfirmedException(failure);
        }
    }

    private static ExecResult exec(Session session, String command, LineListener listener) throws Exception {
        ChannelExec channel = (ChannelExec) session.openChannel("exec");
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        channel.setCommand(command); channel.setInputStream(null); channel.setErrStream(errors);
        try {
        InputStream output = channel.getInputStream(); channel.connect(CHANNEL_CONNECT_TIMEOUT);
        StringBuilder text = new StringBuilder(); ByteArrayOutputStream line = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (!channel.isClosed() || output.available() > 0) {
            int read = output.read(buffer);
            if (read < 0) { if (!channel.isClosed()) Thread.sleep(40L); continue; }
            for (int i = 0; i < read; i++) {
                byte value = buffer[i];
                if (value == '\n') emit(line, text, listener); else if (value != '\r') line.write(value);
            }
        }
        if (line.size() > 0) emit(line, text, listener);
        String error = new String(errors.toByteArray(), StandardCharsets.UTF_8);
        if (!error.trim().isEmpty()) { text.append(error); if (listener != null) for (String value : error.split("\\R")) listener.onLine(value); }
        int exit = channel.getExitStatus(); return new ExecResult(exit, text.toString());
        } finally { channel.disconnect(); }
    }

    private static void emit(ByteArrayOutputStream line, StringBuilder text, LineListener listener) throws IOException {
        String value = new String(line.toByteArray(), StandardCharsets.UTF_8); line.reset();
        text.append(value).append('\n'); if (listener != null) listener.onLine(value);
    }
    private static long remoteSize(Session session, String path) throws Exception {
        ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
        try { sftp.connect(CHANNEL_CONNECT_TIMEOUT); SftpATTRS attrs = sftp.lstat(path); return attrs.getSize(); }
        catch (Exception exception) { return 0L; } finally { sftp.disconnect(); }
    }
    private static void removeRemote(Session session, String... paths) {
        for (String path : paths) try { exec(session, "rm -f -- " + shell(path), null); } catch (Exception ignored) { }
    }
    private static void setPrivatePermissions(Path path) {
        try { Files.setPosixFilePermissions(path, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)); }
        catch (Exception ignored) { }
    }
    private static String parent(String path) { int slash = path.lastIndexOf('/'); return slash <= 0 ? "." : path.substring(0, slash); }
    private static String firstLine(String value) { int newline = value.indexOf('\n'); return newline < 0 ? value.trim() : value.substring(0, newline).trim(); }
    static String withToolEnvironment(String executablePath, String command) {
        String directory = parent(executablePath);
        return "export LD_LIBRARY_PATH=" + shell(directory) + ":${LD_LIBRARY_PATH:-}; " + command;
    }
    static String verificationCommand(String dexpPath, String dimpPath, String remoteDirectory) {
        return "set -e; " + executableCheck(dexpPath) + executableCheck(dimpPath)
                + "mkdir -p " + shell(remoteDirectory) + " || { printf '%s\\n' "
                + shell("SSH 远端备份目录创建失败：" + remoteDirectory) + " >&2; exit 23; }; "
                + "test -w " + shell(remoteDirectory) + " && test -x " + shell(remoteDirectory)
                + " || { printf '%s\\n' " + shell("SSH 远端备份目录不可写或不可访问：" + remoteDirectory) + " >&2; exit 21; }; "
                + "uname -srm; " + toolStartupCheck(dexpPath) + toolStartupCheck(dimpPath);
    }

    private static String executableCheck(String path) {
        return "test -e " + shell(path) + " || { printf '%s\\n' "
                + shell("SSH 远端工具路径不存在或不可访问：" + path) + " >&2; exit 20; }; "
                + "test -f " + shell(path) + " && test -x " + shell(path) + " || { printf '%s\\n' "
                + shell("SSH 远端工具不可执行：" + path) + " >&2; exit 21; }; ";
    }

    private static String toolStartupCheck(String path) {
        return withToolEnvironment(path, shell(path) + " HELP 2>&1") + " || { printf '%s\\n' "
                + shell("DM 工具启动失败：" + path) + " >&2; exit 22; }; ";
    }

    static boolean exportCompletedWithWarnings(String output) {
        String value = output == null ? "" : output.toLowerCase(java.util.Locale.ROOT);
        return value.contains("terminate export success with")
                || value.contains("successfully exported no.");
    }
    private static String[] discoverNativeTools(Session session, String installationDirectory) throws Exception {
        if (blank(installationDirectory)) throw new IllegalArgumentException("DM 安装目录不能为空");
        String root = installationDirectory.trim().replaceAll("/+$", "");
        String bin = root.endsWith("/bin") ? root : root + "/bin";
        ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
        try {
            sftp.connect(CHANNEL_CONNECT_TIMEOUT);
            String dexp = null, dimp = null;
            @SuppressWarnings("unchecked")
            java.util.Vector<LsEntry> entries = sftp.ls(bin);
            for (LsEntry entry : entries) {
                String name = entry.getFilename();
                SftpATTRS attrs = entry.getAttrs();
                if (attrs == null || (attrs.getPermissions() & 0111) == 0) continue;
                if ("dexp".equals(name)) dexp = bin + "/dexp";
                if ("dimp".equals(name)) dimp = bin + "/dimp";
            }
            if (dexp == null || dimp == null)
                throw new IllegalArgumentException("DM 安装目录的 bin 中未同时发现可执行 dexp 和 dimp");
            return new String[] { dexp, dimp };
        } finally { sftp.disconnect(); }
    }
    private static String shell(String value) { return DmBackupCommandBuilder.shell(value); }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static final class ExecResult { final int exitCode; final String output; ExecResult(int exitCode, String output){this.exitCode=exitCode;this.output=output;} }
}
