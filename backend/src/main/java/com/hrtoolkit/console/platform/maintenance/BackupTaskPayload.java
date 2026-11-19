package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.backupbridge.DamengExportScope;
import com.hrtoolkit.console.platform.backupbridge.DamengScheduleOptions;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;

import java.time.DateTimeException;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** The bounded plan and history projections allowed on the maintenance task wire. */
public final class BackupTaskPayload {
    private static final long MAX_BROWSER_INTEGER = 9007199254740991L;
    private static final int HISTORY_LIMIT = 30;
    private static final Pattern ARTIFACT_TOKEN = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern REGION_ZONE = Pattern.compile(
            "(?!(?:UTC|GMT|UT)[+-])[A-Za-z][A-Za-z0-9_~.+-]*(?:/[A-Za-z0-9_~+-][A-Za-z0-9_~.+-]*)*");
    private static final Pattern OFFSET_ZONE = Pattern.compile(
            "(?:UTC|GMT|UT)?[+-](?!00:00$)(?:(?:0[0-9]|1[0-7]):[0-5][0-9](?::(?!00)[0-5][0-9])?|18:00)");
    private static final Set<String> FAILURE_REASONS = new HashSet<>(Arrays.asList(
            "SCHEDULE_CLAIM_UNCONFIRMED", "DEXP_SETUP_FAILED", "DEXP_START_FAILED", "DEXP_TIMEOUT",
            "DEXP_INTERRUPTED", "DEXP_STDIN_CLOSE_FAILED", "DEXP_EXIT_NONZERO", "ARTIFACT_MISSING_OR_EMPTY"));
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private BackupTaskPayload() { }

    public static ObjectNode update(JsonNode value) {
        return schedule(value, "expectedRevision", MAX_BROWSER_INTEGER - 1);
    }

    static ObjectNode exportOptions(JsonNode value) {
        ObjectNode options = DamengExportScope.normalizeOptions(value);
        if (options.toString().getBytes(StandardCharsets.UTF_8).length > 7000) throw invalid();
        return options;
    }

    static ObjectNode exportStatusQuery(JsonNode value) {
        exact(value, "attemptId");
        return JSON.objectNode().put("attemptId", MaintenanceDispatch.canonicalUuid(value.path("attemptId").textValue(), "export attempt"));
    }

    public static boolean matchesExport(Operation operation, String taskId, JsonNode parameters, JsonNode result) {
        String expected = operation == Operation.BACKUP_EXPORT_START ? taskId : parameters.path("attemptId").textValue();
        return expected != null && expected.equals(result.path("attemptId").textValue());
    }

    public static ObjectNode artifact(JsonNode value) {
        exactBackup(value, "attemptId", "artifactToken");
        return copyType(value, JSON.objectNode().put("attemptId", attemptId(value)).put("artifactToken", artifactToken(value)));
    }

    static ObjectNode download(JsonNode value) {
        exactBackup(value, "attemptId", "artifactToken", "sizeBytes");
        return copyType(value, JSON.objectNode().put("attemptId", attemptId(value)).put("artifactToken", artifactToken(value))
                .put("sizeBytes", number(value, "sizeBytes", 1, MAX_BROWSER_INTEGER)));
    }

    static boolean matchesDownload(JsonNode parameters, JsonNode result) {
        ObjectNode admitted = download(parameters);
        return admitted.path("attemptId").equals(result.path("attemptId"))
                && admitted.path("sizeBytes").longValue() == result.path("sizeBytes").longValue()
                && admitted.path("databaseType").equals(result.path("databaseType"))
                && admitted.path("artifactFormat").equals(result.path("artifactFormat"));
    }

    public static ObjectNode mailboxRequest(Operation operation, String taskId, Instant expiresAt, ObjectNode parameters) {
        String action;
        switch (operation) {
            case BACKUP_PLAN_READ: action = "READ_PLAN"; break;
            case BACKUP_PLAN_UPDATE: action = "UPDATE_PLAN"; break;
            case BACKUP_HISTORY: action = "LIST_HISTORY"; break;
            case BACKUP_ARTIFACT_DELETE: action = "DELETE_ARTIFACT"; break;
            case BACKUP_EXPORT_START: action = "START_EXPORT"; break;
            case BACKUP_EXPORT_STATUS: action = "READ_EXPORT"; break;
            default: throw invalid();
        }
        ObjectNode request = JSON.objectNode().put("version", 1).put("requestId", taskId)
                .put("expiresAt", expiresAt.toString()).put("operation", action);
        if (operation == Operation.BACKUP_EXPORT_STATUS) request.set("attemptId", parameters.get("attemptId"));
        else if (operation == Operation.BACKUP_EXPORT_START) request.set("options", parameters);
        else if (parameters != null) request.set(operation == Operation.BACKUP_ARTIFACT_DELETE ? "artifact" : "update", parameters);
        return request;
    }

    public static ObjectNode success(Operation operation, JsonNode value) {
        ObjectNode normalized = JSON.objectNode();
        switch (operation) {
            case BACKUP_EXPORT_START:
            case BACKUP_EXPORT_STATUS:
                exact(value, "attemptId", "exportState");
                String state = text(value, "exportState");
                if (operation == Operation.BACKUP_EXPORT_START ? !"ACCEPTED".equals(state)
                        : !Arrays.asList("EXPORTED", "FAILED", "UNCONFIRMED").contains(state)) throw invalid();
                return normalized.put("attemptId", MaintenanceDispatch.canonicalUuid(value.path("attemptId").textValue(), "export attempt"))
                        .put("exportState", state);
            case BACKUP_PLAN_READ:
            case BACKUP_PLAN_UPDATE:
                exact(value, "plan");
                ObjectNode plan = schedule(value.get("plan"), "revision", MAX_BROWSER_INTEGER);
                if (operation == Operation.BACKUP_PLAN_UPDATE && plan.path("revision").longValue() == 0) throw invalid();
                normalized.set("plan", plan);
                return normalized;
            case BACKUP_HISTORY:
                exact(value, "attempts", "limit");
                JsonNode attempts = value.path("attempts");
                number(value, "limit", HISTORY_LIMIT, HISTORY_LIMIT);
                if (!attempts.isArray() || attempts.size() > HISTORY_LIMIT) throw invalid();
                ArrayNode history = normalized.putArray("attempts");
                Set<String> unique = new HashSet<>();
                for (JsonNode attempt : attempts) {
                    ObjectNode row = historyRow(attempt);
                    if (!unique.add(row.path("attemptId").textValue())) throw invalid();
                    history.add(row);
                }
                return normalized.put("limit", HISTORY_LIMIT);
            case BACKUP_ARTIFACT_DOWNLOAD:
                exactBackup(value, "attemptId", "sizeBytes");
                return copyType(value, normalized.put("attemptId", attemptId(value))
                        .put("sizeBytes", number(value, "sizeBytes", 1, MAX_BROWSER_INTEGER)));
            case BACKUP_ARTIFACT_DELETE:
                exact(value, "attemptId", "removed");
                if (!value.path("removed").isBoolean() || !value.path("removed").booleanValue()) throw invalid();
                return normalized.put("attemptId", attemptId(value)).put("removed", true);
            default:
                throw invalid();
        }
    }

    private static ObjectNode schedule(JsonNode value, String revision, long maximum) {
        boolean retention = value != null && value.has("retentionCopies");
        boolean advanced = value != null && value.has("dmOptions");
        if (retention && advanced) exact(value, revision, "enabled", "zone", "time", "retentionCopies", "dmOptions");
        else if (retention) exact(value, revision, "enabled", "zone", "time", "retentionCopies");
        else if (advanced) exact(value, revision, "enabled", "zone", "time", "dmOptions");
        else exact(value, revision, "enabled", "zone", "time");
        String zone = text(value, "zone");
        String time = text(value, "time");
        if (!value.path("enabled").isBoolean() || !time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
                || !wireZone(zone)) {
            throw invalid();
        }
        ObjectNode normalized = JSON.objectNode().put(revision, number(value, revision, 0, maximum))
                .put("enabled", value.path("enabled").booleanValue()).put("zone", zone).put("time", time);
        if (retention) normalized.put("retentionCopies", (int) number(value, "retentionCopies", 0, 365));
        if (advanced) normalized.set("dmOptions", DamengScheduleOptions.normalize(value.get("dmOptions")));
        return normalized;
    }

    private static boolean wireZone(String zone) {
        // Region availability belongs to the backup JVM. Relay the exact ID across different tzdb versions.
        return zone.length() <= 128 && ("Z".equals(zone) || OFFSET_ZONE.matcher(zone).matches()
                || (zone.length() > 1 && REGION_ZONE.matcher(zone).matches()));
    }

    private static ObjectNode historyRow(JsonNode value) {
        String state = text(value, "state");
        boolean artifact = "ARTIFACT_UNVERIFIED".equals(state);
        String artifactState = null;
        if (artifact) {
            artifactState = value.has("artifactState") ? text(value, "artifactState") : null;
            checkHistoryArtifact(value, artifactState);
        } else if ("FAILED".equals(state)) {
            if (value.has("artifactFormat")) throw invalid();
            exactBackup(value, "attemptId", "state", "reason", "startedAt", "finishedAt");
        } else {
            throw invalid();
        }
        String reason = text(value, "reason");
        boolean mysql = value.has("databaseType");
        if (artifact ? !(mysql ? "MYSQLDUMP_EXIT_ZERO" : "DEXP_EXIT_ZERO").equals(reason) : !knownFailure(mysql, reason)) {
            throw invalid();
        }
        String attemptId = attemptId(value);
        Instant started = instant(text(value, "startedAt"));
        Instant finished = instant(text(value, "finishedAt"));
        if (finished.isBefore(started)) throw invalid();
        ObjectNode row = JSON.objectNode().put("attemptId", attemptId).put("state", state).put("reason", reason)
                .put("startedAt", started.toString()).put("finishedAt", finished.toString());
        if (artifact) row.put("sizeBytes", number(value, "sizeBytes", 1, MAX_BROWSER_INTEGER));
        if (artifactState != null) row.put("artifactState", artifactState);
        if (value.has("artifactToken")) row.put("artifactToken", artifactToken(value));
        return copyType(value, row);
    }

    private static void checkHistoryArtifact(JsonNode value, String artifactState) {
        if (artifactState == null) {
            exactBackup(value, "attemptId", "state", "reason", "startedAt", "finishedAt", "sizeBytes");
        } else if ("REMOVED".equals(artifactState)) {
            exactBackup(value, "attemptId", "state", "reason", "startedAt", "finishedAt", "sizeBytes", "artifactState");
        } else if ("AVAILABLE".equals(artifactState) || "DELETE_PENDING".equals(artifactState)) {
            exactBackup(value, "attemptId", "state", "reason", "startedAt", "finishedAt", "sizeBytes", "artifactState", "artifactToken");
        } else {
            throw invalid();
        }
    }

    private static String attemptId(JsonNode value) {
        return MaintenanceDispatch.canonicalUuid(text(value, "attemptId"), "backup attempt ID");
    }

    private static String artifactToken(JsonNode value) {
        String token = text(value, "artifactToken");
        if (!ARTIFACT_TOKEN.matcher(token).matches()) throw invalid();
        return token;
    }

    private static Instant instant(String value) {
        try {
            Instant parsed = Instant.parse(value);
            if (!parsed.toString().equals(value)) throw invalid();
            return parsed;
        } catch (DateTimeException badTime) {
            throw invalid();
        }
    }

    private static boolean knownFailure(boolean mysql, String reason) {
        if (reason.startsWith("MYSQLDUMP_")) {
            return mysql && FAILURE_REASONS.contains("DEXP_" + reason.substring("MYSQLDUMP_".length()));
        }
        return !(mysql && reason.startsWith("DEXP_")) && FAILURE_REASONS.contains(reason);
    }

    private static ObjectNode copyType(JsonNode value, ObjectNode result) {
        if (value.has("databaseType")) result.put("databaseType", "MYSQL");
        if (value.has("artifactFormat")) result.put("artifactFormat", "ZIP");
        return result;
    }

    private static void exactBackup(JsonNode value, String... fields) {
        if (value != null && value.has("databaseType")) {
            if (!"MYSQL".equals(text(value, "databaseType"))) throw invalid();
            fields = Arrays.copyOf(fields, fields.length + 1);
            fields[fields.length - 1] = "databaseType";
        }
        if (value != null && value.has("artifactFormat")) {
            if (value.has("databaseType") || !"ZIP".equals(text(value, "artifactFormat"))) throw invalid();
            fields = Arrays.copyOf(fields, fields.length + 1);
            fields[fields.length - 1] = "artifactFormat";
        }
        exact(value, fields);
    }
    private static void exact(JsonNode value, String... fields) {
        if (value == null || !value.isObject() || value.size() != fields.length) throw invalid();
        for (String field : fields) if (!value.has(field)) throw invalid();
    }

    private static String text(JsonNode value, String key) {
        JsonNode field = value == null ? null : value.get(key);
        if (field == null || !field.isTextual() || field.textValue().isEmpty()) throw invalid();
        return field.textValue();
    }

    private static long number(JsonNode value, String key, long minimum, long maximum) {
        JsonNode field = value.path(key);
        if (!field.isIntegralNumber() || !field.canConvertToLong()
                || field.longValue() < minimum || field.longValue() > maximum) throw invalid();
        return field.longValue();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid backup task payload");
    }
}
