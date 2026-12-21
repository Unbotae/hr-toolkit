package com.hrtoolkit.console.platform.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.platform.auth.CenterAdministrator;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.transport.*;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.handler.codec.http.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BrowserBackupDownloadTest {
    @TempDir Path dir;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String GRANT = "abcdefghijklmnopqrstuvwxyz1234567890abcdefg";
    private static final String TASKS = "/api/center/backup-downloads/";
    private String root;
    private final AtomicInteger calls = new AtomicInteger();

    @Test void nativeDownloadRequiresUnlockCsrfAndOwningSessionAndIsSingleUse() throws Exception {
        NodeEnrollmentClient client = new NodeEnrollmentClient(PeerIdentity.loadOrCreate(dir.resolve("machine")));
        SessionService sessions = new SessionService("operator","fixture-password",Duration.ofMinutes(15),Instant::now);
        Session owner = sessions.login("operator","fixture-password").get();
        Session other = sessions.login("operator","fixture-password").get();
        CenterNodeRegistry registry = new CenterNodeRegistry(dir.resolve("nodes.json"), client);
        InetSocketAddress loop = new InetSocketAddress("127.0.0.1",0);
        try (NodeEnrollmentServer node = NodeEnrollmentServer.open(loop,dir.resolve("node"),Clock.systemUTC(),
                pipeline -> pipeline.addLast(new SimpleChannelInboundHandler<FullHttpRequest>() {
                    @Override protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
                        calls.incrementAndGet();
                        boolean allowed = GRANT.equals(req.headers().get(NodeRoutePolicy.UNLOCK_HEADER))
                                && "browser".equals(req.headers().get(NodeRoutePolicy.WINDOW_HEADER))
                                && req.method().equals(HttpMethod.GET);
                        byte[] data = "fixture-data".getBytes(StandardCharsets.UTF_8);
                        FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                                allowed ? HttpResponseStatus.OK : HttpResponseStatus.FORBIDDEN, Unpooled.wrappedBuffer(data));
                        res.headers().set("Content-Length",data.length).set("Content-Type","application/octet-stream");
                        ctx.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
                    }
                }));
             CenterHttpServer center = new CenterHttpServer(loop,"/tool","qa",CenterAdministrator.existing(sessions),registry,client,null)) {
            String id = registry.register("fixture","https://127.0.0.1:"+node.address().getPort(),node.registrationCode().get()).getId();
            root = "http://127.0.0.1:"+center.start()+"/tool";
            String prefix = "/nodes/"+id+"/api/database/backup/";
            String manual = prefix+"records/test/dmp/prepare";
            assertEquals(401,call(manual,null,true,false).getResponseCode());
            assertEquals(403,call(manual,owner,true,false).getResponseCode());
            assertEquals(404,call(manual.replace("/dmp/", "/log/"),owner,true,true).getResponseCode());
            for (String route : new String[]{manual,prefix+"automatic-records/00000000-0000-0000-0000-000000000001/dmp/prepare"}) {
                HttpURLConnection create = call(route,owner,true,true);
                assertEquals(202,create.getResponseCode());
                String key = JSON.readTree(create.getInputStream()).get("id").asText();
                assertTrue(key.matches("[a-f0-9]{32}"));
                String status = TASKS+key;
                assertEquals(404,call(status,other,false,false).getResponseCode());
                awaitPhase(owner,status,"READY");
                assertEquals(409,call(route,owner,true,true).getResponseCode());
                assertEquals(404,call(status+"/file",other,false,false).getResponseCode());
                HttpURLConnection file = call(status+"/file",owner,false,false);
                assertEquals(200,file.getResponseCode());
                assertTrue(file.getHeaderField("Content-Disposition").contains("fixture.dmp"));
                assertEquals("no",file.getHeaderField("X-Accel-Buffering"));
                assertEquals(12,file.getContentLengthLong());
                assertEquals("fixture-data",new java.util.Scanner(file.getInputStream(),"UTF-8").next());
                assertEquals(12,awaitPhase(owner,status,"COMPLETE").path("sent").asLong());
                assertNotEquals(200,call(status+"/file",owner,false,false).getResponseCode());
            }
            assertEquals(2,calls.get());
        }
    }

    private JsonNode awaitPhase(Session owner,String path,String wanted) throws Exception {
        for(int i=0;i<100;i++) {
            JsonNode state = JSON.readTree(call(path,owner,false,false).getInputStream());
            if(wanted.equals(state.path("phase").asText())) return state;
            assertNotEquals("FAILED",state.path("phase").asText(),state.toString());
            Thread.sleep(40);
        }
        throw new AssertionError("missing phase "+wanted);
    }

    private HttpURLConnection call(String path,Session session,boolean post,boolean csrf) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)new URL(root+path).openConnection();
        conn.setReadTimeout(6000);
        if(session!=null) conn.setRequestProperty("Cookie","HR_TOOLKIT_CENTER_qa="+session.getToken());
        if(post) {
            if(csrf)conn.setRequestProperty("X-CSRF-Token",session.getCsrfToken());
            conn.setRequestProperty(NodeRoutePolicy.WINDOW_HEADER,"browser");
            conn.setRequestProperty(NodeRoutePolicy.UNLOCK_HEADER,GRANT);
            conn.setRequestProperty("Content-Type","application/json");
            conn.setDoOutput(true);
            try(java.io.OutputStream out=conn.getOutputStream()) {
                out.write("{\"name\":\"fixture.dmp\"}".getBytes(StandardCharsets.UTF_8));
            }
        }
        return conn;
    }
}
