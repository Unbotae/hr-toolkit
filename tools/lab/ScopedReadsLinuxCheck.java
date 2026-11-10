import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.hrtoolkit.console.bootstrap.NodeRuntime;
import com.hrtoolkit.console.platform.registration.*;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Offline Java8 Linux acceptance helper, not a product entry point or a business acceptance test. */
public final class ScopedReadsLinuxCheck {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> checks = new ArrayList<>();
    private static Path runtime;

    public static void main(String[] args) throws Exception {
        if (args.length != 3 || "root".equals(System.getProperty("user.name"))) throw new IllegalArgumentException("Use isolated non-root lab");
        runtime = Paths.get(args[0]).toRealPath();
        Path policyA = Paths.get(args[1]), policyB = Paths.get(args[2]);
        require(!Files.isWritable(policyA) && !Files.isWritable(policyB), "local_scope_files_not_writable_by_node");
        Path logsA = Files.createDirectory(runtime.resolve("logs-a"));
        Path logsB = Files.createDirectory(runtime.resolve("logs-b"));
        byte[] content = "人员SQL\n0123456789\n".getBytes(StandardCharsets.UTF_8);
        Files.write(logsA.resolve("catalina.out"), content);
        Files.write(logsB.resolve("b.log"), "node-b-log".getBytes(StandardCharsets.UTF_8));
        Path outside = Files.createDirectory(runtime.resolve("outside"));
        Files.write(outside.resolve("private.yml"), "not-a-log-scope".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(logsA.resolve("escape.log"), outside.resolve("private.yml"));
        try (ScopedLogReader reader = new ScopedLogReader(Collections.singletonMap("app", logsA))) {
            JsonNode list = reader.list();
            require(list.path("roots").get(0).path("available").asBoolean(), "linux_secure_directory_handles");
            require(list.path("sources").size() == 1 && !list.toString().contains(runtime.toString()), "opaque_sources_no_symlink_or_absolute_path");
            String id = list.path("sources").get(0).path("id").asText();
            JsonNode first = reader.read(id, 0, 5), rest = reader.read(id, 5, 4096);
            byte[] joined = new byte[content.length];
            System.arraycopy(decode(first), 0, joined, 0, 5); System.arraycopy(decode(rest), 0, joined, 5, content.length-5);
            require(Arrays.equals(joined, content), "multibyte_log_fragments_preserve_exact_bytes");
            denied(() -> reader.read(id, 0, 4097), "oversized_log_fragment_rejected");
            denied(() -> reader.read("../../outside/private.yml", 0, 4096), "arbitrary_path_rejected");
            Path moved = runtime.resolve("logs-a-original"); Files.move(logsA, moved); Files.createSymbolicLink(logsA, outside);
            require(Arrays.equals(decode(reader.read(id, 0, 4096)), content), "root_replacement_does_not_redirect_reads");
            try (ScopedLogReader replacement = new ScopedLogReader(Collections.singletonMap("app", logsA))) {
                require(!replacement.list().path("roots").get(0).path("available").asBoolean(), "symlink_root_rejected");
            }
            Files.delete(logsA); Files.move(moved, logsA);
            Files.move(logsA.resolve("catalina.out"), logsA.resolve("catalina.old"));
            Files.createSymbolicLink(logsA.resolve("catalina.out"), outside.resolve("private.yml"));
            denied(() -> reader.read(id, 0, 4096), "old_source_rejects_file_replacement");
            Files.delete(logsA.resolve("catalina.out")); Files.move(logsA.resolve("catalina.old"), logsA.resolve("catalina.out"));
        }
        // Real pinned TLS, registration, leases and two independently scoped NodeRuntime instances.
        TlsIdentity identity = TlsIdentity.loadOrCreate(runtime.resolve("identity"));
        try (ToolkitDatabase database = new ToolkitDatabase(runtime.resolve("center-data"));
             NodeProbeBroker broker = new NodeProbeBroker(System::nanoTime)) {
            NodeRegistrationService registration = new NodeRegistrationService(database);
            try (MachineControlServer machine = new MachineControlServer(identity, registration, broker)) {
                machine.start(new InetSocketAddress("127.0.0.1", 0));
                Path a = enroll(registration, machine, identity, "a"), b = enroll(registration, machine, identity, "b");
                String nodeA = new ObjectMapper(new YAMLFactory()).readTree(a.toFile()).path("nodeId").asText();
                String nodeB = new ObjectMapper(new YAMLFactory()).readTree(b.toFile()).path("nodeId").asText();
                try (NodeRuntime runtimeA = NodeRuntime.start(a, RuntimeEdition.REGULAR, policyA);
                     NodeRuntime runtimeB = NodeRuntime.start(b, RuntimeEdition.REGULAR, policyB)) {
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                    while ((!runtimeA.connector().currentLease().isPresent() || !runtimeB.connector().currentLease().isPresent()) && System.nanoTime() < until) Thread.sleep(20);
                    require(runtimeA.connector().currentLease().isPresent() && runtimeB.connector().currentLease().isPresent(), "two_real_node_leases");
                    JsonNode host = read(broker, nodeA, NodeReadOperation.HOST_ENVIRONMENT, JSON.createObjectNode());
                    require(!host.path("failed").asBoolean() && !host.has("commands") && !host.path("javaRuntime").has("inputArguments"), "tls_host_metadata_minimized");
                    JsonNode metrics = read(broker, nodeA, NodeReadOperation.METRICS_CURRENT, JSON.createObjectNode());
                    require(metrics.path("memoryTotalBytes").asLong() > 0 && metrics.path("timestamp").asLong() > 0, "tls_actual_linux_metrics");
                    JsonNode sourcesA = read(broker, nodeA, NodeReadOperation.LOG_SOURCES, JSON.createObjectNode());
                    JsonNode sourcesB = read(broker, nodeB, NodeReadOperation.LOG_SOURCES, JSON.createObjectNode());
                    require(sourcesA.path("sources").size() == 1 && sourcesB.path("sources").size() == 1, "tls_node_local_log_roots");
                    String sourceA = sourcesA.path("sources").get(0).path("id").asText();
                    String sourceB = sourcesB.path("sources").get(0).path("id").asText();
                    JsonNode chunk = read(broker, nodeA, NodeReadOperation.LOG_CHUNK, chunk(sourceA));
                    require(Arrays.equals(decode(chunk), content), "tls_log_fragment_matches_actual_file");
                    JsonNode denied = read(broker, nodeA, NodeReadOperation.LOG_CHUNK, chunk(sourceB));
                    require(denied.path("failed").asBoolean() && !denied.toString().contains("node-b-log"), "cross_node_log_identity_rejected");
                    denied(() -> NodeReadOperation.parse("shell.open"), "maintenance_command_not_representable");
                }
            }
        }
        ObjectNode result = JSON.createObjectNode().put("passed", true).put("user", System.getProperty("user.name"))
                .put("java", System.getProperty("java.version")).put("architecture", System.getProperty("os.arch"));
        result.set("checks", JSON.valueToTree(checks));
        Files.write(runtime.resolve("verification.json"), JSON.writeValueAsBytes(result), StandardOpenOption.CREATE_NEW);
        System.out.println("SCOPED_READS_ACCEPTED " + JSON.writeValueAsString(result));
    }
    private static Path enroll(NodeRegistrationService registration, MachineControlServer machine, TlsIdentity identity, String label) throws Exception {
        Invitation invitation = registration.createInvitation("isolated-test-"+label, Duration.ofMinutes(5));
        Map<String, String> config = new LinkedHashMap<>();
        config.put("centerUrl", "https://127.0.0.1:"+machine.port()); config.put("centerFingerprint", identity.fingerprint());
        config.put("nodeId", invitation.getNodeId()); config.put("pairingCode", invitation.getCode());
        Path file = runtime.resolve("node-"+label+".yml"); new ObjectMapper(new YAMLFactory()).writeValue(file.toFile(), config); return file;
    }
    private static JsonNode read(NodeProbeBroker broker, String node, NodeReadOperation operation, JsonNode args) throws Exception {
        return broker.request(node, operation, args).getResult().get(9, TimeUnit.SECONDS);
    }
    private static ObjectNode chunk(String id) { return JSON.createObjectNode().put("sourceId", id).put("offset", 0).put("limit",4096); }
    private static byte[] decode(JsonNode chunk) { return Base64.getDecoder().decode(chunk.path("dataBase64").asText()); }
    private static void require(boolean value, String name) { if (!value) throw new AssertionError(name); checks.add(name); }
    private interface Checked { void run() throws Exception; }
    private static void denied(Checked operation, String name) throws Exception {
        try { operation.run(); } catch (java.io.IOException | IllegalArgumentException | SecurityException expected) { checks.add(name); return; }
        throw new AssertionError(name);
    }
}
