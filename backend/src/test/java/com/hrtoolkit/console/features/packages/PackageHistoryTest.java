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

    @Test
    void absentFileAndUnprovenJournalKeepTheHistoricalReason() throws Exception {
        ToolkitConfig config = new ToolkitConfig();
        Path home = Files.createDirectories(root.resolve("tomcat/logs")).getParent();
        config.getInitialization().getPaths().setTomcatHome(home.toString());
        Path records = Files.createDirectories(root.resolve("package-upgrade")).resolve("records.json");
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        mapper.writeValue(records.toFile(), mapper.createArrayNode().add(mapper.createObjectNode().put("id","one")
                .put("kind","WAR").put("targetPath",home.resolve("webapps/longshine.war").toString())
                .put("message","PID changed").put("status","FAILED")));
        JsonNode message = PackageHistory.catalina(root,config,"one");
        assertEquals("PID changed",message.path("reason").asText());
        assertTrue(message.path("text").asText().contains("systemd"));
    }

    @Test
    void journalUsesRecordedUnitAndTimesAndNeverOverridesTheBoundFile() throws Exception {
        ToolkitConfig config=new ToolkitConfig();
        Path home=Files.createDirectories(root.resolve("tomcat/logs")).getParent();
        config.getInitialization().getPaths().setTomcatHome(home.toString());
        Path jobs=Files.createDirectories(root.resolve("package-upgrade/jobs"));
        Path log=jobs.resolve("one.log");
        Files.write(log,"Tomcat 由 systemd 服务管理：hr1-tomcat.service\n".getBytes(StandardCharsets.UTF_8));
        com.fasterxml.jackson.databind.ObjectMapper mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode row=mapper.createObjectNode().put("id","one").put("kind","WAR")
                .put("status","FAILED").put("targetPath",home.resolve("webapps/longshine.war").toString())
                .put("startedAt","2026-12-04T03:06:33.829Z").put("finishedAt","2026-12-04T03:09:01.077Z")
                .put("logPath",log.toString()).put("message","PID changed");
        mapper.writeValue(jobs.getParent().resolve("records.json").toFile(),mapper.createArrayNode().add(row));
        PackageHistory.ServiceJournal journal=(path,unit,start,end)->{
            assertEquals(home,path); assertEquals("hr1-tomcat.service",unit);
            assertEquals(row.get("startedAt").asText(),start.toString());
            assertEquals(row.get("finishedAt").asText(),end.toString());return "scoped journal";
        };
        assertEquals("scoped journal",PackageHistory.catalina(root,config,"one",journal).path("text").asText());
        JsonNode denied=PackageHistory.catalina(root,config,"one",(path,unit,start,end)->{throw new AccessDeniedException("journal");});
        assertTrue(denied.path("text").asText().contains("权限"));assertEquals("PID changed",denied.path("reason").asText());
        Files.write(home.resolve("logs/catalina.out"),"catalina first".getBytes(StandardCharsets.UTF_8));
        assertEquals("catalina first",PackageHistory.catalina(root,config,"one",(p,u,s,e)->{throw new AssertionError();}).path("text").asText());
    }

}
