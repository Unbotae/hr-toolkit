package com.hrtoolkit.console.bootstrap;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseBackupCronTest {
    private static final String EXISTING = "SHELL=/bin/bash\n# keep this comment\n15 2 * * * /backup/unrelated\n";
    private static final String TAG = " # hr-toolkit-dm-backup:scope";
    private static final String ENTRY = "* * * * * /path/to/java --role=database-backup-tick" + TAG;

    @Test
    void replacesOnlyItsOwnEntryAndKeepsOtherBytes() {
        String other = "10 5 * * * /backup/other # hr-toolkit-dm-backup:other\n";
        String initial = EXISTING + other + "14 1 * * * /old" + TAG + "\n";
        assertThat(DatabaseBackupCron.replaceEntry(initial, TAG, ENTRY)).isEqualTo(EXISTING + other + ENTRY + "\n");
        assertThat(DatabaseBackupCron.replaceEntry(EXISTING + other + ENTRY + "\n", TAG, ENTRY))
                .isEqualTo(EXISTING + other + ENTRY + "\n");
        assertThat(DatabaseBackupCron.replaceEntry(initial, TAG, null)).isEqualTo(EXISTING + other);
    }

    @Test
    void verifiesReadBackAndRestoresItsPreviousEntryIfThePlanWriteFails() throws Exception {
        MemoryCron cron = new MemoryCron();
        DatabaseBackupCron.manage(cron, TAG, ENTRY, () -> { });
        assertThat(cron.table).isEqualTo(EXISTING + ENTRY + "\n");
        assertThat(cron.writes).isEqualTo(1);
        DatabaseBackupCron.manage(cron, TAG, ENTRY, () -> { });
        assertThat(cron.writes).isEqualTo(1);
        assertThatThrownBy(() -> DatabaseBackupCron.manage(cron, TAG, null, () -> {
            throw new IOException("test plan unavailable");
        })).isInstanceOf(IOException.class).hasMessage("test plan unavailable");
        assertThat(cron.table).isEqualTo(EXISTING + ENTRY + "\n");
    }

    @Test
    void restoresTheOwnedEntryWithoutDiscardingConcurrentUnrelatedChanges() throws Exception {
        MemoryCron cron = new MemoryCron();
        DatabaseBackupCron.manage(cron, TAG, ENTRY, () -> { });
        String unrelated = "# an unrelated edit after publication\n";
        assertThatThrownBy(() -> DatabaseBackupCron.manage(cron, TAG, null, () -> {
            cron.table += unrelated;
            throw new IOException("test plan unavailable");
        })).isInstanceOf(IOException.class).hasMessage("test plan unavailable");
        assertThat(cron.table).contains(unrelated);
        assertThat(DatabaseBackupCron.entries(cron.table, TAG)).containsExactly(ENTRY);
    }

    @Test
    void requiresVerifiedCronReadBackBeforeChangingThePlan() {
        MemoryCron cron = new MemoryCron();
        cron.keepWrites = false;
        assertThatThrownBy(() -> DatabaseBackupCron.manage(cron, TAG, ENTRY, () -> {
            throw new AssertionError("plan should not commit");
        })).isInstanceOf(IOException.class).hasMessageContaining("回读");
        assertThat(cron.table).isEqualTo(EXISTING);
    }

    private static final class MemoryCron implements DatabaseBackupCron.Table {
        String table = EXISTING;
        int writes;
        boolean keepWrites = true;

        @Override public String read() { return table; }
        @Override public void write(String replacement) {
            writes++;
            if (keepWrites) table = replacement;
        }
    }
}
