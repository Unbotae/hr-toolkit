package com.hrtoolkit.console.platform.backupbridge;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Paths;
import org.junit.jupiter.api.Test;

class BackupMailboxTest {
    @Test void rejectsRelativeAndUnnormalizedRoots() {
        assertThrows(IOException.class, () -> new BackupMailbox(Paths.get("mailbox"), BackupMailbox.Side.BACKUP));
        assertThrows(IOException.class, () -> new BackupMailbox(
                Paths.get(".").toAbsolutePath().normalize().resolve("unused").resolve("..").resolve("mailbox"),
                BackupMailbox.Side.MAINTENANCE));
    }

    @Test void rejectsAnUnsupportedPlatform() {
        assumeTrue(!"Linux".equals(System.getProperty("os.name")));
        assertThrows(IOException.class, () -> new BackupMailbox(
                Paths.get(".").toAbsolutePath().normalize(), BackupMailbox.Side.BACKUP));
    }
}
