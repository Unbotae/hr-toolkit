package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.features.database.relations.RelationAnalysis;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** Exact typed request to a revision of the node's registered target inventory. */
public final class MaintenanceTaskRequest {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final DateTimeFormatter UPGRADE_DATE = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern DATE_TEXT = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}");

    public enum Operation {
        RELATIONS_OVERVIEW("db.relations"),
        RELATIONS_ANALYSIS("db.relations"),
        RELATIONS_SOURCE("db.relations"),
        SQL_OBSERVATION("db.debug"),
        BACKUP_PLAN_READ("db.backup.schedule"),
        BACKUP_PLAN_UPDATE("db.backup.schedule"),
        BACKUP_HISTORY("db.backup.mode"),
        BACKUP_ARTIFACT_DELETE("db.backup.delete"),
        BACKUP_ARTIFACT_DOWNLOAD("db.backup.download"),
        BACKUP_EXPORT_START("db.backup.export"),
        BACKUP_EXPORT_STATUS("db.backup.export"),
        MIDDLEWARE_START("tomcat.control"),
        MIDDLEWARE_STOP("tomcat.control"),
        MIDDLEWARE_RESTART("tomcat.control"),
        FRONTEND_PUBLISH("package.frontend"),
        WAR_PUBLISH("package.war"),
        INTERFACE_PUBLISH("package.interface"),
        DATABASE_UPGRADE("db.update"),
        FRONTEND_PREVIOUS_DELETE("package.frontend"),
        WAR_PREVIOUS_DELETE("package.war"),
        INTERFACE_PREVIOUS_DELETE("package.interface"),
        FRONTEND_PREVIOUS_ROLLBACK("package.frontend"),
        WAR_PREVIOUS_ROLLBACK("package.war"),
        INTERFACE_PREVIOUS_ROLLBACK("package.interface");

        final String feature;
        Operation(String feature) { this.feature = feature; }
        public String getFeature() { return feature; }
        public boolean isBackup() {
            return this == BACKUP_PLAN_READ || this == BACKUP_PLAN_UPDATE || this == BACKUP_HISTORY
                    || this == BACKUP_ARTIFACT_DELETE || this == BACKUP_ARTIFACT_DOWNLOAD || isBackupExport();
        }
        public boolean isBackupExport() { return this == BACKUP_EXPORT_START || this == BACKUP_EXPORT_STATUS; }
        public boolean isMiddleware() {
            return this == MIDDLEWARE_START || this == MIDDLEWARE_STOP || this == MIDDLEWARE_RESTART;
        }
        public boolean isBackendPublication() { return this == WAR_PUBLISH || this == INTERFACE_PUBLISH; }
        public boolean usesSourcePackage() {
            return this == FRONTEND_PUBLISH || this == DATABASE_UPGRADE || isBackendPublication();
        }
        public boolean isPackagePublication() { return this == FRONTEND_PUBLISH || isBackendPublication(); }

        public boolean isPreviousPackageDeletion() {
            return this == FRONTEND_PREVIOUS_DELETE || this == WAR_PREVIOUS_DELETE || this == INTERFACE_PREVIOUS_DELETE;
        }

        public boolean isPreviousPackageRollback() {
            return this == FRONTEND_PREVIOUS_ROLLBACK || this == WAR_PREVIOUS_ROLLBACK
                    || this == INTERFACE_PREVIOUS_ROLLBACK;
        }

        public boolean isPreviousPackageMutation() {
            return isPreviousPackageDeletion() || isPreviousPackageRollback();
        }

        public Operation publicationForHistoryMutation() {
            switch (this) {
                case FRONTEND_PREVIOUS_DELETE:
                case FRONTEND_PREVIOUS_ROLLBACK: return FRONTEND_PUBLISH;
                case WAR_PREVIOUS_DELETE:
                case WAR_PREVIOUS_ROLLBACK: return WAR_PUBLISH;
                case INTERFACE_PREVIOUS_DELETE:
                case INTERFACE_PREVIOUS_ROLLBACK: return INTERFACE_PUBLISH;
                default: throw new IllegalStateException("Expected retained package operation");
            }
        }

        public Operation deletionForPublication() {
            switch (this) {
                case FRONTEND_PUBLISH: return FRONTEND_PREVIOUS_DELETE;
                case WAR_PUBLISH: return WAR_PREVIOUS_DELETE;
                case INTERFACE_PUBLISH: return INTERFACE_PREVIOUS_DELETE;
                default: throw new IllegalStateException("Expected package publication");
            }
        }

        public Operation rollbackForPublication() {
            switch (this) {
                case FRONTEND_PUBLISH: return FRONTEND_PREVIOUS_ROLLBACK;
                case WAR_PUBLISH: return WAR_PREVIOUS_ROLLBACK;
                case INTERFACE_PUBLISH: return INTERFACE_PREVIOUS_ROLLBACK;
                default: throw new IllegalStateException("Expected package publication");
            }
        }

        public boolean isRelationDetail() { return this == RELATIONS_ANALYSIS || this == RELATIONS_SOURCE; }
        boolean requiresScopeFingerprint() {
            return isBackup() || isMiddleware() || usesSourcePackage() || this == SQL_OBSERVATION || isRelationDetail()
                    || isPreviousPackageMutation();
        }
        public boolean isMutation() { return this == BACKUP_PLAN_UPDATE || this == BACKUP_ARTIFACT_DELETE || this == BACKUP_EXPORT_START; }
        public boolean hasParameters() {
            return isMutation() || this == BACKUP_ARTIFACT_DOWNLOAD || this == BACKUP_EXPORT_STATUS || usesSourcePackage() || isRelationDetail()
                    || isPreviousPackageMutation();
        }
    }

    final String nodeId;
    final String targetId;
    final long settingsRevision;
    final String requestKey;
    final Operation operation;
    private final ObjectNode update;

    public MaintenanceTaskRequest(String nodeId, String targetId, long settingsRevision, String requestKey,
                                  Operation operation) {
        this(nodeId, targetId, settingsRevision, requestKey, operation, null);
    }

    public MaintenanceTaskRequest(String nodeId, String targetId, long settingsRevision, String requestKey,
                                  Operation operation, JsonNode update) {
        this.nodeId = identifier(nodeId);
        this.targetId = identifier(targetId);
        if (settingsRevision < 1) throw new IllegalArgumentException("Invalid settings revision");
        this.settingsRevision = settingsRevision;
        this.requestKey = identifier(requestKey);
        this.operation = Objects.requireNonNull(operation, "operation");
        this.update = canonicalUpdate(operation, update);
    }

    public ObjectNode getUpdate() { return update == null ? null : update.deepCopy(); }

    boolean clearsRedis() { return operation == Operation.WAR_PUBLISH && update.path("clearRedis").asBoolean(); }

    static ObjectNode canonicalUpdate(Operation operation, JsonNode value) {
        if (operation.isPreviousPackageMutation()) {
            if (value == null || !value.isObject() || value.size() != 1) {
                throw new IllegalArgumentException("Retained package operation requires a publication task");
            }
            return JsonNodeFactory.instance.objectNode().put("publicationTaskId",
                    MaintenanceDispatch.canonicalUuid(value.path("publicationTaskId").textValue(), "publication task"));
        }
        if (operation == Operation.RELATIONS_ANALYSIS) return canonicalRelationQuery(value);
        if (operation == Operation.RELATIONS_SOURCE) return canonicalObjectSource(value);
        if (operation == Operation.BACKUP_PLAN_UPDATE) return BackupTaskPayload.update(value);
        if (operation == Operation.BACKUP_ARTIFACT_DELETE) return BackupTaskPayload.artifact(value);
        if (operation == Operation.BACKUP_ARTIFACT_DOWNLOAD) return BackupTaskPayload.download(value);
        if (operation == Operation.BACKUP_EXPORT_START) return BackupTaskPayload.exportOptions(value);
        if (operation == Operation.BACKUP_EXPORT_STATUS) return BackupTaskPayload.exportStatusQuery(value);
        if (operation == Operation.FRONTEND_PUBLISH || operation.isBackendPublication()) {
            boolean cleanup = operation == Operation.WAR_PUBLISH && value != null && value.has("clearRedis");
            if (value == null || !value.isObject() || value.size() != (cleanup ? 3 : 2)
                    || (cleanup && !value.path("clearRedis").isBoolean())) {
                throw new IllegalArgumentException("Package publication requires a source identity");
            }
            ObjectNode source = canonicalSource(value);
            if (cleanup && value.path("clearRedis").booleanValue()) source.put("clearRedis", true);
            return source;
        }
        if (operation == Operation.DATABASE_UPGRADE) {
            if (value == null || !value.isObject() || value.size() != 5 || !value.path("dryRun").isBoolean()) {
                throw new IllegalArgumentException("Database upgrade requires a source, date range and mode");
            }
            LocalDateTime begin = upgradeDate(value.path("begin"));
            LocalDateTime end = upgradeDate(value.path("end"));
            if (end.isBefore(begin)) throw new IllegalArgumentException("Invalid database upgrade date range");
            return canonicalSource(value).put("begin", UPGRADE_DATE.format(begin)).put("end", UPGRADE_DATE.format(end))
                    .put("dryRun", value.path("dryRun").booleanValue());
        }
        if (value != null) throw new IllegalArgumentException("Operation does not accept maintenance parameters");
        return null;
    }

    private static ObjectNode canonicalRelationQuery(JsonNode value) {
        if (value == null || !value.isObject() || value.size() != 5 || !value.path("candidates").isBoolean()) {
            throw new IllegalArgumentException("Invalid relation analysis parameters");
        }
        String query = value.path("query").textValue();
        String analysis = value.path("analysis").textValue();
        String direction = value.path("direction").textValue();
        JsonNode depth = value.path("depth");
        if (!RelationAnalysis.isObjectQuery(query) || !depth.isIntegralNumber() || !depth.canConvertToInt()
                || !("update".equals(analysis) || "references".equals(analysis))
                || !("both".equals(direction) || "upstream".equals(direction) || "downstream".equals(direction))
                || depth.intValue() < 1 || depth.intValue() > ("update".equals(analysis) ? 6 : 3)) {
            throw new IllegalArgumentException("Invalid relation analysis parameters");
        }
        return JsonNodeFactory.instance.objectNode().put("query", query.trim()).put("direction", direction)
                .put("depth", depth.intValue()).put("candidates", value.path("candidates").booleanValue())
                .put("analysis", analysis);
    }

    private static ObjectNode canonicalObjectSource(JsonNode value) {
        boolean hasVersion = value != null && value.has("sourceVersion");
        if (value == null || !value.isObject() || value.size() != (hasVersion ? 5 : 4)
                || (hasVersion && !MaintenanceTargets.isScopeFingerprint(value.path("sourceVersion").textValue()))
                || !JdbcRelationOverview.isSourceObject(value.path("name").textValue(), value.path("type").textValue())
                || !sourcePosition(value.path("line"), value.path("offset"))) {
            throw new IllegalArgumentException("Invalid relation source parameters");
        }
        ObjectNode source = JsonNodeFactory.instance.objectNode().put("name", value.path("name").textValue())
                .put("type", value.path("type").textValue()).put("line", value.path("line").intValue())
                .put("offset", value.path("offset").intValue());
        if (hasVersion) {
            if (source.path("line").intValue() == 0 && source.path("offset").intValue() == 0) {
                throw new IllegalArgumentException("Source version is only needed for a continuation");
            }
            source.put("sourceVersion", value.path("sourceVersion").textValue());
        }
        return source;
    }

    static boolean sourcePosition(JsonNode line, JsonNode offset) {
        return line.isIntegralNumber() && line.canConvertToInt() && line.intValue() >= 0
                && offset.isIntegralNumber() && offset.canConvertToInt() && offset.intValue() >= 0
                && offset.intValue() <= JdbcRelationOverview.MAX_SOURCE_ROW_CHARS;
    }

    private static ObjectNode canonicalSource(JsonNode value) {
        JsonNode digest = value.path("sha256");
        JsonNode size = value.path("sizeBytes");
        if (!digest.isTextual() || !MaintenanceTargets.isScopeFingerprint(digest.textValue())
                || !size.isIntegralNumber() || !size.canConvertToLong() || size.longValue() < 1
                || size.longValue() > 9007199254740991L) {
            throw new IllegalArgumentException("Invalid maintenance source identity");
        }
        return JsonNodeFactory.instance.objectNode().put("sha256", digest.textValue()).put("sizeBytes", size.longValue());
    }

    private static LocalDateTime upgradeDate(JsonNode value) {
        if (value.isTextual() && DATE_TEXT.matcher(value.textValue()).matches()) {
            try {
                LocalDateTime date = LocalDateTime.parse(value.textValue(), UPGRADE_DATE);
                if (date.getYear() >= 1) return date;
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("Invalid database upgrade date", invalid);
            }
        }
        throw new IllegalArgumentException("Invalid database upgrade date");
    }

    byte[] digest() {
        String canonical = "maintenance-request-v1\n" + nodeId + "\n" + targetId + "\n"
                + settingsRevision + "\n" + operation.name();
        if (update != null) canonical += "\n" + update.toString();
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    static String identifier(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid maintenance identifier");
        }
        return value;
    }
}
