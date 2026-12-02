package com.hrtoolkit.console.features.packages;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import static org.junit.jupiter.api.Assertions.*;

class PackageHistoryTest {
    @TempDir Path root;
    @Test
    void coldHistoryHasNoMaintenanceSideEffectsAndHidesEvidencePaths() throws Exception {
        ToolkitConfig config = new ToolkitConfig();
        assertEquals(0, PackageHistory.read(root, config).path("records").size());
        assertFalse(Files.exists(root.resolve("package-upgrade")));
        Path directory = Files.createDirectories(root.resolve("package-upgrade"));
        Files.write(directory.resolve("records.json"),
                ("[{\"id\":\"older\",\"kind\":\"WAR\",\"status\":\"FAILED\",\"packagePath\":\"secret\"}]").getBytes(StandardCharsets.UTF_8));
        JsonNode record = PackageHistory.read(root, config).path("records").get(0);
        assertEquals("older", record.path("id").asText());
        assertFalse(record.has("packagePath"));
    }

    @Test
    void failureTailFromOnlyOriginalInstallationIsBounded() throws Exception {
        ToolkitConfig config = new ToolkitConfig();
        Path home = root.resolve("tomcat");
        Path logs = Files.createDirectories(home.resolve("logs"));
        config.getInitialization().getPaths().setTomcatHome(home.toString());
        Path war = home.resolve("webapps/longshine.war");
        Path directory = Files.createDirectories(root.resolve("package-upgrade"));
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        json.writeValue(directory.resolve("records.json").toFile(), json.createArrayNode().add(json.createObjectNode().put("id",
                "one").put("kind", "WAR").put("status", "FAILED").put("targetPath", war.toString())));
        Files.write(logs.resolve("catalina.out"), "本机异常日志".getBytes(StandardCharsets.UTF_8));
        assertEquals("本机异常日志", PackageHistory.catalina(root, config, "one").path("text").asText());
        config.getInitialization().getPaths().setTomcatHome(root.resolve("other").toString());
        assertThrows(IllegalArgumentException.class, () -> PackageHistory.catalina(root, config, "one"));
    }

}
