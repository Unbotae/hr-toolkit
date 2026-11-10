package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Administrator-installed local scope; deliberately separate from center-issued enrollment. */
public final class NodeReadPolicy {
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private NodeReadPolicy() { }
    public static Map<String, Path> load(Path file) throws IOException {
        if (file == null) return Collections.emptyMap();
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("节点日志范围配置不可用");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[1024]; int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > 8192) throw new IOException("Scope configuration exceeds limit");
                    bytes.write(buffer, 0, count);
                }
            }
            JsonNode policy = YAML.readTree(bytes.toByteArray());
            if (policy == null || !policy.isObject() || policy.size() != 1 || !policy.path("logRoots").isObject()
                    || policy.path("logRoots").size() > 8) throw new IOException("Invalid local read scope");
            Map<String, Path> roots = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = policy.path("logRoots").fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (!entry.getKey().matches("[A-Za-z0-9_-]{1,40}") || !entry.getValue().isTextual())
                    throw new IOException("Invalid log root alias");
                Path path = Paths.get(entry.getValue().textValue());
                if (!path.isAbsolute() || !path.equals(path.normalize())) throw new IOException("Invalid log root directory");
                roots.put(entry.getKey(), path);
            }
            return Collections.unmodifiableMap(roots);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new IOException("节点日志范围配置无效，请检查别名和绝对目录");
        }
    }
}
