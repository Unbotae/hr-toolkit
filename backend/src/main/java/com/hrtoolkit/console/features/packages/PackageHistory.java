package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.features.middleware.TomcatJournal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;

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
        out.put("frontend", ready && isFrontendTarget(init.getPaths().getFrontendDirectory()) && init.getPaths().isWorkDirectoriesVerified() && passed(init, "WORKSPACE") && passed(init,
                "FRONTEND"));
        out.put("war", ready && init.getPaths().isTomcatVerified() && "TOMCAT".equalsIgnoreCase(init.getMiddlewareType())
                && passed(init, "WAR") && passed(init, "MIDDLEWARE"));
        return out;
    }

    public static boolean isFrontendTarget(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        Path name = Paths.get(value).toAbsolutePath().normalize().getFileName();
        return name != null && "webapp".equals(name.toString());
    }

    static boolean passed(ToolkitConfig.Initialization init, String key) {
        if (init.getModules().isEmpty()) return true;
        ToolkitConfig.ModuleState module = init.getModules().get(key);
        return module != null && "PASSED".equals(module.getStatus());
    }

    public static ObjectNode catalina(Path work, ToolkitConfig config, String id) throws IOException {
        return catalina(work, config, id, TomcatJournal::read);
    }

    interface ServiceJournal {
        String read(Path home, String unit, Instant start, Instant finish) throws Exception;
    }

    static ObjectNode catalina(Path work, ToolkitConfig config, String id, ServiceJournal scopedJournal) throws IOException {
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
        if (!Files.isSymbolicLink(logs) && Files.notExists(file, LinkOption.NOFOLLOW_LINKS))
            return serviceLog(work, home, row, scopedJournal);
        if (!Files.isDirectory(logs, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !file.toRealPath().equals(home.toRealPath().resolve("logs/catalina.out"))) return logError(row, file.toString(), "该 Tomcat 的 catalina.out 不可读取，请核对路径和读取权限。");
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
            result.put("reason", row.path("message").asText(""));
            result.put("truncated", length> count);
            result.put("text", new String(bytes.array(), 0, bytes.position(), StandardCharsets.UTF_8));
            return result;
        } catch (AccessDeniedException denied) {
            return logError(row, file.toString(), "工具台账号没有读取该 Tomcat 的 catalina.out 的权限。");
        }
    }

    private static ObjectNode serviceLog(Path work, Path home, JsonNode row, ServiceJournal scopedJournal) {
        String path = "Tomcat · systemd 服务日志";
        try {
            String unit = recordedUnit(work, row);
            if (unit == null) return logError(row, path, "本次任务没有可核对的 systemd 服务记录。");
            Instant start = Instant.parse(row.path("startedAt").asText());
            Instant end = Instant.parse(row.path("finishedAt").asText());
            if (start.isAfter(end) || start.isBefore(Instant.EPOCH)) return logError(row, path, "本次任务起止时间无效。");
            path = "systemd · " + unit + " · " + start + " — " + end + "（最多 500 行）";
            String text = scopedJournal.read(home, unit, start, end);
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            int offset = Math.max(0, bytes.length - 131072);
            while (offset < bytes.length && (bytes[offset] & 0xc0) == 0x80) offset++;
            ObjectNode result = JSON.createObjectNode();
            result.put("path", path);
            result.put("reason", row.path("message").asText(""));
            result.put("truncated", offset > 0);
            result.put("text", new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8));
            return result;
        } catch (java.time.format.DateTimeParseException missing) {
            return logError(row, path, "本次任务缺少有效的起止时间。");
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return logError(row, path, "无法读取本次服务日志，请核对该服务的 journal 读取权限。"
                    + (failure.getMessage() == null ? "" : " " + failure.getMessage()));
        }
    }

    private static String recordedUnit(Path work, JsonNode row) throws IOException {
        String id = row.path("id").asText("");
        if (!id.matches("[A-Za-z0-9_-]{1,128}")) return null;
        Path root = work.resolve("package-upgrade/jobs").toAbsolutePath().normalize();
        Path log = root.resolve(id + ".log");
        if (!Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS)
                || !log.toRealPath().equals(work.toRealPath().resolve("package-upgrade/jobs").resolve(id + ".log"))
                || !log.toString().equals(row.path("logPath").asText(""))) return null;
        byte[] first = new byte[131072];
        int length = 0;
        try (InputStream input = Files.newInputStream(log, LinkOption.NOFOLLOW_LINKS)) {
            int read;
            while (length < first.length && (read = input.read(first, length, first.length - length)) > 0) length += read;
        }
        String prefix = "Tomcat 由 systemd 服务管理：", found = null;
        String[] lines = new String(first, 0, length, StandardCharsets.UTF_8).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i == lines.length - 1 && length == first.length) break;
            String line = lines[i].trim();
            if (!line.startsWith(prefix)) continue;
            String unit = line.substring(prefix.length());
            if (!unit.matches("[A-Za-z0-9_@.:-]+\\.service") || (found != null && !found.equals(unit))) return null;
            found = unit;
        }
        return found;
    }

    private static ObjectNode logError(JsonNode row, String path, String detail) {
        ObjectNode result = JSON.createObjectNode();
        result.put("path", path);
        result.put("truncated", false);
        result.put("reason", row.path("message").asText(""));
        result.put("text", detail);
        return result;
    }
}
