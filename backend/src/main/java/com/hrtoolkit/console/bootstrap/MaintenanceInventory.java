package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceDispatch;
import com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskViews;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.EntryTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResultStore;
import com.hrtoolkit.console.platform.maintenance.NodeMaintenanceJournal;
import com.hrtoolkit.console.platform.maintenance.PreviousPackageSnapshot;
import java.util.Optional;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.NodeBackupMailbox;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static com.hrtoolkit.console.bootstrap.MaintenanceNodeConfig.readYaml;
import static com.hrtoolkit.console.bootstrap.MaintenanceNodeConfig.requireFields;
import static com.hrtoolkit.console.bootstrap.MaintenanceNodeConfig.requiredText;

/** Local provisioning entry point. Never starts a listener or publishes credentials. */
final class MaintenanceInventory {
    private static final int MANIFEST_LIMIT = 256 * 1024;
    private static final String ACTION = "--inventory-action";
    private static final String CONFIG = "--config";
    private static final String WORK = "--work-dir";
    private static final String TASK = "--task-id";

    private MaintenanceInventory() { }

    static boolean runIfRequested(String[] arguments, Path application) throws Exception {
        boolean requested = false;
        for (String argument : arguments) requested |= argument.startsWith(ACTION + "=");
        if (!requested) return false;
        Map<String, String> options = options(arguments);
        Path config = application.resolve(Paths.get(requiredOption(options, CONFIG))).toAbsolutePath().normalize();
        String action = options.get(ACTION);
        boolean verify = "verify-backup-hold".equals(action);
        boolean recover = "reconcile-backup-hold".equals(action);
        boolean review = "reconcile-middleware-hold".equals(action);
        boolean frontendReview = "reconcile-frontend-hold".equals(action);
        boolean backendReview = "reconcile-backend-package-hold".equals(action);
        boolean upgradeVerify = "verify-database-upgrade-hold".equals(action);
        boolean upgradeReview = "reconcile-database-upgrade-hold".equals(action);
        boolean deletionReview = "reconcile-previous-package-delete-hold".equals(action);
        boolean rollbackReview = "reconcile-previous-package-rollback-hold".equals(action);
        boolean inspectedHold = review || frontendReview || backendReview || upgradeReview || deletionReview || rollbackReview;
        boolean packageHistory = "list-previous-packages".equals(action);
        boolean verifyPackage = "verify-previous-package".equals(action);
        if (!packageHistory && options.containsKey(TASK) != (verify || recover || inspectedHold || upgradeVerify || verifyPackage)) {
            throw new IllegalArgumentException("Unexpected or missing inventory task ID");
        }
        if ("export-execution".equals(action)) {
            if (options.containsKey(WORK)) throw new IllegalArgumentException("Execution export does not use a work directory");
            System.out.println(executionManifest(MaintenanceNodeConfig.load(config).getScope()));
        } else if ("publish-execution".equals(action) || "publish-entry".equals(action)) {
            Path work = application.resolve(Paths.get(requiredOption(options, WORK))).toAbsolutePath().normalize();
            JsonNode manifest = readYaml(config, MANIFEST_LIMIT);
            boolean execution = "publish-execution".equals(action);
            System.out.println(publish(work, manifest, execution));
        } else if ("prune-package-sources".equals(action)) {
            Path work = application.resolve(Paths.get(requiredOption(options, WORK))).toAbsolutePath().normalize();
            System.out.println(prunePackageSources(work, config));
        } else if (packageHistory || verifyPackage) {
            Path work = application.resolve(Paths.get(requiredOption(options, WORK))).toAbsolutePath().normalize();
            String taskId = options.get(TASK);
            UUID task = taskId == null ? null : UUID.fromString(taskId);
            if (task != null && !task.toString().equals(taskId)) throw new IllegalArgumentException("Invalid task ID");
            System.out.println(previousPackages(work, config, task, verifyPackage));
        } else if (verify || recover || inspectedHold || upgradeVerify) {
            Path work = application.resolve(Paths.get(requiredOption(options, WORK))).toAbsolutePath().normalize();
            String taskId = requiredOption(options, TASK);
            if (upgradeVerify) System.out.println(verifyUpgradeHold(work, config, taskId));
            else if (inspectedHold) {
                System.out.println(reconcileInspectedHold(work, config, taskId, upgradeReview ? Operation.DATABASE_UPGRADE
                        : frontendReview ? Operation.FRONTEND_PUBLISH
                        : backendReview ? Operation.WAR_PUBLISH
                        : deletionReview ? Operation.FRONTEND_PREVIOUS_DELETE
                        : rollbackReview ? Operation.FRONTEND_PREVIOUS_ROLLBACK : Operation.MIDDLEWARE_START));
            }
            else System.out.println(verify ? verifyBackupHold(work, config, taskId) : reconcileBackupHold(work, config, taskId));
        } else {
            throw new IllegalArgumentException("Unsupported maintenance inventory action");
        }
        return true;
    }

    private static ObjectNode prunePackageSources(Path work, Path policy) throws Exception {
        requireExistingCenter(work);
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.CENTER)) {
            requireExistingCenter(work);
            int keep = MaintenanceNodeConfig.readPackageRetention(policy);
            try (ToolkitDatabase database = MaintenanceDatabase.open(work.resolve("data"))) {
                MaintenancePackageStore store = MaintenancePackageStore.openPrivate(work.resolve("source-packages"));
                return new MaintenanceTaskViews(database).prunePackageSources(store, keep);
            }
        }
    }

    private static ObjectNode previousPackages(Path work, Path config, UUID taskId, boolean verifyPackage) throws Exception {
        Path journalPath = work.resolve("maintenance-journal");
        String missing = "Package history requires an existing maintenance node work directory";
        requireExistingState(work, journalPath, missing);
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.NODE);
             MaintenanceNodeConfig.PackageHistoryScopes history = new MaintenanceNodeConfig.PackageHistoryScopes()) {
            requireExistingState(work, journalPath, missing);
            MaintenanceNodeConfig node = MaintenanceNodeConfig.load(config, history);
            MaintenanceNodeScope scope = node.getScope();
            ObjectNode result = receipt(scope.getNodeId(), scope.getRevision());
            ArrayNode targets = result.putArray("targets");
            try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, scope.getNodeId())) {
                for (ExecutionTarget target : scope.getTargets()) {
                    Operation operation = target.getOperation();
                    if (!operation.isPackagePublication()) continue;
                    String resource = target.getResourceId();
                    ArrayNode versions = targets.addObject().put("targetId", target.getTargetId())
                            .put("operation", operation.name()).putArray("versions");
                    if (taskId != null) {
                        if (verifyPackage) {
                            Optional<PreviousPackageSnapshot> prepared = node.preparePreviousPackage(journal, history,
                                    target, taskId, work.toRealPath(), () -> !Thread.currentThread().isInterrupted());
                            if (prepared.isPresent()) {
                                try (PreviousPackageSnapshot snapshot = prepared.get()) {
                                    versions.addObject().put("taskId", taskId.toString()).put("available", true)
                                            .put("sizeBytes", snapshot.sizeBytes()).put("sha256", snapshot.sha256());
                                }
                            } else {
                                node.previousPackageEvidence(journal, history, target, taskId).ifPresent(version -> {
                                    version.put("available", false).remove("sizeBytes");
                                    versions.add(version);
                                });
                            }
                        } else {
                            node.previousPackageEvidence(journal, history, target, taskId).ifPresent(versions::add);
                        }
                    } else {
                        for (UUID task : journal.previousPackageTasks(operation, target.getTargetId(), resource,
                                scope.getRevision(), revision -> history.atRevision(target, revision), 30)) {
                            versions.add(node.previousPackageEvidence(target, task));
                        }
                    }
                }
            }
            return result;
        }
    }

    private static ObjectNode verifyUpgradeHold(Path work, Path inventory, String taskId) throws Exception {
        if (!java.util.UUID.fromString(taskId).toString().equals(taskId)) throw new IOException("Invalid task ID");
        Path journalPath = work.resolve("maintenance-journal");
        requireExistingState(work, journalPath, "Inventory action requires an existing maintenance node work directory");
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.NODE)) {
            Path review = work.resolve("reconciliation").resolve(taskId + ".json");
            JsonNode request = readYaml(requireLocalEvidence(work, review), 4096);
            requireFields(request, "taskId", "inspectionReference");
            if (!taskId.equals(request.path("taskId").textValue())) throw new IOException("Review task ID differs");
            MaintenanceNodeConfig node = MaintenanceNodeConfig.load(inventory);
            try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, node.getScope().getNodeId())) {
                MaintenanceDispatch dispatch = journal.findUnknownDatabaseUpgrade(taskId)
                        .orElseThrow(() -> new IOException("No started database upgrade with an unknown result"));
                com.hrtoolkit.console.platform.maintenance.UpdTabNodeRuntime.Target target =
                        node.getUpgradeTargets().get(dispatch.getResourceId());
                if (target == null || !node.getScope().allows(dispatch)) throw new IOException("Original upgrade scope is unavailable");
                return target.review(dispatch, work.resolve("database-upgrade-jobs"),
                        requiredText(request.get("inspectionReference"), 64));
            }
        }
    }

    private static Map<String, String> options(String[] arguments) {
        Map<String, String> options = new HashMap<>();
        for (String argument : arguments) {
            int split = argument.indexOf('=');
            String key = split < 0 ? "" : argument.substring(0, split);
            if (!(ACTION.equals(key) || CONFIG.equals(key) || WORK.equals(key) || TASK.equals(key))
                    || options.putIfAbsent(key, argument.substring(split + 1)) != null) {
                throw new IllegalArgumentException("Unexpected or repeated maintenance inventory option");
            }
        }
        return options;
    }

    private static String requiredOption(Map<String, String> options, String key) {
        String value = options.get(key);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("Missing inventory option " + key);
        return value;
    }

    private static ObjectNode executionManifest(MaintenanceNodeScope scope) {
        ObjectNode manifest = receipt(scope.getNodeId(), scope.getRevision());
        ArrayNode targets = manifest.putArray("targets");
        for (ExecutionTarget target : scope.getTargets()) {
            ObjectNode entry = targets.addObject().put("targetId", target.getTargetId())
                    .put("resourceId", target.getResourceId()).put("operation", target.getOperation().name());
            if (target.getScopeFingerprint() != null) entry.put("scopeFingerprint", target.getScopeFingerprint());
            if (target.getRelationEngine() != null) entry.put("databaseType", target.getRelationEngine());
        }
        return manifest;
    }

    private static ObjectNode publish(Path work, JsonNode manifest, boolean execution) throws Exception {
        String revisionKey = execution ? "revision" : "expectedRevision";
        requireFields(manifest, "nodeId", revisionKey, "targets");
        String nodeId = requiredText(manifest.get("nodeId"), 128);
        long revision = revision(manifest.get(revisionKey), execution ? 1 : 0);
        JsonNode targets = manifest.get("targets");
        if (!targets.isArray() || targets.size() > 256) throw new IOException("Invalid maintenance manifest targets");
        List<ExecutionTarget> executions = new ArrayList<>();
        List<EntryTarget> entries = new ArrayList<>();
        for (JsonNode target : targets) {
            if (execution) executions.add(executionTarget(target));
            else entries.add(entryTarget(target));
        }
        requireExistingCenter(work);
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.CENTER)) {
            requireExistingCenter(work);
            try (ToolkitDatabase database = MaintenanceDatabase.open(work.resolve("data"))) {
                MaintenanceTargets inventory = new MaintenanceTargets(database);
                long published = execution ? inventory.publishExecution(nodeId, revision - 1, executions)
                        : inventory.publishEntry(nodeId, revision, entries);
                return receipt(nodeId, published);
            }
        }
    }

    private static ObjectNode verifyBackupHold(Path work, Path config, String taskId) throws Exception {
        Path journalPath = work.resolve("maintenance-journal");
        requireExistingState(work, journalPath, "Inventory action requires an existing maintenance node work directory");
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.NODE)) {
            requireExistingState(work, journalPath, "Inventory action requires an existing maintenance node work directory");
            MaintenanceNodeConfig node = MaintenanceNodeConfig.load(config);
            try (NodeMaintenanceJournal journal = NodeMaintenanceJournal.open(journalPath, node.getScope().getNodeId())) {
                MaintenanceDispatch dispatch = journal.findUnknownBackupMutation(taskId)
                        .orElseThrow(() -> new IOException("No started backup mutation with an unknown result"));
                NodeBackupMailbox mailbox = node.getBackupMailboxes().get(dispatch.getResourceId());
                if (mailbox == null || !node.getScope().allows(dispatch)) {
                    throw new IOException("Original backup scope is unavailable");
                }
                return mailbox.verifyExpiredMutation(dispatch)
                        .orElseThrow(() -> new IOException("No matching, expired backup request with a conclusive reply"));
            }
        }
    }

    private static ObjectNode reconcileBackupHold(Path work, Path evidence, String taskId) throws Exception {
        requireExistingCenter(work);
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.CENTER)) {
            requireExistingCenter(work);
            JsonNode proof = readYaml(requireLocalEvidence(work, evidence), 4096);
            if (!taskId.equals(proof.path("taskId").textValue())) throw new IOException("Backup reconciliation task ID differs");
            try (ToolkitDatabase database = MaintenanceDatabase.open(work.resolve("data"))) {
                JdbcAccountRepository repository = new JdbcAccountRepository(database);
                AccountService accounts = new AccountService(repository, new SecretHasher(), accountId -> { });
                if (!new MaintenanceResultStore(accounts, repository).recoverBackup(proof)) {
                    throw new IOException("Backup reconciliation evidence does not match the held task");
                }
                return JsonNodeFactory.instance.objectNode().put("taskId", taskId)
                        .put("verifiedOutcome", proof.path("verifiedOutcome").textValue());
            }
        }
    }

    private static ObjectNode reconcileInspectedHold(Path work, Path evidence, String taskId, Operation operation) throws Exception {
        requireExistingCenter(work);
        try (RuntimeInstanceLock ignored = MaintenanceWorkDirectory.acquire(work, RuntimeRole.CENTER)) {
            requireExistingCenter(work);
            JsonNode review = readYaml(requireLocalEvidence(work, evidence), 4096);
            if (!taskId.equals(review.path("taskId").textValue())) throw new IOException("Review task ID differs");
            try (ToolkitDatabase database = MaintenanceDatabase.open(work.resolve("data"))) {
                JdbcAccountRepository repository = new JdbcAccountRepository(database);
                AccountService accounts = new AccountService(repository, new SecretHasher(), accountId -> { });
                MaintenanceResultStore results = new MaintenanceResultStore(accounts, repository);
                boolean recorded = operation == Operation.DATABASE_UPGRADE ? results.reconcileDatabaseUpgrade(review)
                        : operation == Operation.FRONTEND_PUBLISH ? results.reconcileFrontend(review)
                        : operation.isBackendPublication() ? results.reconcileBackendPublication(review)
                        : operation.isPreviousPackageDeletion() ? results.reconcilePreviousPackageDeletion(review)
                        : operation.isPreviousPackageRollback() ? results.reconcilePreviousPackageRollback(review)
                        : results.reconcileMiddleware(review);
                if (!recorded) {
                    throw new IOException("Review does not match an unknown task");
                }
                return JsonNodeFactory.instance.objectNode().put("taskId", taskId).put("reviewed", true);
            }
        }
    }

    private static Path requireLocalEvidence(Path work, Path evidence) throws IOException {
        Path staging = work.resolve("reconciliation");
        if (!staging.equals(evidence.getParent()) || !Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)
                || !staging.equals(staging.toRealPath())
                || !Files.isRegularFile(evidence, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Evidence must be staged in the private center reconciliation directory");
        }
        if (Files.getFileAttributeView(staging, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null
                && (!Files.getPosixFilePermissions(staging, LinkOption.NOFOLLOW_LINKS)
                        .equals(PosixFilePermissions.fromString("rwx------"))
                    || !Files.getOwner(work, LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(staging, LinkOption.NOFOLLOW_LINKS))
                    || !Files.getOwner(staging, LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(evidence, LinkOption.NOFOLLOW_LINKS)))) {
            throw new IOException("Evidence staging must belong to the maintenance center identity");
        }
        return evidence;
    }

    private static void requireExistingCenter(Path work) throws IOException {
        requireExistingState(work, work.resolve("data"), "Inventory publication requires an existing maintenance center work directory");
    }

    private static void requireExistingState(Path work, Path stateDirectory, String message) throws IOException {
        if (!Files.isRegularFile(work.resolve(".maintenance-role"), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(stateDirectory.resolve("toolkit.mv.db"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(message);
        }
    }

    private static ObjectNode receipt(String node, long revision) {
        return JsonNodeFactory.instance.objectNode().put("nodeId", node).put("revision", revision);
    }

    private static ExecutionTarget executionTarget(JsonNode target) throws IOException {
        String fingerprint = null;
        String relationEngine = null;
        if (target.has("databaseType")) {
            requireFields(target, "targetId", "resourceId", "operation", "scopeFingerprint", "databaseType");
            fingerprint = requiredText(target.get("scopeFingerprint"), 64);
            relationEngine = requiredText(target.get("databaseType"), 8);
        } else if (target.has("scopeFingerprint")) {
            requireFields(target, "targetId", "resourceId", "operation", "scopeFingerprint");
            fingerprint = requiredText(target.get("scopeFingerprint"), 64);
        } else {
            requireFields(target, "targetId", "resourceId", "operation");
        }
        return new ExecutionTarget(requiredText(target.get("targetId"), 128), operation(target.get("operation")),
                requiredText(target.get("resourceId"), 128), fingerprint, relationEngine);
    }

    private static EntryTarget entryTarget(JsonNode target) throws IOException {
        requireFields(target, "targetId", "executorNodeId", "executorRevision", "executorTargetId", "operation");
        return new EntryTarget(requiredText(target.get("targetId"), 128), operation(target.get("operation")),
                requiredText(target.get("executorNodeId"), 128), revision(target.get("executorRevision"), 1),
                requiredText(target.get("executorTargetId"), 128));
    }

    private static Operation operation(JsonNode value) throws IOException {
        try {
            return Operation.valueOf(requiredText(value, 64));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Unsupported maintenance inventory operation");
        }
    }

    private static long revision(JsonNode value, long minimum) throws IOException {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < minimum) {
            throw new IOException("Invalid maintenance inventory revision");
        }
        return value.longValue();
    }
}
