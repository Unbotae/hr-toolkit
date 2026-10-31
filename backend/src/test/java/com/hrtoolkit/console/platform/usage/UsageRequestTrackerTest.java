package com.hrtoolkit.console.platform.usage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.records.ExecutionRecord;
import com.hrtoolkit.console.features.initialization.InitializationModuleView;
import com.hrtoolkit.console.features.initialization.InitializationView;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;
import static org.assertj.core.api.Assertions.*;

class UsageRequestTrackerTest {
    @TempDir Path root;
    private UsageJournal journal(){return new UsageJournal(root, ToolkitConfig.defaults());}

    @Test void excludesNavigationPollingDirectoryBrowsingAndUploadChunks() throws Exception {
        for(String[] request:new String[][]{{"GET","/server/status"},{"GET","/api/metrics"},
                {"GET","/api/files?path=/tmp"},{"GET","/api/logs/chunk?sourceId=abc"},
                {"GET","/api/logs/search/abc"},{"POST","/api/files/upload/abc/chunk"}}){
            try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),request[0],request[1],"admin")){
                completed(200);
            }
        }
        assertThat(lines()).isEmpty();
    }

    @Test void relationInspectionRecordsActionButNeverQueryContents() throws Exception {
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"GET","/api/database/relations?query=private-input","admin")){completed(200);}
        assertThat(lines()).hasSize(1);
        assertThat(lines().get(0)).contains("查询数据库关系").doesNotContain("private-input");
    }

    @Test void waitsForFileTransferAndRecordsFailureRatherThanPretendingItWasDownloaded() throws Exception {
        EmbeddedChannel channel=new EmbeddedChannel();ChannelPromise result=channel.newPromise();
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"GET","/api/files/download?path=private","admin")){
            UsageRequestTracker.fileResponse(result,200,"/tmp/中文.txt",10);
        }
        assertThat(lines()).isEmpty();
        result.setFailure(new java.io.IOException("private-error-output"));channel.runPendingTasks();
        assertThat(lines()).hasSize(1);
        assertThat(lines().get(0)).contains("INTERRUPTED","中文.txt").doesNotContain("private-error-output","path=private");
        channel.finishAndReleaseAll();
    }

    @Test void writesOneResultForSqlAndDoesNotCallHttpAcceptanceAnUpgradeSuccess() throws Exception {
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"POST","/api/packages/war/start","admin")){
            completed(200);
        }
        assertThat(lines()).isEmpty();
        UsageJournal usage=journal();
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(usage,"POST","/api/database/terminal/execute","admin")){
            ExecutionRecord record=new ExecutionRecord();record.setModule("DATABASE");record.setFeature("数据库终端");
            record.setOperation("执行 SQL");record.setExecutor("admin");record.setResult("FAILED");record.setErrorCategory("SQL");
            usage.accept(record);completed(400);
        }
        assertThat(lines()).hasSize(1).allSatisfy(line->assertThat(line).contains("FAILED","SQL"));
    }

    @Test void rejectsAuthenticatedBusinessOperationsButDoesNotTrackLoginOrAnonymousTraffic() throws Exception {
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"POST","/api/middleware/redis/flush","admin")){completed(403);}
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"POST","/api/auth/login","admin")){completed(401);}
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"POST","/api/files/rename","")){completed(403);}
        assertThat(lines()).hasSize(1);
        assertThat(new ObjectMapper().readTree(lines().get(0)).path("result").asText()).isEqualTo("REJECTED");
        assertThat(UsageRequestTracker.current()).isNull();
    }

    @Test void includesActualUpgradeJobDownloadsAndSynchronousUpgradeFileRemoval() throws Exception {
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"GET","/api/database/upgrade/jobs/job1/failures","admin")){completed(200);}
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"DELETE","/api/database/upgrade/file","admin")){completed(200);}
        assertThat(lines()).hasSize(2);
    }

    @Test void preservesPassedFailedAndNormallySkippedModuleValidationResults() throws Exception {
        String[] statuses={"PASSED","FAILED","SKIPPED"};
        for(String status:statuses){
            try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"POST","/api/init/modules/WAR/verify","admin")){
                InitializationModuleView module=new InitializationModuleView("WAR","后端升级",status,"",null,null);
                UsageRequestTracker.responseBody(new InitializationView("DRAFT",null,null,null,true,Collections.singletonList(module)));
                completed(200);
            }
        }
        List<String> values=lines();
        assertThat(values).hasSize(3);
        ObjectMapper json=new ObjectMapper();
        assertThat(json.readTree(values.get(0)).path("result").asText()).isEqualTo("SUCCEEDED");
        assertThat(json.readTree(values.get(1)).path("result").asText()).isEqualTo("FAILED");
        assertThat(json.readTree(values.get(2)).path("result").asText()).isEqualTo("SKIPPED");
        assertThat(json.readTree(values.get(2)).path("target").asText()).isEqualTo("WAR");
        assertThat(values.get(2)).doesNotContain("VALIDATION","操作失败");
    }

    @Test void recordsSqlCancellationRequestAndItsRejectionWithoutCallingTheSqlCanceled() throws Exception {
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"POST","/api/database/terminal/cancel","admin")){completed(200);}
        try(UsageRequestTracker.Binding ignored=UsageRequestTracker.begin(journal(),"POST","/api/database/terminal/cancel","admin")){completed(403);}
        List<String> values=lines();
        assertThat(values).hasSize(2);
        ObjectMapper json=new ObjectMapper();
        assertThat(json.readTree(values.get(0)).path("action").asText()).isEqualTo("请求停止 SQL");
        assertThat(json.readTree(values.get(0)).path("result").asText()).isEqualTo("SUCCEEDED");
        assertThat(json.readTree(values.get(1)).path("result").asText()).isEqualTo("REJECTED");
    }

    private void completed(int status){
        EmbeddedChannel channel=new EmbeddedChannel();ChannelPromise result=channel.newPromise();
        UsageRequestTracker.response(result,status,0);result.setSuccess();channel.runPendingTasks();channel.finishAndReleaseAll();
    }
    private List<String> lines()throws Exception{
        List<String> values=new ArrayList<String>();
        try(java.util.stream.Stream<Path> paths=Files.list(root)){
            for(Path path:paths.collect(Collectors.toList()))if(path.toString().endsWith(".jsonl"))values.addAll(Files.readAllLines(path,StandardCharsets.UTF_8));
        }
        return values;
    }
}
