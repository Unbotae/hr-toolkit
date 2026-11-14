package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.center.*;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.registration.*;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.*;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class SqlObservationHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LOGIN = "fixture-observation-login";
    private static final String SECONDARY = "fixture-observation-secondary";
    @TempDir Path work;

    @Test void observesThroughPinnedTlsAndRejectsASecondUnlockedWindow() throws Exception {
        try (ToolkitDatabase db = MaintenanceDatabase.open(work.resolve("data"));
             SqlObservationEndpoint exchange = new SqlObservationEndpoint(() -> true, System::nanoTime)) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            NodeCredential entry = pair(registration, "application");
            NodeCredential executor = pair(registration, "database");
            String entryId = entry.getNodeId();
            MaintenanceTargets inventory = new MaintenanceTargets(db);
            String pin = String.join("", Collections.nCopies(64, "a"));
            inventory.publishExecution(executor.getNodeId(), 0, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("observer", Operation.SQL_OBSERVATION, "database", pin)));
            inventory.publishEntry(entryId, 0, Collections.singletonList(
                    new MaintenanceTargets.EntryTarget("sql", Operation.SQL_OBSERVATION, executor.getNodeId(), 1, "observer")));

            JdbcAccountRepository repository = new JdbcAccountRepository(db);
            AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
            String initial = "fixture-first-login";
            String admin = accounts.initializeAdministrator("administrator", initial).getId();
            accounts.changeLoginPassword(admin, initial, LOGIN);
            accounts.setSecondaryPassword(admin, LOGIN, SECONDARY);
            String operator = accounts.createOperator(admin, "observer", initial, Collections.singleton(entryId),
                    Collections.singleton("db.debug")).getId();
            accounts.changeLoginPassword(operator, initial, LOGIN);
            accounts.setSecondaryPassword(operator, LOGIN, SECONDARY);
            CenterSessionService sessions = CenterSessionService.accountBacked(accounts, Duration.ofMinutes(10), Instant::now);
            CenterSessionService.Session login = sessions.login("observer", LOGIN);
            TlsIdentity identity = TlsIdentity.loadOrCreate(work.resolve("identity"));
            try (MachineControlServer machine = new MachineControlServer(identity, registration, new NodeProbeBroker(System::nanoTime),
                    new MaintenanceOfferEndpoint(new MaintenanceClaimStore(db), () -> true))) {
                machine.enableObservationEndpoint(exchange);
                machine.start(new InetSocketAddress("127.0.0.1", 0));
                CenterSqlObservations observations = new CenterSqlObservations(db, machine, exchange);
                MaintenanceBrowserRoutes routes = new MaintenanceBrowserRoutes(db, accounts, repository,
                        () -> true, () -> { }, null, null, null, observations);
                try (CenterHttpServer browser = new CenterHttpServer(accounts, sessions,
                        new CenterStaticAssets(getClass().getClassLoader(), "web"),
                        () -> Collections.singletonList(new CenterNodeDirectory.Node(entryId, "Application")),
                        "", null, registration, null, RuntimeEdition.MAINTENANCE, routes);
                     NodeConnector node = new NodeConnector(URI.create("https://127.0.0.1:" + machine.port()),
                             executor.getNodeId(), executor.getCredential(), identity.fingerprint())) {
                    browser.start(new InetSocketAddress("127.0.0.1", 0));
                    String route = "/api/maintenance/nodes/" + entryId + "/sql-observation";
                    JsonNode waiting = targets(browser, login, route).path("targets").get(0);
                    assertThat(waiting.has("ready")).isTrue();
                    assertThat(waiting.path("ready").asBoolean()).isFalse();
                    assertThat(waiting.size()).isEqualTo(3);
                    node.start();
                    ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
                    CountDownLatch inFlight = new CountDownLatch(1);
                    CountDownLatch revokedStop = new CountDownLatch(1);
                    java.util.concurrent.atomic.AtomicReference<String> revokedId = new java.util.concurrent.atomic.AtomicReference<>();
                    CountDownLatch release = new CountDownLatch(1);
                    ExecutorService requests = Executors.newSingleThreadExecutor();
                    try {
                        NodeObservationExchange poller = new NodeObservationExchange(node);
                        worker.scheduleWithFixedDelay(() -> {
                            try {
                                poller.poll((request, lease, sequence) -> {
                                    assertThat(request.path("targetId").asText()).isEqualTo("observer");
                                    assertThat(request.path("scopeFingerprint").asText()).isEqualTo(pin);
                                    if ("revoke-during-request".equals(request.path("arguments").path("query").asText())) {
                                        inFlight.countDown();
                                        try {
                                            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                            throw new java.io.IOException(interrupted);
                                        }
                                    }
                                    if ("STOP".equals(request.path("action").asText())
                                            && request.path("sessionId").asText().equals(revokedId.get())) revokedStop.countDown();
                                    return JSON.createObjectNode().put("action", request.path("action").asText())
                                            .put("stopped", "STOP".equals(request.path("action").asText()));
                                }, () -> Long.MAX_VALUE);
                            } catch (java.io.IOException failure) {
                                throw new java.io.UncheckedIOException(failure);
                            }
                        }, 0, 100, TimeUnit.MILLISECONDS);
                        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                        while (!node.currentLease().isPresent() && System.nanoTime() < limit) Thread.sleep(25);
                        assertThat(node.currentLease()).isPresent();
                        String first = unlock(browser, login, "first");
                        String second = unlock(browser, login, "second");
                        assertThat(targets(browser, login, route).path("targets").get(0).path("ready").asBoolean()).isTrue();
                        ObjectNode start = JSON.createObjectNode().put("action", "START").put("targetId", "sql")
                                .put("settingsRevision", 1).put("windowId", "first");
                        start.putObject("arguments");
                        JsonNode started = post(browser, login, route, start, first, 200);
                        assertThat(started.path("action").asText()).isEqualTo("START");
                        String id = started.path("sessionId").asText();
                        assertThat(id).isNotEmpty();
                        ObjectNode snapshot = start.deepCopy().put("action", "SNAPSHOT").put("sessionId", id);
                        post(browser, login, route, snapshot.deepCopy().put("windowId", "second"), second, 403);
                        assertThat(post(browser, login, route, snapshot, first, 200).path("action").asText()).isEqualTo("SNAPSHOT");
                        assertThat(post(browser, login, route, snapshot.put("action", "STOP"), first, 200)
                                .path("action").asText()).isEqualTo("STOP");
                        post(browser, login, route, snapshot.put("action", "SNAPSHOT"), first, 403);
                        JsonNode restarted = post(browser, login, route, start, first, 200);
                        revokedId.set(restarted.path("sessionId").asText());
                        ObjectNode delayed = snapshot.deepCopy().put("sessionId", restarted.path("sessionId").asText());
                        delayed.putObject("arguments").put("query", "revoke-during-request");
                        Future<JsonNode> pending = requests.submit(() -> post(browser, login, route, delayed, first, 401));
                        assertThat(inFlight.await(5, TimeUnit.SECONDS)).isTrue();
                        sessions.logout(login.getToken());
                        release.countDown();
                        assertThat(pending.get(10, TimeUnit.SECONDS).has("action")).isFalse();
                        observations.retireUnauthorized();
                        assertThat(revokedStop.await(5, TimeUnit.SECONDS)).isTrue();
                    } finally {
                        release.countDown();
                        requests.shutdownNow();
                        worker.shutdownNow();
                        assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                    }
                }
            }
        }
    }

    private static NodeCredential pair(NodeRegistrationService registration, String name) throws Exception {
        Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(1));
        return registration.pair(invitation.getNodeId(), invitation.getCode());
    }

    private static String unlock(CenterHttpServer browser, CenterSessionService.Session session, String window) throws Exception {
        return post(browser, session, "/api/security/unlock", JSON.createObjectNode().put("windowId", window)
                .put("password", SECONDARY), null, 200).path("unlockToken").asText();
    }

    private static JsonNode targets(CenterHttpServer browser, CenterSessionService.Session session, String route) throws Exception {
        HttpURLConnection request = (HttpURLConnection) URI.create("http://127.0.0.1:" + browser.port() + route + "-targets")
                .toURL().openConnection();
        request.setReadTimeout(5000);
        request.setRequestProperty("Cookie", CenterRoutes.SESSION_COOKIE + "=" + session.getToken());
        try (InputStream input = request.getInputStream()) {
            return JSON.readTree(input);
        } finally {
            request.disconnect();
        }
    }

    private static JsonNode post(CenterHttpServer browser, CenterSessionService.Session session, String route,
                                 ObjectNode body, String proof, int expected) throws Exception {
        HttpURLConnection request = (HttpURLConnection) URI.create("http://127.0.0.1:" + browser.port() + route)
                .toURL().openConnection();
        try {
            request.setReadTimeout(12000);
            request.setRequestMethod("POST");
            request.setDoOutput(true);
            request.setRequestProperty("Content-Type", "application/json");
            request.setRequestProperty("Cookie", CenterRoutes.SESSION_COOKIE + "=" + session.getToken());
            request.setRequestProperty("X-CSRF-Token", session.getCsrfToken());
            if (proof != null) request.setRequestProperty("X-Unlock-Token", proof);
            try (java.io.OutputStream output = request.getOutputStream()) {
                output.write(JSON.writeValueAsBytes(body));
            }
            int status = request.getResponseCode();
            try (InputStream input = status < 400 ? request.getInputStream() : request.getErrorStream()) {
                JsonNode result = JSON.readTree(input);
                assertThat(status).as("%s: %s", route, result).isEqualTo(expected);
                return result;
            }
        } finally {
            request.disconnect();
        }
    }
}
