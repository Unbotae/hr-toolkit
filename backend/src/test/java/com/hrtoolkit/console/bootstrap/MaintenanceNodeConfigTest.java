package com.hrtoolkit.console.bootstrap;

import java.io.IOException;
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
import java.sql.Statement;
import java.util.Collections;
import java.util.EnumSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
        return "nodeId: test-node\nrevision: 1\ntargets:\n" + targets;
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
}
