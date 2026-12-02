package com.hrtoolkit.console.features.database;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;
class CenterDatabaseCoordinatorTest {
    @TempDir Path work;
    @Test void sameBindingAcrossNodesHasOneDurableOwnerAndReleasesOnlyAfterConfirmedStop() throws Exception {
        Path path=work.resolve("coordination.vault");
        CenterDatabaseCoordinator ledger=new CenterDatabaseCoordinator(path);
        ObjectNode db=new ObjectMapper().createObjectNode().put("type","DM").put("host","db.internal").put("port",5236).put("database","HR").put("schema","HR");
        String key=CenterDatabaseCoordinator.key(db);
        assertThat(ledger.reserve(key,"alpha","a")).isTrue();
        assertThatThrownBy(() -> new CenterDatabaseCoordinator(path).reserve(key,"beta","b")).hasMessageContaining("其他节点");
        ledger.release(key,"beta","a");
        assertThat(ledger.owner(key)).isEqualTo("alpha");
        ledger.release(key,"alpha","b");
        assertThat(ledger.owner(key)).isEqualTo("alpha");
        ledger.release(key,"alpha","a");
        assertThat(ledger.reserve(key,"beta","c")).isTrue();
    }
    @Test void nodeBSeesOwnerAWhenOfflineAndCanPublishAfterItsGenerationStops() throws Exception {
        ObjectMapper json=new ObjectMapper();
        ObjectNode binding=json.createObjectNode().put("type","DM").put("host","db").put("port",5236).put("database","HR").put("schema","HR");
        ObjectNode a=json.createObjectNode();a.set("binding",binding);
        ObjectNode b=a.deepCopy();
        boolean[] offline={false};
        CenterDatabaseRequests service=new CenterDatabaseRequests(new CenterDatabaseCoordinator(work.resolve("coord.vault")),new CenterDatabaseRequests.Nodes(){
            public String name(String id){return "节点"+id;}
            public com.fasterxml.jackson.databind.JsonNode identity(String id,String actor,String token) throws java.io.IOException {
                if ("A".equals(id) && offline[0]) throw new java.io.IOException("offline");
                return "A".equals(id)?a:b;
            }
        });
        String plan="/api/database/backup/schedule",up="/api/database/upgrade";
        String pub="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",next="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        ObjectNode change=json.createObjectNode().put("enabled",true).put("publicationId",pub);
        ObjectNode view=json.createObjectNode();
        view.putObject("settings").put("scheduleEnabled",true).put("schedulePublicationId",pub);
        service.prepare("A","admin","session","PUT",plan,json.writeValueAsBytes(change)).successful(view);
        ObjectNode remote=a.putObject("plan").put("enabled",true).put("publication",pub);remote.set("binding",binding);
        offline[0]=true;
        assertThat(service.prepare("B","admin","session","GET",plan,null).successful(view).path("ownerNodeName").asText()).isEqualTo("节点A");
        change.put("enabled",false).put("publicationId",next);
        assertThatThrownBy(()->service.prepare("B","admin","session","PUT",plan,json.writeValueAsBytes(change))).hasMessageContaining("其他节点");
        change.put("enabled",true);
        assertThatThrownBy(()->service.prepare("B","admin","session","PUT",plan,json.writeValueAsBytes(change))).hasMessageContaining("其他节点");
        offline[0]=false;
        remote.put("enabled",false); // Login drift check confirmed that the old generation stopped.
        view.with("settings").put("schedulePublicationId",next);
        assertThat(service.prepare("B","admin","session","PUT",plan,json.writeValueAsBytes(change)).successful(view).path("ownerNodeId").asText()).isEqualTo("B");
        String intent="12345678-1234-1234-1234-123456789abc";
        service.prepare("A","admin","session","POST",up+"/start",json.writeValueAsBytes(json.createObjectNode().put("mode","EXECUTE").put("intentId",intent)));
        ObjectNode summary=a.putObject("upgrade").put("id",intent).put("mode","EXECUTE").put("status","SUCCEEDED")
                .put("finishedAt","2026-12-01T10:00:00Z").put("log","node-only");
        summary.set("identity",binding);
        assertThat(service.prepare("B","admin","session","GET",up,null).successful(json.createObjectNode()).path("sharedResult").toString())
                .contains(intent,"节点A").doesNotContain("node-only");
    }

    @Test void simultaneousExecuteHasOneOwnerAndAFailedScriptResultReleasesTheClaim() throws Exception {
        CenterDatabaseCoordinator ledger=new CenterDatabaseCoordinator(work.resolve("state.vault"));
        java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch start=new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<String>> attempts=new java.util.ArrayList<>();
        try {
            for (String node:new String[]{"a","b"}) attempts.add(pool.submit(() -> {
                start.await();
                try {ledger.reserveUpgrade("one",node,"job-"+node);return node;}
                catch (IllegalArgumentException occupied) {return "";}
            }));
            start.countDown();
            String winner=attempts.get(0).get()+attempts.get(1).get();
            assertThat(winner).hasSize(1);
            ledger.observeResult("one",winner,winner,new ObjectMapper().createObjectNode().put("mode","EXECUTE")
                    .put("status","FAILED").put("id","job-"+winner).put("finishedAt","2026-12-01T10:00:00Z"));
            assertThatThrownBy(() -> ledger.reserveUpgrade("one","next","job-"+winner)).hasMessageContaining("已经完成");
            assertThat(ledger.reserveUpgrade("one","next","new-job")).isTrue();
        } finally {pool.shutdownNow();}
    }

    @Test void sharedResultsContainCountsAndProvenanceAndNeverCarryLogsOrPaths() throws Exception {
        CenterDatabaseCoordinator ledger=new CenterDatabaseCoordinator(work.resolve("state.vault"));
        ObjectNode job=new ObjectMapper().createObjectNode().put("mode","EXECUTE").put("status","SUCCEEDED")
                .put("id","job-1").put("finishedAt","2026-12-01T12:00:00Z").put("failedCount",0)
                .put("log","sensitive-log").put("path","node-only").put("failures","failed SQL");
        ledger.observeResult("one","alpha","A",job);
        assertThat(ledger.result("one").toString()).contains("job-1","alpha").doesNotContain("sensitive-log","node-only","failed SQL");
        assertThat(ledger.result("two").isNull()).isTrue();
        job.put("finishedAt","2026-11-01T12:00:00Z");
        ledger.observeResult("one","beta","B",job);
        assertThat(ledger.result("one").path("nodeId").asText()).isEqualTo("alpha");
    }
}
