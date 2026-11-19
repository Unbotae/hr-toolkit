package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.database.debug.SqlDebugService;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
import java.util.function.BooleanSupplier;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.maintenance.PreviousPackageSnapshot;
import java.util.function.BooleanSupplier;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.hrtoolkit.console.platform.maintenance.BackendPackagePublication;
import com.hrtoolkit.console.platform.maintenance.BesWarDeployment;
import com.hrtoolkit.console.platform.maintenance.RedisLogicalDatabase;
import com.hrtoolkit.console.platform.maintenance.FrontendPackagePublication;
import com.hrtoolkit.console.platform.maintenance.UpdTabNodeRuntime;
import com.hrtoolkit.console.platform.maintenance.JdbcRelationOverview;
import com.hrtoolkit.console.platform.maintenance.LocalDatabaseLock;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.transport.NodeBackupMailbox;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.GeneralSecurityException;
import com.hrtoolkit.console.platform.maintenance.SystemdMiddlewareControl;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.sql.SQLException;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.h2.jdbcx.JdbcDataSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.events.CollectionEndEvent;
import org.yaml.snakeyaml.events.CollectionStartEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.NodeEvent;
import org.yaml.snakeyaml.events.ScalarEvent;
import org.yaml.snakeyaml.reader.UnicodeReader;
import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.RELATIONS_ANALYSIS;
import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.RELATIONS_SOURCE;
import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;

/** Reads the local maintenance inventory and opens connections only when a task needs one. */
public final class MaintenanceNodeConfig {
    private static final int CONFIG_LIMIT = 128 * 1024;
    private static final int CREDENTIAL_LIMIT = 8 * 1024;
    private static final int MAX_TARGETS = 256;
    private static final String H2_FILE_PREFIX = "jdbc:h2:file:";
    private static final String DATABASE_LOCK_DIRECTORY = "databaseLockDirectory";
    private static final String UPGRADE_RUNTIME_DIRECTORY = "databaseUpgradeRuntimeDirectory";
    private static final String SQL_OBSERVATION_TARGETS = "sqlObservationTargets";
    private static final String FRONTEND_TARGETS = "frontendTargets";
    private static final String MIDDLEWARE_TARGETS = "middlewareTargets";
    private static final String BACKUP_TARGETS = "backupTargets";
    private static final List<Operation> BACKUP_OPERATIONS = Collections.unmodifiableList(Arrays.asList(
            Operation.BACKUP_PLAN_READ, Operation.BACKUP_PLAN_UPDATE, Operation.BACKUP_HISTORY,
            Operation.BACKUP_ARTIFACT_DELETE, Operation.BACKUP_ARTIFACT_DOWNLOAD));
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final MaintenanceNodeScope scope;
    private final Map<String, JdbcRelationOverview> readers;
    private final Map<String, NodeBackupMailbox> backupMailboxes;
    private final Map<String, SystemdMiddlewareControl> middlewareControls;
    private final Map<Operation, Map<String, BackendPackagePublication>> backendPackages;
    private final Map<String, FrontendPackagePublication> frontendTargets;
    private final Map<String, UpdTabNodeRuntime.Target> upgradeTargets;
    private final Map<String, MaintenanceSqlObservationTarget> sqlObservationTargets;

    private MaintenanceNodeConfig(MaintenanceNodeScope scope, Map<String, JdbcRelationOverview> readers,
                                  Map<String, NodeBackupMailbox> backupMailboxes,
                                  Map<String, SystemdMiddlewareControl> middlewareControls,
                                  Map<Operation, Map<String, BackendPackagePublication>> backendPackages,
                                  Map<String, FrontendPackagePublication> frontendTargets,
                                  Map<String, UpdTabNodeRuntime.Target> upgradeTargets,
                                  Map<String, MaintenanceSqlObservationTarget> sqlObservationTargets) {
        this.scope = scope;
        this.readers = Collections.unmodifiableMap(readers);
        this.backupMailboxes = Collections.unmodifiableMap(backupMailboxes);
        this.middlewareControls = Collections.unmodifiableMap(middlewareControls);
        this.backendPackages = new EnumMap<>(Operation.class);
        backendPackages.forEach((operation, targets) ->
                this.backendPackages.put(operation, Collections.unmodifiableMap(targets)));
        this.frontendTargets = Collections.unmodifiableMap(frontendTargets);
        this.upgradeTargets = Collections.unmodifiableMap(upgradeTargets);
        this.sqlObservationTargets = Collections.unmodifiableMap(sqlObservationTargets);
    }

    private final ReentrantLock previousPackageAccess = new ReentrantLock();

    static int readPackageRetention(Path policy) throws IOException {
        JsonNode settings = readYaml(policy, 4096);
        requireFields(settings, "keepCopies");
        JsonNode keep = settings.path("keepCopies");
        if (!keep.isIntegralNumber() || !keep.canConvertToInt() || keep.intValue() < 1) {
            throw new IOException("Invalid package retention count");
        }
        return keep.intValue();
    }

    /** Resolves the result for one known history task without exposing its local path. */
    Optional<ObjectNode> previousPackageEvidence(NodeMaintenanceJournal journal, PackageHistoryScopes history,
                                                          ExecutionTarget target, UUID task)
            throws SQLException, IOException {
        return recordedPreviousPackage(journal, history, target, task)
                ? Optional.of(previousPackageEvidence(target, task)) : Optional.empty();
    }

    Optional<PreviousPackageSnapshot> preparePreviousPackage(NodeMaintenanceJournal journal, PackageHistoryScopes history,
            ExecutionTarget target, UUID task, Path staging, BooleanSupplier eligible) throws SQLException, IOException {
        if (!previousPackageAccess.tryLock()) throw new IOException("Previous package is busy");
        try {
            if (!recordedPreviousPackage(journal, history, target, task)) return Optional.empty();
            Optional<Path> previous = previousPackagePath(target, task);
            if (!previous.isPresent()) return Optional.empty();
            return Optional.of(PreviousPackageSnapshot.prepare(previous.get(),
                    target.getOperation() == Operation.FRONTEND_PUBLISH, staging, eligible));
        } finally {
            previousPackageAccess.unlock();
        }
    }

    int retainPreviousPackages(NodeMaintenanceJournal journal, PackageHistoryScopes history, MaintenanceDispatch dispatch,
                               MaintenanceResult result, int keepCopies, BooleanSupplier eligible)
            throws SQLException, IOException {
        Operation operation = dispatch.getOperation();
        Operation kind = operation.isPreviousPackageRollback() ? operation.publicationForHistoryMutation() : operation;
        if (keepCopies < 1 || !kind.isPackagePublication() || result.getOutcome() != Outcome.SUCCEEDED
                || !scope.allows(dispatch) || !eligible.getAsBoolean()) return 0;
        ObjectNode evidence = result.getData();
        if (evidence == null || !evidence.path("retained").asBoolean() || !previousPackageAccess.tryLock()) return 0;
        try {
            for (ExecutionTarget target : scope.getTargets()) {
                if (target.getOperation() != kind || !target.getTargetId().equals(dispatch.getExecutorTargetId())) continue;
                UUID current = UUID.fromString(dispatch.getTaskId());
                if (!previousPackagePath(target, current).isPresent()) return 0;
                int retained = 1;
                int removed = 0;
                for (UUID task : journal.retainedPackagesForPruning(kind, target.getTargetId(), target.getResourceId(),
                        scope.getRevision(), revision -> history.atRevision(target, revision))) {
                    if (!eligible.getAsBoolean()) break;
                    if (task.equals(current) || !previousPackagePath(target, task).isPresent()) continue;
                    if (retained < keepCopies) {
                        retained++;
                    } else if (deleteRetainedPackage(target, task, eligible)) {
                        removed++;
                    }
                }
                return removed;
            }
            return 0;
        } finally {
            previousPackageAccess.unlock();
        }
    }

    private boolean deleteRetainedPackage(ExecutionTarget target, UUID task, BooleanSupplier eligible) throws IOException {
        String resource = target.getResourceId();
        Operation kind = target.getOperation();
        return kind == Operation.FRONTEND_PUBLISH ? frontendTargets.get(resource).deletePreviousPackage(task, eligible)
                : backendPackages(kind).get(resource).deletePreviousPackage(task, eligible);
    }

    MaintenanceResult mutatePreviousPackage(NodeMaintenanceJournal journal, PackageHistoryScopes history,
                                            MaintenanceDispatch dispatch, BooleanSupplier eligible) throws SQLException {
        Operation operation = dispatch.getOperation();
        Operation publication = operation.publicationForHistoryMutation();
        UUID previous = UUID.fromString(dispatch.getUpdate().path("publicationTaskId").textValue());
        ExecutionTarget selected = null;
        if (scope.allows(dispatch) && eligible.getAsBoolean()) {
            try {
                for (ExecutionTarget target : scope.getTargets()) {
                    if (publication == target.getOperation() && target.getTargetId().equals(dispatch.getExecutorTargetId())
                            && recordedPreviousPackage(journal, history, target, previous)) {
                        selected = target;
                        break;
                    }
                }
            } catch (SQLException | RuntimeException unavailable) {
                // No filesystem or service operation has started.
            }
        }
        if (operation.isPreviousPackageRollback()) {
            return rollbackPreviousPackage(journal, dispatch, eligible, previous, selected);
        }
        Outcome outcome = Outcome.FAILED_SAFE;
        if (selected != null) {
            try {
                if (!previousPackageAccess.tryLock()) {
                    return MaintenanceResult.previousPackageDeletion(dispatch.getTaskId(), dispatch.getDispatchId(),
                            operation, Outcome.FAILED_SAFE, null);
                }
                try {
                    if (deleteRetainedPackage(selected, previous, eligible)) outcome = Outcome.SUCCEEDED;
                } finally {
                    previousPackageAccess.unlock();
                }
            } catch (IOException | RuntimeException uncertain) {
                outcome = Outcome.UNKNOWN;
            }
        }
        return MaintenanceResult.previousPackageDeletion(dispatch.getTaskId(), dispatch.getDispatchId(),
                operation, outcome, null);
    }

    private MaintenanceResult rollbackPreviousPackage(NodeMaintenanceJournal journal, MaintenanceDispatch dispatch,
            BooleanSupplier eligible, UUID previous, ExecutionTarget selected) {
        Operation operation = dispatch.getOperation();
        Outcome outcome = Outcome.FAILED_SAFE;
        ObjectNode retention = null;
        if (selected != null) {
            UUID task = UUID.fromString(dispatch.getTaskId());
            Operation publication = selected.getOperation();
            String resource = selected.getResourceId();
            if (publication == Operation.FRONTEND_PUBLISH) {
                java.util.concurrent.atomic.AtomicBoolean enteringExchange = new java.util.concurrent.atomic.AtomicBoolean();
                try {
                    frontendTargets.get(resource).rollback(previous, task, eligible, () -> enteringExchange.set(true));
                    outcome = Outcome.SUCCEEDED;
                } catch (IOException | RuntimeException uncertain) {
                    if (enteringExchange.get()) outcome = Outcome.UNKNOWN;
                }
            } else {
                outcome = backendPackages(publication).get(resource).rollback(previous, task, publication, eligible, () -> {
                    try {
                        if (!journal.recordBackendStopIntent(dispatch)) throw new IllegalStateException("Missing rollback stop intent");
                    } catch (SQLException failed) {
                        throw new IllegalStateException("Cannot record rollback stop intent", failed);
                    }
                });
            }
            if (outcome == Outcome.SUCCEEDED) {
                try {
                    ObjectNode evidence = previousPackageEvidence(selected, task);
                    retention = JsonNodeFactory.instance.objectNode().put("retained", evidence.path("available").asBoolean());
                    if (evidence.has("sizeBytes")) retention.set("sizeBytes", evidence.get("sizeBytes"));
                } catch (IOException | RuntimeException unavailable) {
                    // The original rollback result remains available.
                }
            }
        }
        return MaintenanceResult.previousPackageRollback(dispatch.getTaskId(), dispatch.getDispatchId(),
                operation, outcome, retention, null);
    }

    private boolean recordedPreviousPackage(NodeMaintenanceJournal journal, PackageHistoryScopes history,
            ExecutionTarget target, UUID task) throws SQLException {
        Operation operation = target.getOperation();
        return operation.isPackagePublication()
                && journal.hasPreviousPackageTask(operation, target.getTargetId(), target.getResourceId(),
                        scope.getRevision(), revision -> history.atRevision(target, revision), task);
    }

    private Optional<Path> previousPackagePath(ExecutionTarget target, UUID task) throws IOException {
        Operation operation = target.getOperation();
        String resource = target.getResourceId();
        return operation == Operation.FRONTEND_PUBLISH ? frontendTargets.get(resource).previousPackage(task)
                : backendPackages(operation).get(resource).previousPackage(task);
    }

    ObjectNode previousPackageEvidence(ExecutionTarget target, UUID task) throws IOException {
        boolean frontend = target.getOperation() == Operation.FRONTEND_PUBLISH;
        Optional<Path> previous = previousPackagePath(target, task);
        ObjectNode version = JsonNodeFactory.instance.objectNode()
                .put("taskId", task.toString()).put("available", previous.isPresent());
        if (!frontend && previous.isPresent()) {
            try {
                BasicFileAttributes attributes = Files.readAttributes(previous.get(),
                        BasicFileAttributes.class, NOFOLLOW);
                if (attributes.isRegularFile()) version.put("sizeBytes", attributes.size());
                else version.put("available", false);
            } catch (NoSuchFileException removed) {
                version.put("available", false);
            }
        }
        return version;
    }

    public MaintenanceNodeScope getScope() { return scope; }
    public Map<String, JdbcRelationOverview> getReaders() { return readers; }
    public Map<String, NodeBackupMailbox> getBackupMailboxes() { return backupMailboxes; }

    public Map<String, SystemdMiddlewareControl> getMiddlewareControls() { return middlewareControls; }
    void removeAbandonedBackendStages(NodeMaintenanceJournal journal, PackageHistoryScopes history)
            throws SQLException, IOException {
        IOException failure = null;
        for (ExecutionTarget target : scope.getTargets()) {
            Operation operation = target.getOperation();
            if (!operation.isBackendPublication()) continue;
            try {
                backendPackages(operation).get(target.getResourceId()).removeAbandonedStages(journal, target,
                        scope.getRevision(), revision -> history.atRevision(target, revision));
            } catch (IOException unavailable) {
                if (failure == null) failure = unavailable;
                else failure.addSuppressed(unavailable);
            }
        }
        if (failure != null) throw failure;
    }

    Map<String, BackendPackagePublication> backendPackages(Operation operation) {
        return backendPackages.getOrDefault(operation, Collections.emptyMap());
    }
    Map<Operation, Map<String, BackendPackagePublication>> backendPackageTargets() {
        return Collections.unmodifiableMap(backendPackages);
    }

    public Map<String, FrontendPackagePublication> getFrontendTargets() { return frontendTargets; }
    Map<String, UpdTabNodeRuntime.Target> getUpgradeTargets() { return upgradeTargets; }

    Map<String, MaintenanceSqlObservationTarget> getSqlObservationTargets() { return sqlObservationTargets; }

    SqlObservationSession openSqlObservation(MaintenanceDispatch dispatch, NodeLeaseCoordinator coordinator,
                                             NodeLeaseCoordinator.Lease lease, BooleanSupplier windowOpen) {
        if (dispatch.getOperation() != Operation.SQL_OBSERVATION || !scope.allows(dispatch)
                || lease == null || dispatch.getLeaseGeneration() != lease.getGeneration()
                || !dispatch.getCenterEpoch().equals(lease.getCenterSessionId())) {
            throw new IllegalStateException("SQL observation scope is unavailable");
        }
        MaintenanceSqlObservationTarget target = sqlObservationTargets.get(dispatch.getExecutorTargetId());
        return new SqlObservationSession(target.open(coordinator, lease, windowOpen));
    }

    static final class SqlObservationSession implements AutoCloseable {
        private final SqlDebugService service;
        private final SqlObservationPage pages = new SqlObservationPage();

        private SqlObservationSession(SqlDebugService service) {
            this.service = service;
        }

        Map<String, Object> start() { return service.view("observation", "start", null); }
        Map<String, Object> snapshot(String query) { return service.view("observation", "view", query); }
        synchronized ObjectNode snapshotPage(String query)
                throws JsonProcessingException {
            return page(null, query, 0);
        }

        synchronized ObjectNode continueSnapshot(String id, int offset)
                throws JsonProcessingException {
            if (id == null || offset < 1) throw new IllegalArgumentException("Invalid snapshot continuation");
            return page(id, null, offset);
        }

        private ObjectNode page(String id, String query, int offset)
                throws JsonProcessingException {
            try {
                service.ensureOpen();
                ObjectNode result = offset == 0
                        ? pages.start(snapshot(query)) : pages.continueFrom(id, offset);
                service.ensureOpen();
                return result;
            } catch (IllegalArgumentException unavailable) {
                try { service.ensureOpen(); }
                catch (IllegalArgumentException closed) { pages.clear(); }
                throw unavailable;
            }
        }

        Map<String, Object> stop() { return service.view("observation", "stop", null); }

        @Override public void close() {
            service.close();
            synchronized (this) { pages.clear(); }
        }
    }

    public static MaintenanceNodeConfig load(Path path) throws IOException {
        return load(path, null);
    }

    static MaintenanceNodeConfig load(Path path, PackageHistoryScopes history) throws IOException {
        if (path == null) throw new IOException("Local maintenance inventory is required");
        byte[] scopeKey = null;
        try {
            Path config = path.toAbsolutePath().normalize();
            JsonNode inventory = readYaml(config, CONFIG_LIMIT);
            List<String> inventoryFields = new ArrayList<>(Arrays.asList("nodeId", "revision", "targets"));
            if (inventory != null && inventory.has("scopeKey")) inventoryFields.add("scopeKey");
            if (inventory != null && inventory.has(DATABASE_LOCK_DIRECTORY)) inventoryFields.add(DATABASE_LOCK_DIRECTORY);
            if (inventory != null && inventory.has(UPGRADE_RUNTIME_DIRECTORY)) inventoryFields.add(UPGRADE_RUNTIME_DIRECTORY);
            if (inventory != null && inventory.has(BACKUP_TARGETS)) inventoryFields.add(BACKUP_TARGETS);
            if (inventory != null && inventory.has(MIDDLEWARE_TARGETS)) inventoryFields.add(MIDDLEWARE_TARGETS);
            if (inventory != null && inventory.has(FRONTEND_TARGETS)) inventoryFields.add(FRONTEND_TARGETS);
            if (inventory != null && inventory.has(SQL_OBSERVATION_TARGETS)) inventoryFields.add(SQL_OBSERVATION_TARGETS);
            requireFields(inventory, inventoryFields.toArray(new String[0]));
            if (inventory.has("scopeKey")) scopeKey = parseScopeKey(inventory.get("scopeKey"));
            Path lockDirectory = inventory.has(DATABASE_LOCK_DIRECTORY)
                    ? parseDatabaseLockDirectory(inventory.get(DATABASE_LOCK_DIRECTORY)) : null;
            LocalDatabaseLock databaseLock = lockDirectory == null ? null : new LocalDatabaseLock(lockDirectory);
            Path upgradeRuntime = inventory.has(UPGRADE_RUNTIME_DIRECTORY)
                    ? parseDatabaseLockDirectory(inventory.get(UPGRADE_RUNTIME_DIRECTORY)) : null;
            String nodeId = requiredText(inventory.get("nodeId"), 128);
            JsonNode revision = inventory.get("revision");
            JsonNode targets = inventory.get("targets");
            if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
                    || !targets.isArray() || targets.size() > MAX_TARGETS) {
                throw new IOException("Invalid local maintenance inventory revision or targets");
            }

            List<ExecutionTarget> executionTargets = new ArrayList<>();
            Map<String, JdbcRelationOverview> readers = new LinkedHashMap<>();
            Map<String, UpdTabNodeRuntime.Target> upgrades = new LinkedHashMap<>();
            Set<String> targetIds = new HashSet<>();
            Set<Path> databases = new HashSet<>();
            Set<String> networkDatabases = new HashSet<>();
            for (JsonNode target : targets) {
                String driver = requiredText(target.get("driver"), 32);
                boolean upgrade = target.has("databaseUpgrade");
                boolean fixture = "H2".equals(driver);
                String mysqlSourceCatalog = null;
                if (target.has("mysqlSourceCatalog")) {
                    mysqlSourceCatalog = requiredText(target.get("mysqlSourceCatalog"), 64);
                    if (!"MYSQL".equals(driver) || !mysqlSourceCatalog.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
                        throw new IOException("Invalid MySQL source interface catalog");
                    }
                    // The optional catalog is checked separately from the required connection fields.
                    ObjectNode connection = target.deepCopy();
                    connection.remove("mysqlSourceCatalog");
                    target = connection;
                }
                if (fixture) {
                    requireFields(target, "targetId", "resourceId", "driver", "jdbcUrl", "catalog", "schema", "credentialFile");
                } else {
                    if (upgrade) {
                        requireFields(target, "targetId", "resourceId", "driver", "host", "port", "schema",
                                "credentialFile", "databaseUpgrade");
                        if ((!"DM".equals(driver) && !"MYSQL".equals(driver)) || upgradeRuntime == null
                                || !target.get("databaseUpgrade").isBoolean() || !target.get("databaseUpgrade").booleanValue()
                                || databaseLock == null || !"127.0.0.1".equals(target.path("host").textValue())) {
                            throw new IOException("Database upgrade requires a local database target and pinned runtime");
                        }
                    } else {
                        requireFields(target, "targetId", "resourceId", "driver", "host", "port", "schema", "credentialFile");
                    }
                    if (scopeKey == null) throw new IOException("A private maintenance scope key is required for network databases");
                }
                String targetId = requiredText(target.get("targetId"), 128);
                String resourceId = requiredText(target.get("resourceId"), 128);
                if (!targetIds.add(targetId) || readers.containsKey(resourceId)) {
                    throw new IOException("Duplicate local maintenance target or resource");
                }
                JsonNode credential = credential(config.getParent(), target);
                String username = requiredText(credential.get("username"), 256);
                String schema = requiredText(target.get("schema"), "MYSQL".equals(driver) ? 64 : 128);
                String endpoint;
                String catalog = null;
                boolean guarded = false;
                if (fixture) {
                    Path database = h2Database(target);
                    if (!databases.add(database)) throw new IOException("Local maintenance fixture is already configured");
                    endpoint = H2_FILE_PREFIX + database.toString().replace('\\', '/');
                    catalog = target.get("catalog").isNull() ? null : requiredText(target.get("catalog"), 128);
                    readers.put(resourceId, new JdbcRelationOverview(h2Source(endpoint, username, credential), catalog, schema));
                } else {
                    endpoint = networkEndpoint(target, driver, schema, networkDatabases);
                    JdbcRelationOverview reader = MaintenanceRelationDrivers.reader(driver, endpoint, schema, username,
                            requiredText(credential.get("password"), 1024), mysqlSourceCatalog);
                    guarded = "DM".equals(driver) && guardedDamengHost(target.get("host").textValue(), databaseLock != null);
                    if (guarded) {
                        int port = target.get("port").intValue();
                        try {
                            databaseLock.verifyTarget(port, schema);
                        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
                            throw new IOException("Local Dameng maintenance lock is unavailable");
                        }
                        reader = reader.withDatabaseLock(databaseLock, port);
                    }
                    readers.put(resourceId, reader);
                }
                Set<Operation> relationOperations = ("DM".equals(driver) || mysqlSourceCatalog != null)
                        ? EnumSet.of(RELATIONS_OVERVIEW, RELATIONS_ANALYSIS, RELATIONS_SOURCE)
                        : "MYSQL".equals(driver) ? EnumSet.of(RELATIONS_OVERVIEW, RELATIONS_ANALYSIS)
                        : EnumSet.of(RELATIONS_OVERVIEW);
                for (Operation operation : relationOperations) {
                    String fingerprint = null;
                    if (scopeKey != null) {
                        List<String> fields = new ArrayList<>(Arrays.asList(nodeId, Long.toString(revision.longValue()),
                                targetId, resourceId, operation.name(), driver, endpoint,
                                catalog == null ? "" : catalog, schema, username));
                        if (guarded) fields.add(lockDirectory.toString());
                        if (mysqlSourceCatalog != null && operation.isRelationDetail()) fields.add(mysqlSourceCatalog);
                        fingerprint = scopeFingerprint(scopeKey, fields);
                    }
                    executionTargets.add(new ExecutionTarget(targetId, operation, resourceId, fingerprint,
                            operation == RELATIONS_ANALYSIS && "MYSQL".equals(driver) ? driver : null));
                }
                if (upgrade) {
                    LocalDatabaseLock.Engine engine = LocalDatabaseLock.Engine.valueOf(driver);
                    if (engine == LocalDatabaseLock.Engine.DM && !schema.equals(username)) {
                        throw new IOException("Database upgrade requires its Dameng schema account");
                    }
                    int port = target.get("port").intValue();
                    upgrades.put(resourceId, new UpdTabNodeRuntime.Target(upgradeRuntime, databaseLock, engine, port, schema,
                            username, requiredText(credential.get("password"), 1024)));
                    List<String> upgradeScope = new ArrayList<>(Arrays.asList(
                            nodeId, revision.asText(), targetId, resourceId, Operation.DATABASE_UPGRADE.name(),
                            endpoint, schema, lockDirectory.toString(), upgradeRuntime.toString()));
                    if (engine == LocalDatabaseLock.Engine.MYSQL) {
                        upgradeScope.add(driver);
                        upgradeScope.add(username);
                    }
                    String upgradeFingerprint = scopeFingerprint(scopeKey, upgradeScope);
                    executionTargets.add(new ExecutionTarget(targetId, Operation.DATABASE_UPGRADE,
                            resourceId, upgradeFingerprint));
                }
            }
            Map<String, NodeBackupMailbox> backupMailboxes = backupMailboxes(inventory.get(BACKUP_TARGETS),
                    nodeId, revision.longValue(), scopeKey, executionTargets, targetIds);
            Map<Operation, Map<String, BackendPackagePublication>> backendPackages = new EnumMap<>(Operation.class);
            Map<String, SystemdMiddlewareControl> controls = middlewareControls(inventory.get(MIDDLEWARE_TARGETS),
                    nodeId, revision.longValue(), scopeKey, executionTargets, targetIds, backendPackages, history);
            Map<String, FrontendPackagePublication> frontend = frontendTargets(inventory.get(FRONTEND_TARGETS),
                    nodeId, revision.longValue(), scopeKey, executionTargets, targetIds, history);
            Map<String, MaintenanceSqlObservationTarget> observations = sqlObservationTargets(
                    config.getParent(), inventory.get(SQL_OBSERVATION_TARGETS), targetIds,
                    nodeId, revision.longValue(), scopeKey, executionTargets);
            MaintenanceNodeScope nodeScope = new MaintenanceNodeScope(nodeId, revision.longValue(), executionTargets);
            if (history != null && !history.fields.isEmpty()) history.key = scopeKey.clone();
            return new MaintenanceNodeConfig(nodeScope,
                    readers, backupMailboxes, controls, backendPackages, frontend, upgrades, observations);
        } catch (IllegalArgumentException | SecurityException invalid) {
            throw new IOException("Invalid local maintenance inventory");
        } finally {
            if (scopeKey != null) Arrays.fill(scopeKey, (byte) 0);
        }
    }

    private static Map<String, MaintenanceSqlObservationTarget> sqlObservationTargets(
            Path directory, JsonNode targets, Set<String> targetIds, String nodeId, long revision,
            byte[] scopeKey, List<ExecutionTarget> executionTargets) throws IOException {
        Map<String, MaintenanceSqlObservationTarget> result = new LinkedHashMap<>();
        if (targets == null) return result;
        if (!targets.isArray() || targets.size() > MAX_TARGETS - executionTargets.size()) {
            throw new IOException("Invalid local SQL observation targets");
        }
        if (!targets.isEmpty() && scopeKey == null) {
            throw new IOException("A private maintenance scope key is required for SQL observation");
        }
        Set<String> endpoints = new HashSet<>();
        for (JsonNode target : targets) {
            requireFields(target, "targetId", "host", "port", "observedUsername", "credentialFile");
            String id = requiredText(target.get("targetId"), 128);
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || !targetIds.add(id)) {
                throw new IOException("Invalid or duplicate local SQL observation target ID");
            }
            String observed = requiredText(target.get("observedUsername"), 128);
            String endpoint = networkEndpoint(target, "DM", observed, endpoints);
            JsonNode credential = credential(directory, target);
            String username = requiredText(credential.get("username"), 256);
            if (username.equalsIgnoreCase(observed)) {
                throw new IOException("SQL observation requires a separate database account");
            }
            Operation operation = Operation.SQL_OBSERVATION;
            String fingerprint = scopeFingerprint(scopeKey, Arrays.asList(nodeId, Long.toString(revision),
                    id, operation.name(), endpoint, observed, username));
            executionTargets.add(new ExecutionTarget(id, operation, id, fingerprint));
            result.put(id, new MaintenanceSqlObservationTarget(endpoint, observed, username,
                    requiredText(credential.get("password"), 1024)));
        }
        return result;
    }

    private static Map<String, NodeBackupMailbox> backupMailboxes(JsonNode targets, String nodeId, long revision,
                                                                  byte[] scopeKey, List<ExecutionTarget> executionTargets,
                                                                  Set<String> targetIds) throws IOException {
        Map<String, NodeBackupMailbox> mailboxes = new LinkedHashMap<>();
        if (targets == null) return mailboxes;
        if (!targets.isArray() || targets.size() > (MAX_TARGETS - executionTargets.size()) / BACKUP_OPERATIONS.size()) {
            throw new IOException("Invalid local backup inventory");
        }
        if (!targets.isEmpty() && scopeKey == null) throw new IOException("A private maintenance scope key is required for backup targets");
        Set<Path> directories = new HashSet<>();
        Set<String> bindings = new HashSet<>();
        for (JsonNode target : targets) {
            if (target.has("oneTimeExport")) {
                requireFields(target, "targetId", "resourceId", "mailboxDirectory", "mailboxBinding", "oneTimeExport");
                if (!target.path("oneTimeExport").isBoolean()) throw new IOException("Invalid local backup export option");
            } else {
                requireFields(target, "targetId", "resourceId", "mailboxDirectory", "mailboxBinding");
            }
            String targetId = requiredText(target.get("targetId"), 128);
            String resourceId = requiredText(target.get("resourceId"), 128);
            String directory = requiredText(target.get("mailboxDirectory"), 4096);
            Path mailbox = Paths.get(directory);
            if (!mailbox.isAbsolute() || !mailbox.equals(mailbox.normalize()) || mailbox.getParent() == null
                    || directory.startsWith("//") || !directory.equals(mailbox.toString().replace('\\', '/'))) {
                throw new IOException("Invalid local backup mailbox directory");
            }
            String binding = requiredText(target.get("mailboxBinding"), 64);
            if (!binding.matches("[0-9a-f]{64}")) throw new IOException("Invalid local backup mailbox binding");
            if (!targetIds.add(targetId) || mailboxes.containsKey(resourceId)
                    || !directories.add(mailbox) || !bindings.add(binding)) {
                throw new IOException("Duplicate local backup target, resource or mailbox");
            }
            mailboxes.put(resourceId, new NodeBackupMailbox(mailbox, binding));
            List<Operation> operations = new ArrayList<>(BACKUP_OPERATIONS);
            if (target.path("oneTimeExport").asBoolean()) {
                operations.add(Operation.BACKUP_EXPORT_START);
                operations.add(Operation.BACKUP_EXPORT_STATUS);
            }
            if (executionTargets.size() + operations.size() > MAX_TARGETS) throw new IOException("Too many local backup operations");
            for (Operation operation : operations) {
                String fingerprint = scopeFingerprint(scopeKey, Arrays.asList(nodeId, Long.toString(revision),
                        targetId, resourceId, operation.name(), directory, binding));
                executionTargets.add(new ExecutionTarget(targetId, operation, resourceId, fingerprint));
            }
        }
        return mailboxes;
    }

    private static Map<String, SystemdMiddlewareControl> middlewareControls(JsonNode targets, String nodeId, long revision,
            byte[] scopeKey, List<ExecutionTarget> executionTargets, Set<String> targetIds,
            Map<Operation, Map<String, BackendPackagePublication>> backendPackages, PackageHistoryScopes history)
            throws IOException {
        Map<String, SystemdMiddlewareControl> controls = new LinkedHashMap<>();
        if (targets == null) return controls;
        if (!targets.isArray() || targets.size() > MAX_TARGETS - executionTargets.size()) {
            throw new IOException("Invalid local middleware inventory");
        }
        if (!targets.isEmpty() && scopeKey == null) {
            throw new IOException("A private maintenance scope key is required for middleware targets");
        }
        Set<String> units = new HashSet<>();
        Set<String> resources = new HashSet<>();
        Set<Path> packageFiles = new HashSet<>();
        for (ExecutionTarget existing : executionTargets) resources.add(existing.getResourceId());
        for (JsonNode target : targets) {
            List<String> fields = new ArrayList<>(
                    Arrays.asList("targetId", "resourceId", "systemctlPath", "unit", "actions", "timeoutSeconds"));
            if (target.has("warPackage")) fields.add("warPackage");
            if (target.has("interfacePackage")) fields.add("interfacePackage");
            requireFields(target, fields.toArray(new String[0]));
            String targetId = requiredText(target.get("targetId"), 128);
            String resourceId = requiredText(target.get("resourceId"), 128);
            String unit = requiredText(target.get("unit"), 255);
            String executable = requiredText(target.get("systemctlPath"), 4096);
            Path systemctl = Paths.get(executable);
            JsonNode timeout = target.get("timeoutSeconds");
            JsonNode actions = target.get("actions");
            if (!executable.equals(systemctl.toString().replace('\\', '/'))
                    || !timeout.isIntegralNumber() || !timeout.canConvertToInt()
                    || !actions.isArray() || actions.isEmpty() || actions.size() > 3
                    || actions.size() > MAX_TARGETS - executionTargets.size()) {
                throw new IOException("Invalid local middleware target");
            }
            if (!targetIds.add(targetId) || !resources.add(resourceId) || !units.add(unit)) {
                throw new IOException("Duplicate local middleware target, resource or unit");
            }
            SystemdMiddlewareControl control = new SystemdMiddlewareControl(systemctl, unit,
                    Duration.ofSeconds(timeout.intValue()));
            controls.put(resourceId, control);
            Set<Operation> enabled = EnumSet.noneOf(Operation.class);
            for (JsonNode action : actions) {
                Operation operation = Operation.valueOf("MIDDLEWARE_" + requiredText(action, 7));
                if (!operation.isMiddleware() || !enabled.add(operation)) {
                    throw new IOException("Invalid or duplicate middleware action");
                }
                String fingerprint = scopeFingerprint(scopeKey, Arrays.asList(nodeId, Long.toString(revision),
                        targetId, resourceId, operation.name(), executable, unit, timeout.asText()));
                executionTargets.add(new ExecutionTarget(targetId, operation, resourceId, fingerprint));
            }
            List<String> serviceScope = Arrays.asList(nodeId, Long.toString(revision), targetId,
                    resourceId, executable, unit, timeout.asText());
            registerBackendPackage(target.get("warPackage"), Operation.WAR_PUBLISH, control, targetId,
                    resourceId, serviceScope, scopeKey, packageFiles, executionTargets, backendPackages, history);
            registerBackendPackage(target.get("interfacePackage"), Operation.INTERFACE_PUBLISH, control, targetId,
                    resourceId, serviceScope, scopeKey, packageFiles, executionTargets, backendPackages, history);
        }
        return controls;
    }

    private static void registerBackendPackage(JsonNode packageConfig, Operation operation, SystemdMiddlewareControl control,
            String targetId, String resourceId, List<String> serviceScope, byte[] scopeKey, Set<Path> packageFiles,
            List<ExecutionTarget> executionTargets, Map<Operation, Map<String, BackendPackagePublication>> publications,
            PackageHistoryScopes historyScopes) throws IOException {
        if (packageConfig == null) return;
        boolean probeConfigured = packageConfig.has("startupPort") || packageConfig.has("startupTimeoutSeconds");
        List<String> fields = new ArrayList<>(Arrays.asList("path", "historyDirectory"));
        if (probeConfigured) fields.addAll(Arrays.asList("startupPort", "startupTimeoutSeconds"));
        if (operation == Operation.WAR_PUBLISH && packageConfig.has("redis")) fields.add("redis");
        if (operation == Operation.WAR_PUBLISH && packageConfig.has("bes")) fields.add("bes");
        requireFields(packageConfig, fields.toArray(new String[0]));
        String file = requiredText(packageConfig.get("path"), 4096);
        String archive = requiredText(packageConfig.get("historyDirectory"), 4096);
        Path path = Paths.get(file);
        Path history = Paths.get(archive);
        String suffix = operation == Operation.WAR_PUBLISH ? ".war" : ".jar";
        if (!file.equals(path.toString().replace('\\', '/')) || !archive.equals(history.toString().replace('\\', '/'))
                || !file.endsWith(suffix) || executionTargets.size() >= MAX_TARGETS || !packageFiles.add(path)) {
            throw new IOException("Invalid or duplicate backend package target");
        }
        int startupPort = 0;
        int startupTimeout = 0;
        if (probeConfigured) {
            JsonNode port = packageConfig.path("startupPort");
            JsonNode timeout = packageConfig.path("startupTimeoutSeconds");
            if (!port.isIntegralNumber() || !port.canConvertToInt() || port.intValue() < 1 || port.intValue() > 65535
                    || !timeout.isIntegralNumber() || !timeout.canConvertToInt()
                    || timeout.intValue() < 1 || timeout.intValue() > 3600) {
                throw new IOException("Invalid backend startup probe");
            }
            startupPort = port.intValue();
            startupTimeout = timeout.intValue();
        }
        List<String> scope = new ArrayList<>(serviceScope);
        scope.addAll(Arrays.asList(operation.name(), file, archive));
        if (probeConfigured) scope.addAll(Arrays.asList(Integer.toString(startupPort), Integer.toString(startupTimeout)));
        RedisLogicalDatabase redis = null;
        if (packageConfig.has("redis")) {
            JsonNode endpoint = packageConfig.get("redis");
            requireFields(endpoint, "port", "database", "password");
            JsonNode port = endpoint.path("port");
            JsonNode database = endpoint.path("database");
            JsonNode password = endpoint.path("password");
            if (!port.isIntegralNumber() || !port.canConvertToInt() || port.intValue() < 1 || port.intValue() > 65535
                    || !database.isIntegralNumber() || !database.canConvertToInt() || database.intValue() < 0
                    || !password.isTextual() || password.textValue().length() > 1024) {
                throw new IOException("Invalid local WAR Redis binding");
            }
            redis = new RedisLogicalDatabase("127.0.0.1", port.intValue(), database.intValue(), password.textValue());
            scope.addAll(Arrays.asList("redis", "127.0.0.1", port.asText(), database.asText()));
        }
        BesWarDeployment bes = null;
        if (packageConfig.has("bes")) {
            JsonNode binding = packageConfig.get("bes");
            requireFields(binding, "javaHome", "passwordFile", "username", "adminPort");
            String javaHome = requiredText(binding.get("javaHome"), 4096);
            String passwordFile = requiredText(binding.get("passwordFile"), 4096);
            String username = requiredText(binding.get("username"), 127);
            JsonNode adminPort = binding.get("adminPort");
            if (!adminPort.isIntegralNumber() || !adminPort.canConvertToInt()) {
                throw new IOException("Invalid local BES management port");
            }
            bes = new BesWarDeployment(path, Paths.get(javaHome), Paths.get(passwordFile), username,
                    adminPort.intValue(), startupPort, Duration.ofSeconds(Long.parseLong(serviceScope.get(serviceScope.size() - 1))),
                    control);
            scope.addAll(Arrays.asList("bes-standalone", javaHome, passwordFile, username, adminPort.asText()));
        }
        BackendPackagePublication publication = new BackendPackagePublication(path, history, control, startupPort,
                Duration.ofSeconds(startupTimeout), redis, bes);
        ExecutionTarget target = new ExecutionTarget(targetId, operation, resourceId, scopeFingerprint(scopeKey, scope));
        executionTargets.add(target);
        if (historyScopes != null) historyScopes.fields.put(target, scope);
        publications.computeIfAbsent(operation, ignored -> new LinkedHashMap<>()).put(resourceId, publication);
    }

    private static Map<String, FrontendPackagePublication> frontendTargets(JsonNode targets, String nodeId, long revision,
            byte[] scopeKey, List<ExecutionTarget> executionTargets, Set<String> targetIds, PackageHistoryScopes history)
            throws IOException {
        Map<String, FrontendPackagePublication> publications = new LinkedHashMap<>();
        if (targets == null) return publications;
        if (!targets.isArray() || targets.size() > MAX_TARGETS - executionTargets.size()
                || (!targets.isEmpty() && scopeKey == null)) throw new IOException("Invalid local frontend inventory");
        Set<Path> directories = new HashSet<>();
        Set<String> resources = new HashSet<>();
        for (ExecutionTarget existing : executionTargets) resources.add(existing.getResourceId());
        for (JsonNode target : targets) {
            requireFields(target, "targetId", "resourceId", "directory", "directoryMode", "fileMode", "expandedLimitBytes");
            String targetId = requiredText(target.get("targetId"), 128);
            String resourceId = requiredText(target.get("resourceId"), 128);
            String directory = requiredText(target.get("directory"), 4096);
            Path path = Paths.get(directory);
            String directoryMode = requiredText(target.get("directoryMode"), 4);
            String fileMode = requiredText(target.get("fileMode"), 4);
            JsonNode limit = target.get("expandedLimitBytes");
            if (!directory.equals(path.toString().replace('\\', '/')) || !limit.isIntegralNumber()
                    || !limit.canConvertToLong() || limit.longValue() < 1) {
                throw new IOException("Invalid local frontend target");
            }
            if (!targetIds.add(targetId) || !resources.add(resourceId)
                    || directories.stream().anyMatch(existing -> existing.startsWith(path) || path.startsWith(existing))) {
                throw new IOException("Duplicate or overlapping local frontend target");
            }
            directories.add(path);
            publications.put(resourceId, new FrontendPackagePublication(path, directoryMode, fileMode, limit.longValue()));
            Operation operation = Operation.FRONTEND_PUBLISH;
            List<String> fields = Arrays.asList(nodeId, Long.toString(revision), targetId, resourceId,
                    operation.name(), directory, directoryMode, fileMode, limit.asText());
            ExecutionTarget execution = new ExecutionTarget(targetId, operation, resourceId, scopeFingerprint(scopeKey, fields));
            executionTargets.add(execution);
            if (history != null) history.fields.put(execution, fields);
        }
        return publications;
    }

    private static Path parseDatabaseLockDirectory(JsonNode node) throws IOException {
        String configured = requiredText(node, 4096);
        Path path = Paths.get(configured);
        if (!configured.equals(path.toString().replace('\\', '/'))) {
            throw new IOException("Invalid local database lock directory");
        }
        return path;
    }

    private static boolean guardedDamengHost(String configured, boolean registryConfigured) throws IOException {
        String host = configured.toLowerCase(Locale.ROOT);
        if ("127.0.0.1".equals(host)) {
            if (!registryConfigured) throw new IOException("Local Dameng maintenance requires databaseLockDirectory");
            return true;
        }
        // A registry binds this inventory's Dameng targets to the local IPv4 listener.
        boolean loopbackAlias = (host.startsWith("127.") && host.matches("[0-9.]+"))
                || "0.0.0.0".equals(host) || "localhost".equals(host) || host.endsWith(".localhost");
        if (registryConfigured || loopbackAlias) {
            throw new IOException("Guarded local Dameng targets must use 127.0.0.1");
        }
        return false;
    }

    private static byte[] parseScopeKey(JsonNode node) throws IOException {
        String encoded = requiredText(node, 64);
        if (!encoded.matches("[0-9a-f]{64}")) throw new IOException("Invalid private maintenance scope key");
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) Integer.parseInt(encoded.substring(i * 2, i * 2 + 2), 16);
        return key;
    }

    /** Used only during history inspection. Recomputes each stored revision against today's exact binding. */
    static final class PackageHistoryScopes implements AutoCloseable {
        private final Map<ExecutionTarget, List<String>> fields = new LinkedHashMap<>();
        private byte[] key;

        String atRevision(ExecutionTarget target, long revision) {
            List<String> scoped = new ArrayList<>(fields.get(target));
            scoped.set(1, Long.toString(revision));
            try {
                return scopeFingerprint(key, scoped);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot verify package history scope", failure);
            }
        }

        @Override public void close() {
            if (key != null) Arrays.fill(key, (byte) 0);
            fields.clear();
        }
    }

    private static String scopeFingerprint(byte[] key, List<String> fields) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update("hr-toolkit-maintenance-scope-v1".getBytes(StandardCharsets.US_ASCII));
            for (String field : fields) {
                mac.update((byte) 0);
                mac.update(field.getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder encoded = new StringBuilder(64);
            for (byte value : mac.doFinal()) {
                encoded.append(Character.forDigit((value & 0xff) >>> 4, 16));
                encoded.append(Character.forDigit(value & 0xf, 16));
            }
            return encoded.toString();
        } catch (GeneralSecurityException failure) {
            throw new IOException("Cannot compute maintenance scope fingerprint");
        }
    }

    private static Path h2Database(JsonNode target) throws IOException {
        String url = requiredText(target.get("jdbcUrl"), 2048);
        if (!url.startsWith(H2_FILE_PREFIX)) throw new IOException("Local H2 file fixture is required");
        String raw = url.substring(H2_FILE_PREFIX.length());
        if (!raw.matches("(?:[A-Za-z]:)?/[\\p{L}\\p{N}_. /-]+") || raw.startsWith("//") || raw.endsWith("/")) {
            throw new IOException("Invalid local H2 fixture path");
        }
        Path base = Paths.get(raw);
        if (!base.isAbsolute() || !base.equals(base.normalize()) || !raw.equals(base.toString().replace('\\', '/'))) {
            throw new IOException("Invalid local H2 fixture path");
        }
        Path database = base.resolveSibling(base.getFileName() + ".mv.db");
        try {
            requireLocalFile(database);
        } catch (IOException invalid) {
            throw new IOException("Local H2 fixture is unavailable");
        }
        return base;
    }

    private static JdbcDataSource h2Source(String endpoint, String username, JsonNode credential) throws IOException {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL(endpoint + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r");
        source.setUser(username);
        source.setPassword(text(credential.get("password"), 1024));
        return source;
    }

    private static String networkEndpoint(JsonNode target, String driver, String schema, Set<String> databases) throws IOException {
        if (!"DM".equals(driver) && !"MYSQL".equals(driver)) {
            throw new IOException("Unsupported local maintenance JDBC driver");
        }
        String host = requiredText(target.get("host"), 253);
        String[] labels = host.split("\\.", -1);
        for (String label : labels) {
            if (!label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) {
                throw new IOException("Invalid local maintenance database host");
            }
        }
        if (host.matches("[0-9.]+")) {
            if (labels.length != 4) throw new IOException("Invalid local maintenance IPv4 address");
            for (String label : labels) {
                if (!label.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(label) > 255) {
                    throw new IOException("Invalid local maintenance IPv4 address");
                }
            }
        }
        JsonNode port = target.get("port");
        if (!port.isIntegralNumber() || !port.canConvertToInt() || port.intValue() < 1 || port.intValue() > 65535) {
            throw new IOException("Invalid local maintenance database port");
        }
        if (!schema.matches("[\\p{L}\\p{N}_$-]+")) {
            throw new IOException("Invalid local maintenance database schema");
        }
        String endpoint = host.toLowerCase(Locale.ROOT) + ":" + port.intValue();
        if (!databases.add(driver + ":" + endpoint + "/" + schema)) {
            throw new IOException("Local maintenance database scope is already configured");
        }
        return endpoint;
    }

    private static JsonNode credential(Path directory, JsonNode target) throws IOException {
        String name = requiredText(target.get("credentialFile"), 128);
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) {
            throw new IOException("Invalid local maintenance credential filename");
        }
        JsonNode credential = readYaml(directory.resolve(name), CREDENTIAL_LIMIT);
        requireFields(credential, "username", "password");
        return credential;
    }

    static JsonNode readYaml(Path file, int limit) throws IOException {
        byte[] contents;
        try {
            requireLocalFile(file);
            requirePrivateFile(file);
            try (InputStream input = Files.newInputStream(file, NOFOLLOW)) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > limit) throw new IOException("File is too large");
                    bytes.write(buffer, 0, count);
                }
                contents = bytes.toByteArray();
            }
        } catch (IOException invalid) {
            throw new IOException("Private local maintenance file is unavailable or exceeds its size limit");
        }
        // Inspect raw events since Jackson's tree parser drops scalar anchors.
        try (UnicodeReader input = new UnicodeReader(new ByteArrayInputStream(contents))) {
            int depth = 0;
            for (Event event : new Yaml(new SafeConstructor(new LoaderOptions())).parse(input)) {
                if ((event instanceof NodeEvent && ((NodeEvent) event).getAnchor() != null)
                        || (event instanceof ScalarEvent && ((ScalarEvent) event).getTag() != null)) {
                    throw new IOException("Unsupported YAML node syntax");
                }
                if (event instanceof CollectionStartEvent
                        && (++depth > 8 || ((CollectionStartEvent) event).getTag() != null)) {
                    throw new IOException("Unsupported YAML collection syntax");
                }
                if (event instanceof CollectionEndEvent) --depth;
            }
            return YAML.readTree(contents);
        } catch (IOException | IllegalArgumentException | YAMLException invalid) {
            // YAML exceptions may include the credential text around a syntax error.
            throw new IOException("Malformed private local maintenance YAML");
        } finally {
            Arrays.fill(contents, (byte) 0);
        }
    }

    private static void requireLocalFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW) || !file.equals(file.toRealPath())) {
            throw new IOException("Expected a regular local file without links");
        }
    }

    private static void requirePrivateFile(Path file) throws IOException {
        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class, NOFOLLOW);
        if (posix != null) {
            Set<PosixFilePermission> permissions = posix.readAttributes().permissions();
            if (OWNER_ONLY.containsAll(permissions) && permissions.contains(PosixFilePermission.OWNER_READ)) return;
        } else {
            AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class, NOFOLLOW);
            if (acl != null) {
                UserPrincipal owner = acl.getOwner();
                boolean ownerCanRead = false;
                for (AclEntry entry : acl.getAcl()) {
                    if (entry.type() != AclEntryType.ALLOW) continue;
                    if (!owner.equals(entry.principal())) throw new IOException("File grants access to another principal");
                    ownerCanRead |= entry.permissions().contains(AclEntryPermission.READ_DATA);
                }
                if (ownerCanRead) return;
            }
        }
        throw new IOException("Expected an owner-only readable file");
    }

    static void requireFields(JsonNode node, String... fields) throws IOException {
        if (node == null || !node.isObject() || node.size() != fields.length) {
            throw new IOException("Unexpected private local maintenance YAML fields");
        }
        for (String field : fields) {
            if (!node.has(field)) throw new IOException("Missing private local maintenance YAML field");
        }
    }

    static String requiredText(JsonNode node, int limit) throws IOException {
        String value = text(node, limit);
        if (value.trim().isEmpty()) throw new IOException("Missing private local maintenance YAML text");
        return value;
    }

    private static String text(JsonNode node, int limit) throws IOException {
        if (node == null || !node.isTextual() || node.textValue().length() > limit
                || node.textValue().chars().anyMatch(Character::isISOControl)) {
            throw new IOException("Invalid private local maintenance YAML text");
        }
        return node.textValue();
    }
}
