package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** Reads the node journal without constructing a mutable upgrade service or starting a worker.*/
public final class PackageHistory {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String[] FIELDS = {
        "id", "kind", "operation", "status", "version", "packageName", "sha256", "startedAt", "finishedAt", "message", "warning",
                "warReplaced", "recoveryOf", "baselineRecordId", "batchId", "applicationName", "executor", "sizeBytes"
    };
    static java.time.Instant timestamp(String value) {
        if (value == null || value.isEmpty()) return java.time.Instant.MIN;
        try { return java.time.Instant.parse(value); }
        catch (java.time.format.DateTimeParseException invalid) { return java.time.Instant.MIN; }
    }

    private PackageHistory() {
    }

    private static JsonNode journal(Path work) throws IOException {
        Path file = work.resolve("package-upgrade/records.json");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return JSON.createArrayNode();
        if (Files.isSymbolicLink(file.getParent()) || !Files.isRegularFile(file,
                LinkOption.NOFOLLOW_LINKS)) throw new IOException("程序包记录路径无效");
        JsonNode records = JSON.readTree(file.toFile());
        if (records == null || !records.isArray()) throw new IOException("程序包记录格式无效");
        return records;
    }

    public static ObjectNode read(Path work, ToolkitConfig config) throws IOException {
        ObjectNode out = JSON.createObjectNode();
        ArrayNode rows = out.putArray("records");
        for (JsonNode raw : journal(work)) {
            if ("BASELINE".equals(raw.path("operation").asText())) continue;
            ObjectNode row = rows.addObject();
            for (String field : FIELDS) if (raw.hasNonNull(field)) row.set(field, raw.get(field));
        }
        ToolkitConfig.Initialization init = config.getInitialization();
        boolean ready = "READY".equals(config.getInitializationState()) && !init.isRevalidationPending();
        out.put("middleware", init.getMiddlewareType());
        out.put("ready", ready);
        out.put("frontend", ready && init.getPaths().isWorkDirectoriesVerified() && passed(init, "WORKSPACE") && passed(init,
                "FRONTEND"));
        out.put("war", ready && init.getPaths().isTomcatVerified() && "TOMCAT".equalsIgnoreCase(init.getMiddlewareType())
                && passed(init, "WAR") && passed(init, "MIDDLEWARE"));
        return out;
    }

    static boolean passed(ToolkitConfig.Initialization init, String key) {
        if (init.getModules().isEmpty()) return true;
        ToolkitConfig.ModuleState module = init.getModules().get(key);
        return module != null && "PASSED".equals(module.getStatus());
    }

    public static ObjectNode catalina(Path work, ToolkitConfig config, String id) throws IOException {
        JsonNode row = null;
        for (JsonNode record : journal(work)) if (id.equals(record.path("id").asText())) {
            row = record;
            break;
        }
        String bound = config.getInitialization().getPaths().getTomcatHome();
        if (row == null || !"WAR".equals(row.path("kind").asText()) || bound == null
                || bound.isEmpty()) throw new IllegalArgumentException("没有对应的 Tomcat 记录");
        Path home = Paths.get(bound).toAbsolutePath().normalize(), target = home.resolve("webapps/longshine.war");
        if (!target.toString().equals(row.path("targetPath").asText())) throw new IllegalArgumentException("本次升级绑定的 Tomcat 路径已变化");
        Path logs = home.resolve("logs"), file = logs.resolve("catalina.out");
        if (!Files.isDirectory(logs, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !file.toRealPath().equals(home.toRealPath().resolve("logs/catalina.out"))) throw new IllegalArgumentException("该 Tomcat 的 catalina.out 不可读取");
        try (java.nio.channels.SeekableByteChannel input = Files.newByteChannel(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            long length = input.size();
            int count = (int) Math.min(131072, length);
            input.position(length-count);
            java.nio.ByteBuffer bytes = java.nio.ByteBuffer.allocate(count);
            while (bytes.hasRemaining() && input.read(bytes)> 0) {
            }
            ObjectNode result = JSON.createObjectNode();
            result.put("path", file.toString());
            result.put("truncated", length> count);
            result.put("text", new String(bytes.array(), 0, bytes.position(), StandardCharsets.UTF_8));
            return result;
        }
    }

}
