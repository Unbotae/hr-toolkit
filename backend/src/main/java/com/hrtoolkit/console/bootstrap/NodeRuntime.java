package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.hrtoolkit.console.platform.transport.NodeConnector;
import com.hrtoolkit.console.platform.transport.NodeProbeWorker;
import com.hrtoolkit.console.platform.transport.NodeReadService;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import com.hrtoolkit.console.platform.transport.TlsIdentity;
import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/** Node bootstrap contains machine identity only, not users, business grants or OS passwords. */
public final class NodeRuntime implements AutoCloseable {
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final NodeConnector connector;
    private NodeProbeWorker probes;
    private NodeReadService reads;
    private final CountDownLatch closed = new CountDownLatch(1);

    private NodeRuntime(NodeConnector connector) { this.connector = connector; }

    public static NodeRuntime start(Path config) throws Exception {
        return start(config, RuntimeEdition.REGULAR, null);
    }

    public static NodeRuntime start(Path config, RuntimeEdition edition, Path scopeConfig) throws Exception {
        return start(config, edition, scopeConfig, null);
    }

    public static NodeRuntime start(Path config, RuntimeEdition edition, Path scopeConfig, Path workDir) throws Exception {
        return start(config, edition, scopeConfig, workDir, null);
    }

    static NodeRuntime start(Path config, RuntimeEdition edition, Path scopeConfig, Path workDir,
                             String expectedNodeId) throws Exception {
        Objects.requireNonNull(edition, "edition");
        Map<String, Path> logRoots = NodeReadPolicy.load(scopeConfig);
        Path file = config.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16384)
            throw new IOException("A valid node enrollment configuration is required");
        JsonNode source;
        try { source = YAML.readTree(Files.readAllBytes(file)); }
        catch (IOException invalid) { throw new IOException("节点配置文件格式无效，请检查字段和缩进"); }
        if (source == null || !source.isObject()) throw new IOException("Invalid node configuration");
        Set<String> allowed = new HashSet<>(Arrays.asList("centerUrl", "centerFingerprint", "nodeId", "pairingCode", "credential"));
        boolean dedicatedMaintenance = expectedNodeId != null && edition == RuntimeEdition.MAINTENANCE;
        if (dedicatedMaintenance) {
            allowed.add("edition");
            if (!"maintenance".equals(text(source, "edition")))
                throw new IOException("Maintenance node requires a dedicated enrollment file");
            if (Files.getFileStore(file).supportsFileAttributeView("posix")
                    && !PosixFilePermissions.fromString("rw-------").containsAll(Files.getPosixFilePermissions(file))) {
                throw new IOException("Maintenance enrollment file must be private");
            }
        }
        Iterator<String> fields = source.fieldNames();
        while (fields.hasNext()) if (!allowed.contains(fields.next())) throw new IOException("Unknown node configuration field");
        URI center;
        try { center = URI.create(text(source, "centerUrl")); }
        catch (IllegalArgumentException invalid) { throw new IOException("中控地址格式无效"); }
        if (!"https".equalsIgnoreCase(center.getScheme()) || center.getHost() == null || center.getRawUserInfo() != null
                || center.getRawQuery() != null || center.getRawFragment() != null
                || (center.getPath() != null && !center.getPath().isEmpty() && !"/".equals(center.getPath())))
            throw new IOException("Node center URL must be a direct HTTPS machine endpoint");
        String pin = text(source, "centerFingerprint");
        TlsIdentity.pinnedClient(pin);
        String node = text(source, "nodeId");
        if (expectedNodeId != null && !expectedNodeId.equals(node))
            throw new IOException("Node enrollment does not match the local maintenance identity");
        if (!node.matches("[A-Za-z0-9_-]{1,128}")) throw new IOException("Invalid node identity");
        if (!dedicatedMaintenance) restrict(file);
        String credential;
        if (source.has("credential")) {
            if (source.has("pairingCode")) throw new IOException("Node credentials and invitation must not be combined");
            credential = text(source, "credential");
        } else {
            String code = text(source, "pairingCode");
            if (!code.matches("[A-Za-z0-9_-]{43}")) throw new IOException("Invalid node invitation");
            verifyWritableParent(file);
            credential = enroll(center, pin, node, code);
            Map<String, String> saved = new LinkedHashMap<>();
            saved.put("centerUrl", center.toString()); saved.put("centerFingerprint", pin);
            saved.put("nodeId", node); saved.put("credential", credential);
            if (dedicatedMaintenance) saved.put("edition", "maintenance");
            persist(file, saved);
        }
        if (!credential.matches("[A-Za-z0-9_-]{43}")) throw new IOException("Invalid machine credential");
        NodeConnector connector = new NodeConnector(center, node, credential, pin);
        NodeRuntime runtime = new NodeRuntime(connector);
        try {
            Path base = workDir == null ? file.getParent() : workDir.toAbsolutePath().normalize();
            Path readState = base.resolve("read-state").resolve(node);
            runtime.reads = new NodeReadService(edition, logRoots, readState);
            runtime.probes = new NodeProbeWorker(connector, center, node, credential, pin, runtime.reads);
            connector.start(); runtime.probes.start(); return runtime;
        } catch (Exception | Error failure) { runtime.close(); throw failure; }
    }

    private static String enroll(URI center, String pin, String node, String code) throws Exception {
        HttpsURLConnection request = (HttpsURLConnection) center.resolve("/v1/pair").toURL().openConnection();
        request.setSSLSocketFactory(TlsIdentity.pinnedClient(pin).getSocketFactory());
        // The exact pinned certificate is the machine identity; DNS names are not used as trust anchors.
        request.setHostnameVerifier((host, session) -> true);
        request.setConnectTimeout(NodeConnector.IO_TIMEOUT_MILLIS);
        // First enrollment may pay for a cold TLS handshake and a durable registration write.
        request.setReadTimeout(5000);
        request.setInstanceFollowRedirects(false);
        request.setRequestMethod("POST"); request.setRequestProperty("Content-Type", "application/json"); request.setDoOutput(true);
        byte[] bytes = JSON.writeValueAsBytes(JSON.createObjectNode().put("nodeId", node).put("code", code));
        request.setFixedLengthStreamingMode(bytes.length);
        try {
            try (OutputStream output = request.getOutputStream()) { output.write(bytes); }
            if (request.getResponseCode() != 200) throw new IOException("Node enrollment rejected; obtain a new invitation from the administrator");
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            try (InputStream input = request.getInputStream()) {
                byte[] buffer = new byte[1024]; int read;
                while ((read = input.read(buffer)) != -1) {
                    if (response.size() + read > 8192) throw new IOException("Node enrollment response exceeds limit");
                    response.write(buffer, 0, read);
                }
            }
            JsonNode result;
            try { result = JSON.readTree(response.toByteArray()); }
            catch (IOException invalid) { throw new IOException("中控配对响应格式无效"); }
            if (!node.equals(text(result, "nodeId"))) throw new IOException("Node enrollment identity mismatch");
            String credential = text(result, "credential");
            if (!credential.matches("[A-Za-z0-9_-]{43}")) throw new IOException("Invalid machine credential response");
            return credential;
        } finally { request.disconnect(); }
    }

    private static void persist(Path file, Map<String, String> values) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), ".node-enrollment-", ".tmp");
        try {
            restrict(temporary);
            YAML.writeValue(temporary.toFile(), values);
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static void restrict(Path file) throws IOException {
        if (Files.getFileStore(file).supportsFileAttributeView("posix"))
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }

    private static void verifyWritableParent(Path file) throws IOException {
        Path probe = Files.createTempFile(file.getParent(), ".node-write-check-", ".tmp");
        try {
            restrict(probe);
            Files.write(probe, new byte[]{0}, StandardOpenOption.WRITE);
        } finally { Files.deleteIfExists(probe); }
    }

    private static String text(JsonNode source, String field) throws IOException {
        if (source == null || !source.path(field).isTextual() || source.path(field).asText().trim().isEmpty())
            throw new IOException("Missing or invalid node configuration field: " + field);
        return source.path(field).asText();
    }

    public NodeConnector connector() { return connector; }
    public void awaitClose() throws InterruptedException { closed.await(); }
    @Override public void close() {
        try { if (probes != null) probes.close(); }
        finally {
            try { if (reads != null) reads.close(); }
            finally { connector.close(); closed.countDown(); }
        }
    }
}
