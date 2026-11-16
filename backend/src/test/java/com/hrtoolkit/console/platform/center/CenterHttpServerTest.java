package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import static org.assertj.core.api.Assertions.*;

class CenterHttpServerTest {
    private static final String INITIAL = "fixture-initial-123";
    private static final String CHANGED = "fixture-changed-456";
    private static final String SECONDARY = "fixture-secondary-789";
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;
    private ToolkitDatabase db;
    private AccountService accounts;
    private CenterSessionService sessions;
    private CenterHttpServer server;
    private String admin;
    private String origin;
    private URLClassLoader resourceLoader;
    private final List<String> threads = new CopyOnWriteArrayList<>();
    private final List<CenterNodeDirectory.Node> nodes = new CopyOnWriteArrayList<>();
    private final java.util.concurrent.atomic.AtomicReference<Runnable> afterCommittedPasswordChange = new java.util.concurrent.atomic.AtomicReference<>();

    @BeforeEach void start() throws Exception {
        db = new ToolkitDatabase(directory);
        db.transaction(c -> {
            try (java.sql.Statement s = c.createStatement()) {
                s.executeUpdate("INSERT INTO nodes(id,display_name) VALUES ('node-a','Server A'),('node-b','Server B')");
            }
            return null;
        });
        JdbcAccountRepository jdbc = new JdbcAccountRepository(db);
        accounts = new AccountService(new AccountRepository() {
            @Override public <T> T transact(Function<Session, T> work) {
                threads.add(Thread.currentThread().getName());
                T result = jdbc.transact(work);
                if (result instanceof Long) {
                    Runnable afterCommit = afterCommittedPasswordChange.getAndSet(null);
                    if (afterCommit != null) afterCommit.run();
                }
                return result;
            }
        }, new SecretHasher(), id -> {});
        admin = accounts.initializeAdministrator("administrator", INITIAL).getId();
        sessions = CenterSessionService.accountBacked(accounts, Duration.ofMinutes(20), Instant::now);
        nodes.add(new CenterNodeDirectory.Node("node-a", "Server A"));
        nodes.add(new CenterNodeDirectory.Node("node-b", "Server B"));
        Path project = java.nio.file.Paths.get(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        while (project != null && !java.nio.file.Files.isDirectory(project.resolve("backend/src/test/resources"))) project = project.getParent();
        assertThat(project).as("project test resource directory").isNotNull();
        resourceLoader = new URLClassLoader(new URL[] {project.resolve("backend/src/test/resources").toUri().toURL()}, getClass().getClassLoader());
        server = new CenterHttpServer(accounts, sessions,
                new CenterStaticAssets(resourceLoader, "center-http-web"), () -> {
                    threads.add(Thread.currentThread().getName());
                    return new ArrayList<>(nodes);
                }, "", com.hrtoolkit.console.platform.security.RuntimeEdition.MAINTENANCE);
        server.start(new InetSocketAddress("127.0.0.1", 0));
        origin = "http://127.0.0.1:" + server.port();
        threads.clear();
    }

    @AfterEach void stop() throws Exception {
        if (server != null) server.close();
        if (resourceLoader != null) resourceLoader.close();
        if (db != null) db.close();
    }

    @Test void streamsBinaryUploadsInBoundedBatchesWithoutChangingBytes() throws Exception {
        server.close();
        byte[] body = new byte[300 * 1024 + 17];
        Random random = new Random(713);
        for (int i = 0; i < body.length; i++) body[i] = (byte) ('a' + random.nextInt(26));
        ByteArrayOutputStream delivered = new ByteArrayOutputStream();
        List<Integer> writes = new CopyOnWriteArrayList<>();
        java.util.concurrent.CountDownLatch interrupted = new java.util.concurrent.CountDownLatch(1);
        CenterRoutes.BrowserExtension extension = new CenterRoutes.BrowserExtension() {
            @Override public String allowedMethod(String path) { return streamsRequest(path) ? "POST" : null; }
            @Override public boolean streamsRequest(String path) { return "/api/test-upload".equals(path); }
            @Override public io.netty.handler.codec.http.FullHttpResponse handle(String path,
                    io.netty.handler.codec.http.FullHttpRequest request, CenterSessionService.Session session,
                    JsonNode json, PersonalUnlockService unlocks) {
                throw new AssertionError("binary upload was aggregated as JSON");
            }
            @Override public CenterRoutes.StreamUpload openUpload(String path,
                    io.netty.handler.codec.http.HttpRequest request, CenterSessionService.Session session,
                    PersonalUnlockService unlocks, java.util.function.BooleanSupplier connected) {
                return new CenterRoutes.StreamUpload() {
                    private boolean finished;
                    @Override public void write(byte[] bytes) {
                        assertThat(connected.getAsBoolean()).isTrue();
                        delivered.write(bytes, 0, bytes.length);
                        writes.add(bytes.length);
                    }
                    @Override public io.netty.handler.codec.http.FullHttpResponse finish() {
                        finished = true;
                        return new io.netty.handler.codec.http.DefaultFullHttpResponse(
                                io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                                io.netty.handler.codec.http.HttpResponseStatus.CREATED);
                    }
                    @Override public void close() {
                        if (!finished) interrupted.countDown();
                    }
                };
            }
        };
        server = new CenterHttpServer(accounts, sessions, new CenterStaticAssets(resourceLoader, "center-http-web"),
                () -> new ArrayList<>(nodes), "", null, null, null,
                com.hrtoolkit.console.platform.security.RuntimeEdition.MAINTENANCE, extension);
        server.start(new InetSocketAddress("127.0.0.1", 0));
        origin = "http://127.0.0.1:" + server.port();
        readyAdmin();
        Reply operator = login("administrator", CHANGED);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(10000);
            String request = "POST /api/test-upload HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                    + "\r\nCookie: " + operator.cookie.split(";", 2)[0]
                    + "\r\nX-CSRF-Token: " + operator.json().path("csrfToken").asText()
                    + "\r\nContent-Length: " + body.length
                    + "\r\nContent-Type: application/octet-stream\r\nExpect: 100-continue\r\n\r\n";
            OutputStream output = socket.getOutputStream();
            output.write(request.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            BufferedReader response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            assertThat(response.readLine()).startsWith("HTTP/1.1 100");
            output.write(body, 0, 1024);
            output.flush();
        }
        assertThat(interrupted.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(writes).isEmpty();
        Reply reply = call("POST", "/api/test-upload", new String(body, StandardCharsets.US_ASCII), operator,
                headers("Content-Type", "application/octet-stream"), true);
        assertThat(reply.status).isEqualTo(201);
        assertThat(delivered.toByteArray()).containsExactly(body);
        assertThat(writes).hasSize(3).allMatch(size -> size > 0 && size <= 136 * 1024);
    }

    @Test void featureEditsWaitForNextLoginAndPreserveExistingWindowUnlock() throws Exception {
        readyAdmin();
        AccountView operator = readyOperator("alice", "db.debug");
        Reply manager = login("administrator", CHANGED);
        Reply oldDevice = login("alice", CHANGED);
        String token = unlock(oldDevice, "window-a", SECONDARY).json().path("unlockToken").asText();
        assertThat(post("/api/admin/accounts/" + operator.getId() + "/grants",
                "{\"nodeIds\":[\"node-a\"],\"features\":[\"logs.read\"]}", manager).status).isEqualTo(204);
        assertThat(get("/api/bootstrap", oldDevice).json().path("account").path("features").toString())
                .isEqualTo("[\"db.debug\"]");
        assertThat(unlockStatus(oldDevice, "window-a", token).json().path("unlocked").asBoolean()).isTrue();
        Reply newDevice = login("alice", CHANGED);
        assertThat(newDevice.cookie).isNotEqualTo(oldDevice.cookie);
        assertThat(get("/api/bootstrap", newDevice).json().path("account").path("features").toString())
                .isEqualTo("[\"logs.read\"]");
        assertThat(unlock(newDevice, "new-window", SECONDARY).status).isEqualTo(403);
        assertThat(get("/api/bootstrap", oldDevice).json().path("authenticated").asBoolean()).isTrue();
    }

    @Test void nodeScopeChangesAreLiveForOldSessionFeaturesAndInvalidateItsWindowGrant() throws Exception {
        readyAdmin();
        AccountView operator = readyOperator("alice", "db.debug");
        Reply manager = login("administrator", CHANGED);
        Reply oldDevice = login("alice", CHANGED);
        String token = unlock(oldDevice, "window-a", SECONDARY).json().path("unlockToken").asText();
        assertThat(post("/api/admin/accounts/" + operator.getId() + "/grants",
                "{\"nodeIds\":[\"node-b\"],\"features\":[]}", manager).status).isEqualTo(204);
        JsonNode account = get("/api/bootstrap", oldDevice).json().path("account");
        assertThat(account.path("nodeIds").toString()).isEqualTo("[\"node-b\"]");
        assertThat(account.path("features").toString()).isEqualTo("[\"db.debug\"]");
        assertThat(unlockStatus(oldDevice, "window-a", token).json().path("unlocked").asBoolean()).isFalse();
        assertThat(unlock(oldDevice, "window-b", SECONDARY).status).isEqualTo(200);
    }

    @Test void browserBodiesAndHeadersCannotForgeLoginFeatureSnapshotOrRevision() throws Exception {
        readyAdmin();
        readyOperator("zero");
        Reply zero = login("zero", CHANGED);
        Map<String,String> forged = headers("X-Account-Id", admin);
        forged.put("X-Features", "db.debug"); forged.put("X-Login-Revision", "999999");
        Reply bootstrap = call("GET", "/api/bootstrap", null, zero, forged, true);
        assertThat(bootstrap.json().path("account").path("features").size()).isZero();
        String unlockBody = "{\"windowId\":\"window-a\",\"password\":\"" + SECONDARY + "\"}";
        assertThat(call("POST", "/api/security/unlock", unlockBody, zero, forged, true).status).isEqualTo(403);
        for (String field : Arrays.asList("features", "authorization", "loginRevision", "accountId")) {
            assertThat(post("/api/security/unlock", unlockBody.replace("{", "{\"" + field + "\":\"forged\","), zero).status)
                    .isEqualTo(400);
        }
        assertThat(post("/api/auth/login", "{\"username\":\"zero\",\"password\":\"" + CHANGED
                + "\",\"features\":[\"db.debug\"]}", null).status).isEqualTo(400);
    }

    @Test void administratorHasNoOperatorResetApi() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        assertThat(post("/api/admin/accounts/" + admin + "/reset-login-password",
                "{\"initialPassword\":\"" + INITIAL + "\"}", manager).status).isEqualTo(400);
        assertThat(post("/api/admin/accounts/" + admin + "/reset-secondary-password", "{}", manager).status).isEqualTo(400);
        assertThat(login("administrator", CHANGED).status).isEqualTo(200);
        assertThat(accounts.verifySecondary(admin, SECONDARY)).isTrue();
    }

    @Test void bootstrapAndFirstLoginFollowAccountFlagsWithoutLeakingCredentials() throws Exception {
        Reply anonymous = get("/api/bootstrap", null);
        assertThat(anonymous.json().path("authenticated").asBoolean()).isFalse();
        assertThat(anonymous.body).doesNotContain("administrator", "csrfToken");
        Reply login = login("administrator", INITIAL);
        assertThat(login.status).isEqualTo(200);
        assertThat(login.cookie).contains("HttpOnly", "SameSite=Lax", "Path=/").doesNotContain("Secure");
        JsonNode body = login.json();
        assertThat(body.path("username").asText()).isEqualTo("administrator");
        assertThat(body.path("role").asText()).isEqualTo("ADMINISTRATOR");
        assertThat(body.path("loginResetRequired").asBoolean()).isTrue();
        assertThat(body.path("secondaryResetRequired").asBoolean()).isTrue();
        assertThat(body.path("csrfToken").asText()).isNotEmpty();
        assertThat(get("/api/admin/accounts", login).status).isEqualTo(403);
        assertThat(body.path("runtimeRole").asText()).isEqualTo("CENTER");
        assertThat(body.path("initializationState").asText()).isEqualTo("READY");
        assertThat(post("/api/account/setup-secondary", "{\"loginPassword\":\"" + INITIAL
                + "\",\"secondaryPassword\":\"" + SECONDARY + "\"}", login).status).isEqualTo(409);
        assertThat(post("/api/account/change-password", "{\"currentPassword\":\"" + INITIAL
                + "\",\"newPassword\":\"" + CHANGED + "\"}", login).status).isEqualTo(204);
        assertThat(post("/api/account/setup-secondary", "{\"loginPassword\":\"" + CHANGED
                + "\",\"secondaryPassword\":\"" + SECONDARY + "\"}", login).status).isEqualTo(204);
        JsonNode ready = get("/api/bootstrap", login).json();
        assertThat(ready.path("loginResetRequired").asBoolean()).isFalse();
        assertThat(ready.path("secondaryResetRequired").asBoolean()).isFalse();
        assertThat(ready.path("account").path("id").asText()).isEqualTo(admin);
        assertNoSecrets(get("/api/bootstrap", login));
    }

    @Test void logoutRequiresCsrfAndOnlyEndsTheCurrentDeviceSession() throws Exception {
        readyAdmin();
        Reply one = login("administrator", CHANGED);
        Reply two = login("administrator", CHANGED);
        assertThat(one.cookie).isNotEqualTo(two.cookie);
        assertThat(call("POST", "/api/auth/logout", "{}", one, Collections.emptyMap(), false).status).isEqualTo(403);
        assertThat(post("/api/auth/logout", "{}", one).status).isEqualTo(204);
        assertThat(get("/api/bootstrap", one).json().path("authenticated").asBoolean()).isFalse();
        assertThat(get("/api/bootstrap", two).json().path("authenticated").asBoolean()).isTrue();
        assertThat(get("/api/admin/accounts", one).status).isEqualTo(401);
    }

    @Test void adminCrudUsesDirectoryAndRechecksAccountStateOnEveryRequest() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        assertThat(get("/api/admin/nodes", manager).json().get(0).path("name").asText()).isEqualTo("Server A");
        assertThat(post("/api/admin/accounts", createBody("alice", "node-a"), manager).status).isEqualTo(201);
        JsonNode list = get("/api/admin/accounts", manager).json();
        assertThat(list.size()).isEqualTo(2);
        JsonNode alice = list.get(1);
        assertThat(alice.path("displayName").asText()).isEqualTo("alice");
        String id = alice.path("id").asText();
        String base = "/api/admin/accounts/" + id;
        assertThat(post(base + "/grants", "{\"nodeIds\":[\"node-b\"],\"features\":[\"logs.read\"]}", manager).status).isEqualTo(204);
        assertThat(accounts.get(id).getNodeIds()).containsExactly("node-b");
        accounts.changeLoginPassword(id, INITIAL, CHANGED);
        accounts.setSecondaryPassword(id, CHANGED, SECONDARY);
        Reply operator = login("alice", CHANGED);
        assertThat(get("/api/admin/nodes", operator).status).isEqualTo(403);
        assertThat(get("/api/admin/accounts", operator).status).isEqualTo(403);
        assertThat(post(base + "/reset-login-password", "{\"initialPassword\":\"" + INITIAL + "\"}", manager).status).isEqualTo(204);
        assertThat(get("/api/bootstrap", operator).json().path("authenticated").asBoolean()).isFalse();
        assertThat(accounts.get(id).isLoginResetRequired()).isTrue();
        assertThat(accounts.get(id).isSecondaryResetRequired()).isFalse();
        assertThat(post(base + "/reset-secondary-password", "{}", manager).status).isEqualTo(204);
        assertThat(accounts.get(id).isSecondaryResetRequired()).isTrue();
        assertThat(post(base + "/disable", "{}", manager).status).isEqualTo(204);
        assertThat(get("/api/bootstrap", operator).json().path("authenticated").asBoolean()).isFalse();
        assertThat(post(base + "/enable", "{}", manager).status).isEqualTo(204);
        assertThat(get("/api/bootstrap", operator).json().path("authenticated").asBoolean()).isFalse();
        assertThat(post(base + "/delete", "{}", manager).status).isEqualTo(204);
        assertThat(accounts.get(id).getState()).isEqualTo(AccountState.DELETED);
        assertThat(post("/api/admin/accounts", createBody("ALICE", "node-a"), manager).status).isEqualTo(400);
        assertNoSecrets(get("/api/admin/accounts", manager));
    }

    @Test void createReturnsOnlyPublicAccountSnapshotForTheJsonClient() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        Reply created = post("/api/admin/accounts", createBody("alice", "node-a"), manager);
        assertThat(created.status).isEqualTo(201);
        assertThat(created.body).startsWith("{");
        assertThat(created.json().path("username").asText()).isEqualTo("alice");
        assertThat(created.json().path("role").asText()).isEqualTo("OPERATOR");
        assertThat(created.json().path("loginResetRequired").asBoolean()).isTrue();
        assertNoSecrets(created);
    }

    @Test void createPersistsFrontendDisplayNameAcrossCreateListAndBootstrap() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        String body = createBody("alice", "node-a").replace("{", "{\"displayName\":\"Alice Operations\",");
        Reply created = post("/api/admin/accounts", body, manager);
        assertThat(created.status).isEqualTo(201);
        assertThat(created.json().path("displayName").asText()).isEqualTo("Alice Operations");
        String id = created.json().path("id").asText();
        assertThat(accounts.get(id).getDisplayName()).isEqualTo("Alice Operations");
        assertThat(get("/api/admin/accounts", manager).json().get(1).path("displayName").asText()).isEqualTo("Alice Operations");
        Reply alice = login("alice", INITIAL);
        assertThat(get("/api/bootstrap", alice).json().path("account").path("displayName").asText()).isEqualTo("Alice Operations");
        assertNoSecrets(created);
    }

    @Test void unknownNodesAndRoleInjectionCannotCreateAccountsOrChangeGrants() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        assertThat(post("/api/admin/accounts", createBody("alice", "invented-node"), manager).status).isEqualTo(400);
        assertThat(post("/api/admin/accounts", createBody("alice", "node-a").replace("{", "{\"role\":\"ADMINISTRATOR\","), manager).status).isEqualTo(400);
        assertThat(post("/api/admin/accounts", createBody("alice", "node-a").replace("{", "{\"displayName\":123,"), manager).status).isEqualTo(400);
        assertThat(post("/api/admin/accounts", createBody("alice", "node-a"), manager).status).isEqualTo(201);
        String id = accounts.listAccounts(admin).get(1).getId();
        nodes.clear();
        assertThat(post("/api/admin/accounts/" + id + "/grants", "{\"nodeIds\":[\"node-a\"],\"features\":[]}", manager).status).isEqualTo(400);
        assertThat(accounts.get(id).getNodeIds()).containsExactly("node-a");
        assertThat(post("/api/admin/accounts/" + admin + "/delete", "{}", manager).status).isEqualTo(400);
    }

    @Test void originCsrfAndForwardedSchemeCannotBeSpoofed() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        assertThat(call("POST", "/api/auth/logout", "{}", manager,
                headers("Origin", "http://evil.example"), true).status).isEqualTo(403);
        Map<String,String> spoof = headers("Origin", origin.replace("http:", "https:"));
        spoof.put("X-Forwarded-Proto", "https");
        assertThat(call("POST", "/api/auth/logout", "{}", manager, spoof, true).status).isEqualTo(403);
        assertThat(call("POST", "/api/auth/login", credentials("administrator", CHANGED), null,
                headers("Sec-Fetch-Site", "cross-site"), true).status).isEqualTo(403);
        assertThat(call("POST", "/api/auth/logout", "{}", manager,
                headers("X-CSRF-Token", "incorrect"), true).status).isEqualTo(403);
        Reply forwarded = call("POST", "/api/auth/login", credentials("administrator", CHANGED), null,
                headers("X-Forwarded-Proto", "https"), true);
        assertThat(forwarded.cookie).doesNotContain("Secure");
        assertThat(get("/api/bootstrap", manager).json().path("authenticated").asBoolean()).isTrue();
    }

    @Test void boundedStrictJsonAndSanitizedErrors() throws Exception {
        assertThat(post("/api/auth/login", "{broken", null).status).isEqualTo(400);
        assertThat(post("/api/auth/login", "[]", null).status).isEqualTo(400);
        assertThat(post("/api/auth/login", credentials("administrator", INITIAL) + "{}", null).status).isEqualTo(400);
        assertThat(post("/api/auth/login", "{\"username\":\"administrator\",\"password\":123}", null).status).isEqualTo(400);
        assertThat(post("/api/auth/login", "{\"username\":\"administrator\",\"username\":\"other\",\"password\":\"x\"}", null).status).isEqualTo(400);
        Reply failed = login("administrator", "fixture-wrong-secret");
        assertThat(failed.status).isEqualTo(401);
        assertThat(failed.json().path("error").path("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(failed.body).doesNotContain("fixture-wrong-secret", "Exception", "jdbc:");
        String valid = credentials("administrator", INITIAL);
        char[] padding = new char[1024 * 1024 - valid.getBytes(StandardCharsets.UTF_8).length];
        Arrays.fill(padding, ' ');
        assertThat(post("/api/auth/login", valid + new String(padding), null).status).isEqualTo(200);
        Map<String,String> oversized = headers("Content-Length", Integer.toString(1024 * 1024 + 1));
        oversized.put("Content-Type", "application/json");
        Reply tooLarge = call("POST", "/api/auth/login", null, null, oversized, true);
        assertThat(tooLarge.status).isEqualTo(413);
        assertThat(tooLarge.body).startsWith("{");
        assertThat(tooLarge.json().path("error").path("code").asText()).isEqualTo("BODY_TOO_LARGE");
        assertThat(tooLarge.json().path("error").path("message").asText()).contains("1 MiB");
        oversized.put("Expect", "100-continue");
        Reply expectTooLarge = call("POST", "/api/auth/login", null, null, oversized, true);
        assertThat(expectTooLarge.status).isEqualTo(413);
        assertThat(expectTooLarge.json().path("error").path("code").asText()).isEqualTo("BODY_TOO_LARGE");
        assertThat(call("POST", "/api/auth/login", "{}", null,
                headers("Content-Type", "text/plain"), true).status).isEqualTo(415);
    }

    @Test void staticAssetsAreClasspathConfinedAndUnknownApisNeverFallThroughToSpa() throws Exception {
        assertThat(get("/", null).body).contains("center test shell", "<base href=\"/\"");
        assertThat(get("/admin/accounts", null).body).contains("center test shell");
        Reply asset = get("/assets/app.js", null);
        assertThat(asset.status).isEqualTo(200);
        assertThat(asset.type).contains("javascript");
        for (String path : Arrays.asList("/assets/missing.js", "/%2e%2e/pom.xml", "/assets/%2e%2e/index.html",
                "/%252e%252e/secret", "/assets%5capp.js", "/.git/config", "/api/unknown", "/api")) {
            assertThat(get(path, null).status).as(path).isIn(400, 404);
        }
        assertThat(call("POST", "/admin/accounts", "{}", null, Collections.emptyMap(), true).status).isEqualTo(405);
    }

    @Test void serverHasNoLocalBusinessOrMachineEndpointsEvenForAdministrator() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        for (String path : Arrays.asList("/api/host", "/api/metrics", "/api/files", "/api/terminal",
                "/api/database/terminal", "/api/redis/flush", "/api/node/register", "/api/machine/heartbeat")) {
            assertThat(get(path, manager).status).as(path).isEqualTo(404);
            assertThat(post(path, "{}", manager).status).as(path).isEqualTo(404);
        }
    }

    @Test void accountAndDirectoryCallsRunOutsideNettyIoThreads() throws Exception {
        readyAdmin();
        threads.clear();
        Reply manager = login("administrator", CHANGED);
        get("/api/bootstrap", manager);
        get("/api/admin/accounts", manager);
        get("/api/admin/nodes", manager);
        assertThat(threads).isNotEmpty().allSatisfy(name -> assertThat(name).startsWith("center-http-work-"));
    }

    @Test void passwordChangeRevokesOtherDevicesButKeepsCurrentSetupSession() throws Exception {
        Reply current = login("administrator", INITIAL);
        Reply other = login("administrator", INITIAL);
        assertThat(post("/api/account/change-password", "{\"currentPassword\":\"" + INITIAL
                + "\",\"newPassword\":\"" + CHANGED + "\"}", current).status).isEqualTo(204);
        assertThat(get("/api/bootstrap", current).json().path("authenticated").asBoolean()).isTrue();
        assertThat(get("/api/bootstrap", other).json().path("authenticated").asBoolean()).isFalse();
        assertThat(post("/api/account/setup-secondary", "{\"loginPassword\":\"" + CHANGED
                + "\",\"secondaryPassword\":\"" + SECONDARY + "\"}", current).status).isEqualTo(204);
    }

    @Test void revisionCheckedPasswordChangeRefreshesOnlyTheCurrentDevice() throws Exception {
        readyAdmin();
        readyOperator("alice", "db.debug");
        restartWithRevisionCheckedSessions();
        Reply current = login("alice", CHANGED);
        Reply other = login("alice", CHANGED);
        accounts.replaceGrants(admin, current.json().path("account").path("id").asText(), Collections.singleton("node-a"), Collections.emptySet());
        String grant = unlock(current, "window-a", SECONDARY).json().path("unlockToken").asText();
        assertThat(post("/api/account/change-password", "{\"currentPassword\":\"" + CHANGED
                + "\",\"newPassword\":\"" + INITIAL + "\"}", current).status).isEqualTo(204);
        assertThat(get("/api/bootstrap", current).json().path("authenticated").asBoolean()).isTrue();
        assertThat(get("/api/bootstrap", other).json().path("authenticated").asBoolean()).isFalse();
        assertThat(unlockStatus(current, "window-a", grant).json().path("unlocked").asBoolean()).isFalse();
        assertThat(get("/api/bootstrap", current).json().path("account").path("features").toString()).isEqualTo("[\"db.debug\"]");
        assertThat(login("alice", INITIAL).json().path("account").path("features").size()).isZero();
    }

    @Test void resetAfterPasswordChangeCommitCannotRefreshASessionUsingALaterRevision() throws Exception {
        readyAdmin();
        AccountView alice = readyOperator("alice", "db.debug");
        restartWithRevisionCheckedSessions();
        Reply current = login("alice", CHANGED);
        Reply other = login("alice", CHANGED);
        // Commit an actual independent reset after the self-change commits, before its revision returns.
        afterCommittedPasswordChange.set(() -> accounts.resetLoginPassword(admin, alice.getId(), CHANGED));
        Reply changed = post("/api/account/change-password", "{\"currentPassword\":\"" + CHANGED
                + "\",\"newPassword\":\"" + INITIAL + "\"}", current);
        assertThat(changed.status).isEqualTo(401);
        assertThat(changed.json().path("error").path("code").asText()).isEqualTo("SESSION_EXPIRED");
        assertThat(changed.cookie).contains("Max-Age=0");
        assertThat(get("/api/bootstrap", current).json().path("authenticated").asBoolean()).isFalse();
        assertThat(get("/api/bootstrap", other).json().path("authenticated").asBoolean()).isFalse();
        assertThat(accounts.authenticate("alice", CHANGED).isLoginResetRequired()).isTrue();
    }

    private void restartWithRevisionCheckedSessions() throws Exception {
        server.close();
        sessions = CenterSessionService.accountBacked(accounts, Duration.ofMinutes(20), Instant::now);
        server = new CenterHttpServer(accounts, sessions, new CenterStaticAssets(resourceLoader, "center-http-web"),
                () -> new ArrayList<>(nodes), "", com.hrtoolkit.console.platform.security.RuntimeEdition.MAINTENANCE);
        server.start(new InetSocketAddress("127.0.0.1", 0));
        origin = "http://127.0.0.1:" + server.port();
    }

    @Test void personalUnlockIsBoundToEachWindowAndDeviceAndLockOnlyRevokesItsWindow() throws Exception {
        readyAdmin();
        readyOperator("alice", "db.debug");
        Reply one = login("alice", CHANGED);
        Reply two = login("alice", CHANGED);
        Reply a = unlock(one, "window-a", SECONDARY);
        assertThat(a.status).isEqualTo(200);
        assertThat(a.json().path("unlocked").asBoolean()).isTrue();
        String tokenA = a.json().path("unlockToken").asText();
        assertThat(tokenA).hasSize(43);
        assertThat(a.body).doesNotContain(SECONDARY, CHANGED, "accountId", "sessionToken");
        assertThat(unlockStatus(one, "window-a", tokenA).json().path("unlocked").asBoolean()).isTrue();
        assertThat(unlockStatus(one, "window-b", tokenA).json().path("unlocked").asBoolean()).isFalse();
        assertThat(unlockStatus(two, "window-a", tokenA).json().path("unlocked").asBoolean()).isFalse();
        String tokenB = unlock(one, "window-b", SECONDARY).json().path("unlockToken").asText();
        String tokenTwo = unlock(two, "window-a", SECONDARY).json().path("unlockToken").asText();
        assertThat(tokenA).isNotEqualTo(tokenB).isNotEqualTo(tokenTwo);
        assertThat(post("/api/security/lock", "{\"windowId\":\"window-a\"}", one).status).isEqualTo(204);
        assertThat(unlockStatus(one, "window-a", tokenA).json().path("unlocked").asBoolean()).isFalse();
        assertThat(unlockStatus(one, "window-b", tokenB).json().path("unlocked").asBoolean()).isTrue();
        assertThat(unlockStatus(two, "window-a", tokenTwo).json().path("unlocked").asBoolean()).isTrue();
        assertThat(post("/api/auth/logout", "{}", one).status).isEqualTo(204);
        assertThat(unlockStatus(one, "window-b", tokenB).status).isEqualTo(401);
        assertThat(unlockStatus(two, "window-a", tokenTwo).json().path("unlocked").asBoolean()).isTrue();
        assertThat(get("/api/bootstrap", two).body).doesNotContain(tokenA, tokenB, tokenTwo, "unlockToken", "unlocked");
        assertThat(get("/api/database/terminal", two).status).isEqualTo(404);
    }

    @Test void administratorAndZeroOrReadOnlyGrantsCannotUnlockBusiness() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        assertThat(unlock(manager, "admin-window", SECONDARY).status).isEqualTo(403);
        readyOperator("zero");
        readyOperator("reader", "host.read", "metrics.read", "logs.read");
        readyOperator("writer", "db.debug");
        assertThat(unlock(login("zero", CHANGED), "zero-window", SECONDARY).status).isEqualTo(403);
        assertThat(unlock(login("reader", CHANGED), "read-window", SECONDARY).status).isEqualTo(403);
        assertThat(unlock(login("writer", CHANGED), "write-window", "fixture-wrong-secondary").status).isEqualTo(403);
        assertThat(unlock(null, "anonymous-window", SECONDARY).status).isEqualTo(401);
    }

    @Test void personalUnlockEnforcesCsrfOriginAndRejectsBrowserActorAndMalformedWindows() throws Exception {
        readyAdmin();
        readyOperator("alice", "db.debug");
        Reply alice = login("alice", CHANGED);
        String body = "{\"windowId\":\"window-a\",\"password\":\"" + SECONDARY + "\"}";
        assertThat(call("POST", "/api/security/unlock", body, alice, Collections.emptyMap(), false).status).isEqualTo(403);
        assertThat(call("POST", "/api/security/unlock", body, alice, headers("Origin", "http://evil.example"), true).status).isEqualTo(403);
        assertThat(post("/api/security/unlock", body.replace("{", "{\"accountId\":\"" + admin + "\","), alice).status).isEqualTo(400);
        assertThat(unlock(alice, "", SECONDARY).status).isEqualTo(400);
        assertThat(get("/api/security/unlock", alice).status).isEqualTo(400);
        assertThat(get("/api/security/unlock?windowId=a&windowId=b", alice).status).isEqualTo(400);
        Reply grant = unlock(alice, "window-a", SECONDARY);
        assertThat(grant.status).isEqualTo(200);
        String token = grant.json().path("unlockToken").asText();
        assertThat(call("POST", "/api/security/lock", "{\"windowId\":\"window-a\"}", alice, Collections.emptyMap(), false).status).isEqualTo(403);
        assertThat(unlockStatus(alice, "window-a", token).json().path("unlocked").asBoolean()).isTrue();
        assertThat(unlockStatus(alice, "window-a", "incorrect-token").json().path("unlocked").asBoolean()).isFalse();
    }

    @Test void secondaryResetAndLoginResetInvalidatePersonalGrantsAndSessionsIndependently() throws Exception {
        readyAdmin();
        AccountView operator = readyOperator("alice", "db.debug");
        Reply manager = login("administrator", CHANGED);
        Reply alice = login("alice", CHANGED);
        String token = unlock(alice, "window-a", SECONDARY).json().path("unlockToken").asText();
        String base = "/api/admin/accounts/" + operator.getId();
        assertThat(post(base + "/reset-secondary-password", "{}", manager).status).isEqualTo(204);
        assertThat(unlockStatus(alice, "window-a", token).json().path("unlocked").asBoolean()).isFalse();
        assertThat(unlock(alice, "window-a", SECONDARY).status).isEqualTo(403);
        assertThat(post("/api/account/setup-secondary", "{\"loginPassword\":\"" + CHANGED
                + "\",\"secondaryPassword\":\"" + SECONDARY + "\"}", alice).status).isEqualTo(204);
        assertThat(unlockStatus(alice, "window-a", token).json().path("unlocked").asBoolean()).isFalse();
        Reply fresh = unlock(alice, "window-a", SECONDARY);
        assertThat(fresh.status).isEqualTo(200);
        assertThat(post(base + "/reset-login-password", "{\"initialPassword\":\"" + INITIAL + "\"}", manager).status).isEqualTo(204);
        assertThat(unlockStatus(alice, "window-a", fresh.json().path("unlockToken").asText()).status).isEqualTo(401);
    }

    @Test void personalGrantSurvivesFeatureEditButNotRemovedNodeAndNeverUnlocksAnotherAccount() throws Exception {
        readyAdmin();
        AccountView operator = readyOperator("alice", "db.debug");
        readyOperator("bob", "db.debug");
        Reply manager = login("administrator", CHANGED);
        Reply alice = login("alice", CHANGED);
        Reply bob = login("bob", CHANGED);
        String token = unlock(alice, "window-a", SECONDARY).json().path("unlockToken").asText();
        assertThat(unlockStatus(bob, "window-a", token).json().path("unlocked").asBoolean()).isFalse();
        String grants = "/api/admin/accounts/" + operator.getId() + "/grants";
        assertThat(post(grants, "{\"nodeIds\":[\"node-a\"],\"features\":[\"logs.read\"]}", manager).status).isEqualTo(204);
        assertThat(unlockStatus(alice, "window-a", token).json().path("unlocked").asBoolean()).isTrue();
        assertThat(unlock(alice, "window-b", SECONDARY).status).isEqualTo(200);
        assertThat(post(grants, "{\"nodeIds\":[\"node-a\"],\"features\":[\"db.debug\"]}", manager).status).isEqualTo(204);
        assertThat(unlockStatus(alice, "window-a", token).json().path("unlocked").asBoolean()).isTrue();
        String fresh = unlock(alice, "window-a", SECONDARY).json().path("unlockToken").asText();
        nodes.clear();
        assertThat(unlockStatus(alice, "window-a", fresh).json().path("unlocked").asBoolean()).isFalse();
        assertThat(unlock(alice, "window-a", SECONDARY).status).isEqualTo(403);
    }

    private AccountView readyOperator(String username, String... features) {
        AccountView account = accounts.createOperator(admin, username, INITIAL,
                new HashSet<>(Collections.singleton("node-a")), new HashSet<>(Arrays.asList(features)));
        accounts.changeLoginPassword(account.getId(), INITIAL, CHANGED);
        accounts.setSecondaryPassword(account.getId(), CHANGED, SECONDARY);
        return account;
    }

    private Reply unlock(Reply session, String window, String password) throws Exception {
        return post("/api/security/unlock", "{\"windowId\":\"" + window + "\",\"password\":\"" + password + "\"}", session);
    }

    private Reply unlockStatus(Reply session, String window, String token) throws Exception {
        return call("GET", "/api/security/unlock?windowId=" + URLEncoder.encode(window, "UTF-8"), null,
                session, headers("X-Unlock-Token", token), true);
    }

    @Test void deploymentPrefixConfinesApiAssetsAndSessionCookies() throws Exception {
        server.close();
        server = new CenterHttpServer(accounts, sessions, new CenterStaticAssets(resourceLoader, "center-http-web"),
                () -> new ArrayList<>(nodes), "/hr-toolkit");
        server.start(new InetSocketAddress("127.0.0.1", 0));
        assertThat(get("/", null).status).isEqualTo(404);
        assertThat(get("/api/bootstrap", null).status).isEqualTo(404);
        assertThat(get("/hr-toolkitev/api/bootstrap", null).status).isEqualTo(404);
        assertThat(get("/hr-toolkit", null).status).isEqualTo(308);
        Reply index = get("/hr-toolkit/", null);
        assertThat(index.status).isEqualTo(200);
        assertThat(index.body).contains("center test shell", "<base href=\"/hr-toolkit/\"")
                .doesNotContain("<base href=\"/\"");
        assertThat(Integer.parseInt(index.headers.get("Content-Length")))
                .isEqualTo(index.body.getBytes(StandardCharsets.UTF_8).length);
        Reply indexHead = call("HEAD", "/hr-toolkit/", null, null, Collections.emptyMap(), true);
        assertThat(indexHead.status).isEqualTo(200);
        assertThat(indexHead.body).isEmpty();
        assertThat(indexHead.headers.get("Content-Length")).isEqualTo(index.headers.get("Content-Length"));
        assertThat(get("/hr-toolkit/index.html", null).body).isEqualTo(index.body);
        assertThat(get("/hr-toolkit/admin/accounts", null).body).isEqualTo(index.body);
        assertThat(get("/hr-toolkit/assets/app.js", null).status).isEqualTo(200);
        Reply head = call("HEAD", "/hr-toolkit/assets/app.js", null, null, Collections.emptyMap(), true);
        assertThat(head.status).isEqualTo(200);
        assertThat(head.body).isEmpty();
        assertThat(Integer.parseInt(head.headers.get("Content-Length"))).isGreaterThan(0);
        Reply login = post("/hr-toolkit/api/auth/login", credentials("administrator", INITIAL), null);
        assertThat(login.status).isEqualTo(200);
        assertThat(login.cookie).contains("Path=/hr-toolkit/");
        assertThat(get("/hr-toolkit/api/bootstrap", login).json().path("account").path("id").asText()).isEqualTo(admin);
        Reply logout = post("/hr-toolkit/api/auth/logout", "{}", login);
        assertThat(logout.cookie).contains("Path=/hr-toolkit/", "Max-Age=0");
    }

    @Test void emptyTrustedDirectoryIsReturnedAsEmptyAndCannotGrantBrowserNodes() throws Exception {
        readyAdmin();
        Reply manager = login("administrator", CHANGED);
        nodes.clear();
        assertThat(get("/api/admin/nodes", manager).json().size()).isZero();
        Reply invalid = post("/api/admin/accounts", createBody("alice", "node-a"), manager);
        assertThat(invalid.status).isEqualTo(400);
        assertThat(invalid.json().path("error").path("message").asText()).contains("服务器");
        assertThat(accounts.listAccounts(admin)).hasSize(1);
    }

    @Test void listenerRejectsNonLoopbackAndAwaitCloseReturnsOnShutdown() throws Exception {
        CenterHttpServer invalid = new CenterHttpServer(accounts, sessions,
                new CenterStaticAssets(resourceLoader, "center-http-web"), () -> new ArrayList<>(nodes));
        try {
            assertThatThrownBy(() -> invalid.start(new InetSocketAddress("0.0.0.0", 0))).isInstanceOf(IllegalArgumentException.class);
        } finally { invalid.close(); }
        java.util.concurrent.ExecutorService wait = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<?> stopped = wait.submit(() -> {
                try { server.awaitClose(); } catch (InterruptedException interrupted) { throw new RuntimeException(interrupted); }
            });
            assertThat(stopped.isDone()).isFalse();
            assertThatThrownBy(() -> stopped.get(100, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            server.close();
            stopped.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally { wait.shutdownNow(); }
    }

    private void readyAdmin() {
        accounts.changeLoginPassword(admin, INITIAL, CHANGED);
        accounts.setSecondaryPassword(admin, CHANGED, SECONDARY);
    }
    private Reply login(String username, String password) throws Exception {
        return post("/api/auth/login", credentials(username, password), null);
    }
    private static String credentials(String name, String password) throws Exception {
        return JSON.writeValueAsString(new LinkedHashMap<String,String>() {{ put("username", name); put("password", password); }});
    }
    private static String createBody(String name, String node) {
        return "{\"username\":\"" + name + "\",\"initialPassword\":\"" + INITIAL
                + "\",\"nodeIds\":[\"" + node + "\"],\"features\":[]}";
    }
    private Reply get(String path, Reply session) throws Exception {
        return call("GET", path, null, session, Collections.emptyMap(), true);
    }
    private Reply post(String path, String body, Reply session) throws Exception {
        return call("POST", path, body, session, Collections.emptyMap(), true);
    }
    private static Map<String,String> headers(String name, String value) {
        Map<String,String> result = new HashMap<>(); result.put(name, value); return result;
    }
    private Reply call(String method, String path, String body, Reply session, Map<String,String> extra, boolean csrf) throws Exception {
        Map<String,String> headers = new LinkedHashMap<>();
        headers.put("Host", "127.0.0.1:" + server.port());
        headers.put("Connection", "close");
        if (session != null) {
            assertThat(session.cookie).as("successful login must issue a session cookie").isNotNull();
            headers.put("Cookie", session.cookie.split(";", 2)[0]);
            if (csrf) headers.put("X-CSRF-Token", session.json().path("csrfToken").asText());
        }
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        if (body != null) headers.put("Content-Type", "application/json");
        headers.put("Content-Length", Integer.toString(payload.length));
        headers.putAll(extra);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", server.port()), 5000);
            socket.setSoTimeout(10000);
            StringBuilder head = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            headers.forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
            OutputStream request = socket.getOutputStream();
            request.write(head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
            request.write(payload); request.flush();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream stream = socket.getInputStream()) {
                byte[] buffer = new byte[4096]; int read;
                while ((read = stream.read(buffer)) != -1) out.write(buffer, 0, read);
            }
            String wire = new String(out.toByteArray(), StandardCharsets.UTF_8);
            int separator = wire.indexOf("\r\n\r\n");
            assertThat(separator).as("complete HTTP response headers").isGreaterThan(0);
            String[] lines = wire.substring(0, separator).split("\r\n");
            Map<String,String> responseHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                responseHeaders.put(lines[i].substring(0, colon), lines[i].substring(colon + 1).trim());
            }
            return new Reply(Integer.parseInt(lines[0].split(" ")[1]), wire.substring(separator + 4),
                    responseHeaders.get("Set-Cookie"), responseHeaders.get("Content-Type"), responseHeaders);
        }
    }
    private static void assertNoSecrets(Reply reply) {
        assertThat(reply.body).doesNotContain(INITIAL, CHANGED, SECONDARY, "passwordHash", "salt", "iterations", "jdbc:");
    }
    private static final class Reply {
        final int status; final String body; final String cookie; final String type; final Map<String,String> headers;
        Reply(int status, String body, String cookie, String type, Map<String,String> headers) {
            this.status=status; this.body=body; this.cookie=cookie; this.type=type; this.headers=headers;
        }
        JsonNode json() throws Exception { return JSON.readTree(body); }
    }
}
