package com.hrtoolkit.console.features.database.backup;

import java.io.IOException;

/** Both the database-side scheduler and the SSH backup worker claim the same database instance. */
final class DatabaseBackupLock {
    private static final int BUSY = 42;
    private static final int NOT_ACQUIRED = 41;
    private final String commands;
    private final String owner;

    DatabaseBackupLock(int databasePort, String operationId) {
        int port = databasePort > 0 ? databasePort : 5236;
        if (port > 65535 || operationId == null || !operationId.matches("[a-f0-9-]{36}")) {
            throw new IllegalArgumentException("数据库备份占用标识无效");
        }
        commands = "set -eu; umask 077; home=$(getent passwd \"$(id -u)\" | cut -d: -f6); "
                + "case \"$home\" in /*) ;; *) exit " + NOT_ACQUIRED + ";; esac; "
                + "top=\"$home/.hr-toolkit-dm-locks\"; lock=\"$top/port-" + port + "\"; ";
        owner = "\"$lock/" + operationId + "\"";
    }

    void acquire(CommandRunner runner) throws IOException {
        int exit = run(runner, commands + "if ! (test ! -L \"$top\" && mkdir -p \"$top\" && chmod 700 \"$top\"); "
                + "then exit " + NOT_ACQUIRED + "; fi; "
                + "if reason=$(LC_ALL=C mkdir \"$lock\" 2>&1); then mkdir " + owner + "; "
                + "else case \"$reason\" in *': File exists') exit " + BUSY
                + ";; *) exit " + NOT_ACQUIRED + ";; esac; fi");
        if (exit == BUSY) throw new DmBackupRuntime.OperationBusyException();
        if (exit == NOT_ACQUIRED) throw new DmBackupRuntime.OperationNotAcquiredException();
        if (exit != 0) throw unconfirmed();
    }

    void release(CommandRunner runner) throws IOException {
        int exit = run(runner, commands + "test ! -L \"$top\"; test ! -L \"$lock\"; rmdir " + owner + "; rmdir \"$lock\"");
        if (exit != 0) throw unconfirmed();
    }

    private static int run(CommandRunner runner, String command) throws IOException {
        try {
            return runner.run(command);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new DmBackupRuntime.OperationUnconfirmedException(failure);
        }
    }

    private static DmBackupRuntime.OperationUnconfirmedException unconfirmed() {
        return new DmBackupRuntime.OperationUnconfirmedException(new IOException("数据库服务器未确认占用状态"));
    }

    interface CommandRunner {
        int run(String command) throws Exception;
    }
}
