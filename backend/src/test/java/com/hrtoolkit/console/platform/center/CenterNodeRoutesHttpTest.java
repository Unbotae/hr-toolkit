package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.registration.*;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static com.hrtoolkit.console.platform.center.CenterNodeRuntimeHttpTest.*;

class CenterNodeRoutesHttpTest {
    @TempDir Path root;
    ToolkitDatabase database;
    AccountService accounts;
    CenterSessionService sessions;
    NodeRegistrationService registration;
    NodeProbeBroker broker;
    CenterHttpServer browser;
    ExecutorService clients;
    AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
    AtomicLong nanos = new AtomicLong();
    String admin, operator, node, other, origin;
    Reply manager, reader;

    @BeforeEach void start() throws Exception {
        database = new ToolkitDatabase(root);
        accounts = new AccountService(new JdbcAccountRepository(database), new SecretHasher(), id -> {});
        admin = accounts.initializeAdministrator("Administrator", "fixture-initial").getId();
        accounts.changeLoginPassword(admin, "fixture-initial", PASSWORD); accounts.setSecondaryPassword(admin, PASSWORD, "fixture-secondary");
        sessions = CenterSessionService.accountBacked(accounts, Duration.ofMinutes(20), now::get);
        registration = new NodeRegistrationService(database, now::get);
        node = online("Node A"); other = online("Node B");
        broker = new NodeProbeBroker(nanos::get);
        browser = new CenterHttpServer(accounts, sessions, new CenterStaticAssets(getClass().getClassLoader(), "web"),
                Collections::emptyList, "/tools", new CenterNodeManagement(accounts, registration, repeat('a', 64), now::get), registration,
                new CenterHostProbes(accounts, registration, broker, now::get));
        browser.start(new InetSocketAddress("127.0.0.1", 0));
        origin = "http://127.0.0.1:" + browser.port() + "/tools";
        manager = login(origin, "Administrator", PASSWORD);
        operator = ready("reader", Collections.singleton(node), Collections.singleton("host.read"));
        reader = login(origin, "reader", PASSWORD);
        clients = Executors.newFixedThreadPool(8);
    }
    @AfterEach void close() throws Exception {
        if (broker != null) broker.close();
        if (browser != null) browser.close();
        if (clients != null) { clients.shutdownNow(); assertThat(clients.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); }
        if (database != null) database.close();
    }

    @Test void typedReadsRequireTheirOwnFeatureAndRejectManagerOrOtherNode() throws Exception {
        for (String suffix : new String[]{"/metrics/current", "/logs/sources", "/logs/catalog"}) {
            assertThat(call(origin, "GET", "/api/nodes/"+node+suffix, null, reader).status).isEqualTo(403);
            assertThat(call(origin, "GET", "/api/nodes/"+node+suffix, null, manager).status).isEqualTo(403);
        }
        ready("metricreader", Collections.singleton(node), Collections.singleton("metrics.read"));
        Reply metrics = login(origin, "metricreader", PASSWORD);
        assertThat(call(origin, "GET", "/api/nodes/"+other+"/metrics/current", null, metrics).status).isEqualTo(403);
        assertThat(broker.poll(node)).isEmpty(); assertThat(broker.poll(other)).isEmpty();
    }

    @Test void catalogAcceptsOnlyOpaqueCursorAndProjectsOneAuthorizedPage() throws Exception {
        ready("logreader", Collections.singleton(node), Collections.singleton("logs.read"));
        Reply logs = login(origin, "logreader", PASSWORD);
        String path = "/api/nodes/"+node+"/logs/catalog";
        String cursor = UUID.randomUUID().toString(), next = UUID.randomUUID().toString();
        for (String query : new String[]{"cursor=", "cursor=bad", "cursor="+cursor+"&cursor="+next,
                "path=/etc", "cursor="+cursor+"&nodeId="+other})
            assertThat(call(origin, "GET", path+"?"+query, null, logs).status).as(query).isEqualTo(400);
        assertThat(call(origin, "GET", "/api/nodes/"+other+"/logs/catalog", null, logs).status).isEqualTo(403);
        assertThat(broker.poll(node)).isEmpty(); assertThat(broker.poll(other)).isEmpty();
        CompletableFuture<Reply> future = typedRead(logs, path+"?cursor="+cursor);
        NodeProbeBroker.Request request = awaitClaim(node);
        assertThat(request.getOperation()).isEqualTo("logs.catalog");
        assertThat(request.getArguments().toString()).isEqualTo("{\"cursor\":\""+cursor+"\"}");
        ObjectNode page = JSON.createObjectNode().put("truncated", false).put("nextCursor", next).put("private", "PRIVATE");
        page.putArray("roots").addObject().put("id", "app").put("available", true);
        page.putArray("sources").addObject().put("id", UUID.randomUUID().toString()).put("rootId", "app")
                .put("name", "archive/运行.log").put("size", 50).put("modifiedAt", 100).put("path", "/PRIVATE");
        broker.complete(node, request.getId(), page);
        Reply reply = future.get(5, TimeUnit.SECONDS);
        assertThat(reply.status).isEqualTo(200);
        assertThat(reply.json.path("nodeId").asText()).isEqualTo(node);
        assertThat(reply.json.path("nextCursor").asText()).isEqualTo(next);
        assertThat(reply.json.path("sources").get(0).path("name").asText()).isEqualTo("archive/运行.log");
        assertThat(reply.json.toString()).doesNotContain("PRIVATE");
    }

    @Test void catalogRejectsCursorLoopsAndMapsOnlyTheFixedExpiry() throws Exception {
        ready("logreader", Collections.singleton(node), Collections.singleton("logs.read"));
        Reply logs = login(origin, "logreader", PASSWORD);
        String cursor = UUID.randomUUID().toString();
        String path = "/api/nodes/"+node+"/logs/catalog?cursor="+cursor;
        ObjectNode page = JSON.createObjectNode().put("truncated", false).put("nextCursor", cursor);
        page.putArray("roots"); page.putArray("sources");
        CompletableFuture<Reply> future = typedRead(logs, path);
        NodeProbeBroker.Request request = awaitClaim(node);
        broker.complete(node, request.getId(), page);
        assertThat(future.get(5, TimeUnit.SECONDS).status).isEqualTo(503);
        future = typedRead(logs, path); request = awaitClaim(node);
        broker.complete(node, request.getId(), JSON.createObjectNode().put("failed", true)
                .put("code", "LOG_CATALOG_CURSOR_EXPIRED").put("detail", "PRIVATE"));
        Reply reply = future.get(5, TimeUnit.SECONDS);
        assertThat(reply.status).isEqualTo(409);
        assertThat(reply.json.path("error").path("code").asText()).isEqualTo("NODE_LOG_CATALOG_CURSOR_EXPIRED");
        assertThat(reply.json.toString()).doesNotContain("PRIVATE");
    }

    @Test void historyRequiresAuthorizedNodeAndVersionedBoundedRanges() throws Exception {
        ready("logreader", Collections.singleton(node), Collections.singleton("logs.read"));
        Reply logs = login(origin, "logreader", PASSWORD);
        String id = UUID.randomUUID().toString(), version = repeat('a', 64);
        String path = "/api/nodes/"+node+"/logs/"+id+"/history";
        assertThat(call(origin, "GET", path, null, manager).status).isEqualTo(403);
        assertThat(call(origin, "GET", "/api/nodes/"+other+"/logs/"+id+"/history", null, logs).status).isEqualTo(403);
        for (String query : new String[]{"offset=1", "offset=-1", "limit=32769", "version=bad", "version="+version+"&version="+version, "path=/etc"})
            assertThat(call(origin, "GET", path+"?"+query, null, logs).status).as(query).isEqualTo(400);
        assertThat(broker.poll(node)).isEmpty();
        CompletableFuture<Reply> future = typedRead(logs, path+"?offset=1&limit=3&version="+version);
        NodeProbeBroker.Request request = awaitClaim(node);
        assertThat(request.getOperation()).isEqualTo("logs.history");
        assertThat(request.getArguments().path("version").asText()).isEqualTo(version);
        ObjectNode fragment = JSON.createObjectNode().put("sourceId", id).put("startOffset", 1).put("nextOffset", 4)
                .put("size", 4).put("eof", true).put("version", version).put("dataBase64", "YWJj").put("detail", "PRIVATE");
        broker.complete(node, request.getId(), fragment);
        Reply reply = future.get(5, TimeUnit.SECONDS);
        assertThat(reply.status).isEqualTo(200);
        assertThat(reply.json.path("version").asText()).isEqualTo(version);
        assertThat(reply.json.toString()).doesNotContain("PRIVATE");
        future = typedRead(logs, path+"?offset=1&limit=3&version="+version); request = awaitClaim(node);
        broker.complete(node, request.getId(), fragment.put("version", repeat('b', 64)));
        assertThat(future.get(5, TimeUnit.SECONDS).status).isEqualTo(503);
        future = typedRead(logs, path); request = awaitClaim(node);
        broker.complete(node, request.getId(), JSON.createObjectNode().put("failed", true).put("code", "LOG_HISTORY_CHANGED"));
        assertThat(future.get(5, TimeUnit.SECONDS).json.path("error").path("code").asText()).isEqualTo("NODE_LOG_HISTORY_CHANGED");
    }

    @Test void reopenBindsTheReplacementToTheRequestedSource() throws Exception {
        ready("logreader", Collections.singleton(node), Collections.singleton("logs.read"));
        Reply logs = login(origin, "logreader", PASSWORD);
        String id = UUID.randomUUID().toString(), replacement = UUID.randomUUID().toString();
        String path = "/api/nodes/"+node+"/logs/"+id+"/reopen";
        assertThat(call(origin, "GET", path+"?path=/etc", null, logs).status).isEqualTo(400);
        assertThat(call(origin, "GET", path, null, reader).status).isEqualTo(403);
        CompletableFuture<Reply> future = typedRead(logs, path);
        NodeProbeBroker.Request request = awaitClaim(node);
        assertThat(request.getOperation()).isEqualTo("logs.reopen");
        ObjectNode response = JSON.createObjectNode().put("previousSourceId", id);
        response.putObject("source").put("id", replacement).put("rootId", "app").put("name", "catalina.out")
                .put("size", 12).put("modifiedAt", 1).put("path", "/PRIVATE");
        broker.complete(node, request.getId(), response);
        Reply reply = future.get(5, TimeUnit.SECONDS);
        assertThat(reply.status).isEqualTo(200);
        assertThat(reply.json.path("source").path("id").asText()).isEqualTo(replacement);
        assertThat(reply.json.toString()).doesNotContain("PRIVATE");
        future = typedRead(logs, path); request = awaitClaim(node);
        broker.complete(node, request.getId(), JSON.createObjectNode().put("failed", true).put("code", "LOG_SOURCE_PENDING"));
        Reply pending = future.get(5, TimeUnit.SECONDS);
        assertThat(pending.status).isEqualTo(409);
        assertThat(pending.json.path("error").path("code").asText()).isEqualTo("NODE_LOG_SOURCE_PENDING");
    }

    @Test void fullMetricsRejectsUnknownOrDuplicateRangeBeforeQueuing() throws Exception {
        ready("metricreader", Collections.singleton(node), Collections.singleton("metrics.read"));
        Reply metrics = login(origin, "metricreader", PASSWORD);
        for (String query : new String[]{"range=7d", "range=1h&range=24h", "range=", "path=/etc", "range=1h&nodeId="+other})
            assertThat(call(origin, "GET", "/api/nodes/"+node+"/metrics?"+query, null, metrics).status).as(query).isEqualTo(400);
        assertThat(broker.poll(node)).isEmpty();
    }

    @Test void fullMetricsKeepsHistoryAndMapsOnlyTheFixedOversizeFailure() throws Exception {
        ready("metricreader", Collections.singleton(node), Collections.singleton("metrics.read"));
        Reply metrics = login(origin, "metricreader", PASSWORD);
        String path = "/api/nodes/"+node+"/metrics?range=24h";
        CompletableFuture<Reply> future = typedRead(metrics, path); NodeProbeBroker.Request request = awaitClaim(node);
        assertThat(request.getOperation()).isEqualTo("metrics.view");
        assertThat(request.getArguments().path("range").asText()).isEqualTo("24h");
        ObjectNode view = NodeMetricsProjectionTest.view("24h");
        broker.complete(node, request.getId(), view);
        Reply reply = future.get(5, TimeUnit.SECONDS); assertThat(reply.status).isEqualTo(200);
        assertThat(reply.json.path("nodeId").asText()).isEqualTo(node);
        assertThat(reply.json.path("cpuSeries").size()).isEqualTo(289);
        assertThat(reply.json.path("disks").get(0).path("mountPoint").asText()).isEqualTo("/");
        future = typedRead(metrics, path); request = awaitClaim(node);
        broker.complete(node, request.getId(), JSON.createObjectNode().put("failed", true).put("code", "METRICS_VIEW_TOO_LARGE"));
        Reply oversized = future.get(5, TimeUnit.SECONDS);
        assertThat(oversized.status).isEqualTo(503); assertThat(oversized.json.path("error").path("code").asText()).isEqualTo("NODE_METRICS_VIEW_TOO_LARGE");
    }

    @Test void typedReadQueryCannotOverrideTargetOrSupplyDuplicateOrUnboundedInputs() throws Exception {
        ready("logreader", Collections.singleton(node), Collections.singleton("logs.read"));
        Reply logs = login(origin, "logreader", PASSWORD);
        String source = "11111111-1111-4111-8111-111111111111";
        for (String suffix : new String[]{"/logs/sources?path=/etc", "/logs/"+source+"/chunk?offset=0&offset=1",
                "/logs/"+source+"/chunk?limit=4097", "/logs/"+source+"/chunk?offset=-2",
                "/logs/"+source+"/chunk?offset=0.5", "/logs/"+source+"/chunk?nodeId="+other}) {
            Reply reply = call(origin, "GET", "/api/nodes/"+node+suffix, null, logs);
            assertThat(reply.status).as(suffix).isEqualTo(400);
        }
        assertThat(broker.poll(node)).isEmpty();
    }

    @Test void metricsOnlyReaderReceivesTypedProjectedSampleWithoutHostGrant() throws Exception {
        ready("metricreader", Collections.singleton(node), Collections.singleton("metrics.read"));
        Reply metrics = login(origin, "metricreader", PASSWORD);
        CompletableFuture<Reply> future = typedRead(metrics, "/api/nodes/"+node+"/metrics/current");
        NodeProbeBroker.Request request = awaitClaim(node);
        assertThat(request.getOperation()).isEqualTo("metrics.current");
        broker.complete(node, request.getId(), JSON.createObjectNode().put("timestamp", 1000).put("cpuPercent", 25)
                .put("memoryPercent", 50).put("memoryUsedBytes", 100).put("memoryTotalBytes", 200)
                .put("cpuError", "PRIVATE_EXCEPTION").putNull("memoryError").put("credential", "PRIVATE_TOKEN"));
        Reply reply = future.get(5, TimeUnit.SECONDS);
        assertThat(reply.status).isEqualTo(200); assertThat(reply.json.path("nodeId").asText()).isEqualTo(node);
        assertThat(reply.json.path("cpuPercent").asInt()).isEqualTo(25);
        assertThat(reply.json.toString()).doesNotContain("PRIVATE");
    }

    @Test void logFragmentBindsSourceAndOffsetsAndRechecksSessionBeforeDelivery() throws Exception {
        String actor = ready("logreader", Collections.singleton(node), Collections.singleton("logs.read"));
        Reply logs = login(origin, "logreader", PASSWORD);
        String source = "11111111-1111-4111-8111-111111111111";
        String route = "/api/nodes/"+node+"/logs/"+source+"/chunk?offset=0&limit=4";
        CompletableFuture<Reply> future = typedRead(logs, route);
        NodeProbeBroker.Request request = awaitClaim(node);
        assertThat(request.getOperation()).isEqualTo("logs.chunk");
        assertThat(request.getArguments().path("sourceId").asText()).isEqualTo(source);
        ObjectNode chunk = JSON.createObjectNode().put("sourceId", source).put("startOffset", 0).put("nextOffset", 4)
                .put("size", 4).put("eof", true).put("truncated", false).put("dataBase64", "YWJjZA==");
        broker.complete(node, request.getId(), chunk);
        Reply result = future.get(5, TimeUnit.SECONDS); assertThat(result.status).isEqualTo(200);
        assertThat(result.json.path("dataBase64").asText()).isEqualTo("YWJjZA==");
        CompletableFuture<Reply> late = typedRead(logs, route); request = awaitClaim(node);
        accounts.disable(admin, actor); broker.complete(node, request.getId(), chunk);
        assertThat(late.get(5, TimeUnit.SECONDS).status).isEqualTo(401);
    }

    CompletableFuture<Reply> typedRead(Reply session, String path) {
        return CompletableFuture.supplyAsync(() -> {
            try { return call(origin, "GET", path, null, session); }
            catch (Exception failure) { throw new CompletionException(failure); }
        }, clients);
    }

    @Test void trustedSnapshotRetainsFeatureButCurrentNodeScopeAndOperatorRoleApply() throws Exception {
        accounts.replaceGrants(admin, operator, Collections.singleton(node), Collections.emptySet());
        CompletableFuture<Reply> result = sample(reader, node);
        NodeProbeBroker.Request request = awaitClaim(node);
        broker.complete(node, request.getId(), validSample());
        assertThat(result.get(5, TimeUnit.SECONDS).status).isEqualTo(200);
        Reply nextDevice = login(origin, "reader", PASSWORD);
        assertThat(call(origin, "GET", host(node), null, nextDevice).status).isEqualTo(403);
        assertThat(call(origin, "GET", host(other), null, reader).status).isEqualTo(403);
        assertThat(call(origin, "GET", host(node), null, manager).status).isEqualTo(403);
        assertThat(call(origin, "GET", "/api/nodes", null, manager).status).isEqualTo(403);
        JsonNode inventory = call(origin, "GET", "/api/nodes", null, nextDevice).json;
        assertThat(inventory.size()).isEqualTo(1);
        assertThat(inventory.get(0).path("id").asText()).isEqualTo(node);
        assertThat(inventory.toString()).doesNotContain(other, "fingerprint", "code", "credential");
        accounts.replaceGrants(admin, operator, Collections.singleton(other), Collections.emptySet());
        assertThat(call(origin, "GET", host(node), null, reader).status).isEqualTo(403);
        assertThat(call(origin, "GET", "/api/nodes", null, reader).json.get(0).path("id").asText()).isEqualTo(other);
    }

    @ParameterizedTest @ValueSource(strings = {"logout", "disable", "reset-login", "reset-secondary", "idle", "scope", "revoke"})
    void lateResultNeverEscapesChangedCurrentAuthorization(String change) throws Exception {
        CompletableFuture<Reply> result = sample(reader, node);
        NodeProbeBroker.Request request = awaitClaim(node);
        int expected;
        switch (change) {
            case "logout": assertThat(call(origin, "POST", "/api/auth/logout", JSON.createObjectNode(), reader).status).isEqualTo(204); expected = 401; break;
            case "disable": accounts.disable(admin, operator); expected = 401; break;
            case "reset-login": accounts.resetLoginPassword(admin, operator, "fixture-reset"); expected = 401; break;
            case "reset-secondary": accounts.resetSecondaryPassword(admin, operator); expected = 403; break;
            case "idle": now.set(now.get().plus(Duration.ofMinutes(20))); expected = 401; break;
            case "scope": accounts.replaceGrants(admin, operator, Collections.singleton(other), Collections.singleton("host.read")); expected = 403; break;
            case "revoke": registration.revoke(node); expected = 503; break;
            default: throw new AssertionError(change);
        }
        assertThat(broker.complete(node, request.getId(), validSample())).isTrue();
        Reply denied = result.get(5, TimeUnit.SECONDS);
        assertThat(denied.status).as(change).isEqualTo(expected);
        assertThat(denied.json.has("system")).isFalse();
    }

    @Test void fourPendingSamplesDoNotOccupyBrowserWorkersOrDelaySessionAndManagementTraffic() throws Exception {
        List<String> ids = new ArrayList<>(Arrays.asList(node, other, online("Node C"), online("Node D")));
        accounts.replaceGrants(admin, operator, new LinkedHashSet<>(ids), Collections.singleton("host.read"));
        List<CompletableFuture<Reply>> pending = new ArrayList<>();
        List<NodeProbeBroker.Request> requests = new ArrayList<>();
        for (String id : ids) { pending.add(sample(reader, id)); requests.add(awaitClaim(id)); }
        long started = System.nanoTime();
        assertThat(call(origin, "GET", "/api/bootstrap", null, reader).status).isEqualTo(200);
        assertThat(login(origin, "reader", PASSWORD).status).isEqualTo(200);
        assertThat(call(origin, "GET", "/api/admin/nodes", null, manager).status).isEqualTo(200);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        for (CompletableFuture<Reply> result : pending) assertThat(result.isDone()).isFalse();
        for (int i = 0; i < ids.size(); i++) broker.complete(ids.get(i), requests.get(i).getId(), validSample());
        for (CompletableFuture<Reply> result : pending) assertThat(result.get(5, TimeUnit.SECONDS).status).isEqualTo(200);
    }

    @ParameterizedTest @ValueSource(strings = {"bootstrap", "other-probe", "oversized", "expect", "oversized-expect", "malformed"})
    void firstRequestOwnsConnectionUntilItsAsyncResponseClosesIt(String following) throws Exception {
        accounts.replaceGrants(admin, operator, new LinkedHashSet<>(Arrays.asList(node,other)), Collections.singleton("host.read"));
        URI address = URI.create(origin);
        String headers = "Host: " + address.getHost() + ":" + address.getPort() + "\r\nCookie: " + reader.cookie + "\r\n";
        String first = "GET /tools" + host(node) + " HTTP/1.1\r\n" + headers + "\r\n";
        String second;
        switch (following) {
            case "bootstrap": second = "GET /tools/api/bootstrap HTTP/1.1\r\n" + headers + "\r\n"; break;
            case "other-probe": second = "GET /tools" + host(other) + " HTTP/1.1\r\n" + headers + "\r\n"; break;
            case "malformed": second = "THIS IS NOT HTTP\r\n\r\n"; break;
            default:
                boolean oversized = following.startsWith("oversized");
                second = "POST /tools/api/auth/logout HTTP/1.1\r\n" + headers
                        + "Content-Type: application/json\r\nContent-Length: " + (oversized ? CenterHttpServer.MAX_JSON_BYTES + 1 : 2) + "\r\n"
                        + (following.contains("expect") ? "Expect: 100-continue\r\n" : "") + "\r\n";
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address.getHost(),address.getPort()),3000); socket.setSoTimeout(500);
            java.io.OutputStream output = socket.getOutputStream();
            output.write((first + second).getBytes(java.nio.charset.StandardCharsets.US_ASCII)); output.flush();
            NodeProbeBroker.Request claim = awaitClaim(node);
            java.io.InputStream input = socket.getInputStream();
            assertThatThrownBy(input::read).as("pipelined " + following + " must not send a final/100/error response before the first sample")
                    .isInstanceOf(SocketTimeoutException.class);
            assertThat(broker.poll(other)).as("a second decoded probe must never reach the route/broker").isEmpty();
            broker.complete(node,claim.getId(),validSample()); socket.setSoTimeout(5000);
            java.io.ByteArrayOutputStream received = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096]; int count;
            while ((count = input.read(buffer)) != -1) received.write(buffer,0,count);
            String wire = new String(received.toByteArray(),java.nio.charset.StandardCharsets.UTF_8);
            assertThat(wire).startsWith("HTTP/1.1 200 OK\r\n").contains("connection: close\r\n");
            assertThat(wire.indexOf("HTTP/1.1",1)).as("Connection: close emits exactly one final response").isEqualTo(-1);
            JsonNode payload = JSON.readTree(wire.substring(wire.indexOf("\r\n\r\n") + 4));
            assertThat(payload.path("nodeId").asText()).isEqualTo(node);
            assertThat(payload.has("authenticated")).isFalse();
            assertThat(broker.poll(other)).isEmpty();
        }
    }

    @Test void firstRequestCanFinishItsBodyAfterContinueBeforeReadsArePaused() throws Exception {
        URI address = URI.create(origin);
        byte[] body = JSON.writeValueAsBytes(JSON.createObjectNode().put("username","reader").put("password",PASSWORD));
        String headers = "POST /tools/api/auth/login HTTP/1.1\r\nHost: " + address.getHost() + ":" + address.getPort()
                + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nExpect: 100-continue\r\n\r\n";
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address.getHost(),address.getPort()),3000); socket.setSoTimeout(5000);
            java.io.OutputStream output = socket.getOutputStream(); java.io.InputStream input = socket.getInputStream();
            output.write(headers.getBytes(java.nio.charset.StandardCharsets.US_ASCII)); output.flush();
            java.io.ByteArrayOutputStream interim = new java.io.ByteArrayOutputStream();
            while (!new String(interim.toByteArray(),java.nio.charset.StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
                int value = input.read(); assertThat(value).isNotEqualTo(-1); interim.write(value);
                assertThat(interim.size()).isLessThan(16384);
            }
            assertThat(new String(interim.toByteArray(),java.nio.charset.StandardCharsets.US_ASCII)).startsWith("HTTP/1.1 100 Continue\r\n");
            int halfway = body.length / 2; output.write(body,0,halfway); output.flush(); socket.setSoTimeout(200);
            assertThatThrownBy(input::read).isInstanceOf(SocketTimeoutException.class);
            output.write(body,halfway,body.length-halfway); output.flush(); socket.setSoTimeout(5000);
            java.io.ByteArrayOutputStream received = new java.io.ByteArrayOutputStream(); byte[] buffer = new byte[4096]; int count;
            while ((count = input.read(buffer)) != -1) received.write(buffer,0,count);
            String wire = new String(received.toByteArray(),java.nio.charset.StandardCharsets.UTF_8);
            assertThat(wire).startsWith("HTTP/1.1 200 OK\r\n");
            assertThat(wire.indexOf("HTTP/1.1",1)).isEqualTo(-1);
            assertThat(JSON.readTree(wire.substring(wire.indexOf("\r\n\r\n")+4)).path("authenticated").asBoolean()).isTrue();
        }
    }

    @Test void timeoutAndOfflineHaveExplicitSafeErrorsAndNoTargetOverrideOrLocalFallback() throws Exception {
        assertThat(call(origin, "GET", host(node) + "?executorNodeId=" + other, null, reader).status).isEqualTo(400);
        assertThat(call(origin, "POST", host(node), JSON.createObjectNode().put("executorNodeId", other), reader).status).isEqualTo(405);
        CompletableFuture<Reply> pending = sample(reader, node); awaitClaim(node);
        nanos.set(Duration.ofSeconds(10).toNanos()); broker.expire();
        Reply timeout = pending.get(5, TimeUnit.SECONDS);
        assertThat(timeout.status).isEqualTo(504);
        assertThat(timeout.json.path("error").path("code").asText()).isEqualTo("NODE_PROBE_TIMEOUT");
        registration.revoke(node);
        Reply offline = call(origin, "GET", host(node), null, reader);
        assertThat(offline.status).isEqualTo(503);
        assertThat(offline.json.path("error").path("code").asText()).isEqualTo("NODE_PROBE_UNAVAILABLE");
    }

    @Test void strictManagementInputsUseCsrfAndDoNotExposeSecretsInHistoryOrErrors() throws Exception {
        Reply noCsrf = new Reply(200, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8), manager.cookie, null, null);
        assertThat(call(origin, "POST", "/api/admin/nodes/invitations", JSON.createObjectNode().put("name", "X"), noCsrf).status).isEqualTo(403);
        assertThat(call(origin, "POST", "/api/admin/nodes/invitations", JSON.createObjectNode().put("name", "X").put("ttl", 1), manager).status).isEqualTo(400);
        assertThat(call(origin, "POST", "/api/admin/nodes/invitations", JSON.createObjectNode().put("name", "X"), reader).status).isEqualTo(403);
        Reply invalid = call(origin, "POST", "/api/admin/nodes/" + node + "/enrollment", JSON.createObjectNode()
                .put("centerUrl", "https://PRIVATE_USER:PRIVATE_PASSWORD@localhost/").put("code", repeat('a', 43)), manager);
        assertThat(invalid.status).isEqualTo(400); assertThat(invalid.json.toString()).doesNotContain("PRIVATE_");
        assertThat(call(origin, "POST", "/api/admin/nodes/" + node + "/revoke", JSON.createObjectNode().put("executor", other), manager).status).isEqualTo(400);
    }

    @Test void publicDtoDropsNestedExtrasAndRawCollectorErrors() throws Exception {
        CompletableFuture<Reply> pending = sample(reader, node); NodeProbeBroker.Request request = awaitClaim(node);
        ObjectNode data = validSample();
        ((ObjectNode)data.path("system")).put("error", "PRIVATE_EXCEPTION credential=PRIVATE_SECRET");
        ((ObjectNode)data.path("hardware")).putArray("disks").addObject().put("device", "disk").put("credential", "PRIVATE_SECRET");
        broker.complete(node, request.getId(), data);
        Reply reply = pending.get(5, TimeUnit.SECONDS);
        assertThat(reply.status).isEqualTo(200);
        assertThat(reply.json.toString()).doesNotContain("PRIVATE_", "credential");
    }

    @Test void revokeAfterCollectionBeforeAsyncDeliveryStillDeniesSuccess() throws Exception {
        CenterHostProbes probes = new CenterHostProbes(accounts, registration, broker, now::get);
        CenterRoutes routes = new CenterRoutes(accounts, sessions, new CenterStaticAssets(getClass().getClassLoader(), "web"),
                Collections::emptyList, "", new CenterNodeManagement(accounts, registration, repeat('a',64)), registration, probes);
        CenterSessionService.Session session = sessions.login("reader", PASSWORD);
        io.netty.handler.codec.http.FullHttpRequest request = new io.netty.handler.codec.http.DefaultFullHttpRequest(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1, io.netty.handler.codec.http.HttpMethod.GET, host(node));
        request.headers().set("Host", "localhost").set("Cookie", CenterRoutes.SESSION_COOKIE + "=" + session.getToken());
        List<Runnable> delivery = new ArrayList<>();
        CompletableFuture<io.netty.handler.codec.http.FullHttpResponse> response = routes.handleAsync(request, delivery::add);
        request.release(); NodeProbeBroker.Request claim = awaitClaim(node);
        broker.complete(node, claim.getId(), validSample());
        assertThat(delivery).hasSize(1); registration.revoke(node); delivery.remove(0).run();
        io.netty.handler.codec.http.FullHttpResponse ready = response.get(5, TimeUnit.SECONDS);
        try { assertThat(ready.status().code()).isEqualTo(503); } finally { ready.release(); }
    }

    @Test void pendingBrowserResponsesHaveFiniteCapacityAndRecoverAfterCompletion() throws Exception {
        CenterRoutes routes = new CenterRoutes(accounts, sessions, new CenterStaticAssets(getClass().getClassLoader(), "web"),
                Collections::emptyList, "", new CenterNodeManagement(accounts, registration, repeat('a',64)), registration,
                new CenterHostProbes(accounts, registration, broker, now::get));
        CenterSessionService.Session session = sessions.login("reader", PASSWORD);
        List<CompletableFuture<io.netty.handler.codec.http.FullHttpResponse>> pending = new ArrayList<>();
        for (int i = 0; i < 256; i++) pending.add(directProbe(routes, session));
        CompletableFuture<io.netty.handler.codec.http.FullHttpResponse> overflow = directProbe(routes, session);
        assertThat(overflow.isDone()).as("async browser responses are bounded even when a broker sample is shared").isTrue();
        io.netty.handler.codec.http.FullHttpResponse busy = overflow.get(1, TimeUnit.SECONDS);
        try { assertThat(busy.status().code()).isEqualTo(503); } finally { busy.release(); }
        NodeProbeBroker.Request claim = awaitClaim(node); broker.complete(node, claim.getId(), validSample());
        for (CompletableFuture<io.netty.handler.codec.http.FullHttpResponse> response : pending) {
            io.netty.handler.codec.http.FullHttpResponse ready = response.get(5, TimeUnit.SECONDS);
            try { assertThat(ready.status().code()).isEqualTo(200); } finally { ready.release(); }
        }
        CompletableFuture<io.netty.handler.codec.http.FullHttpResponse> recovered = directProbe(routes, session);
        assertThat(recovered.isDone()).isFalse();
        claim = awaitClaim(node); broker.complete(node, claim.getId(), validSample()); recovered.get(5,TimeUnit.SECONDS).release();
    }

    @Test void omittedOperationalServicesNeverPretendToBeInitializedOrReturnLocalSamples() throws Exception {
        try (CenterHttpServer focused = new CenterHttpServer(accounts, sessions,
                new CenterStaticAssets(getClass().getClassLoader(), "web"), Collections::emptyList)) {
            focused.start(new InetSocketAddress("127.0.0.1",0));
            String url = "http://127.0.0.1:" + focused.port();
            assertThat(call(url,"GET", "/api/nodes",null,reader).status).isEqualTo(503);
            assertThat(call(url,"GET",host(node),null,reader).status).isEqualTo(503);
            assertThat(call(url,"POST","/api/admin/nodes/invitations",JSON.createObjectNode().put("name","X"),manager).status).isEqualTo(503);
            assertThat(call(url,"GET","/api/admin/nodes",null,manager).json.isArray()).isTrue();
        }
    }

    @Test void nonProbeInfrastructureErrorsRetainTheExistingHttpErrorContract() throws Exception {
        try (CenterHttpServer focused = new CenterHttpServer(accounts, sessions,
                new CenterStaticAssets(getClass().getClassLoader(), "web"), () -> { throw new RuntimeException("PRIVATE_FAILURE"); })) {
            focused.start(new InetSocketAddress("127.0.0.1",0));
            Reply failed = call("http://127.0.0.1:" + focused.port(),"GET","/api/admin/nodes",null,manager);
            assertThat(failed.status).isEqualTo(500);
            assertThat(failed.json.path("error").path("code").asText()).isEqualTo("INTERNAL_ERROR");
            assertThat(failed.json.toString()).doesNotContain("PRIVATE_FAILURE");
        }
    }

    @Test void httpIssuedInvitationExpiresExactlyAtTenMinutesAtThePinnedMachineEndpoint() throws Exception {
        TlsIdentity identity = TlsIdentity.loadOrCreate(root.resolve("machine-test-identity"));
        try (MachineControlServer machine = new MachineControlServer(identity, registration, broker);
             CenterHttpServer browser = new CenterHttpServer(accounts, sessions,
                     new CenterStaticAssets(getClass().getClassLoader(), "web"), Collections::emptyList, "",
                     new CenterNodeManagement(accounts, registration, identity.fingerprint(), now::get), registration,
                     new CenterHostProbes(accounts, registration, broker, now::get))) {
            machine.start(new InetSocketAddress("127.0.0.1",0)); browser.start(new InetSocketAddress("127.0.0.1",0));
            String url = "http://127.0.0.1:" + browser.port();
            Reply invitation = call(url,"POST","/api/admin/nodes/invitations",JSON.createObjectNode().put("name","expiry"),manager);
            assertThat(invitation.status).isEqualTo(201);
            assertThat(Instant.parse(invitation.json.path("expiresAt").asText())).isEqualTo(now.get().plusSeconds(600));
            Reply download = call(url,"POST","/api/admin/nodes/" + invitation.json.path("nodeId").asText() + "/enrollment",
                    JSON.createObjectNode().put("centerUrl","https://127.0.0.1:" + machine.port())
                            .put("code",invitation.json.path("code").asText()),manager);
            assertThat(download.status).isEqualTo(200);
            Path config = root.resolve("expired-enrollment.json"); java.nio.file.Files.write(config,download.body);
            now.set(now.get().plusSeconds(600));
            assertThatThrownBy(() -> com.hrtoolkit.console.bootstrap.NodeRuntime.start(config)).isInstanceOf(java.io.IOException.class);
            for (NodeInventoryEntry entry : registration.listInventory()) if (entry.getNodeId().equals(invitation.json.path("nodeId").asText())) {
                assertThat(entry.getLifecycle()).isEqualTo(NodeLifecycle.PENDING); assertThat(entry.getLastSeenAt()).isNull();
            }
        }
    }

    CompletableFuture<io.netty.handler.codec.http.FullHttpResponse> directProbe(CenterRoutes routes, CenterSessionService.Session session) {
        io.netty.handler.codec.http.FullHttpRequest request = new io.netty.handler.codec.http.DefaultFullHttpRequest(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1, io.netty.handler.codec.http.HttpMethod.GET, host(node));
        request.headers().set("Host","localhost").set("Cookie",CenterRoutes.SESSION_COOKIE + "=" + session.getToken());
        try { return routes.handleAsync(request,Runnable::run); } finally { request.release(); }
    }

    String online(String name) throws Exception {
        Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(10));
        registration.pair(invitation.getNodeId(), invitation.getCode()); registration.recordHeartbeat(invitation.getNodeId());
        return invitation.getNodeId();
    }
    String ready(String username, Set<String> nodes, Set<String> features) {
        String id = accounts.createOperator(admin, username, "fixture-initial", nodes, features).getId();
        accounts.changeLoginPassword(id, "fixture-initial", PASSWORD); accounts.setSecondaryPassword(id, PASSWORD, "fixture-secondary"); return id;
    }
    CompletableFuture<Reply> sample(Reply session, String id) {
        return CompletableFuture.supplyAsync(() -> {
            try { return call(origin, "GET", host(id), null, session); }
            catch (Exception failure) { throw new CompletionException(failure); }
        }, clients);
    }
    NodeProbeBroker.Request awaitClaim(String id) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        do { Optional<NodeProbeBroker.Request> request = broker.poll(id); if (request.isPresent()) return request.get(); Thread.sleep(5); }
        while (System.nanoTime() < deadline);
        throw new AssertionError("browser did not admit host probe for " + id + " within 5 seconds");
    }
    static String host(String id) { return "/api/nodes/" + id + "/host-environment"; }
    static String repeat(char c, int count) { char[] value = new char[count]; Arrays.fill(value,c); return new String(value); }
    static ObjectNode validSample() {
        ObjectNode data = JSON.createObjectNode().put("collectedAt", Instant.now().toString());
        data.putObject("system").put("hostname", "fixture"); data.putObject("hardware").put("cpuCores",4);
        data.putObject("javaRuntime").put("version","1.8"); return data;
    }
}
