package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.nio.file.Path;
import java.util.List;

public interface DmBackupRuntime {
    interface OperationLease {
        void release() throws Exception;
    }

    final class OperationBusyException extends java.io.IOException {
        public OperationBusyException() {
            super("数据库服务器已有备份或还原任务正在执行或待核查");
        }
    }

    final class OperationNotAcquiredException extends java.io.IOException {
        public OperationNotAcquiredException() {
            super("无法在数据库服务器建立备份占用，请检查备份账号工作目录");
        }
    }

    final class OperationUnconfirmedException extends java.io.IOException {
        public OperationUnconfirmedException(Exception cause) {
            super("未收到数据库服务器的任务终态，请核对远端进程、工具日志和备份文件后再处理", cause);
        }
    }
    Verification verifyAndInstallKey(VerificationRequest request) throws Exception;
    default OperationLease acquireOperation(ToolkitConfig.DatabaseBackup connection, int databasePort,
                                            String operationId) throws Exception {
        return () -> { };
    }
    default String dexpHelp(ToolkitConfig.DatabaseBackup connection) throws Exception { return ""; }
    RunResult execute(BackupCommand command, Path localTarget, LineListener listener) throws Exception;
    RunResult restore(RestoreCommand command, LineListener listener) throws Exception;

    interface LineListener { void onLine(String line); }

    final class VerificationRequest {
        private final String host, username, password, installationDirectory, dexpPath, dimpPath, remoteDirectory;
        private final int port;
        private final Path privateKeyPath, localDirectory;

        public VerificationRequest(String host, int port, String username, String password, String dexpPath,
                                   String dimpPath, String remoteDirectory, Path privateKeyPath, Path localDirectory) {
            this(host, port, username, password, null, dexpPath, dimpPath, remoteDirectory, privateKeyPath, localDirectory);
        }

        public VerificationRequest(String host, int port, String username, String password, String installationDirectory,
                                   String dexpPath, String dimpPath, String remoteDirectory, Path privateKeyPath,
                                   Path localDirectory) {
            this.host = host; this.port = port; this.username = username; this.password = password;
            this.installationDirectory = installationDirectory;
            this.dexpPath = dexpPath; this.dimpPath = dimpPath; this.remoteDirectory = remoteDirectory;
            this.privateKeyPath = privateKeyPath; this.localDirectory = localDirectory;
        }
        public String getHost() { return host; }
        public int getPort() { return port; }
        public String getUsername() { return username; }
        public String getPassword() { return password; }
        public String getInstallationDirectory() { return installationDirectory; }
        public String getDexpPath() { return dexpPath; }
        public String getDimpPath() { return dimpPath; }
        public String getRemoteDirectory() { return remoteDirectory; }
        public Path getPrivateKeyPath() { return privateKeyPath; }
        public Path getLocalDirectory() { return localDirectory; }
    }

    final class Verification {
        private final String serverIdentity, dexpVersion, dexpPath, dimpPath;
        public Verification(String serverIdentity, String dexpVersion) {
            this(serverIdentity, dexpVersion, null, null);
        }
        public Verification(String serverIdentity, String dexpVersion, String dexpPath, String dimpPath) {
            this.serverIdentity = serverIdentity; this.dexpVersion = dexpVersion;
            this.dexpPath = dexpPath; this.dimpPath = dimpPath;
        }
        public String getServerIdentity() { return serverIdentity; }
        public String getDexpVersion() { return dexpVersion; }
        public String getDexpPath() { return dexpPath; }
        public String getDimpPath() { return dimpPath; }
    }

    final class BackupCommand {
        private final ToolkitConfig.DatabaseBackup connection;
        private final String command, remoteDmp, remoteLog;
        private final String connectionInput;
        public BackupCommand(ToolkitConfig.DatabaseBackup connection, String command, String remoteDmp, String remoteLog,
                             String connectionInput) {
            this.connection = connection; this.command = command; this.remoteDmp = remoteDmp; this.remoteLog = remoteLog;
            this.connectionInput = connectionInput;
        }
        public ToolkitConfig.DatabaseBackup getConnection() { return connection; }
        public String getCommand() { return command; }
        public String getRemoteDmp() { return remoteDmp; }
        public String getRemoteLog() { return remoteLog; }
        String connectionInput() { return connectionInput; }
    }

    final class RestoreCommand {
        private final ToolkitConfig.DatabaseBackup connection;
        private final String command;
        private final Path localSource;
        private final String connectionInput;
        private final String remoteDmp, remoteLog;
        public RestoreCommand(ToolkitConfig.DatabaseBackup connection, String command, Path localSource,
                              String remoteDmp, String remoteLog, String connectionInput) {
            this.connectionInput=connectionInput;
            this.connection = connection; this.command = command; this.localSource = localSource;
            this.remoteDmp = remoteDmp; this.remoteLog = remoteLog;
        }
        public ToolkitConfig.DatabaseBackup getConnection() { return connection; }
        public String getCommand() { return command; }
        String connectionInput() { return connectionInput; }
        public Path getLocalSource() { return localSource; }
        public String getRemoteDmp() { return remoteDmp; }
        public String getRemoteLog() { return remoteLog; }
    }

    final class RunResult {
        private final int exitCode;
        private final long remoteSize;
        public RunResult(int exitCode, long remoteSize) { this.exitCode = exitCode; this.remoteSize = remoteSize; }
        public int getExitCode() { return exitCode; }
        public long getRemoteSize() { return remoteSize; }
    }
}
