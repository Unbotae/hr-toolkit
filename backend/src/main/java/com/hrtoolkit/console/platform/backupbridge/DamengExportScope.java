package com.hrtoolkit.console.platform.backupbridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Scope of one Dameng export. Source identity and paths are supplied by the local installation. */
public final class DamengExportScope {
    private static final List<String> FIELDS = Arrays.asList(
            "structureOnly", "includeTables", "excludeTables", "rowFilter", "encryptionAlgorithm", "volumeSize");

    private final boolean structureOnly;
    private final List<String> includeTables;
    private final List<String> excludeTables;
    private final String filterCondition;
    private final String encryptionAlgorithm;
    private final String volumeSize;

    private DamengExportScope(JsonNode options) {
        this.structureOnly = optionalFlag(options, "structureOnly");
        this.includeTables = tables(options, "includeTables");
        this.excludeTables = tables(options, "excludeTables");
        if (!includeTables.isEmpty() && !excludeTables.isEmpty()) {
            throw new IllegalArgumentException("Choose one Dameng table scope");
        }
        this.filterCondition = options.has("rowFilter") ? filterCondition(options.get("rowFilter")) : null;
        this.encryptionAlgorithm = optionalChoice(options, "encryptionAlgorithm", "AES128_CBC", "AES256_CBC");
        this.volumeSize = optionalChoice(options, "volumeSize", "128M", "256M", "512M", "1G", "2G");
    }

    public static DamengExportScope parse(JsonNode options) {
        requireFields(options, FIELDS);
        return new DamengExportScope(options);
    }

    public static ObjectNode normalizeOptions(JsonNode options) {
        if (options == null || !options.isObject()) throw new IllegalArgumentException("Expected export options");
        ObjectNode checked = ((ObjectNode) options).deepCopy();
        JsonNode basic = checked.remove("dmOptions");
        parse(checked);
        ObjectNode normalized = JsonNodeFactory.instance.objectNode();
        for (String field : FIELDS) {
            if (checked.has(field)) normalized.set(field, checked.get(field));
        }
        if (basic != null) normalized.set("dmOptions", DamengScheduleOptions.normalize(basic));
        return normalized;
    }

    public static DamengExportScope fromLocalPlan(JsonNode plan) {
        ObjectNode options = JsonNodeFactory.instance.objectNode();
        for (String field : FIELDS) {
            if (plan.has(field)) options.set(field, plan.get(field));
        }
        return parse(options);
    }

    public boolean structureOnly() { return structureOnly; }
    public List<String> includeTables() { return includeTables; }
    public List<String> excludeTables() { return excludeTables; }
    public String filterCondition() { return filterCondition; }
    public String encryptionAlgorithm() { return encryptionAlgorithm; }
    public String volumeSize() { return volumeSize; }

    private static String optionalChoice(JsonNode data, String field, String... choices) {
        if (!data.has(field)) return null;
        String value = requiredText(data, field);
        if (!Arrays.asList(choices).contains(value)) {
            throw new IllegalArgumentException("Unsupported Dameng export option");
        }
        return value;
    }

    private static String requiredText(JsonNode data, String field) {
        JsonNode value = data.path(field);
        if (!value.isTextual() || value.textValue().isEmpty()) {
            throw new IllegalArgumentException("Expected nonempty JSON string");
        }
        return value.textValue();
    }

    private static void requireFields(JsonNode data, List<String> fields) {
        if (data == null || !data.isObject()) throw new IllegalArgumentException("Expected JSON object");
        for (Iterator<String> names = data.fieldNames(); names.hasNext();) {
            if (!fields.contains(names.next())) throw new IllegalArgumentException("Unrecognized JSON field");
        }
    }

    private String filterCondition(JsonNode filter) {
        if (includeTables.size() != 1 || structureOnly) {
            throw new IllegalArgumentException("A row filter requires one selected table with rows");
        }
        requireFields(filter, Arrays.asList("column", "operator", "type", "value"));
        String column = requiredText(filter, "column");
        if (!tableIdentifier(column)) throw new IllegalArgumentException("Invalid row filter column");
        String operator = requiredText(filter, "operator");
        String left = "WHERE " + column;
        switch (operator) {
            case "IS_NULL":
            case "NOT_NULL":
                if (filter.has("type") || filter.has("value")) throw new IllegalArgumentException("Unexpected filter value");
                return left + ("IS_NULL".equals(operator) ? " IS NULL" : " IS NOT NULL");
            default:
                String sql = filterOperator(operator);
                String value = requiredText(filter, "value");
                String type = requiredText(filter, "type");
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

}
