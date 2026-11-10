package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.host.HostEnvironmentService;
import com.hrtoolkit.console.features.metrics.LinuxResourceCollector;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/** Local immutable read policy. Never loads application.yml, database credentials or SSH keys. */
public final class NodeReadService implements NodeReadOperations, AutoCloseable {
    private final RuntimeEdition edition;
    private final ScopedLogReader logs;
    private final HostEnvironmentService host = new HostEnvironmentService();
    private final LinuxResourceCollector metrics = new LinuxResourceCollector();
    private final ObjectMapper json = new ObjectMapper();

    public NodeReadService(RuntimeEdition edition, Map<String, Path> logRoots) throws IOException {
        this.edition = Objects.requireNonNull(edition, "edition");
        logs = new ScopedLogReader(logRoots);
    }

    @Override public JsonNode execute(NodeReadOperation operation, JsonNode arguments) throws Exception {
        Objects.requireNonNull(operation, "operation");
        if (!edition.allows(operation.feature())) throw new SecurityException("Read operation disabled by local edition");
        JsonNode args = operation.arguments(arguments);
        switch (operation) {
            case HOST_ENVIRONMENT: return publicHost(json.valueToTree(host.collect()));
            case METRICS_CURRENT: return json.valueToTree(metrics.collect());
            case LOG_SOURCES: return logs.list();
            case LOG_CHUNK: return logs.read(args.path("sourceId").textValue(), args.path("offset").longValue(), args.path("limit").intValue());
            default: throw new SecurityException("Read operation denied");
        }
    }

    private ObjectNode publicHost(JsonNode sample) {
        ObjectNode result = json.createObjectNode();
        result.set("collectedAt", sample.get("collectedAt"));
        result.set("system", project(sample.path("system"), "hostname", "operatingSystem", "operatingSystemVersion",
                "kernelVersion", "architecture", "ipAddresses", "currentUser", "error"));
        result.set("hardware", project(sample.path("hardware"), "cpuModel", "cpuCores", "memoryTotalBytes", "disks", "error"));
        result.set("javaRuntime", project(sample.path("javaRuntime"), "version", "vendor", "home", "virtualMachine", "error"));
        return result;
    }
    private ObjectNode project(JsonNode source, String... fields) {
        ObjectNode result = json.createObjectNode();
        for (String field : fields) {
            JsonNode value = source.get(field);
            if (value == null) continue;
            if ("error".equals(field) && !value.isNull()) result.put(field, "节点未能读取此项信息");
            else result.set(field, value.deepCopy());
        }
        return result;
    }
    @Override public void close() { logs.close(); }
}
