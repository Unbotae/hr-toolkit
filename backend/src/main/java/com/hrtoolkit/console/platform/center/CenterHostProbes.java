package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.registration.NodeInventoryEntry;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.transport.NodeProbeBroker;
import com.hrtoolkit.console.platform.transport.NodeReadOperation;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Authorization-aware remote metadata reads. Contains no local collector or execution fallback. */
public final class CenterHostProbes {
    public static final class Unavailable extends RuntimeException {
        public Unavailable(String message) { super(message); }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final AccountService accounts;
    private final NodeRegistrationService registration;
    private final NodeProbeBroker broker;
    private final Supplier<Instant> clock;

    public CenterHostProbes(AccountService accounts, NodeRegistrationService registration, NodeProbeBroker broker,
                            Supplier<Instant> clock) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.registration = Objects.requireNonNull(registration, "registration");
        this.broker = Objects.requireNonNull(broker, "broker");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public CompletableFuture<JsonNode> request(String actorId, String nodeId) {
        requireAuthorized(actorId, nodeId);
        requireOnline(nodeId);
        return broker.request(nodeId).getResult().thenApply(result -> {
            requireAuthorized(actorId, nodeId);
            requireOnline(nodeId);
            return publicSample(nodeId, result);
        });
    }

    /** Browser callers must supply an issuer-bound login snapshot, never a request actor ID. */
    public CompletableFuture<JsonNode> request(AccountService.SessionAuthorization authorization, String nodeId) {
        return request(authorization, nodeId, NodeReadOperation.HOST_ENVIRONMENT, JSON.createObjectNode());
    }

    public CompletableFuture<JsonNode> request(AccountService.SessionAuthorization authorization, String nodeId,
                                               NodeReadOperation operation, JsonNode arguments) {
        JsonNode args = operation.arguments(arguments);
        requireAuthorized(authorization, nodeId, operation);
        requireOnline(nodeId);
        return broker.request(nodeId, operation, args).getResult().thenApply(result -> {
            requireAuthorized(authorization, nodeId, operation);
            requireOnline(nodeId);
            return operation == NodeReadOperation.HOST_ENVIRONMENT ? publicSample(nodeId, result)
                    : NodeReadProjection.project(nodeId, operation, args, result);
        });
    }

    private void requireAuthorized(AccountService.SessionAuthorization authorization, String nodeId) {
        requireAuthorized(authorization, nodeId, NodeReadOperation.HOST_ENVIRONMENT);
    }

    private void requireAuthorized(AccountService.SessionAuthorization authorization, String nodeId, NodeReadOperation operation) {
        if (!accounts.canPerformBusiness(authorization, nodeId, operation.feature()))
            throw new SecurityException("Server metadata read denied");
    }

    /** Rechecked by the browser response worker after asynchronous collection has completed. */
    void requireCurrent(AccountService.SessionAuthorization authorization, String nodeId) {
        requireCurrent(authorization, nodeId, NodeReadOperation.HOST_ENVIRONMENT);
    }

    void requireCurrent(AccountService.SessionAuthorization authorization, String nodeId, NodeReadOperation operation) {
        requireAuthorized(authorization, nodeId, operation);
        requireOnline(nodeId);
    }

    private void requireAuthorized(String actorId, String nodeId) {
        if (actorId == null || !(accounts.canManage(actorId) || accounts.canPerformBusiness(actorId, nodeId, "host.read")))
            throw new SecurityException("Server metadata read denied");
    }

    private void requireOnline(String nodeId) {
        try {
            for (NodeInventoryEntry node : registration.listInventory()) {
                if (node.getNodeId().equals(nodeId) && node.isOnline(clock.get())) return;
            }
        } catch (SQLException unavailable) { throw new Unavailable("服务器连接状态暂时无法读取"); }
        throw new Unavailable("服务器未连接，请确认执行节点正在运行");
    }

    private JsonNode publicSample(String nodeId, JsonNode sample) {
        if (sample == null || sample.path("failed").asBoolean() || !sample.path("collectedAt").isTextual()
                || !sample.path("system").isObject() || !sample.path("hardware").isObject()
                || !sample.path("javaRuntime").isObject()) throw new Unavailable("服务器信息采集失败，请稍后重试");
        try { Instant.parse(sample.path("collectedAt").asText()); }
        catch (RuntimeException invalid) { throw new Unavailable("服务器采集结果格式无效，请检查节点版本"); }
        ObjectNode result = JSON.createObjectNode();
        result.put("nodeId", nodeId);
        result.set("collectedAt", sample.get("collectedAt").deepCopy());
        result.set("system", project(sample.get("system"), "hostname", "operatingSystem", "operatingSystemVersion",
                "kernelVersion", "architecture", "ipAddresses", "currentUser", "error"));
        result.set("hardware", project(sample.get("hardware"), "cpuModel", "cpuCores", "memoryTotalBytes", "disks", "error"));
        result.set("javaRuntime", project(sample.get("javaRuntime"), "version", "vendor", "home", "virtualMachine", "error"));
        return result;
    }

    private ObjectNode project(JsonNode source, String... fields) {
        ObjectNode target = JSON.createObjectNode();
        for (String field : fields) {
            JsonNode value = source.get(field);
            if (value == null) continue;
            if (field.equals("error")) {
                if (value.isNull()) target.putNull(field);
                else target.put(field, "节点未能读取此项信息");
            } else if (field.equals("disks") && value.isArray()) {
                com.fasterxml.jackson.databind.node.ArrayNode disks = target.putArray(field);
                for (JsonNode disk : value) if (disk.isObject())
                    disks.add(project(disk, "device", "mountPoint", "totalBytes", "usableBytes"));
            } else if (field.equals("ipAddresses") && value.isArray()) {
                com.fasterxml.jackson.databind.node.ArrayNode addresses = target.putArray(field);
                for (JsonNode address : value) if (address.isTextual()) addresses.add(address.textValue());
            } else if (value.isValueNode()) target.set(field, value.deepCopy());
        }
        return target;
    }
}
