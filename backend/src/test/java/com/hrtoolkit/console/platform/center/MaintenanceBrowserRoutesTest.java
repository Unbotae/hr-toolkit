package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceOfferEndpoint;
import com.hrtoolkit.console.platform.maintenance.MaintenanceQueueRetirement;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskViews;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResultStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.BACKUP_PLAN_READ;
import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.BACKUP_PLAN_UPDATE;
import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.BACKUP_HISTORY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenanceBrowserRoutesTest {
    private static final String INITIAL = "fixture-initial-123";
    private static final String LOGIN = "fixture-changed-456";
    private static final String SECONDARY = "fixture-secondary-789";
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;
    private ToolkitDatabase database;
    private AccountService accounts;
    private JdbcAccountRepository repository;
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
        repository = new JdbcAccountRepository(database);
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

    @Test void exposesOnlyOwnedBatchesAndDoesNotSkipTheCurrentStep() throws Exception {
        Operation kind = Operation.WAR_PUBLISH;
        com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore packages =
                com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore.openPrivate(directory.resolve("batch-sources"));
        String digest = packages.receive(new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), 3, () -> true);
        long execution = targets.publishExecution(executor, 1, Arrays.asList(
                new ExecutionTarget("a", kind, "batch-a", digest),
                new ExecutionTarget("b", kind, "batch-b", digest)));
        long revision = targets.publishEntry(entry, 1, Arrays.asList(
                new EntryTarget("a", kind, executor, execution, "a"),
                new EntryTarget("b", kind, executor, execution, "b")));
        String window = java.util.UUID.randomUUID().toString();
        String batch = java.util.UUID.randomUUID().toString();
        routes = new MaintenanceBrowserRoutes(database, accounts, repository, windowOpen::get,
                activity::incrementAndGet, window, null, packages);
        CenterSessionService.Session publisher = operator("batch-publisher", kind.getFeature());
        CenterSessionService.Session other = operator("batch-observer", kind.getFeature());
        String proof = unlocks.issue(publisher.getAccountId(), publisher.getToken(), "batch-window", SECONDARY,
                ignored -> true).getSecret();
        String collection = "/api/maintenance/package-batches/war";
        String path = collection + "/" + batch;
        ObjectNode creation = JSON.createObjectNode().put("batchId", batch).put("windowId", "batch-window");
        creation.putObject("source").put("sha256", digest).put("sizeBytes", 3);
        creation.putArray("targets").addObject().put("entryNodeId", entry).put("settingsRevision", revision).put("targetId", "a");
        ((com.fasterxml.jackson.databind.node.ArrayNode) creation.path("targets"))
                .addObject().put("entryNodeId", entry).put("settingsRevision", revision).put("targetId", "b");
        call(HttpMethod.POST, collection, publisher, creation, null, 403);
        assertThat(call(HttpMethod.POST, collection, publisher, creation, proof, 200)
                .path("batchId").asText()).isEqualTo(batch);
        call(HttpMethod.GET, path, other, null, null, 404);
        assertThat(call(HttpMethod.GET, path, publisher, null, null, 200).path("status").asText()).isEqualTo("READY");
        ObjectNode step = JSON.createObjectNode().put("entryNodeId", entry).put("windowId", "batch-window");
        assertThat(call(HttpMethod.POST, path + "/steps/1", publisher, step, proof, 409)
                .path("error").path("code").asText()).isEqualTo("BATCH_WAITING");
        String first = call(HttpMethod.POST, path + "/steps/0", publisher, step, proof, 202).path("taskId").asText();
        assertThat(call(HttpMethod.POST, path + "/steps/0", publisher, step, proof, 200)
                .path("taskId").asText()).isEqualTo(first);
        JsonNode running = call(HttpMethod.GET, path, publisher, null, null, 200);
        assertThat(running.path("status").asText()).isEqualTo("RUNNING");
        assertThat(running.path("steps").get(0).path("taskId").asText()).isEqualTo(first);
        assertThat(running.path("steps").get(1).path("status").asText()).isEqualTo("WAITING");
        ObjectNode closing = JSON.createObjectNode().put("windowId", "batch-window");
        call(HttpMethod.POST, path + "/close", other, closing, null, 404);
        call(HttpMethod.POST, path + "/close", publisher, closing, null, 403);
        windowOpen.set(false);
        assertThat(call(HttpMethod.POST, path + "/close", publisher, closing, proof, 409)
                .path("error").path("code").asText()).isEqualTo("MAINTENANCE_WINDOW_CLOSED");
        windowOpen.set(true);
        call(HttpMethod.POST, path + "/close", publisher, closing, proof, 200);
        call(HttpMethod.POST, path + "/close", publisher, closing, proof, 200);
        JsonNode closed = call(HttpMethod.GET, path, publisher, null, null, 200);
        assertThat(closed.path("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.path("steps").get(0).path("taskId").asText()).isEqualTo(first);
        assertThat(closed.path("steps").get(0).path("status").asText()).isEqualTo("QUEUED");
        assertThat(closed.path("steps").get(1).path("status").asText()).isEqualTo("WAITING");
        MaintenanceTaskViews retention = new MaintenanceTaskViews(database);
        String newer = packages.receive(new java.io.ByteArrayInputStream(new byte[] {4, 5, 6}), 3, () -> true);
        retention.recordPackageVersion(kind, digest, 3, "batch.war");
        retention.recordPackageVersion(kind, newer, 3, "newest.war");
        try (java.sql.Connection connection = database.openConnection();
             java.sql.PreparedStatement update = connection.prepareStatement(
                     "UPDATE maintenance_package_versions SET uploaded_at=DATEADD('DAY',-1,uploaded_at) WHERE sha256=?")) {
            update.setString(1, digest);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
        assertThat(retention.prunePackageSources(packages, 1).path("removed").asInt()).isZero();
        assertThat(packages.contains(digest, 3)).isTrue();
        assertThat(call(HttpMethod.POST, path + "/steps/1", publisher, step, proof, 409)
                .path("error").path("code").asText()).isEqualTo("BATCH_PAUSED");
        assertThat(new MaintenanceQueueRetirement(accounts, repository).retireCurrent(window)).isEqualTo(1);
        JsonNode retired = call(HttpMethod.GET, path, publisher, null, null, 200);
        assertThat(retired.path("status").asText()).isEqualTo("CLOSED");
        assertThat(retired.path("steps").get(0).path("status").asText()).isEqualTo("EXPIRED_BEFORE_DISPATCH");
        assertThat(retention.prunePackageSources(packages, 1).path("removed").asInt()).isEqualTo(1);
        assertThat(packages.contains(digest, 3)).isFalse();
        assertThat(packages.contains(newer, 3)).isTrue();
        try (java.sql.Connection connection = database.openConnection();
             java.sql.PreparedStatement query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM audit_events WHERE event_type='MAINTENANCE_BATCH_CLOSED' AND account_id=?")) {
            query.setString(1, publisher.getAccountId());
            try (java.sql.ResultSet result = query.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(1)).isEqualTo(1);
            }
        }
        assertThat(activity.get()).isEqualTo(1);
    }

    @Test void listsSqlObservationTargetsOnlyForTheDedicatedFeature() throws Exception {
        Operation operation = Operation.SQL_OBSERVATION;
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("private-target", operation, "private-resource", fingerprint)));
        targets.publishEntry(entry, 1, Collections.singletonList(
                new EntryTarget("app-sql", operation, executor, 2, "private-target")));
        CenterSessionService.Session observer = operator("sql-observer", "db.debug");
        String route = base + "/sql-observation-targets";
        assertThat(call(HttpMethod.GET, route, observer, null, null, 200)).isEqualTo(JSON.readTree(
                "{\"targets\":[{\"targetId\":\"app-sql\",\"settingsRevision\":2}]}"));
        call(HttpMethod.GET, route, owner, null, null, 403);
    }

    @Test void middlewareRequiresUnlockAndReadsOnlyTheExactOwnedAction() throws Exception {
        Operation operation = Operation.MIDDLEWARE_RESTART;
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("service", operation, "service-resource", fingerprint)));
        targets.publishEntry(entry, 1, Collections.singletonList(
                new EntryTarget("app", operation, executor, 2, "service")));
        CenterSessionService.Session operator = operator("service-operator", "tomcat.control");
        String route = base + "/middleware-restart";
        ObjectNode body = JSON.createObjectNode().put("targetId", "app").put("settingsRevision", 2)
                .put("requestKey", "restart-1").put("windowId", "service-window");
        assertThat(call(HttpMethod.GET, route + "-targets", operator, null, null, 200).toString())
                .isEqualTo("{\"targets\":[{\"targetId\":\"app\",\"settingsRevision\":2}]}");
        call(HttpMethod.GET, route + "-targets", owner, null, null, 403);
        call(HttpMethod.POST, route + "-jobs", operator, body, null, 403);
        String proof = unlocks.issue(operator.getAccountId(), operator.getToken(), "service-window", SECONDARY,
                ignored -> true).getSecret();
        call(HttpMethod.POST, route + "-jobs", operator, body.deepCopy().put("unit", "other.service"), proof, 400);
        String taskId = call(HttpMethod.POST, route + "-jobs", operator, body, proof, 202).path("taskId").asText();
        String job = route + "-jobs/" + taskId;
        call(HttpMethod.GET, base + "/middleware-stop-jobs/" + taskId, operator, null, null, 404);
        call(HttpMethod.GET, job, operator("another-service-operator", "tomcat.control"), null, null, 404);
        assertThat(call(HttpMethod.GET, job, operator, null, null, 200)).isEqualTo(
                JSON.createObjectNode().put("taskId", taskId).put("status", "QUEUED").putNull("outcome"));
        com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore claims =
                new com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore(database);
        String epoch = java.util.UUID.randomUUID().toString();
        String lease = java.util.UUID.randomUUID().toString();
        String receiver = java.util.UUID.randomUUID().toString();
        String dispatch = claims.offer(executor, epoch, lease, receiver, () -> true).get().getDispatchId();
        assertThat(claims.authorize(executor, epoch, lease, receiver, taskId, dispatch, () -> true)).isTrue();
        com.hrtoolkit.console.platform.maintenance.MaintenanceResult result =
                com.hrtoolkit.console.platform.maintenance.MaintenanceResult.middleware(taskId, dispatch, operation,
                        com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome.SUCCEEDED, null);
        assertThat(new com.hrtoolkit.console.platform.maintenance.MaintenanceResultStore(accounts, repository)
                .accept(executor, result)).isTrue();
        assertThat(call(HttpMethod.GET, job, operator, null, null, 200)).isEqualTo(
                JSON.createObjectNode().put("taskId", taskId).put("status", "SUCCEEDED").put("outcome", "SUCCEEDED"));
        assertThat(activity.get()).isEqualTo(1);
    }

    @Test void packageUploadRequiresCurrentTargetAndUnlockThroughoutReceipt() throws Exception {
        Operation operation = Operation.FRONTEND_PUBLISH;
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("web", operation, "web-resource", fingerprint)));
        targets.publishEntry(entry, 1, Collections.singletonList(
                new EntryTarget("app", operation, executor, 2, "web")));
        CenterSessionService.Session publisher = operator("package-publisher", "package.frontend");
        String proof = unlocks.issue(publisher.getAccountId(), publisher.getToken(), "upload-window", SECONDARY,
                ignored -> true).getSecret();
        assertThat(routes.authorizePackageUpload(entry, "app", 1, publisher, "upload-window", proof, unlocks)).isEmpty();
        assertThat(routes.authorizePackageUpload(entry, "other", 2, publisher, "upload-window", proof, unlocks)).isEmpty();
        assertThat(routes.authorizePackageUpload(entry, "app", 2, owner, "upload-window", proof, unlocks)).isEmpty();
        assertThat(routes.authorizePackageUpload(entry, "app", 2, publisher, "wrong-window", proof, unlocks)).isEmpty();
        java.util.function.BooleanSupplier active = routes.authorizePackageUpload(
                entry, "app", 2, publisher, "upload-window", proof, unlocks).get();
        assertThat(active.getAsBoolean()).isTrue();
        windowOpen.set(false);
        assertThat(active.getAsBoolean()).isFalse();
        windowOpen.set(true);
        registration.revoke(executor);
        assertThat(active.getAsBoolean()).isFalse();
        assertThat(activity.get()).isZero();
    }

    @Test void databaseUpgradeRequiresItsOwnFeatureUnlockAndUploadedSource() throws Exception {
        Operation operation = Operation.DATABASE_UPGRADE;
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("database", operation, "database-resource", fingerprint)));
        targets.publishEntry(entry, 1, Collections.singletonList(
                new EntryTarget("app", operation, executor, 2, "database")));
        com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore packages =
                com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore.openPrivate(directory.resolve("sources"));
        String generation = java.util.UUID.randomUUID().toString();
        routes = new MaintenanceBrowserRoutes(database, accounts, repository, windowOpen::get,
                activity::incrementAndGet, generation, null, packages);
        CenterSessionService.Session operator = operator("upgrade-operator", "db.update");
        CenterSessionService.Session publisher = operator("frontend-only", "package.frontend");
        String proof = unlocks.issue(operator.getAccountId(), operator.getToken(), "upgrade-window", SECONDARY,
                ignored -> true).getSecret();
        String route = base + "/database-upgrade";
        call(HttpMethod.GET, route + "-targets", publisher, null, null, 403);
        call(HttpMethod.GET, route + "-targets", operator, null, null, 200);
        byte[] bytes = {1, 2, 3};
        String sourcePath = route + "-source";
        assertThat(routes.streamsRequest(sourcePath)).isTrue();
        FullHttpRequest upload = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, sourcePath);
        String digest;
        try {
            upload.headers().set("Content-Type", "application/octet-stream").set("Content-Length", bytes.length)
                    .set("X-Target-Id", "app").set("X-Settings-Revision", 2)
                    .set("X-Window-Id", "upgrade-window").set("X-Unlock-Token", proof);
            assertThatThrownBy(() -> routes.openUpload(sourcePath, upload, publisher, unlocks, () -> true))
                    .isInstanceOf(CenterRoutes.ApiFailure.class);
            try (CenterRoutes.StreamUpload transfer = routes.openUpload(sourcePath, upload, operator, unlocks, () -> true)) {
                transfer.write(bytes);
                FullHttpResponse response = transfer.finish();
                try {
                    assertThat(response.status().code()).isEqualTo(201);
                    digest = JSON.readTree(response.content().toString(StandardCharsets.UTF_8)).path("sha256").asText();
                } finally {
                    response.release();
                }
            }
        } finally {
            upload.release();
        }
        ObjectNode body = JSON.createObjectNode().put("targetId", "app").put("settingsRevision", 2)
                .put("requestKey", "upgrade-1").put("windowId", "upgrade-window");
        ObjectNode source = body.putObject("source").put("sha256", digest).put("sizeBytes", 4)
                .put("begin", "2026-11-01 00:00:00").put("end", "2026-11-14 00:00:00").put("dryRun", true);
        call(HttpMethod.POST, route + "-jobs", operator, body, null, 403);
        call(HttpMethod.POST, route + "-jobs", operator, body, proof, 409);
        source.put("sizeBytes", bytes.length);
        JsonNode admitted = call(HttpMethod.POST, route + "-jobs", operator, body, proof, 202);
        assertThat(call(HttpMethod.POST, route + "-jobs", operator, body, proof, 200)).isEqualTo(admitted);
        String job = route + "-jobs/" + admitted.path("taskId").asText();
        call(HttpMethod.GET, job, publisher, null, null, 404);
        assertThat(call(HttpMethod.GET, job, operator, null, null, 200).path("status").asText()).isEqualTo("QUEUED");
        com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore claims =
                new com.hrtoolkit.console.platform.maintenance.MaintenanceClaimStore(database, generation);
        com.hrtoolkit.console.platform.maintenance.MaintenanceOfferEndpoint endpoint =
                new com.hrtoolkit.console.platform.maintenance.MaintenanceOfferEndpoint(claims, windowOpen::get,
                        null, packages);
        String epoch = java.util.UUID.randomUUID().toString();
        String lease = java.util.UUID.randomUUID().toString();
        ObjectNode offer = JSON.createObjectNode().put("receiverId", java.util.UUID.randomUUID().toString());
        assertThat(endpoint.poll(executor, epoch, lease, offer, () -> true).isNull()).isTrue();
        offer.put("databaseUpgradeReady", true);
        assertThat(endpoint.poll(entry, epoch, lease, offer, () -> true).isNull()).isTrue();
        JsonNode dispatch = endpoint.poll(executor, epoch, lease, offer, () -> true);
        assertThat(dispatch.path("operation").asText()).isEqualTo(operation.name());
        String taskId = admitted.path("taskId").asText();
        String dispatchId = dispatch.path("dispatchId").asText();
        assertThat(dispatch.path("taskId").asText()).isEqualTo(taskId);
        ObjectNode chunk = JSON.createObjectNode().put("taskId", taskId).put("dispatchId", dispatchId)
                .put("sourceOffset", 0);
        assertThat(endpoint.poll(executor, epoch, lease, chunk, () -> true).isNull()).isTrue();
        assertThat(endpoint.poll(executor, epoch, lease, offer.put("taskId", taskId).put("dispatchId", dispatchId),
                () -> true).booleanValue()).isTrue();
        assertThat(endpoint.poll(executor, epoch, java.util.UUID.randomUUID().toString(), chunk, () -> true).isNull()).isTrue();
        assertThat(endpoint.poll(executor, epoch, lease, chunk, () -> true).path("bytes").binaryValue()).containsExactly(bytes);
        com.hrtoolkit.console.platform.maintenance.MaintenanceResult result =
                com.hrtoolkit.console.platform.maintenance.MaintenanceResult.databaseUpgrade(taskId, dispatchId,
                        com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome.UNKNOWN, null);
        com.hrtoolkit.console.platform.maintenance.MaintenanceResultStore results =
                new com.hrtoolkit.console.platform.maintenance.MaintenanceResultStore(accounts, repository);
        assertThat(results.accept(executor, result)).isTrue();
        ObjectNode review = JSON.createObjectNode().put("taskId", taskId).put("dispatchId", dispatchId)
                .put("executorNodeId", executor).put("operation", operation.name()).put("centerEpoch", epoch)
                .put("executorRevision", 2).put("executorTargetId", "database").put("resourceId", "database-resource")
                .put("scopeFingerprint", fingerprint).put("inspectionReference", "fixture-review");
        assertThat(results.reconcileDatabaseUpgrade(review.deepCopy().put("executorRevision", 1))).isFalse();
        assertThat(results.reconcileDatabaseUpgrade(review)).isTrue();
        assertThat(results.reconcileDatabaseUpgrade(review)).isTrue();
        assertThat(results.reconcileDatabaseUpgrade(review.deepCopy().put("inspectionReference", "another"))).isFalse();
        JsonNode reviewed = call(HttpMethod.GET, job, operator, null, null, 200);
        assertThat(reviewed.path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(reviewed.path("reviewed").booleanValue()).isTrue();
        String history = route + "-history";
        call(HttpMethod.GET, history, publisher, null, null, 403);
        assertThat(call(HttpMethod.GET, history, operator("other-upgrade", "db.update"), null, null, 200)
                .path("jobs").size()).isZero();
        JsonNode row = call(HttpMethod.GET, history, operator, null, null, 200).path("jobs").get(0);
        assertThat(row.path("taskId").asText()).isEqualTo(taskId);
        assertThat(row.path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(row.path("reviewed").booleanValue()).isTrue();
        assertThat(row.path("upgrade").path("dryRun").booleanValue()).isTrue();
        assertThat(row.path("upgrade").path("begin").asText()).isEqualTo("2026-11-01 00:00:00");
    }

    @ParameterizedTest
    @EnumSource(value = Operation.class, names = {"FRONTEND_PUBLISH", "WAR_PUBLISH", "INTERFACE_PUBLISH"})
    void recoversUploadCapacityAndReusesOneSourceAcrossAuthorizedNodes(Operation operation) throws Exception {
        String stem = operation == Operation.FRONTEND_PUBLISH ? "frontend"
                : operation == Operation.WAR_PUBLISH ? "war" : "interface";
        String targetPath = operation == Operation.FRONTEND_PUBLISH ? "/frontend-source-targets" : "/" + stem + "-publish-targets";
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("web", operation, "web-resource", fingerprint)));
        String secondExecutor = pair("second-package-executor");
        targets.publishExecution(secondExecutor, 0, Collections.singletonList(
                new ExecutionTarget("web", operation, "second-web-resource", fingerprint)));
        targets.publishEntry(entry, 1, Arrays.asList(
                new EntryTarget("app", operation, executor, 2, "web"),
                new EntryTarget("app-second", operation, secondExecutor, 1, "web")));
        CenterSessionService.Session publisher = operator("package-upload-http", operation.getFeature());
        Path packages = directory.resolve("source-packages");
        if (java.nio.file.Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            java.nio.file.Files.createDirectory(packages, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        } else java.nio.file.Files.createDirectory(packages);
        com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore packageStore =
                new com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore(packages.toRealPath(), 2_000_000);
        String generation = java.util.UUID.randomUUID().toString();
        MaintenanceBrowserRoutes extension = new MaintenanceBrowserRoutes(database, accounts, repository,
                windowOpen::get, activity::incrementAndGet, generation, null, packageStore);
        try (CenterHttpServer server = new CenterHttpServer(accounts, sessions,
                new CenterStaticAssets(getClass().getClassLoader(), "web"),
                () -> Collections.singletonList(new CenterNodeDirectory.Node(entry, "Entry")), "/toolkit",
                null, null, null, com.hrtoolkit.console.platform.security.RuntimeEdition.MAINTENANCE, extension)) {
            server.start(new java.net.InetSocketAddress("127.0.0.1", 0));
            int port = server.port();
            java.net.URL targetList = new java.net.URL("http://127.0.0.1:" + port + "/toolkit" + base + targetPath);
            java.net.HttpURLConnection list = (java.net.HttpURLConnection) targetList.openConnection();
            list.setReadTimeout(5000);
            assertThat(list.getResponseCode()).isEqualTo(401);
            list.disconnect();
            list = (java.net.HttpURLConnection) targetList.openConnection();
            list.setReadTimeout(5000);
            list.setRequestProperty("Cookie", CenterRoutes.SESSION_COOKIE + "=" + publisher.getToken());
            try (java.io.InputStream input = list.getInputStream()) {
                JsonNode offered = JSON.readTree(input).path("targets").path(0);
                assertThat(offered.path("targetId").asText()).isEqualTo("app");
                assertThat(offered.path("settingsRevision").asLong()).isEqualTo(2);
            } finally { list.disconnect(); }
            java.net.URL endpoint = new java.net.URL("http://127.0.0.1:" + port + "/toolkit/api/security/unlock");
            java.net.HttpURLConnection unlock = (java.net.HttpURLConnection) endpoint.openConnection();
            unlock.setReadTimeout(5000);
            unlock.setRequestMethod("POST");
            unlock.setDoOutput(true);
            unlock.setRequestProperty("Content-Type", "application/json");
            unlock.setRequestProperty("Cookie", CenterRoutes.SESSION_COOKIE + "=" + publisher.getToken());
            unlock.setRequestProperty("X-CSRF-Token", publisher.getCsrfToken());
            try (java.io.OutputStream output = unlock.getOutputStream()) {
                output.write(JSON.createObjectNode().put("windowId", "upload-window").put("password", SECONDARY)
                        .toString().getBytes(StandardCharsets.UTF_8));
            }
            assertThat(unlock.getResponseCode()).isEqualTo(200);
            String proof;
            try (java.io.InputStream input = unlock.getInputStream()) {
                proof = JSON.readTree(input).path("unlockToken").asText();
            } finally { unlock.disconnect(); }
            String headers = "POST /toolkit" + base + "/" + stem + "-source HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nCookie: " + CenterRoutes.SESSION_COOKIE + "=" + publisher.getToken()
                    + "\r\nX-CSRF-Token: " + publisher.getCsrfToken() + "\r\nX-Unlock-Token: " + proof
                    + "\r\nX-Target-Id: app\r\nX-Settings-Revision: 2\r\nX-Window-Id: upload-window"
                    + "\r\nX-Package-Name: %E6%B5%8B%E8%AF%95-package.zip"
                    + "\r\nContent-Type: application/octet-stream\r\nContent-Length: 1100000\r\n"
                    + "Expect: 100-continue\r\n\r\n";
            try (java.net.Socket orderly = startUpload(port, headers, "100");
                 java.net.Socket reset = startUpload(port, headers, "100")) {
                byte[] partial = new byte[256 * 1024];
                orderly.getOutputStream().write(partial);
                reset.getOutputStream().write(partial);
                try (java.net.Socket ignored = startUpload(port, headers, "429")) {
                    awaitStagedUploads(packages, 2, 128 * 1024);
                }
                reset.setSoLinger(true, 0);
            }
            awaitStagedUploads(packages, 0, 0);
            assertThat(activity.get()).isZero();
            if (operation == Operation.WAR_PUBLISH) {
                try (java.net.Socket silent = startUpload(port, headers, "100")) {
                    silent.getOutputStream().write(new byte[256 * 1024]);
                    awaitStagedUploads(packages, 1, 128 * 1024);
                    silent.setSoTimeout(30000);
                    readHeaders(silent, "408");
                }
                awaitStagedUploads(packages, 0, 0);
                assertThat(activity.get()).isZero();
            }
            String uploadedDigest;
            try (java.net.Socket socket = startUpload(port, headers, "100");
                 java.net.Socket secondSlot = startUpload(port, headers, "100")) {
                byte[] complete = new byte[1_100_000];
                socket.getOutputStream().write(complete);
                readHeaders(socket, "201");
                uploadedDigest = JSON.readTree(socket.getInputStream()).path("sha256").asText();
                assertThat(uploadedDigest).isEqualTo("66ae7500c59710bf2e1479639f4cb3c6316eafd42409946612ce1a2069b035c5");
            }
            awaitStagedUploads(packages, 0, 0);
            try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
                socket.setSoTimeout(5000);
                socket.getOutputStream().write(headers.replace(proof, "invalid").getBytes(StandardCharsets.US_ASCII));
                readHeaders(socket, "403");
            }
            assertThat(activity.get()).isEqualTo(1);
            try (java.util.stream.Stream<Path> entries = java.nio.file.Files.list(packages)) {
                assertThat(entries.map(path -> path.getFileName().toString())).singleElement()
                        .asString().endsWith(".pkg");
            }
            assertThat(extension.allowedMethod(base + "/" + stem + "-publish-jobs")).isEqualTo("POST");
            String digest = uploadedDigest;
            String catalogue = base + "/" + stem + "-source-versions";
            FullHttpRequest versionsRequest = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, catalogue);
            try {
                FullHttpResponse versions = extension.handle(catalogue, versionsRequest, publisher, null, unlocks);
                try {
                    assertThat(versions.status().code()).isEqualTo(200);
                    JsonNode rows = JSON.readTree(versions.content().toString(StandardCharsets.UTF_8)).path("versions");
                    assertThat(rows.size()).isEqualTo(1);
                    assertThat(rows.path(0).path("name").asText()).isEqualTo("测试-package.zip");
                    assertThat(rows.path(0).path("sha256").asText()).isEqualTo(digest);
                    assertThat(rows.path(0).path("sizeBytes").asLong()).isEqualTo(1_100_000);
                    assertThat(Instant.parse(rows.path(0).path("uploadedAt").asText())).isBeforeOrEqualTo(Instant.now());
                } finally { versions.release(); }
                FullHttpResponse denied = extension.handle(catalogue, versionsRequest, owner, null, unlocks);
                try { assertThat(denied.status().code()).isEqualTo(403); }
                finally { denied.release(); }
            } finally { versionsRequest.release(); }
            ObjectNode draft = JSON.createObjectNode().put("targetId", "app").put("settingsRevision", 2)
                    .put("requestKey", "publish-1").put("windowId", "upload-window");
            draft.putObject("source").put("sha256", digest).put("sizeBytes", 1_100_001);
            java.net.URL submit = new java.net.URL("http://127.0.0.1:" + port + "/toolkit" + base + "/" + stem + "-publish-jobs");
            assertThat(publishRequest(submit, publisher, proof, draft, 409).path("error").path("code").asText())
                    .isEqualTo("PACKAGE_UNAVAILABLE");
            ((ObjectNode) draft.path("source")).put("sizeBytes", 1_100_000);
            publishRequest(submit, publisher, "invalid", draft, 403);
            JsonNode queued = publishRequest(submit, publisher, proof, draft, 202);
            assertThat(publishRequest(submit, publisher, proof, draft, 200)).isEqualTo(queued);
            String history = base + "/" + stem + "-publish-history";
            FullHttpRequest historyRequest = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, history);
            try {
                FullHttpResponse ownHistory = extension.handle(history, historyRequest, publisher, null, unlocks);
                try {
                    assertThat(ownHistory.status().code()).isEqualTo(200);
                    JsonNode row = JSON.readTree(ownHistory.content().toString(StandardCharsets.UTF_8)).path("jobs").path(0);
                    assertThat(row.path("taskId")).isEqualTo(queued.path("taskId"));
                    assertThat(row.path("status").asText()).isEqualTo("QUEUED");
                    assertThat(row.path("sha256").asText()).isEqualTo(digest);
                } finally { ownHistory.release(); }
                FullHttpResponse otherHistory = extension.handle(history, historyRequest,
                        operator("other-publisher", operation.getFeature()), null, unlocks);
                try {
                    assertThat(otherHistory.status().code()).isEqualTo(200);
                    assertThat(JSON.readTree(otherHistory.content().toString(StandardCharsets.UTF_8)).path("jobs").size()).isZero();
                } finally { otherHistory.release(); }
            } finally { historyRequest.release(); }
            MaintenanceOfferEndpoint offers = new MaintenanceOfferEndpoint(new MaintenanceClaimStore(database, generation),
                    windowOpen::get, null, packageStore);
            consumePackageOffer(offers, operation, executor, secondExecutor, queued.path("taskId").asText(), digest);

            draft.put("targetId", "app-second").put("requestKey", "publish-2");
            JsonNode second = publishRequest(submit, publisher, proof, draft, 202);
            assertThat(second.path("taskId")).isNotEqualTo(queued.path("taskId"));
            consumePackageOffer(offers, operation, secondExecutor, executor, second.path("taskId").asText(), digest);
            assertThat(activity.get()).isEqualTo(3);
        }
    }

    private static JsonNode publishRequest(java.net.URL endpoint, CenterSessionService.Session session,
                                           String proof, ObjectNode draft, int expected) throws Exception {
        java.net.HttpURLConnection request = (java.net.HttpURLConnection) endpoint.openConnection();
        try {
            request.setReadTimeout(5000);
            request.setRequestMethod("POST");
            request.setDoOutput(true);
            request.setRequestProperty("Content-Type", "application/json");
            request.setRequestProperty("Cookie", CenterRoutes.SESSION_COOKIE + "=" + session.getToken());
            request.setRequestProperty("X-CSRF-Token", session.getCsrfToken());
            request.setRequestProperty("X-Unlock-Token", proof);
            try (java.io.OutputStream out = request.getOutputStream()) {
                out.write(draft.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = request.getResponseCode();
            try (java.io.InputStream in = status >= 400 ? request.getErrorStream() : request.getInputStream()) {
                JsonNode response = JSON.readTree(in);
                assertThat(status).as(response.toString()).isEqualTo(expected);
                return response;
            }
        } finally { request.disconnect(); }
    }

    private void consumePackageOffer(MaintenanceOfferEndpoint offers, Operation operation, String node, String otherNode,
                                     String taskId, String digest) throws Exception {
        String epoch = java.util.UUID.randomUUID().toString();
        String lease = java.util.UUID.randomUUID().toString();
        ObjectNode poll = JSON.createObjectNode().put("receiverId", java.util.UUID.randomUUID().toString())
                .put(operation.isBackendPublication() ? "backendPackageReady" : "frontendReady", true);
        assertThat(offers.poll(otherNode, epoch, lease, poll, () -> true).isNull()).isTrue();
        JsonNode offer = offers.poll(node, epoch, lease, poll, () -> true);
        assertThat(offer.path("taskId").asText()).isEqualTo(taskId);
        assertThat(offer.path("operation").asText()).isEqualTo(operation.name());
        assertThat(offer.path("update").path("sha256").asText()).isEqualTo(digest);
        String dispatchId = offer.path("dispatchId").asText();
        ObjectNode transfer = JSON.createObjectNode().put("taskId", taskId).put("dispatchId", dispatchId)
                .put("sourceOffset", 0);
        assertThat(offers.poll(node, epoch, lease, transfer, () -> true).isNull()).isTrue();
        poll.put("taskId", taskId).put("dispatchId", dispatchId);
        assertThat(offers.poll(node, epoch, lease, poll, () -> true).booleanValue()).isTrue();
        assertThat(offers.poll(otherNode, epoch, lease, transfer, () -> true).isNull()).isTrue();
        java.io.ByteArrayOutputStream downloaded = new java.io.ByteArrayOutputStream();
        while (downloaded.size() < 1_100_000) {
            transfer.put("sourceOffset", downloaded.size());
            JsonNode chunk = offers.poll(node, epoch, lease, transfer, () -> true);
            assertThat(chunk.path("offset").asInt(-1)).isEqualTo(downloaded.size());
            byte[] bytes = chunk.path("bytes").binaryValue();
            assertThat(bytes).isNotEmpty();
            downloaded.write(bytes);
        }
        assertThat(downloaded.toByteArray()).isEqualTo(new byte[1_100_000]);
        MaintenanceResult result = operation.isBackendPublication()
                ? MaintenanceResult.backendPublication(taskId, dispatchId,
                        operation, Outcome.SUCCEEDED, null)
                : MaintenanceResult.frontend(taskId, dispatchId,
                        Outcome.SUCCEEDED, null);
        assertThat(new MaintenanceResultStore(accounts, repository)
                .accept(node, result)).isTrue();
    }

    private static java.net.Socket startUpload(int port, String headers, String status) throws Exception {
        java.net.Socket socket = new java.net.Socket("127.0.0.1", port);
        try {
            socket.setSoTimeout(10000);
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            readHeaders(socket, status);
            return socket;
        } catch (Exception | AssertionError failed) {
            socket.close();
            throw failed;
        }
    }

    private static void awaitStagedUploads(Path packages, int expected, long minimumBytes) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        do {
            int count = 0;
            boolean written = true;
            try (java.nio.file.DirectoryStream<Path> pending = java.nio.file.Files.newDirectoryStream(packages, "*.part")) {
                for (Path part : pending) {
                    count++;
                    if (minimumBytes > 0 && java.nio.file.Files.size(part) < minimumBytes) written = false;
                }
            }
            if (count == expected && written) return;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Expected " + expected + " staged uploads with at least " + minimumBytes + " bytes each");
    }

    private static void readHeaders(java.net.Socket socket, String status) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        int tail = 0;
        while (tail != 0x0d0a0d0a && bytes.size() < 8192) {
            int next = socket.getInputStream().read();
            if (next < 0) break;
            bytes.write(next);
            tail = tail << 8 | next;
        }
        assertThat(bytes.toString("US-ASCII")).startsWith("HTTP/1.1 " + status + " ");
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

    @Test void returnsMysqlAnalysisOptionsThroughTheAuthorizedBindingOnly() throws Exception {
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("private-db", Operation.RELATIONS_ANALYSIS, "resource-db", fingerprint, "MYSQL")));
        targets.publishEntry(entry, 1, Collections.singletonList(
                new EntryTarget("fields", Operation.RELATIONS_ANALYSIS, executor, 2, "private-db")));
        assertThat(call(HttpMethod.GET, base + "/relations-analysis-targets", owner, null, null, 200))
                .isEqualTo(JSON.readTree("{\"targets\":[{\"targetId\":\"fields\",\"settingsRevision\":2,\"databaseType\":\"MYSQL\"}]}"));
        call(HttpMethod.GET, "/api/maintenance/nodes/" + executor + "/relations-analysis-targets", owner, null, null, 403);
    }

    @ParameterizedTest
    @EnumSource(value = Operation.class, names = { "RELATIONS_ANALYSIS", "RELATIONS_SOURCE" })
    void readsDetailedRelationsOnlyFromTheAuthorizedEntryAndRequestOwner(Operation operation) throws Exception {
        boolean source = operation == Operation.RELATIONS_SOURCE;
        String action = source ? "/relations-source" : "/relations-analysis";
        String field = source ? "object" : "query";
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("private-db", operation, "resource-db", fingerprint)));
        targets.publishEntry(entry, 1, Collections.singletonList(
                new EntryTarget("fields", operation, executor, 2, "private-db")));
        String route = base + action;
        assertThat(call(HttpMethod.GET, route + "-targets", owner, null, null, 200)
                .path("targets").get(0).path("targetId").asText()).isEqualTo("fields");
        String proof = unlocks.issue(owner.getAccountId(), owner.getToken(), "analysis-window", SECONDARY,
                ignored -> true).getSecret();
        ObjectNode body = JSON.createObjectNode().put("targetId", "fields").put("settingsRevision", 2)
                .put("requestKey", "analysis-1").put("windowId", "analysis-window");
        if (source) body.putObject(field).put("name", "P_TEST").put("type", "PROCEDURE").put("line", 0).put("offset", 0);
        else body.putObject(field).put("query", "EMP.ID").put("direction", "both").put("depth", 2)
                .put("candidates", false).put("analysis", "update");
        call(HttpMethod.POST, route + "-jobs", owner, body, null, 403);
        ObjectNode malformed = body.deepCopy();
        ((ObjectNode) malformed.get(field)).put("schema", "OTHER");
        call(HttpMethod.POST, route + "-jobs", owner, malformed, proof, 400);
        String id = call(HttpMethod.POST, route + "-jobs", owner, body, proof, 202).path("taskId").asText();
        String job = route + "-jobs/" + id;
        assertThat(call(HttpMethod.GET, job, owner, null, null, 200).path("data").isNull()).isTrue();

        MaintenanceOfferEndpoint endpoint = new MaintenanceOfferEndpoint(new MaintenanceClaimStore(database), () -> true);
        String epoch = java.util.UUID.randomUUID().toString();
        String lease = java.util.UUID.randomUUID().toString();
        ObjectNode poll = JSON.createObjectNode().put("receiverId", java.util.UUID.randomUUID().toString())
                .put(source ? "relationSourceReady" : "relationAnalysisReady", true);
        JsonNode dispatch = endpoint.poll(executor, epoch, lease, poll, () -> true);
        String dispatchId = dispatch.path("dispatchId").asText();
        assertThat(endpoint.poll(executor, epoch, lease, poll.put("taskId", id).put("dispatchId", dispatchId),
                () -> true).asBoolean()).isTrue();
        ObjectNode data = JSON.createObjectNode().put("schema", "HR_LOCAL");
        if (source) {
            data.setAll((ObjectNode) body.get(field));
            data.put("text", "BEGIN NULL; END;\n").putNull("nextLine").putNull("nextOffset").put("limited", false);
        } else {
            data.put("query", "EMP.ID").put("databaseType", "DM").put("analysis", "update")
                    .put("truncated", false).put("cached", false).put("rootId", "object:1:column:ID").putNull("snapshotAt");
            data.putArray("nodes");
            data.putArray("edges");
            data.putArray("warnings");
            data.putObject("coverage");
        }
        assertThat(new com.hrtoolkit.console.platform.maintenance.MaintenanceResultStore(accounts, repository).accept(
                executor, com.hrtoolkit.console.platform.maintenance.MaintenanceResult.relationDetail(id, dispatchId, operation,
                        com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome.SUCCEEDED, data, null))).isTrue();
        assertThat(call(HttpMethod.GET, job, owner, null, null, 200).path("data")).isEqualTo(data);
        call(HttpMethod.GET, base + "/relations-jobs/" + id, owner, null, null, 404);
        call(HttpMethod.GET, job, operator("other-reader"), null, null, 404);
        call(HttpMethod.GET, "/api/maintenance/nodes/" + executor + action + "-jobs/" + id,
                owner, null, null, 404);
        accounts.replaceGrants(admin, owner.getAccountId(), Collections.singleton(executor),
                Collections.singleton("db.relations"));
        call(HttpMethod.GET, job, owner, null, null, 404);
    }

    @Test void backupOperationsRequireTheirOwnFeatureAndExposeOnlyOwnedTypedJobs() throws Exception {
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Arrays.asList(
                new ExecutionTarget("physical-plan", BACKUP_PLAN_READ, "backup-resource", fingerprint),
                new ExecutionTarget("physical-plan", BACKUP_PLAN_UPDATE, "backup-resource", fingerprint),
                new ExecutionTarget("physical-plan", BACKUP_HISTORY, "backup-resource", fingerprint)));
        targets.publishEntry(entry, 1, Arrays.asList(
                new EntryTarget("alias-plan", BACKUP_PLAN_READ, executor, 2, "physical-plan"),
                new EntryTarget("alias-plan", BACKUP_PLAN_UPDATE, executor, 2, "physical-plan"),
                new EntryTarget("alias-plan", BACKUP_HISTORY, executor, 2, "physical-plan")));
        CenterSessionService.Session scheduler = operator("scheduler", "db.backup.schedule");
        CenterSessionService.Session history = operator("historian", "db.backup.mode");
        String edit = base + "/backup-plan-update-jobs";
        String plan = base + "/backup-plan-read-jobs";
        JsonNode visible = call(HttpMethod.GET, base + "/backup-plan-read-targets", scheduler, null, null, 200);
        assertThat(visible.path("targets").get(0).path("targetId").asText()).isEqualTo("alias-plan");
        call(HttpMethod.GET, base + "/backup-history-targets", scheduler, null, null, 403);
        call(HttpMethod.GET, base + "/backup-history-targets", history, null, null, 200);
        call(HttpMethod.GET, base + "/backup-plan-read-targets", owner, null, null, 403);

        String proof = unlocks.issue(scheduler.getAccountId(), scheduler.getToken(), "window-b", SECONDARY,
                ignored -> accounts.canPerformBusiness(scheduler.getAuthorization(), entry, "db.backup.schedule")).getSecret();
        ObjectNode body = JSON.createObjectNode().put("targetId", "alias-plan").put("settingsRevision", 2)
                .put("requestKey", "edit-1").put("windowId", "window-b");
        body.putObject("update").put("expectedRevision", 0).put("enabled", true).put("zone", "UTC").put("time", "02:15");
        ObjectNode injected = body.deepCopy();
        ((ObjectNode) injected.path("update")).put("backupRoot", "/fixture");
        call(HttpMethod.POST, edit, scheduler, injected, proof, 400);
        call(HttpMethod.POST, edit, history, body, proof, 403);
        call(HttpMethod.POST, edit, scheduler, body, null, 403);
        String task = call(HttpMethod.POST, edit, scheduler, body, proof, 202).path("taskId").asText();
        JsonNode job = call(HttpMethod.GET, edit + "/" + task, scheduler, null, null, 200);
        assertThat(job).isEqualTo(JSON.createObjectNode().put("taskId", task).put("status", "QUEUED")
                .putNull("outcome").putNull("data"));
        call(HttpMethod.GET, plan + "/" + task, scheduler, null, null, 404);
        call(HttpMethod.GET, edit + "/" + task, operator("another-scheduler", "db.backup.schedule"), null, null, 404);
    }

    @Test void deletionRequiresTheAuthorizedTargetAndCurrentWindowProof() throws Exception {
        String path = base + "/backup-artifact-delete";
        assertThat(routes.allowedMethod(path + "-jobs")).isEqualTo("POST");
        Operation operation = Operation.BACKUP_ARTIFACT_DELETE;
        String token = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("physical-plan", operation, "backup-resource", token)));
        targets.publishEntry(entry, 1, Collections.singletonList(
                new EntryTarget("alias-plan", operation, executor, 2, "physical-plan")));
        CenterSessionService.Session remover = operator("remover", "db.backup.mode", "db.backup.delete");
        CenterSessionService.Session reader = operator("reader", "db.backup.mode");
        call(HttpMethod.GET, path + "-targets", reader, null, null, 403);
        assertThat(call(HttpMethod.GET, path + "-targets", remover, null, null, 200).path("targets").get(0)
                .path("targetId").asText()).isEqualTo("alias-plan");

        String proof = unlocks.issue(remover.getAccountId(), remover.getToken(), "delete-window", SECONDARY,
                ignored -> accounts.canPerformBusiness(remover.getAuthorization(), entry, "db.backup.delete")).getSecret();
        ObjectNode body = JSON.createObjectNode().put("targetId", "alias-plan").put("settingsRevision", 2)
                .put("requestKey", "remove-1").put("windowId", "delete-window");
        body.putObject("artifact").put("attemptId", "383339ee-71ca-4ea0-b46b-33918507b034").put("artifactToken", token);
        call(HttpMethod.POST, path + "-jobs", remover, body.deepCopy().put("windowId", "different-window"), proof, 403);
        call(HttpMethod.POST, path + "-jobs", remover, body.deepCopy().put("targetId", "physical-plan"), proof, 409);
        ObjectNode injected = body.deepCopy();
        ((ObjectNode) injected.path("artifact")).put("path", "/fixture");
        call(HttpMethod.POST, path + "-jobs", remover, injected, proof, 400);
        JsonNode admitted = call(HttpMethod.POST, path + "-jobs", remover, body, proof, 202);
        assertThat(call(HttpMethod.POST, path + "-jobs", remover, body, proof, 200)).isEqualTo(admitted);
        String jobPath = path + "-jobs/" + admitted.path("taskId").asText();
        assertThat(call(HttpMethod.GET, jobPath, remover, null, null, 200).toString()).doesNotContain(token);
        call(HttpMethod.GET, jobPath, reader, null, null, 404);
        assertThat(activity.get()).isEqualTo(1);
    }

    @Test void downloadRequiresDistinctGrantAndRetiresAnAbandonedBrowserResponse() throws Exception {
        String path = base + "/backup-artifact-download-jobs";
        assertThat(routes.allowedMethod(path)).isNull();
        Operation operation = Operation.BACKUP_ARTIFACT_DOWNLOAD;
        String token = String.join("", Collections.nCopies(64, "a"));
        targets.publishExecution(executor, 1, Collections.singletonList(
                new ExecutionTarget("physical-plan", operation, "backup-resource", token)));
        targets.publishEntry(entry, 1, Collections.singletonList(
                new EntryTarget("alias-plan", operation, executor, 2, "physical-plan")));
        CenterSessionService.Session downloader = operator("downloader", "db.backup.mode", "db.backup.download");
        CenterSessionService.Session reader = operator("history-only", "db.backup.mode");
        String proof = unlocks.issue(downloader.getAccountId(), downloader.getToken(), "download-window", SECONDARY,
                ignored -> accounts.canPerformBusiness(downloader.getAuthorization(), entry, "db.backup.download")).getSecret();
        ObjectNode body = JSON.createObjectNode().put("targetId", "alias-plan").put("settingsRevision", 2)
                .put("requestKey", "download-1").put("windowId", "download-window");
        body.putObject("artifact").put("attemptId", "383339ee-71ca-4ea0-b46b-33918507b034")
                .put("artifactToken", token).put("sizeBytes", 128);
        String generation = java.util.UUID.randomUUID().toString();
        try (com.hrtoolkit.console.platform.transport.BackupDownloadBroker broker =
                     new com.hrtoolkit.console.platform.transport.BackupDownloadBroker()) {
            routes = new MaintenanceBrowserRoutes(database, accounts, repository,
                    windowOpen::get, activity::incrementAndGet, generation, broker);
            call(HttpMethod.POST, path, reader, body, proof, 403);
            call(HttpMethod.POST, path, downloader, body, null, 403);
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, path);
            request.headers().set("X-Unlock-Token", proof);
            try {
                FullHttpResponse response = routes.handle(path, request, downloader, body, unlocks);
                try {
                    assertThat(response).isInstanceOf(MaintenanceDownloadResponse.class);
                    ((MaintenanceDownloadResponse) response).abandon();
                } finally {
                    response.release();
                }
            } finally {
                request.release();
            }
            call(HttpMethod.POST, path, downloader, body, proof, 409);
            assertThat(activity.get()).isEqualTo(1);
        }
    }

    @Test void sourceAndAnalysisUnderTheSameAliasMustUseTheSameDatabaseBinding() throws Exception {
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        assertThatThrownBy(() -> targets.publishExecution(executor, 1, Arrays.asList(
                new ExecutionTarget("same", Operation.RELATIONS_ANALYSIS, "r1", fingerprint),
                new ExecutionTarget("same", Operation.RELATIONS_SOURCE, "r2", fingerprint))))
                .isInstanceOf(IllegalArgumentException.class);
        targets.publishExecution(executor, 1, Arrays.asList(
                new ExecutionTarget("same", Operation.RELATIONS_ANALYSIS, "r1", fingerprint),
                new ExecutionTarget("same", Operation.RELATIONS_SOURCE, "r1", fingerprint),
                new ExecutionTarget("other", Operation.RELATIONS_SOURCE, "r2", fingerprint)));
        assertThatThrownBy(() -> targets.publishEntry(entry, 1, Arrays.asList(
                new EntryTarget("relations", Operation.RELATIONS_ANALYSIS, executor, 2, "same"),
                new EntryTarget("relations", Operation.RELATIONS_SOURCE, executor, 2, "other"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(targets.publishEntry(entry, 1, Arrays.asList(
                new EntryTarget("relations", Operation.RELATIONS_ANALYSIS, executor, 2, "same"),
                new EntryTarget("relations", Operation.RELATIONS_SOURCE, executor, 2, "same")))).isEqualTo(2);
    }

    @Test void rejectsBackupAliasesThatReadOnePlanAndWriteAnother() throws Exception {
        String fingerprint = String.join("", Collections.nCopies(64, "a"));
        String otherFingerprint = String.join("", Collections.nCopies(64, "b"));
        assertThatThrownBy(() -> targets.publishExecution(executor, 1, Arrays.asList(
                new ExecutionTarget("first", BACKUP_PLAN_READ, "resource-a", fingerprint),
                new ExecutionTarget("first", BACKUP_PLAN_UPDATE, "resource-b", fingerprint))))
                .isInstanceOf(IllegalArgumentException.class);
        targets.publishExecution(executor, 1, Arrays.asList(
                new ExecutionTarget("first", BACKUP_PLAN_READ, "resource-a", fingerprint),
                new ExecutionTarget("second", BACKUP_PLAN_UPDATE, "resource-b", otherFingerprint)));
        assertThatThrownBy(() -> targets.publishEntry(entry, 1, Arrays.asList(
                new EntryTarget("alias-plan", BACKUP_PLAN_READ, executor, 2, "first"),
                new EntryTarget("alias-plan", BACKUP_PLAN_UPDATE, executor, 2, "second"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(targets.publishEntry(entry, 1, Arrays.asList(
                new EntryTarget("first-alias", BACKUP_PLAN_READ, executor, 2, "first"),
                new EntryTarget("second-alias", BACKUP_PLAN_UPDATE, executor, 2, "second")))).isEqualTo(2);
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
        return operator(name, "db.relations");
    }

    private CenterSessionService.Session operator(String name, String... features) {
        String id = accounts.createOperator(admin, name, INITIAL, Collections.singleton(entry),
                new HashSet<>(Arrays.asList(features))).getId();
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
