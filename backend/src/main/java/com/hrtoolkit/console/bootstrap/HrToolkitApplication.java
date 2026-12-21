package com.hrtoolkit.console.bootstrap;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

public final class HrToolkitApplication {
    private HrToolkitApplication() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "--center-script".equals(args[0])) {
            System.exit(BundledCenterLauncher.run(applicationDirectory(), args[1]));
            return;
        }
        if (args.length > 0 && "--local-launcher".equals(args[0])) {
            LinuxLauncher.run(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        RuntimeOptions options = RuntimeOptions.parse(args, applicationDirectory(), ReleaseRole.read());
        if (options.getRole() == RuntimeOptions.Role.DATABASE_BACKUP_TICK
                || options.getRole() == RuntimeOptions.Role.DATABASE_BACKUP_PLAN) {
            DatabaseServerBackupTick.checkPrivateWorkDirectory(options.getWorkDir());
        }
        if (options.getRole() == RuntimeOptions.Role.DATABASE_BACKUP_PLAN) {
            DatabaseServerBackupPlan.run(options, System.in, System.out);
            return;
        }
        RuntimeInstanceLock instanceLock;
        try { instanceLock = RuntimeInstanceLock.acquire(options.getWorkDir()); }
        catch (RuntimeInstanceLock.AlreadyRunningException busy) {
            if (options.getRole() == RuntimeOptions.Role.DATABASE_BACKUP_TICK) return;
            throw busy;
        }
        try {
            if (options.getRole() == RuntimeOptions.Role.CENTER) {
                CenterProcess.run(options);
                return;
            }
            if (options.getRole() == RuntimeOptions.Role.DATABASE_BACKUP_TICK) {
                DatabaseServerBackupTick.run(options);
                return;
            }
            NodeProcess.run(options);
        } finally {
            instanceLock.close();
        }
    }

    private static Path applicationDirectory() {
        try {
            URI location = HrToolkitApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            Path path = Paths.get(location).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path.getParent();
            }
        } catch (Exception ignored) {
            // Fall back to the working directory for IDE and unusual class loaders.
        }
        return Paths.get(".").toAbsolutePath().normalize();
    }
}
