package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import java.io.IOException;
import java.util.UUID;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.EnumSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MaintenanceNodeConfigTest {
    @TempDir Path directory;
    private Path configuration;
    private Path credential;
    private String url;

    @BeforeEach void prepare() throws Exception {
        assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null
                || Files.getFileAttributeView(directory, AclFileAttributeView.class) != null);
        directory = directory.toRealPath();
        configuration = directory.resolve("maintenance.yml");
        credential = directory.resolve("fixture-credentials.yml");
        url = "jdbc:h2:file:" + directory.resolve("fixture").toString().replace('\\', '/');
        try (Connection connection = DriverManager.getConnection(url, "sa", "fixture-password");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE PUBLIC.TEST_TABLE (ID INTEGER)");
        }
        writePrivate(credential, "username: sa\npassword: fixture-password\n");
    }

    @Test void loadsPrivateScopeAndReadsOnlyTheFixedFixtureMetadata() throws Exception {
        writePrivate(configuration, inventory(target("relations", "fixture-db", url, "fixture-credentials.yml")));
        MaintenanceNodeConfig config = MaintenanceNodeConfig.load(configuration);
        assertThat(config.getScope().getNodeId()).isEqualTo("test-node");
        assertThat(config.getReaders()).containsOnlyKeys("fixture-db");
        assertThat(config.getReaders().get("fixture-db").countTables(() -> true)).isEqualTo(1);
        assertThat(config.getUpgradeTargets()).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"DM", "MYSQL"})
    void refusesUpgradeOnRemoteDatabaseEvenWhenLocalPathsAreDeclared(String engine) throws Exception {
        String key = String.join("", Collections.nCopies(64, "a"));
        String local = directory.toString().replace('\\', '/');
        writePrivate(configuration, "nodeId: test-node\nrevision: 1\nscopeKey: '" + key + "'\n"
                + "databaseLockDirectory: '" + local + "/locks'\n"
                + "databaseUpgradeRuntimeDirectory: '" + local + "/updtab'\n"
                + "targets:\n  - targetId: database\n    resourceId: hr-db\n    driver: " + engine + "\n"
                + "    host: db.example.test\n    port: 5236\n    schema: HR\n"
                + "    credentialFile: fixture-credentials.yml\n    databaseUpgrade: true\n");
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration))
                .isInstanceOf(IOException.class).hasMessage("Database upgrade requires a local database target and pinned runtime");
    }

    @Test void loadsPrivateSqlObservationTargetWithoutPublishingItAsARelationsTarget() throws Exception {
        writePrivate(credential, "username: observer\npassword: observer-fixture-password\n");
        writePrivate(configuration, sqlObservationInventory("fixture-credentials.yml"));
        MaintenanceNodeConfig config = MaintenanceNodeConfig.load(configuration);
        assertThat(config.getSqlObservationTargets()).containsOnlyKeys("hr2-sql");
        assertThat(config.getReaders()).isEmpty();
        assertThat(config.getScope().getTargets()).extracting(target -> target.getOperation().name())
                .containsExactly("SQL_OBSERVATION");
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
        com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator leases =
                new com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator(clock::get, session -> true);
        com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator.Lease original = leases.connect("center");
        MaintenanceSqlObservationTarget target = config.getSqlObservationTargets().get("hr2-sql");
        assertThatThrownBy(() -> target.open(leases, original, () -> false))
                .isInstanceOf(IllegalStateException.class);
        try (com.hrtoolkit.console.features.database.debug.SqlDebugService observer =
                     target.open(leases, original, () -> true)) {
            assertThat(observer.view("window", "view", null))
                    .containsEntry("username", "DMDEMOTEST")
                    .doesNotContainValue("observer");
            clock.set(java.time.Duration.ofSeconds(30).toNanos());
            assertThatThrownBy(() -> target.open(leases, original, () -> true))
                    .isInstanceOf(IllegalStateException.class);
            leases.connect("center");
            assertThatThrownBy(() -> observer.view("window", "view", null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void opensOnlyAnObservationBoundToTheExactNodeScopeAndLease() throws Exception {
        writePrivate(credential, "username: observer\npassword: observer-fixture-password\n");
        writePrivate(configuration, sqlObservationInventory("fixture-credentials.yml"));
        MaintenanceNodeConfig config = MaintenanceNodeConfig.load(configuration);
        NodeLeaseCoordinator leases = new NodeLeaseCoordinator(System::nanoTime, session -> true);
        NodeLeaseCoordinator.Lease lease = leases.connect(UUID.randomUUID().toString());
        String pin = config.getScope().getTargets().get(0).getScopeFingerprint();
        MaintenanceDispatch dispatch = sqlObservationDispatch(lease, 1, pin);
        assertThatThrownBy(() -> config.openSqlObservation(dispatch, leases, lease, () -> true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> config.openSqlObservation(sqlObservationDispatch(lease, 2, pin)
                .withContinuousLease(lease.getGeneration()), leases, lease, () -> true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> config.openSqlObservation(sqlObservationDispatch(lease, 1,
                String.join("", Collections.nCopies(64, "f"))).withContinuousLease(lease.getGeneration()),
                leases, lease, () -> true)).isInstanceOf(IllegalStateException.class);
        try (MaintenanceNodeConfig.SqlObservationSession session = config.openSqlObservation(
                dispatch.withContinuousLease(lease.getGeneration()), leases, lease, () -> true)) {
            assertThat(session.snapshot(null)).containsEntry("username", "DMDEMOTEST").containsEntry("total", 0);
            NodeLeaseCoordinator.Lease replacement = leases.connect(lease.getCenterSessionId());
            assertThatThrownBy(() -> config.openSqlObservation(dispatch.withContinuousLease(lease.getGeneration()),
                    leases, replacement, () -> true)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> session.snapshot(null)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void boundsObservationPagesBySerializedBytesWithoutDroppingFollowingRows() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        java.util.Map<String, Object> snapshot = new java.util.LinkedHashMap<>();
        snapshot.put("running", true);
        snapshot.put("total", 3);
        snapshot.put("rows", java.util.Arrays.asList(
                Collections.singletonMap("sql", "SELECT 1"),
                Collections.singletonMap("sql", String.join("", Collections.nCopies(24000, "测"))),
                Collections.singletonMap("sql", "SELECT 3")));
        com.fasterxml.jackson.databind.JsonNode page = SqlObservationPage.project(snapshot, 0);
        assertThat(json.writeValueAsBytes(page).length).isLessThan(60000);
        assertThat(page.path("rows").get(0).path("sql").asText()).isEqualTo("SELECT 1");
        assertThat(page.path("nextOffset").asInt()).isEqualTo(1);
        page = SqlObservationPage.project(snapshot, 1);
        assertThat(page.path("oversizeRow").asInt()).isEqualTo(1);
        assertThat(page.path("nextOffset").asInt()).isEqualTo(2);
        page = SqlObservationPage.project(snapshot, 2);
        assertThat(page.path("rows").get(0).path("sql").asText()).isEqualTo("SELECT 3");
        assertThat(page.path("nextOffset").isNull()).isTrue();
    }

    @Test void keepsContinuationsOnTheOriginalSnapshotUntilRefresh() throws Exception {
        java.util.Map<String, Object> snapshot = new java.util.LinkedHashMap<>();
        java.util.List<java.util.Map<String, String>> rows = new java.util.ArrayList<>();
        String longSql = String.join("", Collections.nCopies(18000, "测"));
        rows.add(Collections.singletonMap("sql", longSql + " first"));
        rows.add(Collections.singletonMap("sql", longSql + " second"));
        snapshot.put("rows", rows);

        SqlObservationPage pages = new SqlObservationPage();
        com.fasterxml.jackson.databind.JsonNode first = pages.start(snapshot);
        String token = first.path("snapshotId").asText();
        assertThat(first.path("nextOffset").asInt()).isEqualTo(1);
        rows.add(0, Collections.singletonMap("sql", "newly collected"));
        com.fasterxml.jackson.databind.JsonNode second = pages.continueFrom(token, 1);
        assertThat(second.path("rows").get(0).path("sql").asText()).endsWith(" second");
        assertThat(second.path("matched").asInt()).isEqualTo(2);
        assertThat(second.path("nextOffset").isNull()).isTrue();

        com.fasterxml.jackson.databind.JsonNode refreshed = pages.start(snapshot);
        assertThat(refreshed.path("rows").get(0).path("sql").asText()).isEqualTo("newly collected");
        assertThatThrownBy(() -> pages.continueFrom(token, 1)).isInstanceOf(IllegalArgumentException.class);
        String refreshedToken = refreshed.path("snapshotId").asText();
        pages.clear();
        assertThatThrownBy(() -> pages.continueFrom(refreshedToken, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    private static MaintenanceDispatch sqlObservationDispatch(NodeLeaseCoordinator.Lease lease, long revision, String pin) {
        return new MaintenanceDispatch(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "test-node",
                revision, "hr2-sql", "hr2-sql", Operation.SQL_OBSERVATION, lease.getCenterSessionId(), 1, pin);
    }

    @Test void rejectsSqlObservationWithBusinessCredentialsOrUntrustedEndpoint() throws Exception {
        String inventory = sqlObservationInventory("fixture-credentials.yml");
        writePrivate(credential, "username: dmdemotest\npassword: observer-fixture-password\n");
        reject(inventory);
        writePrivate(credential, "username: observer\npassword: observer-fixture-password\n");
        reject(inventory.replace("127.0.0.1", "127.0.0.1?user=other"));
        reject(inventory.replace("fixture-credentials.yml", "../fixture-credentials.yml"));
        reject(inventory.replace("    credentialFile:", "    password: inline-secret\n    credentialFile:"));
    }

    private String sqlObservationInventory(String filename) {
        return "nodeId: test-node\nrevision: 1\ntargets: []\nscopeKey: bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\nsqlObservationTargets:\n"
                + "  - targetId: hr2-sql\n    host: 127.0.0.1\n    port: 5236\n"
                + "    observedUsername: DMDEMOTEST\n    credentialFile: " + filename + "\n";
    }

    @Test void exportsDistinctPrivateBackupScopesWithoutOpeningTheMailbox() throws Exception {
        String mailbox = directory.resolve("mailbox").toString().replace('\\', '/');
        String binding = String.join("", Collections.nCopies(64, "a"));
        writePrivate(configuration, "nodeId: test-node\nrevision: 1\ntargets: []\n"
                + "scopeKey: '" + binding + "'\n" + backupTarget(mailbox, binding));
        MaintenanceNodeConfig config = MaintenanceNodeConfig.load(configuration);
        assertThat(config.getScope().getTargets()).extracting(target -> target.getOperation().name())
                .containsExactlyInAnyOrder("BACKUP_PLAN_READ", "BACKUP_PLAN_UPDATE", "BACKUP_HISTORY", "BACKUP_ARTIFACT_DELETE", "BACKUP_ARTIFACT_DOWNLOAD");
        assertThat(config.getScope().getTargets()).extracting(target -> target.getScopeFingerprint())
                .doesNotContainNull().doesNotHaveDuplicates();
        assertThat(config.getReaders()).isEmpty();
    }

    @Test void refusesBackupTargetsWithoutPrivateKeyOrWithUnnormalizedDirectory() throws Exception {
        String inventory = "nodeId: test-node\nrevision: 1\ntargets: []\n";
        String mailbox = directory.resolve("mailbox").toString().replace('\\', '/');
        String binding = String.join("", Collections.nCopies(64, "a"));
        writePrivate(configuration, inventory + backupTarget(mailbox, binding));
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration))
                .isInstanceOf(IOException.class).hasMessageContaining("scope key");
        writePrivate(configuration, inventory + "scopeKey: '" + binding + "'\n"
                + backupTarget(mailbox + "/../other", binding));
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration))
                .isInstanceOf(IOException.class).hasMessageContaining("mailbox directory");
    }

    @Test void bindsOnlyEnabledServiceActionsAndChangesScopeWhenTheUnitChanges() throws Exception {
        String base = "nodeId: test-node\nrevision: 1\ntargets: []\nscopeKey: '" + String.join("", Collections.nCopies(64, "b")) + "'\n";
        String service = serviceTarget("application", "tomcat", "hr2-tomcat.service", "[START, RESTART]");
        writePrivate(configuration, base + "middlewareTargets:\n" + service);
        MaintenanceNodeConfig first = MaintenanceNodeConfig.load(configuration);
        assertThat(first.getMiddlewareControls()).containsOnlyKeys("tomcat");
        assertThat(first.getScope().getTargets()).extracting(target -> target.getOperation().name())
                .containsExactlyInAnyOrder("MIDDLEWARE_START", "MIDDLEWARE_RESTART");
        assertThat(first.getScope().getTargets()).extracting(target -> target.getResourceId())
                .containsOnly("tomcat");
        assertThat(first.getScope().getTargets()).extracting(target -> target.getScopeFingerprint())
                .doesNotContainNull().doesNotHaveDuplicates();
        writePrivate(configuration, base + "middlewareTargets:\n" + service.replace("hr2-tomcat", "lab-tomcat"));
        assertThat(MaintenanceNodeConfig.load(configuration).getScope().getTargets())
                .extracting(target -> target.getScopeFingerprint())
                .doesNotContainAnyElementsOf(first.getScope().getTargets().stream()
                        .map(target -> target.getScopeFingerprint()).collect(java.util.stream.Collectors.toList()));
    }

    @Test void rejectsMiddlewareWithoutScopeKeyOrWithUnboundedActionsAndDuplicateUnits() throws Exception {
        String base = "nodeId: test-node\nrevision: 1\ntargets: []\n";
        String scope = "scopeKey: '" + String.join("", Collections.nCopies(64, "b")) + "'\n";
        String service = serviceTarget("application", "tomcat", "hr2-tomcat.service", "[STOP]");
        reject(base + "middlewareTargets:\n" + service);
        reject(base + scope + "middlewareTargets:\n" + service.replace("[STOP]", "[STOP, STOP]"));
        reject(base + scope + "middlewareTargets:\n" + service.replace("[STOP]", "[RELOAD]"));
        reject(base + scope + "middlewareTargets:\n" + service.replace("[STOP]", "[]"));
        reject(base + scope + "middlewareTargets:\n" + service.replace("hr2-tomcat.service", "*.service"));
        reject(base + scope + "middlewareTargets:\n" + service
                + serviceTarget("other", "other-resource", "hr2-tomcat.service", "[START]"));
    }

    @Test void bindsBackendPackageToTheSameResourceAsItsServiceActions() throws Exception {
        String base = "nodeId: test-node\nrevision: 1\ntargets: []\nscopeKey: '"
                + String.join("", Collections.nCopies(64, "b")) + "'\nmiddlewareTargets:\n";
        String service = serviceTarget("application", "tomcat", "hr2-tomcat.service", "[START, STOP]");
        Path firstWar = Files.write(directory.resolve("longshine.war"), new byte[]{1});
        Path otherWar = Files.write(directory.resolve("other.war"), new byte[]{2});
        Path interfaceJar = Files.write(directory.resolve("interface.jar"), new byte[]{3});
        Path history = Files.createDirectory(directory.resolve("package-history"));
        String packages = backendPackage("warPackage", firstWar, history)
                + backendPackage("interfacePackage", interfaceJar, history);
        String config = base + service + packages;
        writePrivate(configuration, config);
        MaintenanceNodeConfig first = MaintenanceNodeConfig.load(configuration);
        assertThat(first.getScope().getTargets()).extracting(target -> target.getOperation().name())
                .containsExactlyInAnyOrder("MIDDLEWARE_START", "MIDDLEWARE_STOP", "WAR_PUBLISH", "INTERFACE_PUBLISH");
        assertThat(first.getScope().getTargets()).extracting(target -> target.getResourceId()).containsOnly("tomcat");
        assertThat(first.backendPackages(Operation.WAR_PUBLISH)).containsOnlyKeys("tomcat");
        assertThat(first.backendPackages(Operation.INTERFACE_PUBLISH)).containsOnlyKeys("tomcat");
        assertThat(first.backendPackages(Operation.WAR_PUBLISH).get("tomcat").hasStartupProbe()).isFalse();

        String fingerprint = first.getScope().getTargets().stream()
                .filter(target -> "WAR_PUBLISH".equals(target.getOperation().name())).findFirst().get()
                .getScopeFingerprint();
        String probe = "      startupPort: 8081\n      startupTimeoutSeconds: 180\n";
        String withProbe = base + service + backendPackage("warPackage", firstWar, history) + probe;
        writePrivate(configuration, withProbe);
        MaintenanceNodeConfig ready = MaintenanceNodeConfig.load(configuration);
        assertThat(ready.backendPackages(Operation.WAR_PUBLISH).get("tomcat").hasStartupProbe()).isTrue();
        assertThat(ready.getScope().getTargets()).extracting(target -> target.getScopeFingerprint())
                .doesNotContain(fingerprint);
        reject(withProbe.replace("8081", "0"));
        reject(withProbe.replace("180", "3601"));
        String redis = "      redis:\n        port: 6380\n        database: 3\n        password: ''\n";
        writePrivate(configuration, withProbe + redis);
        String boundScope = MaintenanceNodeConfig.load(configuration).getScope().getTargets().stream()
                .filter(target -> target.getOperation() == Operation.WAR_PUBLISH).findFirst().get().getScopeFingerprint();
        writePrivate(configuration, withProbe + redis.replace("database: 3", "database: 4"));
        assertThat(MaintenanceNodeConfig.load(configuration).getScope().getTargets())
                .extracting(target -> target.getScopeFingerprint()).doesNotContain(boundScope);
        reject(withProbe + redis.replace("database: 3", "database: -1"));
        reject(base + service + backendPackage("interfacePackage", interfaceJar, history) + redis);
        writePrivate(configuration, base + service + backendPackage("warPackage", otherWar, history));
        assertThat(MaintenanceNodeConfig.load(configuration).getScope().getTargets())
                .extracting(target -> target.getScopeFingerprint()).doesNotContain(fingerprint);
        reject(config + serviceTarget("other", "other-service", "other.service", "[START]")
                + backendPackage("warPackage", firstWar, history));
        reject(base + service + backendPackage("interfacePackage", firstWar, history));
    }

    private static String backendPackage(String kind, Path path, Path history) {
        return "    " + kind + ":\n      path: '" + path.toString().replace('\\', '/')
                + "'\n      historyDirectory: '" + history.toString().replace('\\', '/') + "'\n";
    }

    private String serviceTarget(String target, String resource, String unit, String actions) {
        String executable = directory.resolve("systemctl").toString().replace('\\', '/');
        return "  - targetId: " + target + "\n    resourceId: " + resource
                + "\n    systemctlPath: '" + executable + "'\n    unit: '" + unit + "'\n    actions: "
                + actions + "\n    timeoutSeconds: 30\n";
    }

    @Test void bindsFrontendPublicationToOneLocalDirectoryAndItsModes() throws Exception {
        String live = Files.createDirectory(directory.resolve("webapp")).toString().replace('\\', '/');
        String prefix = "nodeId: test-node\nrevision: 1\ntargets: []\nscopeKey: '" + String.join("", Collections.nCopies(64, "a")) + "'\n";
        String target = "frontendTargets:\n  - targetId: web\n    resourceId: application\n    directory: '" + live
                + "'\n    directoryMode: '0755'\n    fileMode: '0644'\n    expandedLimitBytes: 1048576\n";
        writePrivate(configuration, prefix + target);
        MaintenanceNodeConfig first = MaintenanceNodeConfig.load(configuration);
        assertThat(first.getFrontendTargets()).containsOnlyKeys("application");
        assertThat(first.getScope().getTargets()).extracting(row -> row.getOperation().name())
                .containsExactly("FRONTEND_PUBLISH");
        String fingerprint = first.getScope().getTargets().get(0).getScopeFingerprint();
        writePrivate(configuration, prefix + target.replace("0644", "0640"));
        assertThat(MaintenanceNodeConfig.load(configuration).getScope().getTargets().get(0).getScopeFingerprint())
                .isNotEqualTo(fingerprint);
        reject(prefix + target.replace(live, live + "/../webapp"));
        reject(prefix + target.replace("0755", "0077"));
        reject(prefix + target.replace("1048576", "0"));
        reject("nodeId: test-node\nrevision: 1\ntargets: []\n" + target);
    }

    private static String backupTarget(String mailbox, String binding) {
        return "backupTargets:\n  - targetId: backup\n    resourceId: fixed-plan\n"
                + "    mailboxDirectory: '" + mailbox + "'\n    mailboxBinding: '" + binding + "'\n";
    }

    @ParameterizedTest
    @ValueSource(strings = {"DM", "MYSQL"})
    void loadsNetworkTargetsAndUsesTheBundledDriverOnlyOnDemand(String driver) throws Exception {
        InetAddress address = "DM".equals(driver) ? networkFixtureAddress() : InetAddress.getByName("127.0.0.1");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ServerSocket endpoint = new ServerSocket(0, 1, address)) {
            endpoint.setSoTimeout(7000);
            writePrivate(configuration, inventory(networkTarget(driver, address.getHostAddress(),
                    Integer.toString(endpoint.getLocalPort()), "Fixture_1", "fixture-credentials.yml")));
            MaintenanceNodeConfig config = MaintenanceNodeConfig.load(configuration);
            assertThat(config.getReaders()).containsOnlyKeys("network-db");
            endpoint.setSoTimeout(200);
            assertThatThrownBy(endpoint::accept).isInstanceOf(SocketTimeoutException.class);
            endpoint.setSoTimeout(7000);
            Future<Boolean> received = executor.submit(() -> {
                try (Socket connection = endpoint.accept()) {
                    return connection.isConnected();
                }
            });
            assertThatThrownBy(() -> config.getReaders().get("network-db").countTables(() -> true))
                    .isInstanceOf(SQLException.class)
                    .hasMessageNotContaining("fixture-password")
                    .hasMessageNotContaining(address.getHostAddress())
                    .hasNoCause();
            assertThat(received.get(8, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test void registersNativeAnalysisAndRestrictsSourceToDameng() throws Exception {
        String dameng = networkTarget("DM", "db.example.test", "5236", "Fixture_1", "fixture-credentials.yml");
        String mysql = networkTarget("MYSQL", "127.0.0.1", "3306", "Fixture_1", "fixture-credentials.yml")
                .replace("network-relations", "mysql-relations").replace("network-db", "mysql-db");
        writePrivate(configuration, inventory(dameng + mysql));
        MaintenanceNodeConfig config = MaintenanceNodeConfig.load(configuration);
        com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget detailed = config.getScope()
                .getTargets().stream().filter(value -> value.getOperation() == Operation.RELATIONS_ANALYSIS)
                .findFirst().orElseThrow(AssertionError::new);
        assertThat(detailed.getResourceId()).isEqualTo("network-db");
        String overview = config.getScope().getTargets().stream()
                .filter(value -> value.getOperation() == Operation.RELATIONS_OVERVIEW && value.getResourceId().equals("network-db"))
                .findFirst().orElseThrow(AssertionError::new).getScopeFingerprint();
        assertThat(detailed.getScopeFingerprint()).matches("[a-f0-9]{64}").isNotEqualTo(overview);
        assertThat(config.getScope().getTargets()).filteredOn(value -> value.getOperation() == Operation.RELATIONS_ANALYSIS)
                .extracting(value -> value.getResourceId()).containsExactlyInAnyOrder("network-db", "mysql-db");
        assertThat(config.getScope().getTargets()).filteredOn(value -> value.getOperation() == Operation.RELATIONS_SOURCE)
                .extracting(value -> value.getResourceId()).containsExactly("network-db");
        long mysqlFingerprints = config.getScope().getTargets().stream()
                .filter(value -> value.getResourceId().equals("mysql-db"))
                .map(value -> value.getScopeFingerprint()).distinct().count();
        assertThat(mysqlFingerprints).isEqualTo(2);

    }

    @Test void interruptsTheBundledDamengDriverWhenTheServerStallsBeforeAuthentication() throws Exception {
        InetAddress address = networkFixtureAddress();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ServerSocket endpoint = new ServerSocket(0, 1, address)) {
            endpoint.setSoTimeout(7000);
            writePrivate(configuration, inventory(networkTarget("DM", address.getHostAddress(),
                    Integer.toString(endpoint.getLocalPort()), "FIXTURE_1", "fixture-credentials.yml")));
            MaintenanceNodeConfig config = MaintenanceNodeConfig.load(configuration);
            CountDownLatch finished = new CountDownLatch(1);
            Future<Integer> pending = executor.submit(() -> {
                try {
                    return config.getReaders().get("network-db").countTables(() -> true);
                } finally {
                    finished.countDown();
                }
            });
            try (Socket accepted = endpoint.accept()) {
                accepted.setSoTimeout(5000);
                assertThat(accepted.getInputStream().read()).isGreaterThanOrEqualTo(0);
                assertThat(pending.cancel(true)).isTrue();
                assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test void rechecksEligibilityBeforeOpeningTheNetworkConnection() throws Exception {
        InetAddress address = networkFixtureAddress();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ServerSocket endpoint = new ServerSocket(0, 1, address)) {
            endpoint.setSoTimeout(1500);
            writePrivate(configuration, inventory(networkTarget("DM", address.getHostAddress(),
                    Integer.toString(endpoint.getLocalPort()), "FIXTURE_1", "fixture-credentials.yml")));
            MaintenanceNodeConfig config = MaintenanceNodeConfig.load(configuration);
            Future<Boolean> received = executor.submit(() -> {
                try (ServerSocket listener = endpoint; Socket connection = listener.accept()) {
                    return connection.isConnected();
                } catch (SocketTimeoutException expected) {
                    return false;
                }
            });
            AtomicInteger checks = new AtomicInteger();
            assertThatThrownBy(() -> config.getReaders().get("network-db").countTables(() -> checks.getAndIncrement() == 0))
                    .isInstanceOf(SQLException.class);
            assertThat(checks).hasValue(2);
            assertThat(received.get(3, TimeUnit.SECONDS)).isFalse();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test void mysqlSourceCapabilityIsOptInAndRejectsArbitrarySql() throws Exception {
        String mysql = networkTarget("MYSQL", "db.example", "3306", "Fixture_1", "fixture-credentials.yml");
        writePrivate(configuration, inventory(mysql));
        assertThat(MaintenanceNodeConfig.load(configuration).getScope().getTargets())
                .noneMatch(item -> item.getOperation().name().equals("RELATIONS_SOURCE"));
        writePrivate(configuration, inventory(mysql + "    mysqlSourceCatalog: Tool_Meta\n"));
        assertThat(MaintenanceNodeConfig.load(configuration).getScope().getTargets())
                .anyMatch(item -> item.getOperation().name().equals("RELATIONS_SOURCE") && item.getScopeFingerprint() != null);
        reject(inventory(mysql + "    mysqlSourceCatalog: 'Tool_Meta.read_other()'\n"));
        reject(inventory(mysql.replace("driver: MYSQL", "driver: DM") + "    mysqlSourceCatalog: Tool_Meta\n"));
    }

    @Test void rejectsNetworkTargetsThatTryToSupplyUrlSyntaxOrCredentialPaths() throws Exception {
        String valid = networkTarget("MYSQL", "db.example", "3306", "Fixture_1", "fixture-credentials.yml");
        reject(inventory(valid + "    jdbcUrl: 'jdbc:mysql://other.example/data'\n"));
        reject(inventory(valid + "    properties: { allowMultiQueries: true }\n"));
        reject(inventory(valid.replace("db.example", "db.example,other.example")));
        reject(inventory(valid.replace("db.example", "db.example/another?allowMultiQueries=true")));
        reject(inventory(valid.replace("db.example", "127.1")));
        reject(inventory(valid.replace("db.example", "127.000.000.001")));
        reject(inventory(valid.replace("db.example", "127.0.0.256")));
        reject(inventory(valid.replace("Fixture_1", "Fixture_1?allowMultiQueries=true")));
        reject(inventory(valid.replace("3306", "65536")));
        reject(inventory(valid.replace("3306", "'3306'")));
        reject(inventory(valid.replace("fixture-credentials.yml", "../fixture-credentials.yml")));
    }

    @Test void rejectsDuplicateDeclaredNetworkScopesAcrossHostLetterCase() throws Exception {
        String first = networkTarget("MYSQL", "DB.example", "3306", "Fixture_1", "fixture-credentials.yml");
        String second = first.replace("DB.example", "db.example")
                .replace("network-relations", "other-relations").replace("network-db", "other-db");
        reject(inventory(first + second));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCALHOST", "test.localhost", "127.0.0.2", "0.0.0.0", "db.example", "192.0.2.10"})
    void requiresCanonicalLoopbackAddressForGuardedDamengTargets(String host) throws Exception {
        String lockPath = directory.resolve("database-locks").toString().replace('\\', '/');
        String target = networkTarget("DM", host, "5236", "FIXTURE_1", "fixture-credentials.yml");
        writePrivate(configuration, "databaseLockDirectory: '" + lockPath + "'\n" + inventory(target));

        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class)
                .hasMessage("Guarded local Dameng targets must use 127.0.0.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"LOCALHOST", "test.localhost", "127.0.0.2", "0.0.0.0"})
    void rejectsAlternateDamengLoopbackAddressesWithoutTheRegistry(String host) throws Exception {
        writePrivate(configuration, inventory(networkTarget("DM", host, "5236", "FIXTURE_1", "fixture-credentials.yml")));

        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class)
                .hasMessage("Guarded local Dameng targets must use 127.0.0.1");
    }

    @Test void requiresTheLockRegistryForCanonicalLocalDameng() throws Exception {
        String target = networkTarget("DM", "127.0.0.1", "5236", "FIXTURE_1", "fixture-credentials.yml");
        writePrivate(configuration, inventory(target));

        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class)
                .hasMessage("Local Dameng maintenance requires databaseLockDirectory");
    }

    @Test void rejectsAnUnprovisionedLockForLocalDamengAtLoad() throws Exception {
        String lockPath = directory.resolve("missing-database-locks").toString().replace('\\', '/');
        String target = networkTarget("DM", "127.0.0.1", "5236", "FIXTURE_1", "fixture-credentials.yml");
        writePrivate(configuration, "databaseLockDirectory: '" + lockPath + "'\n" + inventory(target));

        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class)
                .hasMessage("Local Dameng maintenance lock is unavailable");
    }

    @Test void preservesMysqlAndH2FingerprintsWithTheLocalDamengLockRegistryConfigured() throws Exception {
        String lockPath = directory.resolve("database-locks").toString().replace('\\', '/');
        String loopbackMysql = networkTarget("MYSQL", "127.0.0.1", "3306", "Fixture_1", "fixture-credentials.yml")
                .replace("network-relations", "mysql-relations").replace("network-db", "mysql-db");
        String h2 = target("relations", "fixture-db", url, "fixture-credentials.yml");
        String contents = inventory(loopbackMysql + h2);
        writePrivate(configuration, contents);
        MaintenanceNodeConfig original = MaintenanceNodeConfig.load(configuration);
        writePrivate(configuration, "databaseLockDirectory: '" + lockPath + "'\n" + contents);

        MaintenanceNodeConfig configured = MaintenanceNodeConfig.load(configuration);
        assertThat(configured.getReaders()).containsOnlyKeys("mysql-db", "fixture-db");
        assertThat(configured.getScope()).usingRecursiveComparison().isEqualTo(original.getScope());
    }

    @Test void rejectsRepeatedTargetsAndResourceReaders() throws Exception {
        String target = target("relations", "fixture-db", url, "fixture-credentials.yml");
        reject(inventory(target + target));
        reject(inventory(target + target("other", "fixture-db", url, "fixture-credentials.yml")));
        reject(inventory(target + target("other", "other-db", url, "fixture-credentials.yml")));
    }

    @Test void rejectsExtraDuplicateMalformedAndTrailingFields() throws Exception {
        String config = inventory(target("relations", "fixture-db", url, "fixture-credentials.yml"));
        reject(config + "extra: value\n");
        reject(config + "revision: 2\n");
        reject(config + "---\nrevision: 2\n");
        reject(config.replace("revision: 1", "revision: '1'"));
        reject(config.replace("driver: H2", "driver: DM"));
        reject(config.replace("schema: PUBLIC\n", "unexpected: PUBLIC\n"));
        reject(config.replace("nodeId: test-node", "nodeId: &id test-node"));
        reject(config.replace("schema: PUBLIC", "schema: *id"));
    }

    @Test void rejectsDatabaseOptionsNonlocalAndMissingFixturePaths() throws Exception {
        reject(inventory(target("relations", "fixture-db", url + ";ACCESS_MODE_DATA=rw", "fixture-credentials.yml")));
        reject(inventory(target("relations", "fixture-db", "jdbc:h2:tcp://localhost/fixture", "fixture-credentials.yml")));
        reject(inventory(target("relations", "fixture-db", "jdbc:h2:file:./fixture", "fixture-credentials.yml")));
        reject(inventory(target("relations", "fixture-db", url + "-missing", "fixture-credentials.yml")));
        assertThat(Files.exists(directory.resolve("fixture-missing.mv.db"))).isFalse();
    }

    @Test void rejectsCredentialTraversal() throws Exception {
        reject(inventory(target("relations", "fixture-db", url, "../fixture-credentials.yml")));
    }

    @Test void rejectsCredentialAndConfigurationSymlinks() throws Exception {
        Path alias = directory.resolve("alias.yml");
        try {
            Files.createSymbolicLink(alias, credential.getFileName());
        } catch (IOException | UnsupportedOperationException unavailable) {
            assumeTrue(false, "Symbolic links are unavailable for this test user");
        }
        reject(inventory(target("relations", "fixture-db", url, "alias.yml")));
        Path configurationAlias = directory.resolve("maintenance-alias.yml");
        Files.createSymbolicLink(configurationAlias, configuration.getFileName());
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configurationAlias)).isInstanceOf(IOException.class);
    }

    @Test void rejectsFilesReadableByOtherUsers() throws Exception {
        assumeTrue(Files.getFileAttributeView(directory, PosixFileAttributeView.class) != null);
        writePrivate(configuration, inventory(target("relations", "fixture-db", url, "fixture-credentials.yml")));
        Files.setPosixFilePermissions(configuration, PosixFilePermissions.fromString("rw-r-----"));
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class);
        Files.setPosixFilePermissions(configuration, PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(credential, PosixFilePermissions.fromString("rw----r--"));
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class);
    }

    @Test void hidesCredentialContentsFromSyntaxErrorsAndRejectsOversizedInput() throws Exception {
        writePrivate(configuration, inventory(target("relations", "fixture-db", url, "fixture-credentials.yml")));
        writePrivate(credential, "username: sa\npassword: [fixture-secret\n");
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration))
                .isInstanceOf(IOException.class).hasNoCause().hasMessageNotContaining("fixture-secret");
        writePrivate(credential, "username: sa\npassword: fixture-password\nextra: field\n");
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class);
        Files.write(credential, new byte[1024 * 1024]);
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class);
        Files.write(configuration, new byte[1024 * 1024]);
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class);
    }

    private void reject(String contents) throws IOException {
        writePrivate(configuration, contents);
        assertThatThrownBy(() -> MaintenanceNodeConfig.load(configuration)).isInstanceOf(IOException.class);
    }

    private static InetAddress networkFixtureAddress() throws IOException {
        for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!network.isUp() || network.isLoopback()) continue;
            for (InetAddress address : Collections.list(network.getInetAddresses())) {
                if (address instanceof Inet4Address && !address.isAnyLocalAddress() && !address.isLoopbackAddress()) {
                    return address;
                }
            }
        }
        assumeTrue(false, "No non-loopback IPv4 fixture interface");
        throw new AssertionError("Unreachable");
    }

    private static void writePrivate(Path file, String contents) throws IOException {
        if (!Files.exists(file)) {
            if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else {
                Files.createFile(file);
                AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
                AclEntry ownerAccess = AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                        .setPrincipal(view.getOwner()).setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
                view.setAcl(Collections.singletonList(ownerAccess));
            }
        }
        Files.write(file, contents.getBytes(StandardCharsets.UTF_8));
    }

    private static String inventory(String targets) {
        String key = targets.contains("    host: ")
                ? "scopeKey: '0f210487cd3a4a519a063e3afce0103c92fe9ee9f14c42e5447710170e3942a3'\n" : "";
        return "nodeId: test-node\nrevision: 1\n" + key + "targets:\n" + targets;
    }

    private static String target(String targetId, String resourceId, String jdbcUrl, String credentialFile) {
        return "  - targetId: " + targetId + "\n"
                + "    resourceId: " + resourceId + "\n"
                + "    driver: H2\n"
                + "    jdbcUrl: '" + jdbcUrl + "'\n"
                + "    catalog: FIXTURE\n"
                + "    schema: PUBLIC\n"
                + "    credentialFile: '" + credentialFile + "'\n";
    }

    private static String networkTarget(String driver, String host, String port, String schema, String credentialFile) {
        return "  - targetId: network-relations\n"
                + "    resourceId: network-db\n"
                + "    driver: " + driver + "\n"
                + "    host: '" + host + "'\n"
                + "    port: " + port + "\n"
                + "    schema: '" + schema + "'\n"
                + "    credentialFile: '" + credentialFile + "'\n";
    }
}
