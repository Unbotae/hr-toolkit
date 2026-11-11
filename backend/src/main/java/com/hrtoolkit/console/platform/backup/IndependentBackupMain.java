package com.hrtoolkit.console.platform.backup;

import com.hrtoolkit.console.platform.maintenance.LocalDatabaseLock;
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
        if (!"Linux".equals(System.getProperty("os.name"))) {
            System.err.println("Independent backup requires Linux.");
            return 2;
        }
        try {
            BackupCommand command = BackupCommand.parse(args);
            Path source = command.plan;
            BackupFiles.requireEffectiveOwner(source);
            long backupUid = BackupExecutablePolicy.ownerUid(source);
            if (backupUid == 0) throw new IOException("Backup requires a non-root identity");
            IndependentBackupPlan plan = IndependentBackupPlan.parse(BackupFiles.readPrivateFile(source, null), source);
            ScheduledBackupStore schedule = new ScheduledBackupStore(
                    source.resolveSibling(source.getFileName() + ".schedule"), Clock.systemUTC(),
                    plan.taskId + ":" + plan.port + ":" + plan.schema + ":" + plan.backupRoot);
            switch (command.action) {
                case SHOW: return showSchedule(schedule.read());
                case SET:
                    BackupCommand.Update update = BackupCommand.readUpdate(System.in);
                    return showSchedule(schedule.replace(update.expectedRevision, update.enabled, update.zone, update.time));
                case TICK:
                    if (!schedule.isDue()) return 0;
                    break;
                case RUN: break;
                default: throw new AssertionError(command.action);
            }
            UserPrincipal owner = BackupFiles.requireDirectory(plan.backupRoot, null);
            BackupFiles.requirePrivateFile(source, owner);
            BackupExecutablePolicy.verify(plan.executable, plan.dexpOwnerUid, backupUid);
            IndependentBackupRunner.Permit permit = command.action == BackupCommand.Action.TICK
                    ? schedule::claimDue : () -> true;
            IndependentBackupRunner.Outcome outcome = new IndependentBackupRunner(Clock.systemUTC(), ProcessBuilder::start)
                    .run(plan, new LocalDatabaseLock(command.registry), permit);
            if (outcome == IndependentBackupRunner.Outcome.NOT_DUE) return 0;
            System.out.println(outcome.name());
            switch (outcome) {
                case ARTIFACT_UNVERIFIED: return 0;
                case FAILED: return 1;
                case BUSY: return 3;
                case RECOVERY_REQUIRED: return 4;
                default: throw new AssertionError(outcome);
            }
        } catch (ScheduledBackupStore.RevisionConflictException conflict) {
            System.out.println(IndependentBackupPlan.JSON.createObjectNode()
                    .put("status", "REVISION_CONFLICT").put("currentRevision", conflict.actualRevision));
            return 5;
        } catch (IllegalArgumentException | IOException failure) {
            // Jackson/native exceptions can include values from the credential file.
            System.err.println("Backup configuration or local filesystem operation failed.");
            return 2;
        }
    }

    private static int showSchedule(ScheduledBackupStore.Snapshot schedule) {
        System.out.println(IndependentBackupPlan.JSON.createObjectNode().put("revision", schedule.revision)
                .put("enabled", schedule.enabled).put("zone", schedule.zone.getId()).put("time", schedule.time.toString()));
        return 0;
    }
}
