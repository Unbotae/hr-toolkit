package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.EntryTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static com.hrtoolkit.console.bootstrap.MaintenanceNodeConfig.readYaml;
import static com.hrtoolkit.console.bootstrap.MaintenanceNodeConfig.requireFields;
import static com.hrtoolkit.console.bootstrap.MaintenanceNodeConfig.requiredText;

/** Local provisioning entry point. Never starts a listener or publishes credentials. */
final class MaintenanceInventory {
    private static final int MANIFEST_LIMIT = 256 * 1024;
    private static final String ACTION = "--inventory-action";
    private static final String CONFIG = "--config";
    private static final String WORK = "--work-dir";

    private MaintenanceInventory() { }

    static boolean runIfRequested(String[] arguments, Path application) throws Exception {
        boolean requested = false;
        for (String argument : arguments) requested |= argument.startsWith(ACTION + "=");
        if (!requested) return false;
        Map<String, String> options = options(arguments);
        Path config = application.resolve(Paths.get(requiredOption(options, CONFIG))).toAbsolutePath().normalize();
        String action = options.get(ACTION);
        if ("export-execution".equals(action)) {
            if (options.containsKey(WORK)) throw new IllegalArgumentException("Execution export does not use a work directory");
            System.out.println(executionManifest(MaintenanceNodeConfig.load(config).getScope()));
        } else if ("publish-execution".equals(action) || "publish-entry".equals(action)) {
            Path work = application.resolve(Paths.get(requiredOption(options, WORK))).toAbsolutePath().normalize();
            JsonNode manifest = readYaml(config, MANIFEST_LIMIT);
            boolean execution = "publish-execution".equals(action);
            System.out.println(publish(work, manifest, execution));
        } else {
            throw new IllegalArgumentException("Unsupported maintenance inventory action");
        }
        return true;
    }

    private static Map<String, String> options(String[] arguments) {
        Map<String, String> options = new HashMap<>();
        for (String argument : arguments) {
            int split = argument.indexOf('=');
            String key = split < 0 ? "" : argument.substring(0, split);
            if (!(ACTION.equals(key) || CONFIG.equals(key) || WORK.equals(key))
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

    private static void requireExistingCenter(Path work) throws IOException {
        if (!Files.isRegularFile(work.resolve(".maintenance-role"), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(work.resolve("data/toolkit.mv.db"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Inventory publication requires an existing maintenance center work directory");
        }
    }

    private static ObjectNode receipt(String node, long revision) {
        return JsonNodeFactory.instance.objectNode().put("nodeId", node).put("revision", revision);
    }

    private static ExecutionTarget executionTarget(JsonNode target) throws IOException {
        String fingerprint = null;
        if (target.has("scopeFingerprint")) {
            requireFields(target, "targetId", "resourceId", "operation", "scopeFingerprint");
            fingerprint = requiredText(target.get("scopeFingerprint"), 64);
        } else {
            requireFields(target, "targetId", "resourceId", "operation");
        }
        return new ExecutionTarget(requiredText(target.get("targetId"), 128), operation(target.get("operation")),
                requiredText(target.get("resourceId"), 128), fingerprint);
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
