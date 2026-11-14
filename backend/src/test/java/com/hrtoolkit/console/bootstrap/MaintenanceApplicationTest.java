package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskStore;
import com.hrtoolkit.console.platform.registration.Invitation;
import com.hrtoolkit.console.platform.registration.NodeCredential;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.TlsIdentity;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclFileAttributeView;
import java.util.EnumSet;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaintenanceApplicationTest {
    @TempDir Path root;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void requiresExplicitEditionAndRejectsAnOccupiedOrWrongRoleDirectory() throws Exception {
        assertThatThrownBy(() -> MaintenanceApplication.main(new String[] { "--work-dir=" + root.resolve("missing-edition") }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(root.resolve("missing-edition")).doesNotExist();
        Path occupied = Files.createDirectory(root.resolve("regular"));
        Path marker = Files.createFile(occupied.resolve("regular-data"));
        assertThatThrownBy(() -> MaintenanceWorkDirectory.acquire(occupied, RuntimeRole.CENTER))
                .isInstanceOf(java.io.IOException.class);
        assertThat(marker).exists();
        assertThat(occupied.resolve(".instance.lock")).doesNotExist();

        Path maintenance = root.resolve("maintenance");
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(maintenance, RuntimeRole.CENTER)) {
            assertThat(maintenance.resolve(".maintenance-role")).exists();
        }
        byte[] originalLock = Files.readAllBytes(maintenance.resolve(".instance.lock"));
        RuntimeOptions regular = RuntimeOptions.parseRegular(new String[] { "--work-dir=" + maintenance }, root);
        assertThatThrownBy(() -> RuntimeBootstrap.run(regular)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readAllBytes(maintenance.resolve(".instance.lock"))).containsExactly(originalLock);
        assertThatThrownBy(() -> MaintenanceWorkDirectory.acquire(maintenance, RuntimeRole.NODE))
                .isInstanceOf(java.io.IOException.class);
    }

    @Test void rejectsDirectNonLoopbackBrowserListenerBeforeCreatingState() {
        Path work = root.resolve("non-loopback");
        assertThatThrownBy(() -> MaintenanceApplication.main(new String[] { "--edition=maintenance", "--role=center",
                "--work-dir=" + work, "--host=0.0.0.0" })).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("loopback");
        assertThat(work).doesNotExist();
    }

    @Test void startsFromItsOwnEmptyWorkDirectoryWithoutLoggingBeforeRoleClaim() throws Exception {
        Path work = root.resolve("same-cwd");
        if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
            Files.createDirectory(work, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectory(work);
        }
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.CENTER)) {
            Path packages = work.resolve("source-packages");
            if (Files.getFileStore(work).supportsFileAttributeView("posix")) {
                Files.createDirectory(packages, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectory(packages);
            }
            com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore store =
                    new com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore(packages.toRealPath(), 16);
            store.receive(new java.io.ByteArrayInputStream(new byte[]{1, 2, 3}), 3, () -> true);
            Files.write(packages.resolve(".upload-abandoned.part"), new byte[]{4});
        }
        int browserPort;
        int machinePort;
        try (ServerSocket browser = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             ServerSocket machine = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            browserPort = browser.getLocalPort();
            machinePort = machine.getLocalPort();
        }
        Path output = root.resolve("same-cwd.log");
        Process process = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), MaintenanceApplication.class.getName(),
                "--edition=maintenance", "--role=center", "--work-dir=" + work, "--port=" + browserPort,
                "--node-port=" + machinePort, "--window-seconds=1", "--drain-seconds=1")
                .directory(work.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).withFailMessage(() -> log(output)).isZero();
            assertThat(work.resolve(".maintenance-role")).exists();
            assertThat(work.resolve("logs/hr-toolkit.log")).exists();
            Path packages = work.resolve("source-packages");
            assertThat(packages.resolve(".upload-abandoned.part")).doesNotExist();
            try (java.util.stream.Stream<Path> files = Files.list(packages)) {
                assertThat(files.map(path -> path.getFileName().toString()))
                        .containsExactly("039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81.pkg");
            }
        } finally {
            stop(process);
        }
    }

    @Test void recoversInterruptedOwnershipBeforeAnyStateWasCreated() throws Exception {
        Path work = root.resolve("interrupted");
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.NODE)) {
            assertThat(work.resolve(".maintenance-role")).exists();
        }
        Files.delete(work.resolve(".maintenance-role"));
        Path pending = work.resolve(".maintenance-role.pending");
        byte[] prefix = "hr-toolkit-maintenance-v1:".getBytes(StandardCharsets.US_ASCII);
        Files.write(pending, prefix);
        RuntimeOptions regular = RuntimeOptions.parseRegular(new String[] { "--work-dir=" + work }, root);
        assertThatThrownBy(() -> RuntimeBootstrap.run(regular)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readAllBytes(pending)).containsExactly(prefix);
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.NODE)) {
            assertThat(work.resolve(".maintenance-role")).exists();
            assertThat(pending).doesNotExist();
        }
    }

    @Test void independentCenterAndNodeProcessesExecuteTheBoundReadAndCloseOnSchedule() throws Exception {
        Path centerWork = root.resolve("center");
        Path nodeWork = root.resolve("node");
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(centerWork, RuntimeRole.CENTER)) {
            assertThat(centerWork.resolve(".maintenance-role")).exists();
        }
        NodeCredential executor;
        String entryNodeId;
        try (ToolkitDatabase db = MaintenanceDatabase.open(centerWork.resolve("data"))) {
            NodeRegistrationService registration = new NodeRegistrationService(db);
            entryNodeId = pair(registration, "entry").getNodeId();
            executor = pair(registration, "executor");
            NodeCredential offline = pair(registration, "offline");
            MaintenanceTargets targets = new MaintenanceTargets(db);
            MaintenanceTaskRequest.Operation operation = MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;
            targets.publishExecution(executor.getNodeId(), 0, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-db", operation, "resource-a")));
            targets.publishExecution(offline.getNodeId(), 0, Collections.singletonList(
                    new MaintenanceTargets.ExecutionTarget("local-offline", operation, "resource-offline")));
            targets.publishEntry(entryNodeId, 0, Arrays.asList(
                    new MaintenanceTargets.EntryTarget("db", operation, executor.getNodeId(), 1, "local-db"),
                    new MaintenanceTargets.EntryTarget("offline-db", operation, offline.getNodeId(), 1, "local-offline")));
            initializeOperatorAndQueuePreviousJob(db, entryNodeId, operation);
        }
        String fingerprint = TlsIdentity.loadOrCreate(centerWork.resolve("machine-identity")).fingerprint();
        Path configDir = root.resolve("private-config");
        Files.createDirectory(configDir);
        Path h2File = root.resolve("relation-fixture");
        String jdbcUrl = "jdbc:h2:file:" + h2File.toString().replace('\\', '/');
        String catalog;
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", ""); Statement s = c.createStatement()) {
            catalog = c.getCatalog();
            s.execute("CREATE SCHEMA HR_LOCAL");
            s.execute("CREATE TABLE HR_LOCAL.EXAMPLE(ID INT)");
            s.execute("CREATE TABLE PUBLIC.OUT_OF_SCOPE(ID INT)");
            s.execute("CREATE USER LOCAL_READER PASSWORD 'fixture-jdbc-password'");
            s.execute("GRANT SELECT ON HR_LOCAL.EXAMPLE, PUBLIC.OUT_OF_SCOPE TO LOCAL_READER");
        }
        int browserPort;
        int machinePort;
        try (ServerSocket browser = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             ServerSocket machine = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            browserPort = browser.getLocalPort();
            machinePort = machine.getLocalPort();
        }
        Path enrollment = configDir.resolve("enrollment.yml");
        writePrivate(enrollment, "edition: maintenance\nnodeId: " + executor.getNodeId() + "\ncenterFingerprint: '" + fingerprint
                + "'\ncenterUrl: https://127.0.0.1:" + machinePort + "\ncredential: '" + executor.getCredential() + "'\n");
        writePrivate(configDir.resolve("jdbc.yml"), "username: LOCAL_READER\npassword: fixture-jdbc-password\n");
        Path targets = configDir.resolve("targets.yml");
        writePrivate(targets, "nodeId: " + executor.getNodeId() + "\nrevision: 1\ntargets:\n"
                + "  - targetId: local-db\n    resourceId: resource-a\n    driver: H2\n    jdbcUrl: '" + jdbcUrl
                + "'\n    catalog: '" + catalog + "'\n    schema: HR_LOCAL\n    credentialFile: jdbc.yml\n");
        Path centerLog = root.resolve("center.log");
        Path nodeLog = root.resolve("node.log");
        Process center = start(centerLog, "--role=center", "--work-dir=" + centerWork, "--port=" + browserPort,
                "--node-port=" + machinePort, "--window-seconds=20", "--idle-seconds=8", "--drain-seconds=2");
        Process node = null;
        try {
            awaitListen(center, browserPort);
            awaitListen(center, machinePort);
            BrowserReply login = browser(browserPort, "POST", "/api/auth/login",
                    "{\"username\":\"operator\",\"password\":\"fixture-operator-password\"}", null, null, null);
            assertThat(login.status).isEqualTo(200);
            String cookie = login.cookie.split(";", 2)[0];
            String csrf = login.body.path("csrfToken").asText();
            String entryPath = "/api/maintenance/nodes/" + entryNodeId;
            BrowserReply targetReply = browser(browserPort, "GET", entryPath + "/relations-targets",
                    null, cookie, null, null);
            assertThat(targetReply.status).isEqualTo(200);
            assertThat(targetReply.body.path("targets").get(0).path("targetId").asText()).isEqualTo("db");
            assertThat(targetReply.body.toString()).doesNotContain(executor.getNodeId(), "resource-a", "local-db");
            String submission = "{\"targetId\":\"db\",\"settingsRevision\":1,"
                    + "\"requestKey\":\"startup-fixture\",\"windowId\":\"fixture-window\"}";
            String jobs = entryPath + "/relations-jobs";
            assertThat(browser(browserPort, "POST", jobs, submission, cookie, csrf, null).status).isEqualTo(403);
            BrowserReply unlocked = browser(browserPort, "POST", "/api/security/unlock",
                    "{\"windowId\":\"fixture-window\",\"password\":\"fixture-secondary-password\"}", cookie, csrf, null);
            assertThat(unlocked.status).isEqualTo(200);
            String proof = unlocked.body.path("unlockToken").asText();
            assertThat(browser(browserPort, "POST", jobs, submission, cookie, null, proof).status).isEqualTo(403);
            BrowserReply queued = browser(browserPort, "POST", jobs, submission, cookie, csrf, proof);
            assertThat(queued.status).isEqualTo(202);
            String task = queued.body.path("taskId").asText();
            BrowserReply replay = browser(browserPort, "POST", jobs, submission, cookie, csrf, proof);
            assertThat(replay.status).isEqualTo(200);
            assertThat(replay.body.path("taskId").asText()).isEqualTo(task);
            BrowserReply notDispatched = browser(browserPort, "POST", jobs,
                    submission.replace("\"db\"", "\"offline-db\"").replace("startup-fixture", "offline-fixture"),
                    cookie, csrf, proof);
            assertThat(notDispatched.status).isEqualTo(202);
            long pollingUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(14);
            node = start(nodeLog, "--role=node", "--work-dir=" + nodeWork, "--config=" + enrollment,
                    "--targets-config=" + targets, "--window-seconds=3", "--drain-seconds=1");
            boolean completed = false;
            while (center.isAlive() && System.nanoTime() < pollingUntil) {
                try {
                    BrowserReply status = browser(browserPort, "GET", jobs + "/" + task, null, cookie, null, null);
                    if (status.status == 200 && "SUCCEEDED".equals(status.body.path("status").asText())) {
                        assertThat(status.body.path("tableCount").asInt()).isEqualTo(1);
                        completed = true;
                    }
                } catch (java.io.IOException closing) {
                    // The idle window closes the browser before the result-reporting grace ends.
                }
                Thread.sleep(100);
            }
            assertThat(completed).isTrue();
            assertThat(node.waitFor(7, TimeUnit.SECONDS)).isTrue();
            assertThat(node.exitValue()).withFailMessage(() -> log(nodeLog)).isZero();
            assertThat(center.isAlive()).as("Status polling must not extend the maintenance idle window").isFalse();
            assertThat(center.exitValue()).withFailMessage(() -> log(centerLog)).isZero();
            assertThat(listening(browserPort)).isFalse();
            assertThat(listening(machinePort)).isFalse();
        } finally {
            stop(node);
            stop(center);
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(centerWork.resolve("data"));
             Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet rows = s.executeQuery("SELECT outcome,table_count FROM maintenance_task_results")) {
            assertThat(rows.next()).withFailMessage(() -> log(nodeLog) + "\n" + log(centerLog)).isTrue();
            assertThat(rows.getString(1)).isEqualTo("SUCCEEDED");
            assertThat(rows.getInt(2)).isEqualTo(1);
            assertThat(rows.next()).isFalse();
        }
        try (ToolkitDatabase db = MaintenanceDatabase.open(centerWork.resolve("data"));
             Connection c = db.openConnection(); Statement s = c.createStatement();
             ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM tasks WHERE task_state='EXPIRED_BEFORE_DISPATCH'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(2);
        }
        assertThat(log(nodeLog)).contains("Maintenance node window closed").doesNotContain("fixture-jdbc-password", executor.getCredential());
        assertThat(log(centerLog)).contains("Maintenance center window closed").doesNotContain("fixture-jdbc-password", executor.getCredential());
    }

    private static BrowserReply browser(int port, String method, String path, String body, String cookie, String csrf,
                                        String unlock) throws Exception {
        java.net.HttpURLConnection connection = (java.net.HttpURLConnection) new java.net.URL(
                "http://127.0.0.1:" + port + path).openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(600);
            connection.setReadTimeout(1500);
            if (cookie != null) connection.setRequestProperty("Cookie", cookie);
            if (csrf != null) connection.setRequestProperty("X-CSRF-Token", csrf);
            if (unlock != null) connection.setRequestProperty("X-Unlock-Token", unlock);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (java.io.OutputStream stream = connection.getOutputStream()) {
                    stream.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = connection.getResponseCode();
            try (java.io.InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                return new BrowserReply(status, connection.getHeaderField("Set-Cookie"), JSON.readTree(stream));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static final class BrowserReply {
        final int status;
        final String cookie;
        final JsonNode body;

        BrowserReply(int status, String cookie, JsonNode body) {
            this.status = status;
            this.cookie = cookie;
            this.body = body;
        }
    }

    private static Process start(Path log, String... args) throws Exception {
        List<String> command = new ArrayList<>(Arrays.asList(Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), MaintenanceApplication.class.getName(), "--edition=maintenance"));
        command.addAll(Arrays.asList(args));
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private static void awaitListen(Process process, int port) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (process.isAlive() && System.nanoTime() < until) {
            if (listening(port)) return;
            Thread.sleep(50);
        }
        throw new AssertionError("Maintenance process did not open its configured listener");
    }

    private static boolean listening(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 200);
            return true;
        } catch (java.io.IOException closed) { return false; }
    }

    private static void stop(Process process) throws InterruptedException {
        if (process != null && process.isAlive()) {
            process.destroy();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(3, TimeUnit.SECONDS);
            }
        }
    }

    private static String log(Path log) {
        try { return new String(Files.readAllBytes(log), StandardCharsets.UTF_8); }
        catch (java.io.IOException unavailable) { return "Fixture log unavailable"; }
    }

    static void writePrivate(Path file, String content) throws Exception {
        if (Files.getFileStore(file.getParent()).supportsFileAttributeView("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(file);
            AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
            acl.setAcl(Collections.singletonList(AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                    .setPrincipal(acl.getOwner()).setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
        }
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static NodeCredential pair(NodeRegistrationService registration, String name) throws Exception {
        Invitation invitation = registration.createInvitation(name, Duration.ofMinutes(1));
        return registration.pair(invitation.getNodeId(), invitation.getCode());
    }

    private static void initializeOperatorAndQueuePreviousJob(ToolkitDatabase db, String entry,
                                                               MaintenanceTaskRequest.Operation operation) {
        JdbcAccountRepository repository = new JdbcAccountRepository(db);
        AccountService accounts = new AccountService(repository, new SecretHasher(), ignored -> { });
        String admin = accounts.initializeAdministrator("administrator", "fixture-initial-password").getId();
        accounts.changeLoginPassword(admin, "fixture-initial-password", "fixture-admin-password");
        accounts.setSecondaryPassword(admin, "fixture-admin-password", "fixture-secondary-password");
        String operator = accounts.createOperator(admin, "operator", "fixture-initial-password",
                Collections.singleton(entry), Collections.singleton("db.relations")).getId();
        accounts.changeLoginPassword(operator, "fixture-initial-password", "fixture-operator-password");
        accounts.setSecondaryPassword(operator, "fixture-operator-password", "fixture-secondary-password");
        new MaintenanceTaskStore(accounts, repository).admit(accounts.authenticateForSession("operator", "fixture-operator-password"),
                new MaintenanceTaskRequest(entry, "db", 1, "prior-window-fixture", operation));
    }
}
