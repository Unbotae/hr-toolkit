package com.hrtoolkit.console.features.initialization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.Collections;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ApplicationConfigDetector {
    private static final Pattern JDBC = Pattern.compile("^jdbc:(dm|mysql)://([^/:?;]+)(?::(\\d+))?/([^?;]+).*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{[^}:]+:([^}]+)}");
    private final ObjectMapper mapper = new ObjectMapper(new YAMLFactory())
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final TomcatAdditionalLogSource additionalLogs;

    public ApplicationConfigDetector() { this(Paths.get("/proc"), () -> null); }
    public ApplicationConfigDetector(java.util.function.Supplier<String> savedLogSource) { this(Paths.get("/proc"), savedLogSource); }
    ApplicationConfigDetector(Path processDirectory, java.util.function.Supplier<String> savedLogSource) {
        additionalLogs = new TomcatAdditionalLogSource(processDirectory, savedLogSource);
    }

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
            List<JsonNode> roots = readRoots(bytes);
            Map<String, String> values = effectiveValues(roots);
            String logs = logDirectory(values), source = logSource(values);
            Map<String, String> effectiveLogs = values;
            boolean externalDirectory = configuredLogKey(values) != null;
            Path embedded = additionalLogs.find(normalized);
            if (embedded != null) {
                    try {
                        List<JsonNode> combined = readRoots(Files.readAllBytes(embedded));
                        combined.addAll(roots);
                        Map<String, String> logValues = effectiveValues(combined);
                        effectiveLogs = logValues;
                        if (!externalDirectory) logs = logDirectory(logValues);
                        String key = externalDirectory ? source : logSource(logValues);
                        if (logs != null && key != null) source = TomcatAdditionalLogSource.provenance(normalized, embedded, key);
                    } catch (IOException | IllegalArgumentException | SecurityException ignored) {
                        // Optional log discovery must not invalidate the explicit database/Redis binding.
                    }
            }
            return new ApplicationConfigDetection(
                    databases(values), redis(roots), logs, source, sha256(bytes), logName(effectiveLogs));
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException("application.yml YAML 解析失败", exception);
        }
    }

    private List<JsonNode> readRoots(byte[] bytes) throws IOException {
        List<JsonNode> roots = new ArrayList<JsonNode>();
        try (MappingIterator<JsonNode> documents = mapper.readerFor(JsonNode.class).readValues(bytes)) {
            while (documents.hasNextValue()) {
                JsonNode root = documents.nextValue();
                if (root == null || root.isNull()) continue;
                if (!root.isObject()) throw new IllegalArgumentException("application.yml YAML 内容无效");
                roots.add(root);
            }
        }
        if (roots.isEmpty()) throw new IllegalArgumentException("application.yml YAML 内容无效");
        return roots;
    }

    private static Map<String, String> effectiveValues(List<JsonNode> roots) {
        Map<String, String> values = new LinkedHashMap<String, String>();
        Set<String> active = activeProfiles(roots);
        for (JsonNode root : roots) if (profileApplies(root, active)) flatten(root, "", values);
        return values;
    }

    private static Set<String> activeProfiles(List<JsonNode> roots) {
        Set<String> active = new LinkedHashSet<String>();
        Set<String> included = new LinkedHashSet<String>();
        Set<String> defaults = new LinkedHashSet<String>(Collections.singleton("default"));
        for (JsonNode root : roots) {
            if (!selector(root).isMissingNode()) continue;
            JsonNode chosen = property(root, "spring.profiles.active");
            JsonNode fallback = property(root, "spring.profiles.default");
            if (!chosen.isMissingNode()) active = profileNames(chosen);
            if (!fallback.isMissingNode()) defaults = profileNames(fallback);
            included.addAll(profileNames(property(root, "spring.profiles.include")));
        }
        active.addAll(included);
        return active.isEmpty() ? defaults : active;
    }

    private static JsonNode selector(JsonNode root) {
        JsonNode modern = property(root, "spring.config.activate.on-profile");
        if (!modern.isMissingNode()) return modern;
        JsonNode legacy = property(root, "spring.profiles");
        return legacy.isTextual() || legacy.isArray() ? legacy : modern;
    }

    private static JsonNode property(JsonNode root, String key) {
        if (root.has(key)) return root.path(key);
        for (int split = key.indexOf('.'); split >= 0; split = key.indexOf('.', split + 1)) {
            String head = key.substring(0, split);
            if (root.has(head)) {
                JsonNode found = property(root.path(head), key.substring(split + 1));
                if (!found.isMissingNode()) return found;
            }
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    private static Set<String> profileNames(JsonNode node) {
        Set<String> names = new LinkedHashSet<String>();
        if (node.isMissingNode() || node.isNull()) return names;
        if (node.isArray()) {
            for (JsonNode item : node) names.addAll(profileNames(item));
            return names;
        }
        for (String part : resolve(node.asText()).split(",")) {
            String name = part.trim();
            if (name.isEmpty()) continue;
            if (!name.matches("!?[a-zA-Z0-9_.-]+")) {
                throw new IllegalArgumentException("application.yml 含暂不支持的 profile 表达式，请明确指定生效环境");
            }
            names.add(name);
        }
        return names;
    }

    private static boolean profileApplies(JsonNode root, Set<String> active) {
        JsonNode selector = selector(root);
        if (selector.isMissingNode()) return true;
        boolean modern = !property(root, "spring.config.activate.on-profile").isMissingNode();
        boolean positive = false;
        boolean matched = false;
        for (String name : profileNames(selector)) {
            boolean negative = name.startsWith("!");
            boolean present = active.contains(negative ? name.substring(1) : name);
            if (modern) matched |= negative ? !present : present;
            else if (negative && present) return false;
            else if (!negative) { positive = true; matched |= present; }
        }
        return modern ? matched : !positive || matched;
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

    /** The HR process may override placeholder defaults independently of the toolkit process. */
    ApplicationConfigDetection.RedisCandidate detectRedis(Path path) {
        try {
            if (path == null || !path.isAbsolute()) return null;
            return redis(readRoots(Files.readAllBytes(path)));
        } catch (IOException | RuntimeException failure) {
            return null;
        }
    }

    private ApplicationConfigDetection.RedisCandidate redis(List<JsonNode> roots) {
        Map<String, String> values = new LinkedHashMap<String, String>();
        Set<String> active = activeProfiles(roots);
        for (JsonNode root : roots) {
            for (String key : new String[]{"spring.profiles.active", "spring.profiles.default", "spring.profiles.include"}) {
                if (property(root, key).toString().contains("${")) return null;
            }
            if (selector(root).toString().contains("${")) return null;
            if (profileApplies(root, active)) {
                if (!property(root, "spring.config.import").isMissingNode()
                        || !property(root, "spring.profiles.group").isMissingNode()) return null;
                Map<String, String> document = new LinkedHashMap<String, String>();
                if (!flattenRedis(root, "", document)) return null;
                values.putAll(document);
            }
        }
        String redissonKey = null;
        Set<String> parents = new LinkedHashSet<String>();
        for (String path : values.keySet()) {
            String lower = path.toLowerCase(Locale.ROOT);
            if (!lower.contains("redis")) continue;
            if (lower.endsWith(".redisson.config")) {
                if (redissonKey != null) return null;
                redissonKey = path;
                continue;
            }
            if (lower.endsWith(".url") || lower.endsWith(".uri") || lower.endsWith(".address") || lower.contains(".redisson.")
                    || lower.endsWith(".redisson") || lower.startsWith("redisson.")
                    || lower.contains(".sentinel.")
                    || lower.contains(".cluster.")) return null;
            int dot = path.lastIndexOf('.');
            if (dot < 0) continue;
            String field = lower.substring(dot + 1);
            if ("host".equals(field) || "database".equals(field) || "port".equals(field)) {
                parents.add(path.substring(0, dot));
            }
        }
        if (parents.size() != 1) return null;
        String parent = parents.iterator().next();
        String host = child(values, parent, "host").trim();
        String password = child(values, parent, "password");
        if (host.isEmpty() || host.contains("${") || password.contains("${")) return null;
        String portKey = findKey(values, parent + ".port");
        String dbKey = findKey(values, parent + ".database");
        int port = portKey == null ? 6379 : redisNumber(values.get(portKey));
        int database = dbKey == null ? 0 : redisNumber(values.get(dbKey));
        if (port < 1 || port > 65535 || database < 0) return null;
        if (redissonKey != null && (!redissonKey.equals(parent + ".redisson.config")
                || portKey == null || dbKey == null
                || !sameRedissonServer(values.get(redissonKey), host, port, database))) return null;
        return new ApplicationConfigDetection.RedisCandidate(host, port, database, password, parent,
                portKey != null && dbKey != null && ("spring.redis".equals(parent)
                        || "spring.data.redis".equals(parent) || "redis".equals(parent)));
    }

    // Only a literal single-server declaration can corroborate the outer Spring target.
    // Read tagged codecs as JsonNode data; no Redisson class or custom codec is instantiated.
    private boolean sameRedissonServer(String yaml, String host, int port, int database) {
        if (yaml.isEmpty() || yaml.contains("${")) return false;
        try {
            List<JsonNode> documents = readRoots(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (documents.size() != 1) return false;
            JsonNode root = documents.get(0);
            if (!onlyFields(root, "singleServerConfig", "threads", "nettyThreads", "codec", "transportMode")) return false;
            JsonNode single = root.path("singleServerConfig");
            if (!onlyFields(single, "address", "database", "password", "username", "clientName",
                    "idleConnectionTimeout", "connectTimeout", "timeout", "retryAttempts", "retryInterval",
                    "subscriptionsPerConnection", "subscriptionConnectionMinimumIdleSize", "subscriptionConnectionPoolSize",
                    "connectionMinimumIdleSize", "connectionPoolSize", "dnsMonitoringInterval")) return false;
            if (!single.path("address").isTextual() || redisNumber(single.path("database").asText("")) != database)
                return false;
            java.net.URI address = new java.net.URI(single.path("address").textValue());
            return "redis".equals(address.getScheme()) && host.equalsIgnoreCase(address.getHost())
                    && port == address.getPort() && address.getRawUserInfo() == null && address.getRawPath().isEmpty()
                    && address.getRawQuery() == null && address.getRawFragment() == null;
        } catch (IOException | IllegalArgumentException | java.net.URISyntaxException invalid) {
            return false;
        }
    }

    private static boolean onlyFields(JsonNode object, String... allowed) {
        if (!object.isObject()) return false;
        List<String> names = java.util.Arrays.asList(allowed);
        Iterator<String> keys = object.fieldNames();
        while (keys.hasNext()) if (!names.contains(keys.next())) return false;
        return true;
    }

    private static boolean flattenRedis(JsonNode node, String path, Map<String, String> fields) {
        if (node.isObject() && node.size() > 0) {
            Iterator<Map.Entry<String, JsonNode>> children = node.fields();
            while (children.hasNext()) {
                Map.Entry<String, JsonNode> child = children.next();
                String key = child.getKey().toLowerCase(Locale.ROOT);
                if (!flattenRedis(child.getValue(), path.isEmpty() ? key : path + "." + key, fields)) return false;
            }
        } else if (path.contains("redis")) {
            // A dotted key and a nested key may declare the same setting in one document.
            if (fields.containsKey(path)) return false;
            fields.put(path, node.isValueNode() ? node.asText("") : "");
        }
        return true;
    }

    private static int redisNumber(String raw) {
        String value = raw.trim();
        if (!value.matches("[0-9]+")) return -1;
        try { return Integer.parseInt(value); }
        catch (NumberFormatException overflow) { return -1; }
    }

    private static String logDirectory(Map<String, String> values) {
        String source = logSource(values);
        return source == null ? null : resolveLogValue(values.get(source), values, 0);
    }

    private static String logName(Map<String, String> values) {
        String key = findKey(values, "logging.name");
        return key == null ? "longshine" : resolveLogValue(values.get(key), values, 0);
    }

    private static String logSource(Map<String, String> values) {
        String key = configuredLogKey(values);
        if (key == null) return null;
        String resolved = resolveLogValue(values.get(key), values, 0);
        return resolved == null || resolved.isEmpty() ? null : key;
    }

    private static String configuredLogKey(Map<String, String> values) {
        String[] preferred = {"logging.file.path", "logging.path", "logging.home", "LsLog.LOG_PATH",
                "log.path", "logs.path", "log_path"};
        for (String key : preferred) {
            String actual = findKey(values, key);
            if (actual != null && !values.get(actual).trim().isEmpty()) {
                return actual;
            }
        }
        return null;
    }

    // Resolve only against the bound YAML; the toolkit's own environment is not the application's.
    private static String resolveLogValue(String value, Map<String, String> values, int depth) {
        if (value == null || depth > 32) return null;
        StringBuilder resolved = new StringBuilder();
        int offset = 0;
        int start;
        while ((start = value.indexOf("${", offset)) >= 0) {
            resolved.append(value, offset, start);
            int nesting = 1;
            int end = start + 2;
            for (; end < value.length(); end++) {
                if (value.startsWith("${", end)) {
                    nesting++;
                    end++;
                } else if (value.charAt(end) == '}' && --nesting == 0) {
                    break;
                }
            }
            if (nesting != 0) return null;
            String expression = value.substring(start + 2, end);
            int separator = expression.indexOf(':');
            String key = separator < 0 ? expression : expression.substring(0, separator);
            String actual = findKey(values, key);
            String replacement = actual == null
                    ? (separator < 0 ? null : expression.substring(separator + 1)) : values.get(actual);
            replacement = resolveLogValue(replacement, values, depth + 1);
            if (replacement == null) return null;
            resolved.append(replacement);
            offset = end + 1;
        }
        resolved.append(value, offset, value.length());
        return resolved.toString().trim();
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
