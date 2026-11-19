package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.LocalDatabaseLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Pattern;

final class IndependentBackupPlan {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final List<String> FIELDS = Arrays.asList("version", "taskId", "schema", "port", "dexpPath",
            "credentialFile", "backupRoot", "fileVersion", "maxRuntimeSeconds", "dexpOwnerUid",
            "databaseType", "mysqldumpPath", "mysqldumpOwnerUid", "retentionCopies", "compress", "compressionLevel", "lowLoad",
            "structureOnly", "includeTables", "excludeTables", "rowFilter", "encryptionAlgorithm", "volumeSize");
    private static final int DEFAULT_RUNTIME_SECONDS = 12 * 60 * 60;
    private static final Pattern DM_IDENTIFIER = Pattern.compile("[A-Z][A-Z0-9_]{0,127}");
    private static final Pattern TASK_ID = Pattern.compile("[a-z][a-z0-9-]{0,63}");

    final String taskId;
    final Path source;
    final String schema;
    final int port;
    final Path executable;
    final Path credential;
    final Path backupRoot;
    final Integer fileVersion;
    final boolean compress;
    final Integer compressionLevel;
    final boolean lowLoad;
    final boolean structureOnly;
    final List<String> includeTables;
    final List<String> excludeTables;
    final String filterCondition;
    final String encryptionAlgorithm;
    final String volumeSize;
    final int maxRuntimeSeconds;
    final Integer retentionCopies;
    final long executableOwnerUid;
    final LocalDatabaseLock.Engine engine;

    private IndependentBackupPlan(JsonNode data, Path source) {
        integer(data, "version", 1, 1);
        this.source = source;
        this.taskId = text(data, "taskId");
        if (!TASK_ID.matcher(taskId).matches()) throw new IllegalArgumentException("Invalid task ID");
        this.engine = data.has("databaseType")
                ? LocalDatabaseLock.Engine.valueOf(text(data, "databaseType")) : LocalDatabaseLock.Engine.DM;
        this.schema = mysql() ? text(data, "schema") : identifier(text(data, "schema"));
        this.port = integer(data, "port", 1, 65535);
        targetName();
        if (mysql() ? data.has("dexpPath") || data.has("dexpOwnerUid") || data.has("fileVersion")
                || data.has("compress") || data.has("compressionLevel") || data.has("lowLoad")
                || data.has("structureOnly") || data.has("includeTables") || data.has("excludeTables") || data.has("rowFilter")
                || data.has("encryptionAlgorithm") || data.has("volumeSize")
                : data.has("mysqldumpPath") || data.has("mysqldumpOwnerUid")) {
            throw new IllegalArgumentException("Backup options must match the database type");
        }
        String tool = mysql() ? "mysqldump" : "dexp";
        this.executable = absolute(text(data, tool + "Path"));
        if (!tool.equals(executable.getFileName().toString())) throw new IllegalArgumentException("Invalid export tool path");
        String owner = tool + "OwnerUid";
        this.executableOwnerUid = data.has(owner) ? number(data, owner, 0, 4294967294L) : 0;
        this.credential = absolute(text(data, "credentialFile"));
        if (credential.equals(source)) throw new IllegalArgumentException("Credential must be separate");
        this.backupRoot = absolute(text(data, "backupRoot"));
        this.fileVersion = data.has("fileVersion") ? integer(data, "fileVersion", 1, Integer.MAX_VALUE) : null;
        this.encryptionAlgorithm = data.has("encryptionAlgorithm") ? text(data, "encryptionAlgorithm") : null;
        if (encryptionAlgorithm != null && !Arrays.asList("AES128_CBC", "AES256_CBC").contains(encryptionAlgorithm)) {
            throw new IllegalArgumentException("Unsupported Dameng encryption algorithm");
        }
        this.volumeSize = data.has("volumeSize") ? text(data, "volumeSize") : null;
        if (volumeSize != null && !Arrays.asList("128M", "256M", "512M", "1G", "2G").contains(volumeSize)) {
            throw new IllegalArgumentException("Unsupported Dameng volume size");
        }
        this.compress = optionalFlag(data, "compress") || encryptionAlgorithm != null;
        this.compressionLevel = data.has("compressionLevel") ? integer(data, "compressionLevel", 0, 9) : null;
        if (compressionLevel != null && !compress) throw new IllegalArgumentException("Compression level requires compression");
        this.lowLoad = optionalFlag(data, "lowLoad");
        this.structureOnly = optionalFlag(data, "structureOnly");
        this.includeTables = tables(data, "includeTables");
        this.excludeTables = tables(data, "excludeTables");
        if (!includeTables.isEmpty() && !excludeTables.isEmpty()) {
            throw new IllegalArgumentException("Choose one Dameng table scope");
        }
        this.filterCondition = data.has("rowFilter") ? filterCondition(data.get("rowFilter")) : null;
        this.retentionCopies = data.has("retentionCopies") ? integer(data, "retentionCopies", 1, 365) : null;
        this.maxRuntimeSeconds = data.has("maxRuntimeSeconds")
                ? integer(data, "maxRuntimeSeconds", 1, 86400) : DEFAULT_RUNTIME_SECONDS;
    }

    static IndependentBackupPlan parse(String json, Path source) throws IOException {
        return new IndependentBackupPlan(object(json, FIELDS), source);
    }

    static JsonNode object(String json, List<String> fields) throws IOException {
        return validateObject(JSON.readTree(json), fields);
    }

    static JsonNode validateObject(JsonNode data, List<String> fields) {
        if (data == null || !data.isObject()) throw new IllegalArgumentException("Expected JSON object");
        for (Iterator<String> names = data.fieldNames(); names.hasNext();) {
            if (!fields.contains(names.next())) throw new IllegalArgumentException("Unrecognized JSON field");
        }
        return data;
    }

    boolean mysql() {
        return engine == LocalDatabaseLock.Engine.MYSQL;
    }

    String targetName() {
        return LocalDatabaseLock.targetName(engine, port, schema);
    }

    boolean partial() {
        return structureOnly || !includeTables.isEmpty() || !excludeTables.isEmpty();
    }

    ObjectNode dmDefaults() {
        ObjectNode options = JSON.createObjectNode().put("compress", compress).put("lowLoad", lowLoad);
        if (fileVersion != null) options.put("fileVersion", fileVersion);
        if (compressionLevel != null) options.put("compressionLevel", compressionLevel);
        return options;
    }

    boolean supportsScheduleOptions() {
        return !mysql() && !oneTimeExport();
    }

    boolean oneTimeExport() {
        return partial() || encryptionAlgorithm != null || volumeSize != null;
    }

    String publicationTarget() {
        if (!oneTimeExport()) return targetName();
        String scope = structureOnly + "|" + String.join(",", includeTables) + "|" + String.join(",", excludeTables);
        if (filterCondition != null) scope += "|" + filterCondition;
        if (encryptionAlgorithm != null) scope += "|encrypt=" + encryptionAlgorithm;
        if (volumeSize != null) scope += "|volume=" + volumeSize;
        return targetName() + ":partial:" + BackupFiles.sha256(scope.getBytes(StandardCharsets.UTF_8));
    }

    String artifactName() {
        if (volumeSize != null) return "backup.zip";
        return mysql() ? "backup.sql" : "backup.dmp";
    }

    String nativeReason(String reason) {
        return (mysql() ? "MYSQLDUMP_" : "DEXP_") + reason;
    }

    String bindingIdentity() {
        return (mysql() ? "mysql:" : "") + taskId + ":" + port + ":" + schema + ":" + backupRoot;
    }

    String mailboxIdentity() {
        return "hr-toolkit-backup-mailbox-v1\0" + bindingIdentity() + "\0" + source;
    }

    static String text(JsonNode data, String field) {
        JsonNode value = data.get(field);
        if (value == null || !value.isTextual() || value.textValue().isEmpty()) {
            throw new IllegalArgumentException("Expected nonempty JSON string");
        }
        return value.textValue();
    }

    static String identifier(String value) {
        if (!DM_IDENTIFIER.matcher(value).matches()) throw new IllegalArgumentException("Invalid DM identifier");
        return value;
    }

    static Path absolute(String value) {
        Path path = Paths.get(value);
        if (!path.isAbsolute() || path.getParent() == null || !path.equals(path.normalize())) {
            throw new IllegalArgumentException("Expected normalized absolute path");
        }
        return path;
    }

    private String filterCondition(JsonNode filter) {
        if (includeTables.size() != 1 || structureOnly) {
            throw new IllegalArgumentException("A row filter requires one selected table with rows");
        }
        validateObject(filter, Arrays.asList("column", "operator", "type", "value"));
        String column = text(filter, "column");
        if (!tableIdentifier(column)) throw new IllegalArgumentException("Invalid row filter column");
        String operator = text(filter, "operator");
        String left = "WHERE " + column;
        switch (operator) {
            case "IS_NULL":
            case "NOT_NULL":
                if (filter.has("type") || filter.has("value")) throw new IllegalArgumentException("Unexpected filter value");
                return left + ("IS_NULL".equals(operator) ? " IS NULL" : " IS NOT NULL");
            default:
                String sql = filterOperator(operator);
                String value = text(filter, "value");
                String type = text(filter, "type");
                if ("NUMBER".equals(type) && value.length() <= 64 && value.matches("-?[0-9]+(?:\\.[0-9]+)?")) {
                    return left + " " + sql + " " + value;
                }
                if ("TEXT".equals(type) && ("EQ".equals(operator) || "NE".equals(operator))
                        && value.matches("[\\p{L}\\p{N} _-]{1,128}")) {
                    return left + " " + sql + " '" + value + "'";
                }
                throw new IllegalArgumentException("Invalid row filter value");
        }
    }

    private static String filterOperator(String operator) {
        switch (operator) {
            case "EQ": return "=";
            case "NE": return "<>";
            case "GT": return ">";
            case "GE": return ">=";
            case "LT": return "<";
            case "LE": return "<=";
            default: throw new IllegalArgumentException("Invalid row filter operator");
        }
    }

    private static boolean tableIdentifier(String name) {
        return name.matches("[A-Z_][A-Z0-9_$#]{0,127}");
    }

    private static List<String> tables(JsonNode data, String key) {
        JsonNode value = data.get(key);
        if (value == null) return Collections.emptyList();
        if (!value.isArray() || value.size() < 1 || value.size() > 100) {
            throw new IllegalArgumentException("Expected 1 to 100 Dameng table names");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (JsonNode table : value) {
            if (!table.isTextual() || !tableIdentifier(table.textValue())
                    || !unique.add(table.textValue())) {
                throw new IllegalArgumentException("Invalid or duplicate Dameng table name");
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(unique));
    }

    private static boolean optionalFlag(JsonNode data, String name) {
        JsonNode flag = data.get(name);
        if (flag == null) return false;
        if (!flag.isBoolean()) throw new IllegalArgumentException("Expected a boolean backup option");
        return flag.booleanValue();
    }

    static int integer(JsonNode data, String field, int minimum, int maximum) {
        return (int) number(data, field, minimum, maximum);
    }

    private static long number(JsonNode data, String field, long minimum, long maximum) {
        JsonNode value = data.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < minimum || value.longValue() > maximum) {
            throw new IllegalArgumentException("Invalid plan integer");
        }
        return value.longValue();
    }
}
