package com.hrtoolkit.console.features.database;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.hrtoolkit.console.platform.config.PrivateStore;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;

public final class CenterDatabaseCoordinator {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final PrivateStore store;
    public CenterDatabaseCoordinator(Path database) { store = new PrivateStore(database); }

    public static ObjectNode identity(ToolkitConfig.Database db) {
        String type = db.getType() == null ? "" : db.getType().toUpperCase(Locale.ROOT);
        String schema = type.contains("MYSQL") ? db.getDatabase() : db.getUsername();
        return JSON.createObjectNode().put("type", type).put("host", db.getHost()).put("port", db.getPort())
                .put("database", db.getDatabase()).put("schema",schema);
    }

    public static String key(JsonNode db) {
        String type = db.path("type").asText("").trim().toUpperCase(Locale.ROOT);
        String host = db.path("host").asText("").trim().toLowerCase(Locale.ROOT);
        int port = db.path("port").asInt();
        String database = db.path("database").asText("");
        String schema = db.path("schema").asText("");
        if (!(type.equals("DM") || type.equals("MYSQL")) || host.isEmpty() || port < 1 || port > 65535 || schema.isEmpty())
            throw new IllegalArgumentException("当前节点缺少已验证的数据库绑定");
        return JSON.createArrayNode().add(type).add(host).add(port).add(database).add(schema).toString();
    }

    private static JsonNode read(Map<String,byte[]> records,String name) throws IOException {
        byte[] data = records.get(name);
        return data == null ? NullNode.instance : JSON.readTree(data);
    }
    public String owner(String db) throws IOException {
        return store.transact(records -> read(records,"plan:"+db).path("node").asText(null));
    }
    public JsonNode claim(String db) throws IOException {
        return store.transact(records -> read(records,"plan:"+db));
    }
    public boolean reserve(String db,String node,String publication) throws IOException {
        int result = store.transact(records -> {
            JsonNode current = read(records,"plan:"+db);
            if (!current.isNull() && !node.equals(current.path("node").asText()))
                return -1;
            if (!current.isNull()) return 0;
            records.put("plan:"+db, JSON.writeValueAsBytes(JSON.createObjectNode().put("node",node).put("publication",publication)));
            return 1;
        });
        if (result < 0) throw new IllegalArgumentException("该数据库的自动备份计划已归属其他节点");
        return result == 1;
    }
    public void release(String db,String node,String publication) throws IOException {
        store.transact(records -> {
            JsonNode current = read(records,"plan:"+db);
            if (node.equals(current.path("node").asText()) && publication.equals(current.path("publication").asText()))
                records.remove("plan:"+db);
            return null;
        });
    }
    public void confirm(String db,String node,String publication) throws IOException {
        store.transact(records -> {
            JsonNode current = read(records,"plan:"+db);
            if (node.equals(current.path("node").asText()))
                records.put("plan:"+db,JSON.writeValueAsBytes(JSON.createObjectNode().put("node",node).put("publication",publication)));
            return null;
        });
    }
    public boolean reserveUpgrade(String db,String node,String id) throws IOException {
        int result = store.transact(records -> {
            if (records.containsKey("upgrade-completed:"+db+":"+id)) return -2;
            String key="upgrade-running:"+db;
            JsonNode current=read(records,key);
            if (!current.isNull()) {
                if (node.equals(current.path("node").asText()) && id.equals(current.path("id").asText())) return 0;
                return -1;
            }
            records.put(key,JSON.writeValueAsBytes(JSON.createObjectNode().put("node",node).put("id",id)));
            records.put("upgrade-source:"+db,JSON.writeValueAsBytes(node));
            return 1;
        });
        if (result == -2) throw new IllegalArgumentException("此数据库已经完成该升级请求，请查看原执行节点");
        if (result < 0) throw new IllegalArgumentException("此数据库已有正式升级正在执行，请先查看原执行节点");
        return result == 1;
    }
    public void clearUpgrade(String db,String node,String id) throws IOException {
        store.transact(records -> {
            JsonNode current=read(records,"upgrade-running:"+db);
            if (node.equals(current.path("node").asText()) && id.equals(current.path("id").asText())) records.remove("upgrade-running:"+db);
            return null;
        });
    }
    public String source(String db) throws IOException {
        return store.transact(records -> read(records,"upgrade-source:"+db).asText(null));
    }
    public JsonNode result(String db) throws IOException {
        return store.transact(records -> read(records,"result:"+db));
    }
    public static ObjectNode summary(JsonNode job) {
        ObjectNode out = JSON.createObjectNode();
        for (String key : new String[]{"id","mode","status","startedAt","finishedAt","okCount","skippedCount","failedCount","total"})
            if (job.hasNonNull(key)) out.set(key,job.get(key));
        return out;
    }
    public void observeResult(String db,String node,String name,JsonNode job) throws IOException {
        if (!"EXECUTE".equals(job.path("mode").asText()) || !job.hasNonNull("finishedAt") || !job.hasNonNull("id")) return;
        Instant end = Instant.parse(job.path("finishedAt").asText());

        store.transact(records -> {
            String id=job.path("id").asText();
            JsonNode claim=read(records,"upgrade-running:"+db);
            if (!"INTERRUPTED".equals(job.path("status").asText())) {
                records.put("upgrade-completed:"+db+":"+id,new byte[]{1});
                if (node.equals(claim.path("node").asText()) && id.equals(claim.path("id").asText()))
                    records.remove("upgrade-running:"+db);
            }
            String key = "result:"+db;
            JsonNode old = read(records,key);
            if (old.isNull() || Instant.parse(old.path("finishedAt").asText()).isBefore(end))
                records.put(key,JSON.writeValueAsBytes(summary(job).put("nodeId",node).put("nodeName",name)));
            return null;
        });
    }
}
