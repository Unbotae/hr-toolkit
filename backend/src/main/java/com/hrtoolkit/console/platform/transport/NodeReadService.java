package com.hrtoolkit.console.platform.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.host.HostEnvironmentService;
import com.hrtoolkit.console.features.metrics.*;
import com.hrtoolkit.console.features.host.LocalHostProbe;
import com.hrtoolkit.console.features.notifications.ResourceAlertObserver;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.time.Instant;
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
    private final ResourceMetricsService resources;
    private final ObjectMapper json = new ObjectMapper();

    public NodeReadService(RuntimeEdition edition, Map<String, Path> logRoots) throws IOException {
        this(edition, logRoots, null);
    }

    /** Owns its collector scheduler and anchored logs; the caller owns this service. */
    public NodeReadService(RuntimeEdition edition, Map<String, Path> logRoots, Path readState) throws IOException {
        this.edition = Objects.requireNonNull(edition, "edition");
        logs = new ScopedLogReader(logRoots);
        ResourceMetricsService service = null;
        try {
            if (readState != null) {
                ToolkitConfig config = new ToolkitConfig();
                if (!logRoots.isEmpty()) config.getInitialization().setLogDirectory(logRoots.values().iterator().next().toString());
                service = new ResourceMetricsService(metrics, new MetricHistoryRepository(readState.resolve("metrics")),
                        new LogUsageHistoryRepository(readState.resolve("log-usage")), new LocalHostProbe(),
                        config, Instant::now, ResourceAlertObserver.NONE, logs::measureUsage);
                service.start();
            }
            resources = service;
        } catch (RuntimeException | Error failure) {
            if (service != null) service.close();
            logs.close(); throw failure;
        }
    }

    @Override public JsonNode execute(NodeReadOperation operation, JsonNode arguments) throws Exception {
        Objects.requireNonNull(operation, "operation");
        if (!edition.allows(operation.feature())) throw new SecurityException("Read operation disabled by local edition");
        JsonNode args = operation.arguments(arguments);
        switch (operation) {
            case HOST_ENVIRONMENT: return publicHost(json.valueToTree(host.collect()));
            case METRICS_CURRENT: return json.valueToTree(resources == null ? metrics.collect()
                    : resources.view(MetricRange.SIXTY_SECONDS).getCurrent());
            case METRICS_VIEW:
                if (resources == null) throw new IllegalStateException("节点未配置资源历史工作目录");
                JsonNode view = json.valueToTree(resources.view(MetricRange.parse(args.path("range").textValue())));
                if (json.writeValueAsBytes(view).length > 60000)
                    return json.createObjectNode().put("failed", true).put("code", "METRICS_VIEW_TOO_LARGE");
                return view;
            case LOG_SOURCES: return logs.list();
            case LOG_CATALOG: return logs.catalog(args.path("cursor").textValue());
            case LOG_CHUNK:
                try { return logs.read(args.path("sourceId").textValue(), args.path("offset").longValue(), args.path("limit").intValue()); }
                catch (ScopedLogReader.SourceChangedException changed) {
                    return json.createObjectNode().put("failed", true).put("code", "LOG_SOURCE_CHANGED");
                }
            case LOG_HISTORY:
                return logs.history(args.path("sourceId").textValue(), args.path("offset").longValue(),
                        args.path("limit").intValue(), args.path("version").textValue());
            case LOG_REOPEN: return logs.reopen(args.path("sourceId").textValue());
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
    @Override public void close() {
        try { if (resources != null) resources.close(); }
        finally { logs.close(); }
    }
}
