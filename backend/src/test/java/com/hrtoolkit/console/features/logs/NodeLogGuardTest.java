package com.hrtoolkit.console.features.logs;

import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.capability.CapabilityService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.http.ToolkitHttpServer;
import com.hrtoolkit.console.platform.transport.NodeEnrollmentServer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

class NodeLogGuardTest {
    @TempDir Path directory;

    @Test void skippedLogModuleDeniesDelegatedReadsDownloadsAndSearchButAllowsStopping() {
        ToolkitConfig config=ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setLogDirectory(directory.toString());
        config.getInitialization().getModules().put("LOGS",new ToolkitConfig.ModuleState("SKIPPED", "日志未验证",null,null));
        try (ToolkitHttpServer http=ToolkitHttpServer.nodeReadOnly(config,null,null,new CapabilityService(config,directory),
                new com.hrtoolkit.console.features.metrics.ResourceMetricsService(null,null,null,config,java.time.Instant::now),
                null,null,null,new LogCenterService(config),null,null,null)) {
            EmbeddedChannel channel=new EmbeddedChannel();
            channel.attr(NodeEnrollmentServer.OPERATOR).set(Session.nodeOperator("operator","delegated"));
            http.installNodeRoutes(channel.pipeline());
            try {
                for(String path:new String[]{"sources","chunk","recent","history/files","history/chunk","history/download","search/job"}) {
                    assertThat(status(channel,HttpMethod.GET,path)).as(path).isEqualTo(403);
                }
                assertThat(status(channel,HttpMethod.POST,"search")).isEqualTo(403);
                assertThat(status(channel,HttpMethod.POST,"search/job/stop")).isEqualTo(400);
                config.getInitialization().getModules().get("LOGS").setStatus("PASSED");
                assertThat(status(channel,HttpMethod.GET,"sources")).isEqualTo(200);
            } finally {channel.finishAndReleaseAll();}
        }
    }
    private static int status(EmbeddedChannel channel,HttpMethod method,String path) {
        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,method,"/api/logs/"+path));
        FullHttpResponse response=channel.readOutbound();
        try{return response.status().code();} finally{response.release();}
    }
}