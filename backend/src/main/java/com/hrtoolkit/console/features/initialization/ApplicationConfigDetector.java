package com.hrtoolkit.console.features.initialization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ApplicationConfigDetector {
    private static final Pattern JDBC = Pattern.compile("^jdbc:(dm|mysql)://([^/:?;]+)(?::(\\d+))?/([^?;]+).*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{[^}:]+:([^}]+)}");
    private final ObjectMapper mapper = new ObjectMapper(new YAMLFactory());

    public ApplicationConfigDetection detect(Path path) {
        Path normalized = path == null ? null : path.normalize();
        if (normalized == null || !normalized.isAbsolute()) {
            throw new IllegalArgumentException("application.yml 必须使用绝对路径");
        }
        if (!Files.isRegularFile(normalized) || !Files.isReadable(normalized)) {
            throw new IllegalArgumentException("application.yml 不存在或不可读取");
        }
        try {
            byte[] bytes = Files.readAllBytes(normalized);
            Map<String, String> values = new LinkedHashMap<String, String>();
            boolean documentFound = false;
            try (MappingIterator<JsonNode> documents = mapper.readerFor(JsonNode.class).readValues(bytes)) {
                while (documents.hasNextValue()) {
                    JsonNode root = documents.nextValue();
                    if (root == null || root.isNull()) {
                        continue;
                    }
                    if (!root.isObject()) {
                        throw new IllegalArgumentException("application.yml YAML 内容无效");
                    }
                    flatten(root, "", values);
                    documentFound = true;
                }
            }
            if (!documentFound) {
                throw new IllegalArgumentException("application.yml YAML 内容无效");
            }
            return new ApplicationConfigDetection(
                    databases(values), redis(values), logDirectory(values), logSource(values), sha256(bytes));
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException("application.yml YAML 解析失败", exception);
        }
    }

    private static List<ApplicationConfigDetection.DatabaseCandidate> databases(Map<String, String> values) {
        List<ApplicationConfigDetection.DatabaseCandidate> result = new ArrayList<ApplicationConfigDetection.DatabaseCandidate>();
        int index = 1;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (!entry.getKey().toLowerCase(Locale.ROOT).endsWith(".url")) {
                continue;
            }
            String url = resolve(entry.getValue());
            Matcher matcher = JDBC.matcher(url);
            if (!matcher.matches()) {
                continue;
            }
            String parent = entry.getKey().substring(0, entry.getKey().length() - 4);
            String type = matcher.group(1).toUpperCase(Locale.ROOT);
            int defaultPort = "DM".equals(type) ? 5236 : 3306;
            int port = matcher.group(3) == null ? defaultPort : parseInt(resolve(matcher.group(3)), defaultPort);
            String username = child(values, parent, "username");
            String password = child(values, parent, "password");
            result.add(new ApplicationConfigDetection.DatabaseCandidate(
                    "database-" + index++, type, resolve(matcher.group(2)), port, resolve(matcher.group(4)),
                    resolve(username), resolve(password), url, parent));
        }
        return result;
    }

    private static ApplicationConfigDetection.RedisCandidate redis(Map<String, String> values) {
        for (String path : values.keySet()) {
            String lower = path.toLowerCase(Locale.ROOT);
            if (!lower.contains("redis") || !lower.endsWith(".host")) {
                continue;
            }
            String parent = path.substring(0, path.length() - 5);
            String host = resolve(values.get(path));
            int port = parseInt(resolve(child(values, parent, "port")), 6379);
            int database = parseInt(resolve(child(values, parent, "database")), 0);
            return new ApplicationConfigDetection.RedisCandidate(
                    host, port, database, resolve(child(values, parent, "password")), parent);
        }
        return null;
    }

    private static String logDirectory(Map<String, String> values) {
        String source = logSource(values);
        return source == null ? null : resolve(values.get(source));
    }

    private static String logSource(Map<String, String> values) {
        String[] preferred = {"logging.file.path", "log.path", "logs.path", "log_path"};
        for (String key : preferred) {
            String actual = findKey(values, key);
            if (actual != null && !resolve(values.get(actual)).isEmpty()) {
                return actual;
            }
        }
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String lower = entry.getKey().toLowerCase(Locale.ROOT);
            if ((lower.contains("log") && lower.endsWith(".path")) || lower.endsWith("log_path")) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static String child(Map<String, String> values, String parent, String child) {
        String key = findKey(values, parent + "." + child);
        return key == null ? "" : values.get(key);
    }

    private static String findKey(Map<String, String> values, String expected) {
        for (String key : values.keySet()) {
            if (key.equalsIgnoreCase(expected)) {
                return key;
            }
        }
        return null;
    }

    private static void flatten(JsonNode node, String prefix, Map<String, String> values) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                flatten(field.getValue(), prefix.isEmpty() ? field.getKey() : prefix + "." + field.getKey(), values);
            }
        } else if (node.isValueNode()) {
            values.put(prefix, node.asText(""));
        }
    }

    private static String resolve(String value) {
        if (value == null) {
            return "";
        }
        Matcher matcher = PLACEHOLDER.matcher(value.trim());
        StringBuffer resolved = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(matcher.group(1)));
        }
        matcher.appendTail(resolved);
        return resolved.toString();
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null || value.isEmpty() ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            hex.append(String.format("%02x", value & 0xff));
        }
        return hex.toString();
    }
}
