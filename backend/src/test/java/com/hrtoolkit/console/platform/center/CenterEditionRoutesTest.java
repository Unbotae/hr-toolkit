package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.*;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class CenterEditionRoutesTest {
    @TempDir Path root;
    private ToolkitDatabase db;
    private AccountService accounts;
    private CenterSessionService sessions;
    private CenterSessionService.Session manager;
    private String admin;
    private static final String INITIAL="fixture-initial-123", CHANGED="fixture-changed-456", SECONDARY="fixture-secondary-789";
    private static final ObjectMapper JSON=new ObjectMapper();

    @BeforeEach void start() throws Exception {
        db=new ToolkitDatabase(root);
        db.transaction(c->{try(java.sql.Statement s=c.createStatement()){s.executeUpdate("INSERT INTO nodes(id,display_name) VALUES ('node-a','Server A')");}return null;});
        accounts=new AccountService(new JdbcAccountRepository(db),new SecretHasher(),id->{});
        admin=accounts.initializeAdministrator("manager",INITIAL).getId();
        accounts.changeLoginPassword(admin,INITIAL,CHANGED);accounts.setSecondaryPassword(admin,CHANGED,SECONDARY);
        sessions=CenterSessionService.accountBacked(accounts,Duration.ofMinutes(30),Instant::now);
        manager=sessions.login("manager",CHANGED);
    }
    @AfterEach void close() throws Exception {db.close();}
    private CenterRoutes routes(RuntimeEdition edition) {
        return new CenterRoutes(accounts,sessions,new CenterStaticAssets(getClass().getClassLoader(),"web"),
                ()->Collections.singletonList(new CenterNodeDirectory.Node("node-a","Server A")),"",edition);
    }
    private Reply call(CenterRoutes routes,String method,String path,String body,CenterSessionService.Session actor) throws Exception {
        FullHttpRequest request=new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,HttpMethod.valueOf(method),path,
                Unpooled.copiedBuffer(body,StandardCharsets.UTF_8));
        request.headers().set(HttpHeaderNames.HOST,"localhost");request.headers().set(HttpHeaderNames.CONTENT_TYPE,"application/json");
        if(actor!=null){request.headers().set(HttpHeaderNames.COOKIE,CenterRoutes.SESSION_COOKIE+"="+actor.getToken());request.headers().set("X-CSRF-Token",actor.getCsrfToken());}
        FullHttpResponse response=null;
        try{response=routes.handle(request);return new Reply(response.status().code(),response.content().isReadable()?JSON.readTree(response.content().toString(StandardCharsets.UTF_8)):null);}
        finally{request.release();if(response!=null)response.release();}
    }
    private static String create(String name,String feature) {
        return "{\"username\":\""+name+"\",\"initialPassword\":\""+INITIAL+"\",\"nodeIds\":[\"node-a\"],\"features\":[\""+feature+"\"]}";
    }
    @Test void regularRejectsMaintenanceGrantsBeforeTheyCanBePersisted() throws Exception {
        CenterRoutes routes=routes(RuntimeEdition.REGULAR);
        assertThat(call(routes,"POST","/api/admin/accounts",create("blocked","db.update"),manager).status).isEqualTo(400);
        assertThat(accounts.listAccounts(admin)).hasSize(1);
        assertThat(call(routes,"POST","/api/admin/accounts",create("reader","logs.read"),manager).status).isEqualTo(201);
        String id=accounts.listAccounts(admin).stream().filter(a->a.getUsername().equals("reader")).findFirst().get().getId();
        assertThat(call(routes,"POST","/api/admin/accounts/"+id+"/grants","{\"nodeIds\":[\"node-a\"],\"features\":[\"package.war\"]}",manager).status).isEqualTo(400);
        assertThat(accounts.get(id).getFeatures()).containsExactly("logs.read");
    }
    @Test void neitherEditionCanGrantRemovedTerminalOrFileFunctions() throws Exception {
        int index=0;
        for(RuntimeEdition edition:RuntimeEdition.values())for(String feature:Arrays.asList("shell.open","db.terminal","file.browse","file.write"))
            assertThat(call(routes(edition),"POST","/api/admin/accounts",create("blocked"+(index++),feature),manager).status).as(edition+":"+feature).isEqualTo(400);
        assertThat(accounts.listAccounts(admin)).hasSize(1);
    }
    @Test void bootstrapProjectsExistingGrantsAndDisclosesItsActualLocalEdition() throws Exception {
        AccountView operator=accounts.createOperator(admin,"operator",INITIAL,Collections.singleton("node-a"),new HashSet<>(Arrays.asList("logs.read","db.update")));
        accounts.changeLoginPassword(operator.getId(),INITIAL,CHANGED);accounts.setSecondaryPassword(operator.getId(),CHANGED,SECONDARY);
        CenterSessionService.Session actor=sessions.login("operator",CHANGED);
        JsonNode regular=call(routes(RuntimeEdition.REGULAR),"GET","/api/bootstrap","",actor).body;
        assertThat(regular.path("runtimeEdition").asText()).isEqualTo("REGULAR");
        assertThat(regular.path("account").path("features").toString()).isEqualTo("[\"logs.read\"]");
        assertThat(regular.path("availableFeatures").toString()).doesNotContain("db.update");
        CenterRoutes regularRoutes = routes(RuntimeEdition.REGULAR);
        assertThat(call(regularRoutes,"POST","/api/security/unlock","{\"windowId\":\"w\",\"password\":\""+SECONDARY+"\"}",actor).status).isEqualTo(404);
        assertThat(call(regularRoutes,"GET","/api/security/unlock?windowId=w","",actor).status).isEqualTo(404);
        assertThat(call(regularRoutes,"POST","/api/security/lock","{\"windowId\":\"w\"}",actor).status).isEqualTo(404);
        JsonNode maintenance=call(routes(RuntimeEdition.MAINTENANCE),"GET","/api/bootstrap","",actor).body;
        assertThat(maintenance.path("runtimeEdition").asText()).isEqualTo("MAINTENANCE");
        assertThat(maintenance.path("account").path("features").toString()).contains("db.update");
    }
    private static class Reply {final int status;final JsonNode body;Reply(int status,JsonNode body){this.status=status;this.body=body;}}
}
