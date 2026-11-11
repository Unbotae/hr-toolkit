package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.hrtoolkit.console.platform.maintenance.JdbcRelationOverview;
import com.hrtoolkit.console.platform.maintenance.MaintenanceNodeScope;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTargets.ExecutionTarget;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
import static com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW;

/** Reads the local maintenance inventory and opens connections only when a task needs one. */
public final class MaintenanceNodeConfig {
    private static final int CONFIG_LIMIT = 128 * 1024;
    private static final int CREDENTIAL_LIMIT = 8 * 1024;
    private static final int MAX_TARGETS = 256;
    private static final String H2_FILE_PREFIX = "jdbc:h2:file:";
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final MaintenanceNodeScope scope;
    private final Map<String, JdbcRelationOverview> readers;

    private MaintenanceNodeConfig(MaintenanceNodeScope scope, Map<String, JdbcRelationOverview> readers) {
        this.scope = scope;
        this.readers = Collections.unmodifiableMap(readers);
    }

    public MaintenanceNodeScope getScope() { return scope; }
    public Map<String, JdbcRelationOverview> getReaders() { return readers; }

    public static MaintenanceNodeConfig load(Path path) throws IOException {
        if (path == null) throw new IOException("Local maintenance inventory is required");
        try {
            Path config = path.toAbsolutePath().normalize();
            JsonNode inventory = readYaml(config, CONFIG_LIMIT);
            requireFields(inventory, "nodeId", "revision", "targets");
            JsonNode revision = inventory.get("revision");
            JsonNode targets = inventory.get("targets");
            if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
                    || !targets.isArray() || targets.size() > MAX_TARGETS) {
                throw new IOException("Invalid local maintenance inventory revision or targets");
            }

            List<ExecutionTarget> executionTargets = new ArrayList<>();
            Map<String, JdbcRelationOverview> readers = new LinkedHashMap<>();
            Set<String> targetIds = new HashSet<>();
            Set<Path> databases = new HashSet<>();
            Set<String> networkDatabases = new HashSet<>();
            for (JsonNode target : targets) {
                String driver = requiredText(target.get("driver"), 32);
                if ("H2".equals(driver)) {
                    requireFields(target, "targetId", "resourceId", "driver", "jdbcUrl", "catalog", "schema", "credentialFile");
                } else {
                    requireFields(target, "targetId", "resourceId", "driver", "host", "port", "schema", "credentialFile");
                }
                String targetId = requiredText(target.get("targetId"), 128);
                String resourceId = requiredText(target.get("resourceId"), 128);
                if (!targetIds.add(targetId) || readers.containsKey(resourceId)) {
                    throw new IOException("Duplicate local maintenance target or resource");
                }
                executionTargets.add(new ExecutionTarget(targetId, RELATIONS_OVERVIEW, resourceId));

                if ("H2".equals(driver)) {
                    Path database = h2Database(target);
                    if (!databases.add(database)) throw new IOException("Local maintenance fixture is already configured");
                    JdbcDataSource source = h2Source(config.getParent(), target, database);
                    JsonNode catalog = target.get("catalog");
                    readers.put(resourceId, new JdbcRelationOverview(source,
                            catalog.isNull() ? null : requiredText(catalog, 128), requiredText(target.get("schema"), 128)));
                } else {
                    readers.put(resourceId, networkReader(config.getParent(), target, driver, networkDatabases));
                }
            }
            return new MaintenanceNodeConfig(new MaintenanceNodeScope(requiredText(inventory.get("nodeId"), 128),
                    revision.longValue(), executionTargets), readers);
        } catch (IllegalArgumentException | SecurityException invalid) {
            throw new IOException("Invalid local maintenance inventory");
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

    private static JdbcDataSource h2Source(Path directory, JsonNode target, Path database) throws IOException {
        JsonNode credential = credential(directory, target);
        JdbcDataSource source = new JdbcDataSource();
        source.setURL(H2_FILE_PREFIX + database.toString().replace('\\', '/') + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r");
        source.setUser(requiredText(credential.get("username"), 256));
        source.setPassword(text(credential.get("password"), 1024));
        return source;
    }

    private static JdbcRelationOverview networkReader(Path directory, JsonNode target, String driver,
                                                       Set<String> databases) throws IOException {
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
        String schema = requiredText(target.get("schema"), "MYSQL".equals(driver) ? 64 : 128);
        if (!schema.matches("[\\p{L}\\p{N}_$-]+")) {
            throw new IOException("Invalid local maintenance database schema");
        }
        String endpoint = host + ":" + port.intValue();
        if (!databases.add(driver + ":" + endpoint.toLowerCase(Locale.ROOT) + "/" + schema)) {
            throw new IOException("Local maintenance database scope is already configured");
        }
        JsonNode credential = credential(directory, target);
        return MaintenanceRelationDrivers.reader(driver, endpoint, schema,
                requiredText(credential.get("username"), 256), requiredText(credential.get("password"), 1024));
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
