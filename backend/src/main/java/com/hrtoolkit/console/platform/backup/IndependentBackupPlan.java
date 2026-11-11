package com.hrtoolkit.console.platform.backup;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Pattern;

final class IndependentBackupPlan {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final List<String> FIELDS = Arrays.asList("version", "taskId", "schema", "port", "dexpPath",
            "credentialFile", "backupRoot", "fileVersion", "maxRuntimeSeconds", "dexpOwnerUid");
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
    final int maxRuntimeSeconds;
    final long dexpOwnerUid;

    private IndependentBackupPlan(JsonNode data, Path source) {
        integer(data, "version", 1, 1);
        this.source = source;
        this.taskId = text(data, "taskId");
        if (!TASK_ID.matcher(taskId).matches()) throw new IllegalArgumentException("Invalid task ID");
        this.schema = identifier(text(data, "schema"));
        this.port = integer(data, "port", 1, 65535);
        this.executable = absolute(text(data, "dexpPath"));
        if (!"dexp".equals(executable.getFileName().toString())) throw new IllegalArgumentException("Invalid dexp path");
        this.credential = absolute(text(data, "credentialFile"));
        if (credential.equals(source)) throw new IllegalArgumentException("Credential must be separate");
        this.backupRoot = absolute(text(data, "backupRoot"));
        this.fileVersion = data.has("fileVersion") ? integer(data, "fileVersion", 1, Integer.MAX_VALUE) : null;
        this.maxRuntimeSeconds = data.has("maxRuntimeSeconds")
                ? integer(data, "maxRuntimeSeconds", 1, 86400) : DEFAULT_RUNTIME_SECONDS;
        this.dexpOwnerUid = data.has("dexpOwnerUid") ? number(data, "dexpOwnerUid", 0, 4294967294L) : 0;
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

    String bindingIdentity() {
        return taskId + ":" + port + ":" + schema + ":" + backupRoot;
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

    private static int integer(JsonNode data, String field, int minimum, int maximum) {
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
