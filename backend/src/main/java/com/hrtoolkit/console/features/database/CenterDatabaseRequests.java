package com.hrtoolkit.console.features.database;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry;
import com.hrtoolkit.console.platform.transport.NodeEnrollmentClient;
import com.hrtoolkit.console.platform.transport.NodeRoutePolicy;
import javax.net.ssl.HttpsURLConnection;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;

/** Coordinates only the schedule publication and the shared execution summary on the center. */
public final class CenterDatabaseRequests {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final CenterDatabaseCoordinator ledger;
    interface Nodes {
        JsonNode identity(String id,String actor,String token) throws IOException,GeneralSecurityException;
        String name(String id);
    }
    private final Nodes nodes;
    public CenterDatabaseRequests(CenterDatabaseCoordinator ledger,CenterNodeRegistry registry,NodeEnrollmentClient client) {
        this(ledger, new Nodes() {
            public String name(String id) { return registry.node(id).getName(); }
            public JsonNode identity(String id,String actor,String token) throws IOException,GeneralSecurityException {
                CenterNodeRegistry.Endpoint endpoint=registry.endpoint(id);
                if (endpoint==null) throw new IOException("节点未登记");
                byte[] scoped = MessageDigest.getInstance("SHA-256").digest((id+":"+token).getBytes(StandardCharsets.UTF_8));
                HttpsURLConnection reply=client.forward(endpoint.address(),endpoint.fingerprint(),"GET","/api/database/identity",null,null,actor,
                        Collections.singletonMap(NodeRoutePolicy.DELEGATED_SESSION_HEADER,Base64.getUrlEncoder().withoutPadding().encodeToString(scoped)));
                try {
                    if (reply.getResponseCode()!=200) throw new IOException("无法核实节点数据库身份");
                    try (InputStream data=reply.getInputStream()) { return JSON.readTree(data); }
                } finally { reply.disconnect(); }
            }
        });
    }

    CenterDatabaseRequests(CenterDatabaseCoordinator ledger,Nodes nodes) {
        this.ledger=ledger;
        this.nodes=nodes;
    }
    public static boolean supports(String method,String path) {
        return NodeRoutePolicy.BACKUP_SCHEDULE.equals(path) || "GET".equals(method) && NodeRoutePolicy.DATABASE_UPGRADE.equals(path)
                || (NodeRoutePolicy.DATABASE_UPGRADE+"/start").equals(path);
    }
    private JsonNode readNode(String id,String actor,String token) throws IOException, GeneralSecurityException {
        JsonNode state=nodes.identity(id,actor,token);
        if (state==null || !state.isObject()) throw new IOException("节点数据库身份响应无效");
        JsonNode plan=state.path("plan");
        if (plan.path("binding").isObject() && plan.path("publication").isTextual() && plan.path("enabled").isBoolean()) {
            String key=CenterDatabaseCoordinator.key(plan.path("binding"));
            if (!plan.path("enabled").asBoolean()) {
                ledger.release(key,id,plan.path("publication").asText());
                if (plan.path("previousPublication").isTextual()) ledger.release(key,id,plan.path("previousPublication").asText());
            }
        }
        JsonNode upgrade=state.path("upgrade");
        if (upgrade.path("identity").isObject())
            ledger.observeResult(CenterDatabaseCoordinator.key(upgrade.path("identity")),id,nodes.name(id),upgrade);
        return state;
    }
    public Operation prepare(String node,String actor,String token,String method,String path,byte[] bytes)
            throws IOException, GeneralSecurityException {
        boolean schedule=NodeRoutePolicy.BACKUP_SCHEDULE.equals(path);
        JsonNode body=bytes==null?JSON.createObjectNode():JSON.readTree(bytes);
        boolean mutate=!"GET".equals(method);
        boolean enable=schedule && mutate && body.path("enabled").asBoolean(false);
        boolean stop=schedule && mutate && !enable;
        boolean execute=!schedule && mutate && "EXECUTE".equalsIgnoreCase(body.path("mode").asText(""));
        JsonNode local=readNode(node,actor,token);
        JsonNode binding=stop && local.path("plan").path("binding").isObject()
                ? local.path("plan").path("binding") : local.path("binding");
        String db=binding.isObject()?CenterDatabaseCoordinator.key(binding):null;
        if ((execute||enable)&&db==null) throw new IllegalArgumentException("请先核对并验证当前数据库绑定");
        String related=db==null?null:schedule?ledger.owner(db):ledger.source(db);
        if (related!=null && !related.equals(node)) {
            try { readNode(related,actor,token); }
            catch (IOException offline) { /* An unavailable owner retains its claim and last confirmed result. */ }
        }
        String id=body.path(schedule?"publicationId":"intentId").asText("");
        if (enable && !id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("计划发布编号无效");
        if (execute && !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) throw new IllegalArgumentException("升级请求编号无效");
        JsonNode prior=db==null?JSON.nullNode():ledger.claim(db);
        if (schedule && mutate && prior.path("node").isTextual() && !node.equals(prior.path("node").asText())
                && !(stop && local.path("plan").path("pending").asBoolean()))
            throw new IllegalArgumentException("该数据库的自动备份计划已归属其他节点");
        boolean reserved=enable?ledger.reserve(db,node,id):execute && ledger.reserveUpgrade(db,node,id);
        return new Operation(node,db,id,prior.path("publication").asText(""),schedule,enable,stop,execute,reserved);
    }

    public final class Operation {
        private final String node,db,id,previous;
        private final boolean schedule,enable,stop,execute,reserved;
        Operation(String node,String db,String id,String previous,boolean schedule,boolean enable,boolean stop,boolean execute,boolean reserved) {
            this.node=node; this.db=db; this.id=id; this.previous=previous; this.schedule=schedule;
            this.enable=enable; this.stop=stop; this.execute=execute; this.reserved=reserved;
        }
        public void rejected() throws IOException {
            if (reserved && enable) ledger.release(db,node,id);
            if (reserved && execute) ledger.clearUpgrade(db,node,id);
        }
        public ObjectNode successful(JsonNode view) throws IOException {
            if (view==null || !view.isObject()) throw new IOException("数据库操作回执无效");
            ObjectNode result=(ObjectNode)view;
            if (schedule) {
                JsonNode settings=view.path("settings");
                if (db!=null && enable && settings.path("scheduleEnabled").asBoolean() && id.equals(settings.path("schedulePublicationId").asText()))
                    ledger.confirm(db,node,id);
                if (db!=null && stop && settings.path("scheduleEnabled").isBoolean() && !settings.path("scheduleEnabled").asBoolean())
                    ledger.release(db,node,previous);
                String owner=db==null?null:ledger.owner(db);
                result.put("ownerNodeId",owner).put("ownerNodeName",owner==null?null:nodes.name(owner));
            } else result.set("sharedResult",db==null?JSON.nullNode():ledger.result(db));
            return result;
        }
    }
}
