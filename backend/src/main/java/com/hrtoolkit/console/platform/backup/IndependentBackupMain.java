package com.hrtoolkit.console.platform.backup;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.time.Clock;

/** One scheduled Dameng schema export on the local Linux database host. */
public final class IndependentBackupMain {
    private IndependentBackupMain() { }

    public static void main(String[] args) {
        System.exit(execute(args));
    }

    private static int execute(String[] args) {
        if (args.length != 1 || !args[0].startsWith("--plan=")) {
            System.err.println("Usage: java -jar hr-toolkit-backup.jar --plan=<absolute-private-plan.json>");
            return 2;
        }
        if (!"Linux".equals(System.getProperty("os.name"))) {
            System.err.println("Independent backup requires Linux.");
            return 2;
        }
        try {
            Path source = IndependentBackupPlan.absolute(args[0].substring("--plan=".length()));
            BackupFiles.requireEffectiveOwner(source);
            IndependentBackupPlan plan = IndependentBackupPlan.parse(BackupFiles.readPrivateFile(source, null), source);
            UserPrincipal owner = BackupFiles.requireDirectory(plan.backupRoot, null);
            BackupFiles.requirePrivateFile(source, owner);
            BackupExecutablePolicy.verify(plan.executable, plan.dexpOwnerUid, BackupExecutablePolicy.ownerUid(source));
            IndependentBackupRunner.Outcome outcome = new IndependentBackupRunner(Clock.systemUTC(), ProcessBuilder::start)
                    .run(plan);
            System.out.println(outcome.name());
            switch (outcome) {
                case ARTIFACT_UNVERIFIED: return 0;
                case FAILED: return 1;
                case BUSY: return 3;
                case RECOVERY_REQUIRED: return 4;
                default: throw new AssertionError(outcome);
            }
        } catch (IllegalArgumentException | IOException failure) {
            // Jackson/native exceptions can include values from the credential file.
            System.err.println("Backup configuration or local filesystem operation failed.");
            return 2;
        }
    }
}
