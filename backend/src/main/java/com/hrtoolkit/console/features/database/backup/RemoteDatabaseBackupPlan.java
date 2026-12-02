package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.time.Instant;

/** Shared wire validation for application-node schedules and their download timeout. */
public final class RemoteDatabaseBackupPlan {
    public static final int DOWNLOAD_TIMEOUT = 480_000;
    private RemoteDatabaseBackupPlan() {}
    public static void checkChange(DatabaseBackupService.ScheduleInput change) {
        if (change.publicationId == null || !change.publicationId.matches("[0-9a-f]{32}") || change.publicationId.equals(change.previousPublicationId)
                || change.previousPublicationId != null && !change.previousPublicationId.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("计划发布编号无效，请刷新后重新保存");
        }
        DatabaseBackupService.prepareSchedule(change, new ToolkitConfig.BackupSchedule(), Instant.now());
    }

}
