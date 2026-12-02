package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;

class MaintenanceLogCleanupTest {
    @TempDir Path directory;

    @Test void realWorkerRechecksBindingAndRecordsManualAndScheduledCleanup() throws Exception {
        Path root = Files.createDirectory(directory.resolve("logs"));
        Path work = Files.createDirectory(directory.resolve("work"));
        Path config = directory.resolve("toolkit.yml");
        ToolkitConfig node = ToolkitConfig.defaults();
        node.setInitializationState("READY");
        node.getInitialization().setLogDirectory(root.toString());
        YamlConfigStore store = new YamlConfigStore(config);
        store.save(node);
        Path archived = root.resolve("longshine.error.2020-01-01.0.log"), current = root.resolve("longshine.error.log");
        Files.write(archived,"过期".getBytes(StandardCharsets.UTF_8)); Files.write(current,new byte[0]);
        try (MaintenanceProcess worker = MaintenanceProcess.start(config,work)) {
            assertThatThrownBy(() -> worker.logCleanup("app","run","operator","{\"confirmed\":false,\"retentionDays\":5}")).isInstanceOf(IllegalArgumentException.class);
            assertThat(archived).exists();
            JsonNode manual = worker.logCleanup("app","run","operator","{\"confirmed\":true,\"retentionDays\":5}");
            assertThat(manual.path("deletedFiles").asInt()).isEqualTo(1);
            assertThat(archived).doesNotExist(); assertThat(current).exists();
            worker.logCleanup("app","rule","operator","{\"enabled\":true,\"retentionDays\":5,\"dailyTime\":\"00:00\"}");
            Files.write(archived,new byte[0]);
            assertThat(worker.logCleanup("app","scheduled","system","{}").path("deletedFiles").asInt()).isEqualTo(1);
            Files.write(archived,new byte[0]);
            assertThat(worker.logCleanup("app","scheduled","system","{}").isNull()).isTrue();
            assertThat(archived).exists();
            ToolkitConfig changed=store.load(); changed.setInitializationState("UNINITIALIZED");store.save(changed);
            assertThatThrownBy(() -> worker.logCleanup("app","run","operator","{\"confirmed\":true,\"retentionDays\":5}")).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(new JsonExecutionRecordRepository(work.resolve("records")).load()).hasSize(3);
    }
}