package com.hrtoolkit.console.features.database.backup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScheduledBackupSpoolTest {
    @TempDir Path work;

    @Test
    void onlyTheNamedReceiverIsCancelledAndRemoved() throws Exception {
        Path root = ScheduledBackupSpool.root(work);
        Path cancelled = ScheduledBackupSpool.prepare(work);
        Path other = ScheduledBackupSpool.prepare(work);
        Path unrelated = Files.createFile(work.resolve("original.dmp"));
        Path partial = Files.createFile(cancelled.resolve("partial.dmp"));
        assertThat(ScheduledBackupSpool.require(root, partial.toString())).isEqualTo(partial);
        assertThatThrownBy(() -> ScheduledBackupSpool.require(root, unrelated.toString())).isInstanceOf(java.io.IOException.class);

        ScheduledBackupSpool.cancel(cancelled);
        assertThat(ScheduledBackupSpool.receiving(cancelled)).isFalse();
        assertThat(ScheduledBackupSpool.receiving(other)).isTrue();
        assertThatThrownBy(() -> ScheduledBackupSpool.receivingDirectory(work, cancelled.getFileName().toString()))
                .isInstanceOf(java.io.IOException.class);

        ScheduledBackupSpool.discard(cancelled);
        assertThat(Files.exists(cancelled)).isFalse();
        assertThat(Files.exists(other)).isTrue();
        assertThat(Files.exists(unrelated)).isTrue();
        ScheduledBackupSpool.cleanAtNodeStartup(work);
        assertThat(Files.exists(other)).isFalse();
        assertThat(Files.exists(unrelated)).isTrue();
    }
}
