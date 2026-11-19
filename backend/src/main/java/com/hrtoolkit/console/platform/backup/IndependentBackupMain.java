package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.backupbridge.BackupMailbox;
import com.hrtoolkit.console.platform.maintenance.LocalDatabaseLock;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.UserPrincipal;
import java.time.Clock;

/** One scheduled database export on the local Linux database host. */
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
            String installed = BackupFiles.readPrivateFile(source, null);
            boolean oneTime = command.action == BackupCommand.Action.EXPORT_ONCE;
            JsonNode exportOptions = oneTime ? BackupCommand.readOptions(System.in) : null;
            IndependentBackupPlan plan = oneTime
                    ? IndependentBackupPlan.forOneTimeExport(installed, source, exportOptions)
                    : IndependentBackupPlan.parse(installed, source);
            Clock clock = Clock.systemUTC();
            ScheduledBackupStore schedule = new ScheduledBackupStore(
                    source.resolveSibling(source.getFileName() + ".schedule"), clock, plan.bindingIdentity());
            switch (command.action) {
                case SHOW: return showSchedule(schedule.read(), plan);
                case SET:
                    BackupCommand.Update update = BackupCommand.readUpdate(System.in);
                    if (update.enabled && plan.oneTimeExport()) throw new IllegalArgumentException("A scheduled backup cannot use one-time options");
                    if (update.dmOptions != null && !plan.supportsScheduleOptions()) throw new IllegalArgumentException("Dameng schedule required");
                    return showSchedule(schedule.replace(null, update, () -> true), plan);
                case MANAGEMENT:
                    pollManagement(command, schedule, plan, installed, clock, backupUid);
                    return 0;
                case TICK:
                    if (plan.oneTimeExport()) throw new IllegalArgumentException("A scheduled backup cannot use one-time options");
                    if (!schedule.isDue()) return 0;
                    break;
                case EXPORT_ONCE:
                case RUN: break;
                default: throw new AssertionError(command.action);
            }
            verifyInstall(plan, backupUid);
            ScheduledBackupStore.Snapshot scheduled = command.action == BackupCommand.Action.TICK ? schedule.read() : null;
            IndependentBackupRunner.Permit permit = scheduled == null ? () -> true : () -> schedule.claimDue(scheduled.revision);
            IndependentBackupRunner runner = new IndependentBackupRunner(clock, ProcessBuilder::start);
            LocalDatabaseLock registry = new LocalDatabaseLock(command.registry);
            IndependentBackupRunner.Outcome outcome = command.requestId == null
                    ? runner.run(plan, registry, permit, () -> schedule.retentionCopiesOr(plan.retentionCopies),
                            scheduled != null && !plan.mysql() ? scheduled.dmOptions : null)
                    : runner.runRequested(plan, registry, permit, command.requestId,
                            BackupFiles.sha256(exportOptions.toString().getBytes(StandardCharsets.UTF_8)));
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

    private static void pollManagement(BackupCommand command, ScheduledBackupStore schedule, IndependentBackupPlan plan,
                                       String installed, Clock clock, long backupUid) throws IOException {
        BackupManagementWorker.ExportExecutor exporter = command.managedExportEnabled && plan.supportsScheduleOptions()
                ? (request, permit) -> {
                    IndependentBackupPlan export = IndependentBackupPlan.forOneTimeExport(installed, plan.source, request.exportOptions);
                    verifyInstall(export, backupUid);
                    return new IndependentBackupRunner(clock, ProcessBuilder::start).runRequested(export,
                            new LocalDatabaseLock(command.registry), permit, request.id,
                            BackupFiles.sha256(request.exportOptions.toString().getBytes(StandardCharsets.UTF_8)));
                } : null;
        BackupManagementWorker.poll(new BackupMailbox(command.management, BackupMailbox.Side.BACKUP),
                schedule, plan, clock, exporter);
    }

    private static void verifyInstall(IndependentBackupPlan plan, long backupUid) throws IOException {
        UserPrincipal owner = BackupFiles.requireDirectory(plan.backupRoot, null);
        BackupFiles.requirePrivateFile(plan.source, owner);
        BackupExecutablePolicy.verify(plan.executable, plan.executableOwnerUid, backupUid);
    }

    private static int showSchedule(ScheduledBackupStore.Snapshot schedule, IndependentBackupPlan plan) {
        System.out.println(BackupManagementWorker.scheduleView(schedule, plan));
        return 0;
    }
}
