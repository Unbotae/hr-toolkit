package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.logs.LogCleanupRule;
import com.hrtoolkit.console.features.logs.LogCleanupService;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.platform.capability.CapabilityDecision;
import com.hrtoolkit.console.platform.capability.CapabilityKey;
import com.hrtoolkit.console.platform.capability.CapabilityService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;

final class MaintenanceLogCleanup {
    static final String ROUTE = "/log-cleanup";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final YamlConfigStore store;
    private final Path work;
    private final ExecutionRecordService records;
    MaintenanceLogCleanup(YamlConfigStore store, Path work, ExecutionRecordService records) {
        this.store = store; this.work = work; this.records = records;
    }
    static CapabilityKey capability(String scope) {
        if ("app".equals(scope)) return CapabilityKey.LOGS_CLEANUP_APP;
        if ("tomcat".equals(scope)) return CapabilityKey.LOGS_CLEANUP_TOMCAT;
        throw new IllegalArgumentException("日志清理范围无效");
    }
    synchronized Object execute(String suffix, String operator, JsonNode body) throws IOException {
        String[] parts = suffix.split("/", -1);
        if (parts.length != 2) throw new IllegalArgumentException("日志清理操作无效");
        String scope = parts[0], action = parts[1];
        ToolkitConfig config = store.load();
        CapabilityService capabilities = new CapabilityService(config,work);
        CapabilityDecision current = capabilities.decision(capability(scope));
        if (!current.isAvailable()) throw new IllegalArgumentException(current.getReason());
        try (LogCleanupService logs = new LogCleanupService(config,store,work,Instant::now,null,records,
                s -> capabilities.decision(capability(s)).isAvailable())) {
            if ("rule".equals(action)) return logs.saveRuleAndRecord(scope,JSON.treeToValue(body, LogCleanupRule.class),operator,records);
            if ("scheduled".equals(action)) return logs.runScheduledScope(scope);
            if (!"run".equals(action) || !body.path("confirmed").isBoolean() || !body.path("confirmed").asBoolean()
                    || !body.path("retentionDays").isIntegralNumber() || !body.path("retentionDays").canConvertToInt()) {
                throw new IllegalArgumentException("请确认清理范围与保留天数");
            }
            return logs.runNow(scope,body.path("retentionDays").intValue(),"MANUAL",operator);
        }
    }
}
