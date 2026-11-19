package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.backupbridge.DamengScheduleOptions;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.DateTimeException;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.UUID;

final class BackupCommand {
    enum Action { RUN, EXPORT_ONCE, TICK, SHOW, SET, MANAGEMENT }

    private static final String PLAN = "--plan=";
    private static final String REGISTRY = "--database-lock-dir=";
    private static final String MANAGEMENT = "--management-dir=";
    private static final String REQUEST_ID = "--request-id=";
    private static final Path DEFAULT_REGISTRY = Paths.get("/var/lib/hr-toolkit/db-locks");
    private static final int MAX_UPDATE_BYTES = 8192;

    final Action action;
    final Path plan;
    final Path registry;
    final Path management;
    final UUID requestId;
    final boolean managedExportEnabled;

    private BackupCommand(Action action, Path plan, Path registry, Path management, UUID requestId,
                          boolean managedExportEnabled) {
        this.action = action;
        this.plan = plan;
        this.registry = registry;
        this.management = management;
        this.requestId = requestId;
        this.managedExportEnabled = managedExportEnabled;
    }

    static BackupCommand parse(String... args) {
        Path plan = null;
        Path registry = null;
        Path management = null;
        UUID requestId = null;
        Action action = Action.RUN;
        for (String option : args) {
            if (option.startsWith(PLAN) && plan == null) {
                plan = IndependentBackupPlan.absolute(option.substring(PLAN.length()));
            } else if (option.startsWith(REGISTRY) && registry == null) {
                registry = IndependentBackupPlan.absolute(option.substring(REGISTRY.length()));
            } else if (option.startsWith(MANAGEMENT) && management == null) {
                management = IndependentBackupPlan.absolute(option.substring(MANAGEMENT.length()));
            } else if (option.startsWith(REQUEST_ID) && requestId == null) {
                String id = option.substring(REQUEST_ID.length());
                requestId = UUID.fromString(id);
                if (!requestId.toString().equals(id)) throw new IllegalArgumentException("Invalid backup request ID");
            } else if (action == Action.RUN) {
                switch (option) {
                    case "--schedule-tick": action = Action.TICK; break;
                    case "--schedule-show": action = Action.SHOW; break;
                    case "--schedule-set": action = Action.SET; break;
                    case "--management-tick": action = Action.MANAGEMENT; break;
                    case "--export-once": action = Action.EXPORT_ONCE; break;
                    default: throw new IllegalArgumentException("Unknown backup option");
                }
            } else {
                throw new IllegalArgumentException("Duplicate or unknown backup option");
            }
        }
        if (plan == null || (registry != null && action != Action.RUN && action != Action.EXPORT_ONCE
                && action != Action.TICK && action != Action.MANAGEMENT)
                || (management != null && action != Action.MANAGEMENT)
                || (requestId != null && action != Action.EXPORT_ONCE)
                || (action == Action.MANAGEMENT && management == null)) {
            throw new IllegalArgumentException("Invalid backup command");
        }
        return new BackupCommand(action, plan, registry == null ? DEFAULT_REGISTRY : registry, management, requestId,
                registry != null && action == Action.MANAGEMENT);
    }

    static Update readUpdate(InputStream input) throws IOException {
        return parseUpdate(readOptions(input));
    }

    static JsonNode readOptions(InputStream input) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        int bytes;
        while ((bytes = input.read(chunk)) != -1) {
            if (data.size() + bytes > MAX_UPDATE_BYTES) throw new IOException("Backup input is too large");
            data.write(chunk, 0, bytes);
        }
        String json = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data.toByteArray())).toString();
        return IndependentBackupPlan.JSON.readTree(json);
    }

    static Update parseUpdate(JsonNode update) {
        return parseUpdate(update, false);
    }

    static Update parseManagementUpdate(JsonNode update) {
        return parseUpdate(update, true);
    }

    private static Update parseUpdate(JsonNode update, boolean requireCanonicalZone) {
        IndependentBackupPlan.validateObject(update, Arrays.asList("expectedRevision", "enabled", "zone", "time", "retentionCopies", "dmOptions"));
        JsonNode revision = update.path("expectedRevision");
        JsonNode enabled = update.path("enabled");
        String time = IndependentBackupPlan.text(update, "time");
        if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 0
                || !enabled.isBoolean() || !time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw new IllegalArgumentException("Invalid schedule update");
        }
        String zoneText = IndependentBackupPlan.text(update, "zone");
        if (requireCanonicalZone && zoneText.length() > 128) throw new InvalidZoneException(null);
        ZoneId zone;
        try {
            zone = ZoneId.of(zoneText);
        } catch (DateTimeException invalid) {
            throw new InvalidZoneException(invalid);
        }
        if (requireCanonicalZone && !zone.getId().equals(zoneText)) throw new InvalidZoneException(null);
        Integer retention = update.has("retentionCopies")
                ? IndependentBackupPlan.integer(update, "retentionCopies", 0, 365) : null;
        ObjectNode options = update.has("dmOptions") ? DamengScheduleOptions.normalize(update.get("dmOptions")) : null;
        return new Update(revision.longValue(), enabled.booleanValue(), zone, LocalTime.parse(time), retention, options);
    }

    static final class InvalidZoneException extends IllegalArgumentException {
        private InvalidZoneException(Throwable cause) {
            super("Invalid schedule zone", cause);
        }
    }

    static final class Update {
        final long expectedRevision;
        final boolean enabled;
        final ZoneId zone;
        final LocalTime time;
        final Integer retentionCopies;
        final ObjectNode dmOptions;

        private Update(long expectedRevision, boolean enabled, ZoneId zone, LocalTime time, Integer retentionCopies, ObjectNode dmOptions) {
            this.expectedRevision = expectedRevision;
            this.enabled = enabled;
            this.zone = zone;
            this.time = time;
            this.retentionCopies = retentionCopies;
            this.dmOptions = dmOptions;
        }
    }
}
