package com.hrtoolkit.console.platform.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

class ToolkitDatabaseTest {
    @TempDir Path directory;

    @Test
    void upgradesRealV1PreservingAccountsNodesGrantsAndMigrationHistory() throws Exception {
        SchemaMigration foundation = StoreSchema.migrations().get(0);
        Map<String, String> originalAccount;
        Map<String, String> originalNode;
        Map<String, String> originalHistory;
        Map<String, String> originalJournal;
        try (ToolkitDatabase db = new ToolkitDatabase(directory, Collections.singletonList(foundation));
             Connection c = db.openConnection()) {
            assertThat(db.schemaVersion()).isEqualTo(1);
            update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "legacy-node", "existing node");
            update(c, "INSERT INTO accounts(id, username, display_name, login_password_hash, login_salt, login_iterations, "
                    + "secondary_password_hash, secondary_salt, secondary_iterations, login_reset_required, "
                    + "secondary_reset_required, revocation_generation, security_revision) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    "legacy-account", "legacy.operator", "Existing operator", "synthetic-login-hash", "synthetic-login-salt", 12000,
                    "synthetic-secondary-hash", "synthetic-secondary-salt", 14000, false, false, 4L, 9L);
            update(c, "INSERT INTO account_node_grants(account_id, node_id) VALUES (?, ?)", "legacy-account", "legacy-node");
            update(c, "INSERT INTO account_feature_grants(account_id, feature_id) VALUES (?, ?)", "legacy-account", "logs");
            originalAccount = row(c, "SELECT * FROM accounts");
            assertThat(originalAccount).doesNotContainKey("LOGIN_REVISION");
            originalNode = row(c, "SELECT * FROM nodes");
            originalHistory = row(c, "SELECT * FROM schema_migrations WHERE version = 1");
            originalJournal = row(c, "SELECT * FROM migration_journal WHERE version = 1");
        }
        Map<String, String> upgradeHistory;
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            // Query first so the regression identifies the missing column, rather than only a version mismatch.
            assertThat(number(c, "SELECT login_revision FROM accounts")).isEqualTo(1);
            assertThat(db.schemaVersion()).isEqualTo(2);
            Map<String, String> upgradedAccount = row(c, "SELECT * FROM accounts");
            assertThat(upgradedAccount.remove("LOGIN_REVISION")).isEqualTo("1");
            assertThat(upgradedAccount).isEqualTo(originalAccount);
            assertThat(row(c, "SELECT * FROM nodes")).isEqualTo(originalNode);
            assertThat(text(c, "SELECT node_id FROM account_node_grants WHERE account_id = ?", "legacy-account")).isEqualTo("legacy-node");
            assertThat(text(c, "SELECT feature_id FROM account_feature_grants WHERE account_id = ?", "legacy-account")).isEqualTo("logs");
            assertThat(number(c, "SELECT COUNT(*) FROM account_node_grants")).isEqualTo(1);
            assertThat(number(c, "SELECT COUNT(*) FROM account_feature_grants")).isEqualTo(1);
            assertThat(row(c, "SELECT * FROM schema_migrations WHERE version = 1")).isEqualTo(originalHistory);
            assertThat(row(c, "SELECT * FROM migration_journal WHERE version = 1")).isEqualTo(originalJournal);
            upgradeHistory = row(c, "SELECT * FROM schema_migrations WHERE version = 2");
            assertThat(text(c, "SELECT migration_state FROM migration_journal WHERE version = ?", 2)).isEqualTo("APPLIED");
            for (Long invalid : Arrays.asList(null, 0L, -1L)) {
                assertThatThrownBy(() -> update(c, "UPDATE accounts SET login_revision = ?", invalid)).isInstanceOf(SQLException.class);
            }
            update(c, "UPDATE accounts SET login_revision = ?", 4294967297L);
            update(c, "INSERT INTO accounts(id, username) VALUES (?, ?)", "new-account", "new.operator");
            assertThat(text(c, "SELECT login_revision FROM accounts WHERE id = ?", "new-account")).isEqualTo("1");
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
                assertThat(db.schemaVersion()).isEqualTo(2);
                assertThat(text(c, "SELECT login_revision FROM accounts WHERE id = ?", "legacy-account")).isEqualTo("4294967297");
                assertThat(number(c, "SELECT COUNT(*) FROM schema_migrations")).isEqualTo(2);
                assertThat(number(c, "SELECT COUNT(*) FROM migration_journal")).isEqualTo(2);
                assertThat(row(c, "SELECT * FROM schema_migrations WHERE version = 1")).isEqualTo(originalHistory);
                assertThat(row(c, "SELECT * FROM migration_journal WHERE version = 1")).isEqualTo(originalJournal);
                assertThat(row(c, "SELECT * FROM schema_migrations WHERE version = 2")).isEqualTo(upgradeHistory);
            }
        }
    }

    @Test
    void interruptedLoginRevisionDdlRequiresExplicitReplaySafeRecovery() throws Exception {
        SchemaMigration foundation = StoreSchema.migrations().get(0);
        SchemaMigration upgrade = StoreSchema.migrations().get(1);
        try (ToolkitDatabase db = new ToolkitDatabase(directory, Collections.singletonList(foundation));
             Connection c = db.openConnection()) {
            update(c, "INSERT INTO accounts(id, username) VALUES (?, ?)", "legacy-account", "legacy.operator");
            update(c, "INSERT INTO migration_journal(version, name, fingerprint, migration_state) VALUES (?, ?, ?, ?)",
                    upgrade.version, upgrade.name, upgrade.fingerprint(), "STARTED");
            // Model a process stopping after H2 committed the additive DDL but before history was recorded.
            for (String ddl : upgrade.schemaStatements) update(c, ddl);
            update(c, "UPDATE accounts SET login_revision = ?", 12L);
        }
        assertThatThrownBy(() -> new ToolkitDatabase(directory)).isInstanceOf(SQLException.class).hasMessageContaining("explicit recovery required");
        try (Connection c = inspect()) {
            assertThat(number(c, "SELECT MAX(version) FROM schema_migrations")).isEqualTo(1);
            assertThat(number(c, "SELECT login_revision FROM accounts")).isEqualTo(12);
        }
        try (ToolkitDatabase db = ToolkitDatabase.recover(directory); Connection c = db.openConnection()) {
            assertThat(db.schemaVersion()).isEqualTo(2);
            assertThat(number(c, "SELECT login_revision FROM accounts")).isEqualTo(12);
            assertThat(number(c, "SELECT COUNT(*) FROM accounts")).isEqualTo(1);
            assertThat(number(c, "SELECT COUNT(*) FROM account_registry_lock")).isEqualTo(1);
            assertThat(text(c, "SELECT migration_state FROM migration_journal WHERE version = ?", 2)).isEqualTo("APPLIED");
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) { assertThat(db.schemaVersion()).isEqualTo(2); }
    }

    @Test
    void reopensDurablyAndBindsValuesWithoutDeletingData() throws Exception {
        Path data = directory.resolve("nested space ' data");
        String name = "node '); DROP TABLE nodes; --";
        try (ToolkitDatabase db = new ToolkitDatabase(data)) {
            assertThat(db.schemaVersion()).isEqualTo(2);
            db.transaction(c -> { update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "n1", name); return null; });
        }
        assertThat(Files.isRegularFile(data.resolve("toolkit.mv.db"))).isTrue();
        try (ToolkitDatabase db = new ToolkitDatabase(data); Connection c = db.openConnection()) {
            assertThat(text(c, "SELECT display_name FROM nodes WHERE id = ?", "n1")).isEqualTo(name);
            assertThat(number(c, "SELECT COUNT(*) FROM schema_migrations")).isEqualTo(2);
        }
    }

    @Test
    void concurrentInitializersShareOneVersionAndClosingDoesNotShutdownPeers() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ToolkitDatabase>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 6; i++) futures.add(pool.submit(() -> { start.await(); return new ToolkitDatabase(directory); }));
            start.countDown();
            List<ToolkitDatabase> databases = new ArrayList<>();
            for (Future<ToolkitDatabase> future : futures) databases.add(future.get(25, TimeUnit.SECONDS));
            databases.get(0).close();
            for (int i = 1; i < databases.size(); i++) {
                assertThat(databases.get(i).schemaVersion()).isEqualTo(2);
                try (Connection c = databases.get(i).openConnection()) {
                    assertThat(number(c, "SELECT COUNT(*) FROM schema_migrations")).isEqualTo(2);
                }
            }
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            for (Future<ToolkitDatabase> future : futures) {
                try { future.get().close(); } catch (Exception ignored) { /* Keep original failure. */ }
            }
        }
    }

    @Test
    void rollsBackSqlAndRuntimeFailuresAndReturnsCommittedResult() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            assertThatThrownBy(() -> db.transaction(c -> {
                update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "sql", "rollback");
                throw new SQLException("deliberate failure");
            })).isInstanceOf(SQLException.class).hasMessage("deliberate failure");
            assertThatThrownBy(() -> db.transaction(c -> {
                update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "runtime", "rollback");
                throw new IllegalStateException("deliberate runtime failure");
            })).isInstanceOf(IllegalStateException.class);
            try (Connection c = db.openConnection()) { assertThat(number(c, "SELECT COUNT(*) FROM nodes")).isZero(); }
            assertThat(db.<String>transaction(c -> { update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "ok", "committed"); return "result"; })).isEqualTo("result");
        }
    }

    @Test
    void failedMigrationRollsBackDataAndVersionAndCanBeRetried() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory)) {
            db.transaction(c -> { update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "original", "keep"); return null; });
        }
        List<String> ddl = Collections.singletonList("CREATE TABLE IF NOT EXISTS extension_data(id VARCHAR PRIMARY KEY)");
        AtomicBoolean fail = new AtomicBoolean(true);
        List<SchemaMigration> migrations = new ArrayList<>(StoreSchema.migrations());
        migrations.add(new SchemaMigration(3, "extension", ddl, c -> {
            update(c, "INSERT INTO extension_data(id) VALUES (?)", "rolled-back");
            update(c, "UPDATE nodes SET display_name = ? WHERE id = ?", "changed", "original");
            if (fail.getAndSet(false)) throw new SQLException("migration failed");
        }));
        assertThatThrownBy(() -> new ToolkitDatabase(directory, migrations)).isInstanceOf(SQLException.class).hasMessage("migration failed");
        assertThatThrownBy(() -> new ToolkitDatabase(directory, migrations)).isInstanceOf(SQLException.class).hasMessageContaining("recovery required");
        try (Connection c = inspect()) {
            assertThat(number(c, "SELECT MAX(version) FROM schema_migrations")).isEqualTo(2);
            assertThat(number(c, "SELECT COUNT(*) FROM extension_data")).isZero();
            assertThat(text(c, "SELECT display_name FROM nodes WHERE id = ?", "original")).isEqualTo("keep");
            assertThat(text(c, "SELECT migration_state FROM migration_journal WHERE version = ?", 3)).isEqualTo("FAILED");
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory, migrations, true)) { assertThat(db.schemaVersion()).isEqualTo(3); }
        assertThatThrownBy(() -> new ToolkitDatabase(directory)).isInstanceOf(SQLException.class).hasMessageContaining("newer");
        try (ToolkitDatabase db = new ToolkitDatabase(directory, migrations); Connection c = db.openConnection()) {
            assertThat(number(c, "SELECT COUNT(*) FROM extension_data")).isEqualTo(1);
            assertThat(number(c, "SELECT COUNT(*) FROM nodes")).isEqualTo(1);
        }
    }

    @Test
    void failedDdlDoesNotAdvanceVersionAndRetryPreservesPartialSchemaData() throws Exception {
        try (ToolkitDatabase ignored = new ToolkitDatabase(directory)) { }
        List<SchemaMigration> migrations = new ArrayList<>(StoreSchema.migrations());
        String ddl = "CREATE TABLE IF NOT EXISTS recovery_probe(id INT PRIMARY KEY)";
        migrations.add(new SchemaMigration(3, "extension", Arrays.asList(ddl,
                "CREATE INDEX IF NOT EXISTS recovery_dependency_index ON recovery_dependency(id)"), c -> { }));
        assertThatThrownBy(() -> new ToolkitDatabase(directory, migrations)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> new ToolkitDatabase(directory, migrations)).isInstanceOf(SQLException.class).hasMessageContaining("recovery required");
        try (Connection c = inspect()) {
            assertThat(number(c, "SELECT MAX(version) FROM schema_migrations")).isEqualTo(2);
            update(c, "INSERT INTO recovery_probe(id) VALUES (?)", 7);
            update(c, "CREATE TABLE recovery_dependency(id INT PRIMARY KEY)");
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory, migrations, true); Connection c = db.openConnection()) {
            assertThat(db.schemaVersion()).isEqualTo(3);
            assertThat(number(c, "SELECT COUNT(*) FROM recovery_probe")).isEqualTo(1);
        }
    }

    @Test
    void storesHashMetadataStateAndSingleAdministratorWithoutCredentials() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            update(c, "INSERT INTO accounts(id, username, role) VALUES (?, ?, ?)", "admin", "administrator", "ADMINISTRATOR");
            assertThatThrownBy(() -> update(c, "INSERT INTO accounts(id, username, role) VALUES (?, ?, ?)", "other", "second", "ADMINISTRATOR")).isInstanceOf(SQLException.class);
            update(c, "INSERT INTO accounts(id, username) VALUES (?, ?)", "a1", "operator");
            assertThat(text(c, "SELECT account_state FROM accounts WHERE id = ?", "a1")).isEqualTo("ACTIVE");
            assertThat(number(c, "SELECT COUNT(*) FROM accounts WHERE login_password_hash IS NULL AND secondary_password_hash IS NULL AND login_reset_required AND secondary_reset_required")).isEqualTo(2);
            assertThatThrownBy(() -> update(c, "UPDATE accounts SET login_iterations = ? WHERE id = ?", 1, "a1")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "UPDATE accounts SET account_state = ? WHERE id = ?", "INVALID", "a1")).isInstanceOf(SQLException.class);
        }
    }

    @Test
    void supportsDurableTaskMembershipRevocationAndRegistryLock() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            assertThat(number(c, "SELECT COUNT(*) FROM account_registry_lock WHERE id = 1")).isEqualTo(1);
            update(c, "INSERT INTO accounts(id, username) VALUES (?, ?)", "a1", "operator");
            assertThat(number(c, "SELECT revocation_generation FROM accounts")).isZero();
            update(c, "INSERT INTO account_active_tasks(account_id, task_id) VALUES (?, ?)", "a1", "external-task");
            assertThatThrownBy(() -> update(c, "INSERT INTO account_active_tasks(account_id, task_id) VALUES (?, ?)", "missing", "task")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "UPDATE accounts SET revocation_generation = ? WHERE id = ?", -1, "a1")).isInstanceOf(SQLException.class);
        }
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            assertThat(number(c, "SELECT COUNT(*) FROM account_active_tasks")).isEqualTo(1);
            assertThat(number(c, "SELECT COUNT(*) FROM account_registry_lock")).isEqualTo(1);
        }
    }

    @Test
    void refusesInterruptedAndAlteredMigrationHistory() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            update(c, "UPDATE migration_journal SET migration_state = ? WHERE version = ?", "STARTED", 1);
        }
        assertThatThrownBy(() -> new ToolkitDatabase(directory)).isInstanceOf(SQLException.class).hasMessageContaining("journal");
        assertThatThrownBy(() -> ToolkitDatabase.recover(directory)).isInstanceOf(SQLException.class);
        try (Connection c = inspect()) {
            update(c, "UPDATE migration_journal SET migration_state = ? WHERE version = ?", "APPLIED", 1);
            update(c, "UPDATE schema_migrations SET fingerprint = ? WHERE version = ?", "changed", 1);
        }
        assertThatThrownBy(() -> new ToolkitDatabase(directory)).isInstanceOf(SQLException.class).hasMessageContaining("definition changed");
    }

    @Test
    void refusesMissingAppliedJournalRows() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            update(c, "DELETE FROM migration_journal WHERE version = ?", 1);
        }
        assertThatThrownBy(() -> new ToolkitDatabase(directory)).isInstanceOf(SQLException.class).hasMessageContaining("journal");
    }

    @Test
    void interruptedNextMigrationRequiresExplicitRecovery() throws Exception {
        SchemaMigration next = new SchemaMigration(3, "interrupted", Collections.singletonList(
                "CREATE TABLE IF NOT EXISTS interrupted_probe(id INT PRIMARY KEY)"), c -> { });
        List<SchemaMigration> migrations = new ArrayList<>(StoreSchema.migrations());
        migrations.add(next);
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            update(c, "INSERT INTO migration_journal(version, name, fingerprint, migration_state) VALUES (?, ?, ?, ?)",
                    3, next.name, next.fingerprint(), "STARTED");
        }
        assertThatThrownBy(() -> new ToolkitDatabase(directory, migrations)).isInstanceOf(SQLException.class).hasMessageContaining("recovery required");
        try (ToolkitDatabase db = new ToolkitDatabase(directory, migrations, true)) { assertThat(db.schemaVersion()).isEqualTo(3); }
    }

    @Test
    void versionWriteFailureRollsBackMigrationDataAndAppliedJournal() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            update(c, "ALTER TABLE schema_migrations ADD CONSTRAINT test_version_write_failure CHECK(version < 3)");
        }
        List<SchemaMigration> migrations = new ArrayList<>(StoreSchema.migrations());
        migrations.add(new SchemaMigration(3, "version write failure", Collections.emptyList(), c ->
                update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "rollback", "not committed")));
        assertThatThrownBy(() -> new ToolkitDatabase(directory, migrations)).isInstanceOf(SQLException.class);
        try (Connection c = inspect()) {
            assertThat(number(c, "SELECT MAX(version) FROM schema_migrations")).isEqualTo(2);
            assertThat(number(c, "SELECT COUNT(*) FROM nodes")).isZero();
            assertThat(text(c, "SELECT migration_state FROM migration_journal WHERE version = ?", 3)).isEqualTo("FAILED");
        }
        assertThatThrownBy(() -> new ToolkitDatabase(directory, migrations)).isInstanceOf(SQLException.class).hasMessageContaining("recovery required");
    }

    @Test
    void corruptExistingDatabaseIsNotResetOrDeleted() throws Exception {
        Path file = directory.resolve("toolkit.mv.db");
        byte[] original = "not an H2 database; preserve this file".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(file, original);
        assertThatThrownBy(() -> new ToolkitDatabase(directory)).isInstanceOf(SQLException.class);
        assertThat(Files.readAllBytes(file)).isEqualTo(original);
    }

    @Test
    void anotherJvmCannotOpenActiveEmbeddedFile() throws Exception {
        try (ToolkitDatabase ignored = new ToolkitDatabase(directory)) {
            Process process = new ProcessBuilder(java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    StoreOpenProbe.class.getName(), directory.toString()).redirectErrorStream(true).start();
            try {
                assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).isZero();
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int read;
                while ((read = process.getInputStream().read(buffer)) != -1) bytes.write(buffer, 0, read);
                assertThat(new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8)).contains("FILE_LOCK_REJECTED");
            } finally {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void rejectsJdbcOptionInjectionBeforeCreatingFiles() {
        Path unsafe = directory.resolve("data;INIT=anything");
        assertThatThrownBy(() -> new ToolkitDatabase(unsafe)).isInstanceOf(IOException.class);
        assertThat(Files.exists(unsafe)).isFalse();
    }

    @Test
    void neverTruncatesExistingFile() throws Exception {
        Path file = directory.resolve("existing");
        Files.write(file, new byte[] { 1, 2, 3 });
        assertThatThrownBy(() -> new ToolkitDatabase(file)).isInstanceOf(IOException.class);
        assertThat(Files.readAllBytes(file)).containsExactly(1, 2, 3);
    }

    @Test
    void closeIsIdempotentAndRejectsNewWork() throws Exception {
        ToolkitDatabase db = new ToolkitDatabase(directory);
        db.close();
        db.close();
        assertThatThrownBy(db::openConnection).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> db.transaction(c -> null)).isInstanceOf(SQLException.class);
        assertThatThrownBy(db::schemaVersion).isInstanceOf(SQLException.class);
        try (ToolkitDatabase reopened = new ToolkitDatabase(directory)) { assertThat(reopened.schemaVersion()).isEqualTo(2); }
    }

    @Test
    void preservesPermanentCanonicalUsernameTombstones() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            update(c, "INSERT INTO accounts(id, username) VALUES (?, ?)", "a1", "operator");
            assertThatThrownBy(() -> update(c, "INSERT INTO accounts(id, username) VALUES (?, ?)", "a2", "Operator")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "UPDATE accounts SET username = ? WHERE id = ?", "renamed", "a1")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "UPDATE accounts SET id = ? WHERE id = ?", "changed", "a1")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "DELETE FROM accounts WHERE id = ?", "a1")).isInstanceOf(SQLException.class);
            update(c, "UPDATE accounts SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", "a1");
            assertThatThrownBy(() -> update(c, "INSERT INTO accounts(id, username) VALUES (?, ?)", "a2", "operator")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "UPDATE accounts SET deleted_at = NULL WHERE id = ?", "a1")).isInstanceOf(SQLException.class);
        }
    }

    @Test
    void validatesSettingsJsonRevisionsAndForeignKeys() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "n1", "local");
            String sql = "INSERT INTO node_settings(node_id, revision, settings_json, validated_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)";
            update(c, sql, "n1", 1, "{\"port\":8080}");
            update(c, sql, "n1", 2, "{\"port\":8081}");
            for (String json : Arrays.asList("bad", "[]", "null", "{\"x\":1,\"x\":2}")) {
                assertThatThrownBy(() -> update(c, sql, "n1", 3, json)).isInstanceOf(SQLException.class);
            }
            assertThatThrownBy(() -> update(c, sql, "n1", 0, "{}")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, sql, "n1", 1, "{}")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, sql, "missing", 1, "{}")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "INSERT INTO node_settings(node_id, revision, settings_json) VALUES (?, ?, ?)", "n1", 3, "{}")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "DELETE FROM nodes WHERE id = ?", "n1")).isInstanceOf(SQLException.class);
            assertThat(number(c, "SELECT COUNT(*) FROM node_settings")).isEqualTo(2);
        }
    }

    @Test
    void supportsGrantsTasksAuditAndPlansWithoutSeededCredentials() throws Exception {
        try (ToolkitDatabase db = new ToolkitDatabase(directory); Connection c = db.openConnection()) {
            assertThat(number(c, "SELECT COUNT(*) FROM accounts")).isZero();
            update(c, "INSERT INTO nodes(id, display_name) VALUES (?, ?)", "n1", "local");
            update(c, "INSERT INTO accounts(id, username) VALUES (?, ?)", "a1", "operator");
            update(c, "INSERT INTO account_node_grants(account_id, node_id) VALUES (?, ?)", "a1", "n1");
            update(c, "INSERT INTO account_feature_grants(account_id, feature_id) VALUES (?, ?)", "a1", "logs");
            assertThatThrownBy(() -> update(c, "INSERT INTO account_node_grants(account_id, node_id) VALUES (?, ?)", "missing", "n1")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "INSERT INTO account_feature_grants(account_id, feature_id) VALUES (?, ?)", "missing", "logs")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> update(c, "INSERT INTO account_node_grants(account_id, node_id) VALUES (?, ?)", "a1", "n1")).isInstanceOf(SQLException.class);
            update(c, "INSERT INTO tasks(id, node_id, account_id, feature_id, task_state) VALUES (?, ?, ?, ?, ?)", "t1", "n1", "a1", "logs", "QUEUED");
            update(c, "INSERT INTO task_events(task_id, event_sequence, event_type, details_json) VALUES (?, ?, ?, ?)", "t1", 1, "QUEUED", "{}");
            assertThatThrownBy(() -> update(c, "INSERT INTO task_events(task_id, event_sequence, event_type) VALUES (?, ?, ?)", "missing", 1, "QUEUED")).isInstanceOf(SQLException.class);
            update(c, "INSERT INTO audit_events(account_id, node_id, event_type, details_json) VALUES (?, ?, ?, ?)", "a1", "n1", "TASK_CREATED", "{}");
            update(c, "INSERT INTO scheduled_plans(id, node_id, account_id, feature_id, schedule_expression, zone_id, settings_json) VALUES (?, ?, ?, ?, ?, ?, ?)", "p1", "n1", "a1", "logs", "0 0 * * *", "Asia/Shanghai", "{}");
            for (String table : Arrays.asList("tasks", "task_events", "audit_events", "scheduled_plans")) {
                assertThat(number(c, "SELECT COUNT(*) FROM " + table)).isEqualTo(1);
            }
            assertThat(number(c, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA='PUBLIC' AND LOWER(COLUMN_NAME) IN ('password', 'system_password', 'ssh_password')")).isZero();
        }
    }

    private Connection inspect() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:file:" + directory.resolve("toolkit").toString().replace('\\', '/'), "sa", "");
    }

    private static Map<String, String> row(Connection c, String sql) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql); ResultSet r = s.executeQuery()) {
            assertThat(r.next()).isTrue();
            Map<String, String> values = new LinkedHashMap<>();
            for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                values.put(r.getMetaData().getColumnLabel(i), r.getString(i));
            }
            assertThat(r.next()).isFalse();
            return values;
        }
    }

    static int update(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) { bind(s, values); return s.executeUpdate(); }
    }
    static long number(Connection c, String sql) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql); ResultSet r = s.executeQuery()) { r.next(); return r.getLong(1); }
    }
    static String text(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            bind(s, values);
            try (ResultSet r = s.executeQuery()) { assertThat(r.next()).isTrue(); return r.getString(1); }
        }
    }
    private static void bind(PreparedStatement s, Object[] values) throws SQLException {
        for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
    }
}
