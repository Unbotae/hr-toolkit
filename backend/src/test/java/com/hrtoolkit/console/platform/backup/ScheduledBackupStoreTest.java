package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledOnOs(OS.LINUX)
class ScheduledBackupStoreTest {
    private static final ZoneId UTC = ZoneId.of("UTC");
    private static final String NOON = "2026-11-11T12:00:00Z";
    private static final String PLAN_IDENTITY = "js-backup:5236:JS:/var/lib/backup/js";

    @TempDir Path temporary;

    @Test void settingsAreVersionedAndDisablePreservesThePriorClaim() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore store = store(directory, NOON);
        assertSnapshot(store.read(), 0, false, UTC, LocalTime.MIDNIGHT);
        assertFalse(store.claimDue());
        LocalTime due = LocalTime.of(11, 45);
        assertSnapshot(store.replace(0, true, UTC, due), 1, true, UTC, due);
        assertTrue(store.claimDue());
        ScheduledBackupStore reloaded = store(directory, NOON);
        assertSnapshot(reloaded.read(), 1, true, UTC, due);
        ScheduledBackupStore.RevisionConflictException conflict = assertThrows(
                ScheduledBackupStore.RevisionConflictException.class, () -> reloaded.replace(0, false, UTC, due));
        assertEquals(0, conflict.expectedRevision);
        assertEquals(1, conflict.actualRevision);
        assertSnapshot(reloaded.replace(1, false, UTC, due), 2, false, UTC, due);
        assertFalse(store(directory, "2026-11-12T12:00:00Z").claimDue());
        assertSnapshot(reloaded.replace(2, true, UTC, due), 3, true, UTC, due);
        assertFalse(store(directory, "2026-11-11T12:00:01Z").claimDue());
        assertTrue(store(directory, "2026-11-12T12:00:00Z").claimDue());
    }

    @Test void onlyTheCurrentDateCanBeClaimedAtOrAfterItsDueTime() throws Exception {
        Path directory = privateDirectory();
        store(directory, "2026-11-11T00:00:00Z").replace(0, true, UTC, LocalTime.of(8, 0));
        assertFalse(store(directory, "2026-11-12T07:59:59Z").claimDue());
        assertTrue(store(directory, "2026-11-12T08:00:00Z").claimDue());
        assertFalse(store(directory, "2026-11-12T23:59:59Z").claimDue());
        assertFalse(store(directory, "2026-11-11T23:59:59Z").claimDue());
        assertTrue(store(directory, "2026-11-13T19:27:00Z").claimDue());
    }

    @Test void checkingWhetherThePlanIsDueDoesNotConsumeTheClaim() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore store = store(directory, NOON);
        assertFalse(store.isDue());
        store.replace(0, true, UTC, LocalTime.NOON);
        assertTrue(store.isDue());
        assertTrue(store.isDue());
        assertTrue(store.claimDue());
        assertFalse(store.isDue());
    }

    @Test void repeatedDstMinuteIsDueAtTheFirstOccurrence() throws Exception {
        Path directory = privateDirectory();
        ZoneId newYork = ZoneId.of("America/New_York");
        store(directory, NOON).replace(0, true, newYork, LocalTime.of(1, 30));
        assertFalse(store(directory, "2026-11-01T05:29:59Z").claimDue());
        assertTrue(store(directory, "2026-11-01T05:30:00Z").claimDue());
        assertFalse(store(directory, "2026-11-01T06:30:00Z").claimDue());
    }

    @Test void secondPassThroughAnEarlierWallMinuteRemainsDue() throws Exception {
        Path directory = privateDirectory();
        store(directory, NOON).replace(0, true, ZoneId.of("America/New_York"), LocalTime.of(1, 30));
        assertTrue(store(directory, "2026-11-01T06:00:00Z").claimDue());
    }

    @Test void skippedDstMinuteIsDueWhenTheGapEnds() throws Exception {
        Path directory = privateDirectory();
        store(directory, NOON).replace(0, true, ZoneId.of("America/New_York"), LocalTime.of(2, 30));
        assertFalse(store(directory, "2026-03-08T06:59:59Z").claimDue());
        assertTrue(store(directory, "2026-03-08T07:00:00Z").claimDue());
    }

    @Test void zoneChangesCannotClaimAnEarlierDateOrARepeatedInstant() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore store = store(directory, "2026-11-11T00:10:00Z");
        store.replace(0, true, UTC, LocalTime.MIDNIGHT);
        assertTrue(store.claimDue());
        store.replace(1, true, ZoneId.of("America/Adak"), LocalTime.MIDNIGHT);
        assertFalse(store(directory, "2026-11-11T00:11:00Z").claimDue());
        assertFalse(store(directory, "2026-11-11T23:59:59Z").claimDue());
        assertTrue(store(directory, "2026-11-12T10:00:00Z").claimDue());
        store.replace(2, true, ZoneId.of("Pacific/Kiritimati"), LocalTime.MIDNIGHT);
        assertFalse(store(directory, "2026-11-12T10:00:00Z").claimDue());
        assertTrue(store(directory, "2026-11-12T10:01:00Z").claimDue());
    }

    @Test void rejectsSubMinuteScheduleWithoutWritingSettings() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore store = store(directory, NOON);
        assertThrows(IllegalArgumentException.class, () -> store.replace(0, true, UTC, LocalTime.of(7, 0, 1)));
        assertThrows(IllegalArgumentException.class, () -> store.replace(0, true, UTC, LocalTime.of(7, 0, 0, 1)));
        assertSnapshot(store.read(), 0, false, UTC, LocalTime.MIDNIGHT);
    }

    @Test void rejectsCorruptStateForReadReplaceAndClaim() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore store = store(directory, NOON);
        store.replace(0, true, UTC, LocalTime.of(8, 0));
        Path settings = directory.resolve("schedule.json");
        String initial = new String(Files.readAllBytes(settings), StandardCharsets.UTF_8);
        String corrupt = initial.replace("08:00", "8:00");
        Files.write(settings, corrupt.getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, store::read);
        assertThrows(IOException.class, () -> store.replace(1, false, UTC, LocalTime.of(8, 0)));
        assertThrows(IOException.class, store::claimDue);
        assertEquals(corrupt, new String(Files.readAllBytes(settings), StandardCharsets.UTF_8));
    }

    @Test void refusesScheduleAccessAfterTheFixedBackupPlanChanges() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore original = store(directory, NOON);
        original.replace(0, true, UTC, LocalTime.MIDNIGHT);
        for (String identity : new String[]{"js-backup:5236:GD:/var/lib/backup/js", "js-backup:5236:JS:/other/js"}) {
            ScheduledBackupStore changed = store(directory, NOON, identity);
            assertThrows(IOException.class, changed::read);
            assertThrows(IOException.class, changed::isDue);
            assertThrows(IOException.class, changed::claimDue);
            assertThrows(IOException.class, () -> changed.replace(1, false, UTC, LocalTime.MIDNIGHT));
        }
        assertSnapshot(original.read(), 1, true, UTC, LocalTime.MIDNIGHT);
        assertTrue(original.claimDue());
    }

    @Test void refusesPersistedSettingsWithoutAPlanIdentity() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore store = store(directory, NOON);
        store.replace(0, true, UTC, LocalTime.MIDNIGHT);
        Path settings = directory.resolve("schedule.json");
        ObjectNode data = (ObjectNode) IndependentBackupPlan.JSON.readTree(Files.readAllBytes(settings));
        data.remove("planIdentity");
        Files.write(settings, IndependentBackupPlan.JSON.writeValueAsBytes(data));
        assertThrows(IOException.class, store::read);
        assertThrows(IOException.class, store::claimDue);
    }

    @Test void rejectsEmptyOrOversizedPlanIdentity() {
        assertThrows(IllegalArgumentException.class, () -> store(temporary, NOON, ""));
        assertThrows(IllegalArgumentException.class, () -> store(temporary, NOON, null));
        assertThrows(IllegalArgumentException.class, () -> store(temporary, NOON, new String(new char[8192])));
    }

    @Test void refusesAnExistingScheduleWithItsStableLockMissing() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore store = store(directory, NOON);
        store.replace(0, true, UTC, LocalTime.MIDNIGHT);
        Path lock = directory.resolve("schedule.lock");
        Files.move(lock, directory.resolve("detached.lock"));
        assertThrows(IOException.class, store::claimDue);
        assertFalse(Files.exists(lock));
    }

    @Test void rejectsASymlinkedDirectoryAndNonPrivateSettings() throws Exception {
        Path directory = privateDirectory();
        ScheduledBackupStore store = store(directory, NOON);
        store.replace(0, true, UTC, LocalTime.MIDNIGHT);
        Path alias = Files.createSymbolicLink(temporary.resolve("alias"), directory);
        assertThrows(IOException.class, () -> store(alias, NOON).claimDue());
        Path settings = directory.resolve("schedule.json");
        Files.setPosixFilePermissions(settings, PosixFilePermissions.fromString("rw-r-----"));
        assertThrows(IOException.class, store::claimDue);
    }

    @Test void concurrentJavaProcessesGrantExactlyOneClaimUnderTheStableLock() throws Exception {
        Path directory = privateDirectory();
        store(directory, NOON).replace(0, true, UTC, LocalTime.MIDNIGHT);
        Path lockPath = directory.resolve("schedule.lock");
        Object inode = Files.getAttribute(lockPath, "unix:ino");
        List<Process> children = new ArrayList<>();
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        try {
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.WRITE);
                 FileLock lock = channel.lock()) {
                for (int index = 0; index < 3; index++) {
                    Path ready = directory.resolve("ready-" + index);
                    children.add(new ProcessBuilder(java, "-cp", classPath, ClaimProcess.class.getName(),
                            directory.toString(), ready.toString(), PLAN_IDENTITY).inheritIO().start());
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!Files.exists(ready) && System.nanoTime() < deadline) Thread.sleep(10);
                    assertTrue(Files.exists(ready));
                }
                for (Process child : children) assertFalse(child.waitFor(200, TimeUnit.MILLISECONDS));
            }
            int grants = 0;
            for (Process child : children) {
                assertTrue(child.waitFor(15, TimeUnit.SECONDS));
                int result = child.exitValue();
                assertTrue(result == 0 || result == 3, "Unexpected child exit " + result);
                if (result == 0) grants++;
            }
            assertEquals(1, grants);
            assertEquals(inode, Files.getAttribute(lockPath, "unix:ino"));
        } finally {
            for (Process child : children) {
                if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    public static final class ClaimProcess {
        public static void main(String[] args) throws Exception {
            ScheduledBackupStore store = store(Paths.get(args[0]), NOON, args[2]);
            Files.createFile(Paths.get(args[1]));
            System.exit(store.claimDue() ? 0 : 3);
        }
    }

    private Path privateDirectory() throws IOException {
        return Files.createDirectory(temporary.toRealPath().resolve("schedule"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static ScheduledBackupStore store(Path directory, String time) {
        return store(directory, time, PLAN_IDENTITY);
    }

    private static ScheduledBackupStore store(Path directory, String time, String planIdentity) {
        return new ScheduledBackupStore(directory, Clock.fixed(Instant.parse(time), ZoneOffset.UTC), planIdentity);
    }

    private static void assertSnapshot(ScheduledBackupStore.Snapshot snapshot, long revision, boolean enabled,
                                       ZoneId zone, LocalTime time) {
        assertEquals(revision, snapshot.revision);
        assertEquals(enabled, snapshot.enabled);
        assertEquals(zone, snapshot.zone);
        assertEquals(time, snapshot.time);
    }
}
