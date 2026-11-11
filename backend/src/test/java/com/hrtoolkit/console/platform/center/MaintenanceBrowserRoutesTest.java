package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.EntryTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
import static org.assertj.core.api.Assertions.assertThat;

class MaintenanceBrowserRoutesTest {
    private static final String INITIAL = "fixture-initial-123";
    private static final String LOGIN = "fixture-changed-456";
    private static final String SECONDARY = "fixture-secondary-789";
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;
    private ToolkitDatabase database;
    private AccountService accounts;
    private NodeRegistrationService registration;
    private MaintenanceTargets targets;
    private CenterSessionService sessions;
    private CenterSessionService.Session owner;
    private PersonalUnlockService unlocks;
    private MaintenanceBrowserRoutes routes;
    private String admin;
    private String entry;
    private String executor;
    private String base;
    private final AtomicBoolean windowOpen = new AtomicBoolean(true);
    private final AtomicInteger activity = new AtomicInteger();

    @BeforeEach void setup() throws Exception {
        database = MaintenanceDatabase.open(directory);
        registration = new NodeRegistrationService(database);
        entry = pair("entry");
        executor = pair("executor");
        base = "/api/maintenance/nodes/" + entry;
        targets = new MaintenanceTargets(database);
        publishExecution(0);
        publishEntry(0, 1);
        JdbcAccountRepository repository = new JdbcAccountRepository(database);
        accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
        admin = accounts.initializeAdministrator("administrator", INITIAL).getId();
        accounts.changeLoginPassword(admin, INITIAL, LOGIN);
        accounts.setSecondaryPassword(admin, LOGIN, SECONDARY);
        sessions = CenterSessionService.accountBacked(accounts, Duration.ofMinutes(20), Instant::now);
        owner = operator("owner");
        unlocks = new PersonalUnlockService(accounts, sessions, Duration.ofMinutes(2), 4, 8, Instant::now);
        routes = new MaintenanceBrowserRoutes(database, accounts, repository, windowOpen::get, activity::incrementAndGet);
    }

    @AfterEach void close() throws Exception {
        if (database != null) database.close();
    }

    @Test void listsOnlyCurrentEntryTargetsWithPairedExecutor() throws Exception {
        assertThat(call(HttpMethod.GET, base + "/relations-targets", owner, null, null, 200))
                .isEqualTo(JSON.readTree("{\"targets\":[{\"targetId\":\"alias\",\"settingsRevision\":1}]}"));
        publishExecution(1);
        assertThat(call(HttpMethod.GET, base + "/relations-targets", owner, null, null, 200)
                .get("targets")).isEmpty();
        publishEntry(1, 2);
        assertThat(call(HttpMethod.GET, base + "/relations-targets", owner, null, null, 200)
                .get("targets").get(0).get("settingsRevision").asLong()).isEqualTo(2);
        registration.revoke(executor);
        assertThat(call(HttpMethod.GET, base + "/relations-targets", owner, null, null, 200)
                .get("targets")).isEmpty();
        assertThat(activity.get()).isZero();
    }

    @Test void admitsOnlyUnlockedOpenWindowAndScopesStatusToTheRequestingAccountAndEntry() throws Exception {
        String jobs = base + "/relations-jobs";
        ObjectNode body = JSON.createObjectNode().put("targetId", "alias").put("settingsRevision", 1)
                .put("requestKey", "request-1").put("windowId", "window-a");
        String token = unlocks.issue(owner.getAccountId(), owner.getToken(), "window-a", SECONDARY,
                ignored -> accounts.canPerformBusiness(owner.getAuthorization(), entry, "db.relations")).getSecret();
        call(HttpMethod.POST, jobs, owner, body.deepCopy().put("windowId", "window-b"), token, 403);
        call(HttpMethod.POST, jobs, owner, body.deepCopy().put("sql", "fixture"), token, 400);
        windowOpen.set(false);
        call(HttpMethod.POST, jobs, owner, body, token, 409);
        windowOpen.set(true);
        assertThat(activity.get()).isZero();
        JsonNode admitted = call(HttpMethod.POST, jobs, owner, body, token, 202);
        assertThat(admitted.size()).isEqualTo(1);
        assertThat(call(HttpMethod.POST, jobs, owner, body, token, 200)).isEqualTo(admitted);
        String id = admitted.get("taskId").asText();
        String status = jobs + "/" + id;
        assertThat(call(HttpMethod.GET, status, owner, null, null, 200))
                .isEqualTo(JSON.createObjectNode().put("taskId", id).put("status", "QUEUED")
                        .putNull("outcome").putNull("tableCount"));
        call(HttpMethod.GET, status, operator("another"), null, null, 404);
        accounts.replaceGrants(admin, owner.getAccountId(), new HashSet<>(Arrays.asList(entry, executor)),
                Collections.singleton("db.relations"));
        call(HttpMethod.GET, "/api/maintenance/nodes/" + executor + "/relations-jobs/" + id,
                owner, null, null, 404);
        accounts.replaceGrants(admin, owner.getAccountId(), Collections.singleton(executor),
                Collections.singleton("db.relations"));
        call(HttpMethod.GET, status, owner, null, null, 404);
        assertThat(activity.get()).isEqualTo(1);
    }

    private JsonNode call(HttpMethod method, String path, CenterSessionService.Session session,
                          JsonNode body, String token, int expected) throws Exception {
        assertThat(routes.allowedMethod(path)).isEqualTo(method.name());
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, path);
        if (token != null) request.headers().set("X-Unlock-Token", token);
        try {
            FullHttpResponse response = routes.handle(path, request, session, body, unlocks);
            try {
                assertThat(response.status().code()).isEqualTo(expected);
                return JSON.readTree(response.content().toString(StandardCharsets.UTF_8));
            } finally {
                response.release();
            }
        } finally {
            request.release();
        }
    }

    private String pair(String label) throws Exception {
        Invitation invitation = registration.createInvitation(label, Duration.ofMinutes(5));
        registration.pair(invitation.getNodeId(), invitation.getCode());
        return invitation.getNodeId();
    }

    private CenterSessionService.Session operator(String name) {
        String id = accounts.createOperator(admin, name, INITIAL, Collections.singleton(entry),
                Collections.singleton("db.relations")).getId();
        accounts.changeLoginPassword(id, INITIAL, LOGIN);
        accounts.setSecondaryPassword(id, LOGIN, SECONDARY);
        return sessions.login(name, LOGIN);
    }

    private void publishExecution(long expected) throws Exception {
        targets.publishExecution(executor, expected, Collections.singletonList(
                new ExecutionTarget("physical-target", RELATIONS_OVERVIEW, "internal-resource")));
    }

    private void publishEntry(long expected, long executionRevision) throws Exception {
        targets.publishEntry(entry, expected, Collections.singletonList(
                new EntryTarget("alias", RELATIONS_OVERVIEW, executor, executionRevision, "physical-target")));
    }
}
