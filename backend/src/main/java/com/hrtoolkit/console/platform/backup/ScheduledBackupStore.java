package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.DamengScheduleOptions;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.zone.ZoneRules;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class ScheduledBackupStore {
    private static final Object LOCAL_LOCK = new Object();
    private static final int MAX_PLAN_IDENTITY_JSON_BYTES = 6 * 1024;
    private static final String MANAGEMENT_REQUEST_ID = "lastManagementRequestId";
    private static final List<String> FIELDS = Arrays.asList(
            "version", "planIdentity", "revision", "enabled", "zone", "time", "lastClaimedDate", "lastClaimedAt",
            MANAGEMENT_REQUEST_ID, "retentionCopies", "dmOptions");
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final State DISABLED = new State(new Snapshot(0, false, ZoneId.of("UTC"), LocalTime.MIDNIGHT, null, null),
            null, null, null);

    private final Path directory;
    private final Path settings;
    private final Path lockPath;
    private final Clock clock;
    private final String planIdentity;

    ScheduledBackupStore(Path directory, Clock clock, String planIdentity) {
        this.directory = IndependentBackupPlan.absolute(directory.toString());
        this.settings = this.directory.resolve("schedule.json");
        this.lockPath = this.directory.resolve("schedule.lock");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.planIdentity = requirePlanIdentity(planIdentity);
    }

    private static String requirePlanIdentity(String identity) {
        if (identity == null || identity.isEmpty() || identity.length() > MAX_PLAN_IDENTITY_JSON_BYTES
                || !StandardCharsets.UTF_8.newEncoder().canEncode(identity)) {
            throw new IllegalArgumentException("Invalid backup plan identity");
        }
        // Leave space for the schedule fields in the 8 KiB configuration limit, including JSON escaping.
        try {
            if (IndependentBackupPlan.JSON.writeValueAsBytes(identity).length > MAX_PLAN_IDENTITY_JSON_BYTES) {
                throw new IllegalArgumentException("Backup plan identity is too large");
            }
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Invalid backup plan identity", invalid);
        }
        return identity;
    }

    Snapshot read() throws IOException {
        return withLock(state -> state.settings);
    }

    Integer retentionCopiesOr(Integer fallback) throws IOException {
        if (isMissing(directory)) return fallback;
        Integer retention = read().retentionCopies;
        return retention == null ? fallback : retention;
    }

    Snapshot replace(long expectedRevision, boolean enabled, ZoneId zone, LocalTime time) throws IOException {
        return replace(null, expectedRevision, enabled, zone, time, null, null, () -> true);
    }

    Snapshot replaceForRequest(UUID requestId, long expectedRevision, boolean enabled, ZoneId zone, LocalTime time)
            throws IOException {
        return replaceForRequest(requestId, expectedRevision, enabled, zone, time, () -> true);
    }

    Snapshot replaceForRequest(UUID requestId, long expectedRevision, boolean enabled, ZoneId zone, LocalTime time,
                               BooleanSupplier eligible) throws IOException {
        return replace(Objects.requireNonNull(requestId, "requestId"), expectedRevision, enabled, zone, time, null, null,
                Objects.requireNonNull(eligible, "eligible"));
    }

    Snapshot replace(UUID requestId, BackupCommand.Update update, BooleanSupplier eligible) throws IOException {
        return replace(requestId, update.expectedRevision, update.enabled, update.zone, update.time,
                update.retentionCopies, update.dmOptions, eligible);
    }

    private Snapshot replace(UUID requestId, long expectedRevision, boolean enabled, ZoneId zone, LocalTime time,
                             Integer retentionCopies, ObjectNode dmOptions,
                             BooleanSupplier eligible) throws IOException {
        if (expectedRevision < 0 || zone == null || time == null || time.getSecond() != 0 || time.getNano() != 0) {
            throw new IllegalArgumentException("Expected a revision, time zone and minute of day");
        }
        return withLock(state -> {
            requireEligible(eligible);
            Snapshot current = state.settings;
            long actual = current.revision;
            if (requestId != null && requestId.equals(state.lastManagementRequestId)) {
                if (expectedRevision == actual - 1 && enabled == current.enabled
                        && zone.equals(current.zone) && time.equals(current.time)
                        && (retentionCopies == null || retentionCopies.equals(current.retentionCopies))
                        && (dmOptions == null || dmOptions.equals(current.dmOptions))) {
                    return current;
                }
                throw new RevisionConflictException(expectedRevision, actual);
            }
            if (expectedRevision != actual) throw new RevisionConflictException(expectedRevision, actual);
            if (actual == Long.MAX_VALUE) throw new IOException("Schedule revision exhausted");
            Snapshot replacement = new Snapshot(actual + 1, enabled, zone, time,
                    retentionCopies == null ? current.retentionCopies : retentionCopies,
                    dmOptions == null ? current.dmOptions : dmOptions);
            writeState(new State(replacement, state.lastClaimedDate, state.lastClaimedAt, requestId), eligible);
            return replacement;
        });
    }

    boolean isDue() throws IOException {
        return withLock(state -> dueDate(state, clock.instant()) != null);
    }

    boolean claimDue() throws IOException {
        return claimDue(null);
    }

    boolean claimDue(Long revision) throws IOException {
        return withLock(state -> {
            if (revision != null && revision != state.settings.revision) return false;
            Instant now = clock.instant();
            LocalDate date = dueDate(state, now);
            if (date == null) return false;
            writeState(new State(state.settings, date, now, state.lastManagementRequestId), () -> true);
            return true;
        });
    }

    private static LocalDate dueDate(State state, Instant now) throws IOException {
        if (!state.settings.enabled || (state.lastClaimedAt != null && !now.isAfter(state.lastClaimedAt))) {
            return null;
        }
        try {
            ZoneId zone = state.settings.zone;
            LocalDate date = now.atZone(zone).toLocalDate();
            // Keep the date watermark across time-zone and wall-time changes.
            if (state.lastClaimedDate != null && !date.isAfter(state.lastClaimedDate)) return null;
            LocalDateTime wallTime = date.atTime(state.settings.time);
            ZoneRules rules = zone.getRules();
            List<ZoneOffset> offsets = rules.getValidOffsets(wallTime);
            // In an overlap use the first occurrence. A gap becomes due at its first valid instant.
            Instant due = offsets.isEmpty() ? rules.getTransition(wallTime).getInstant()
                    : wallTime.toInstant(offsets.get(0));
            return now.isBefore(due) ? null : date;
        } catch (DateTimeException invalid) {
            throw new IOException("Cannot determine the current schedule date", invalid);
        }
    }

    private <T> T withLock(LockedOperation<T> operation) throws IOException {
        // On Linux, closing another descriptor for this inode can release this JVM's fcntl lock.
        synchronized (LOCAL_LOCK) {
            UserPrincipal owner = BackupFiles.requireDirectory(directory, null);
            BackupFiles.requireEffectiveOwner(directory);
            ensureLock();
            BackupFiles.requirePrivateFile(lockPath, owner);
            Object identity = BackupFiles.attributes(lockPath).fileKey();
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.lock()) {
                BackupFiles.requirePrivateFile(lockPath, owner);
                if (identity == null || !identity.equals(BackupFiles.attributes(lockPath).fileKey())) {
                    throw new IOException("Schedule lock identity changed");
                }
                return operation.apply(readState(owner));
            }
        }
    }

    private void ensureLock() throws IOException {
        if (isMissing(lockPath)) {
            if (!isMissing(settings) && isMissing(lockPath)) throw new IOException("Schedule lock is missing");
            try {
                BackupFiles.createPrivateFile(lockPath, new byte[0]);
                BackupFiles.syncDirectory(directory);
            } catch (FileAlreadyExistsException concurrentCreation) {
                // Another process created the stable inode. It is validated before use.
            }
        }
    }

    private static boolean isMissing(Path path) throws IOException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return false;
        } catch (NoSuchFileException missing) {
            return true;
        }
    }

    private State readState(UserPrincipal owner) throws IOException {
        if (isMissing(settings)) return DISABLED;
        try {
            JsonNode data = IndependentBackupPlan.object(BackupFiles.readPrivateFile(settings, owner), FIELDS);
            if (!planIdentity.equals(IndependentBackupPlan.text(data, "planIdentity"))) {
                throw new IOException("Backup schedule belongs to a different plan");
            }
            JsonNode version = data.path("version");
            JsonNode revision = data.path("revision");
            JsonNode enabled = data.path("enabled");
            JsonNode date = data.path("lastClaimedDate");
            JsonNode instant = data.path("lastClaimedAt");
            if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() != 1
                    || !revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
                    || !enabled.isBoolean() || date.isMissingNode() || instant.isMissingNode()
                    || date.isNull() != instant.isNull()) {
                throw new IllegalArgumentException("Invalid schedule fields");
            }
            ZoneId zone = ZoneId.of(IndependentBackupPlan.text(data, "zone"));
            LocalTime time = LocalTime.parse(IndependentBackupPlan.text(data, "time"), MINUTE);
            Snapshot snapshot = new Snapshot(revision.longValue(), enabled.booleanValue(), zone, time,
                    data.has("retentionCopies") ? IndependentBackupPlan.integer(data, "retentionCopies", 0, 365) : null,
                    data.has("dmOptions") ? DamengScheduleOptions.normalize(data.get("dmOptions")) : null);
            LocalDate lastClaimedDate = date.isNull() ? null : LocalDate.parse(IndependentBackupPlan.text(data,
                    "lastClaimedDate"));
            Instant lastClaimedAt = instant.isNull() ? null : Instant.parse(IndependentBackupPlan.text(data,
                    "lastClaimedAt"));
            UUID lastManagementRequestId = null;
            if (data.has(MANAGEMENT_REQUEST_ID)) {
                String requestId = IndependentBackupPlan.text(data, MANAGEMENT_REQUEST_ID);
                lastManagementRequestId = UUID.fromString(requestId);
                if (!lastManagementRequestId.toString().equals(requestId)) {
                    throw new IllegalArgumentException("Invalid schedule management request ID");
                }
            }
            return new State(snapshot, lastClaimedDate, lastClaimedAt, lastManagementRequestId);
        } catch (IllegalArgumentException | DateTimeException corrupt) {
            throw new IOException("Invalid backup schedule", corrupt);
        }
    }

    private static void requireEligible(BooleanSupplier eligible) throws IOException {
        if (!eligible.getAsBoolean()) throw new IOException("Backup schedule request expired");
    }

    private void writeState(State state, BooleanSupplier eligible) throws IOException {
        ObjectNode data = IndependentBackupPlan.JSON.createObjectNode();
        data.put("version", 1);
        data.put("planIdentity", planIdentity);
        data.put("revision", state.settings.revision);
        data.put("enabled", state.settings.enabled);
        data.put("zone", state.settings.zone.getId());
        data.put("time", MINUTE.format(state.settings.time));
        if (state.settings.retentionCopies != null) data.put("retentionCopies", state.settings.retentionCopies);
        if (state.settings.dmOptions != null) data.set("dmOptions", state.settings.dmOptions);
        data.put("lastClaimedDate", Objects.toString(state.lastClaimedDate, null));
        data.put("lastClaimedAt", Objects.toString(state.lastClaimedAt, null));
        if (state.lastManagementRequestId != null) {
            data.put(MANAGEMENT_REQUEST_ID, state.lastManagementRequestId.toString());
        }
        ByteBuffer content = ByteBuffer.wrap(IndependentBackupPlan.JSON.writeValueAsBytes(data));
        Path temporary = Files.createTempFile(directory, ".schedule-", ".tmp",
                PosixFilePermissions.asFileAttribute(BackupFiles.PRIVATE_FILE));
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                while (content.hasRemaining()) channel.write(content);
                channel.force(true);
            }
            requireEligible(eligible);
            Files.move(temporary, settings, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            BackupFiles.syncDirectory(directory);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static final class Snapshot {
        final long revision;
        final boolean enabled;
        final ZoneId zone;
        final LocalTime time;

        final Integer retentionCopies;
        final ObjectNode dmOptions;

        private Snapshot(long revision, boolean enabled, ZoneId zone, LocalTime time, Integer retentionCopies, ObjectNode dmOptions) {
            this.revision = revision;
            this.enabled = enabled;
            this.zone = zone;
            this.time = time;
            this.retentionCopies = retentionCopies;
            this.dmOptions = dmOptions;
        }
    }

    static final class RevisionConflictException extends IOException {
        private static final long serialVersionUID = 1L;
        final long expectedRevision;
        final long actualRevision;

        private RevisionConflictException(long expectedRevision, long actualRevision) {
            super("Backup schedule revision conflict");
            this.expectedRevision = expectedRevision;
            this.actualRevision = actualRevision;
        }
    }

    private static final class State {
        final Snapshot settings;
        final LocalDate lastClaimedDate;
        final Instant lastClaimedAt;
        final UUID lastManagementRequestId;

        State(Snapshot settings, LocalDate lastClaimedDate, Instant lastClaimedAt, UUID lastManagementRequestId) {
            this.settings = settings;
            this.lastClaimedDate = lastClaimedDate;
            this.lastClaimedAt = lastClaimedAt;
            this.lastManagementRequestId = lastManagementRequestId;
        }
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T apply(State state) throws IOException;
    }
}
