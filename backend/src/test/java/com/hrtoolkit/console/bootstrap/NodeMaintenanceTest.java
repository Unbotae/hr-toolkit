package com.hrtoolkit.console.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.capability.RiskOperationDeniedException;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeMaintenanceTest {
    @TempDir Path directory;

    @Test
    void pollsSqlObservationWithoutRenewingItsScopedGrant() throws Exception {
        Fixture fixture = new Fixture();
        YamlConfigStore store = new YamlConfigStore(directory.resolve("toolkit.yml"));
        ToolkitConfig config = store.load();
        config.setInitializationState("READY");
        config.getInitialization().setDatabaseVerified(true);
        config.getInitialization().getDatabase().setType("DM");
        config.getInitialization().getDatabase().setDatabase("FIXTURE_SCHEMA");
        store.save(config);
        try (NodeMaintenance maintenance = fixture.maintenance) {
            assertThatThrownBy(() -> maintenance.sqlDebug(fixture.first, "one", null, "view", null))
                    .isInstanceOf(RiskOperationDeniedException.class);
            String grant = maintenance.unlock(fixture.first, "one", Fixture.SECONDARY).getToken();
            assertThatThrownBy(() -> maintenance.sqlDebug(fixture.first, "two", grant, "view", null))
                    .isInstanceOf(RiskOperationDeniedException.class);
            fixture.nanoClock.set(Duration.ofMinutes(29).toNanos());
            JsonNode snapshot = maintenance.sqlDebug(fixture.first, "one", grant, "view", null);
            assertThat(snapshot.path("running").asBoolean()).isFalse();
            assertThat(snapshot.path("total").asInt()).isZero();
            assertThat(snapshot.path("database").asText()).isEqualTo("FIXTURE_SCHEMA");
            fixture.nanoClock.set(Duration.ofMinutes(31).toNanos());
            assertThatThrownBy(() -> maintenance.sqlDebug(fixture.first, "one", grant, "view", null))
                    .isInstanceOf(RiskOperationDeniedException.class);
        }
    }

    @Test
    void readsTheCurrentVerifiedRelationsBindingOnlyInTheGrantedWindow() throws Exception {
        Fixture fixture = new Fixture();
        YamlConfigStore store = new YamlConfigStore(directory.resolve("toolkit.yml"));
        ToolkitConfig config = store.load();
        config.setInitializationState("READY");
        config.getInitialization().setDatabaseVerified(true);
        config.getInitialization().getDatabase().setType("DM");
        config.getInitialization().getDatabase().setUsername("FIXTURE_SCHEMA");
        store.save(config);
        try (NodeMaintenance maintenance = fixture.maintenance) {
            assertThatThrownBy(() -> maintenance.databaseRelations(fixture.first, "a", null, "query=", false))
                    .isInstanceOf(RiskOperationDeniedException.class);
            String grant = maintenance.unlock(fixture.first, "a", Fixture.SECONDARY).getToken();
            JsonNode context = maintenance.databaseRelations(fixture.first, "a", grant, "query=&analysis=update", false);
            assertThat(context.path("schema").asText()).isEqualTo("FIXTURE_SCHEMA");
            assertThat(context.path("analysis").asText()).isEqualTo("update");
            assertThatThrownBy(() -> maintenance.databaseRelations(fixture.first, "b", grant, "query=", false))
                    .isInstanceOf(RiskOperationDeniedException.class);
            assertThatThrownBy(() -> maintenance.databaseRelations(fixture.second, "a", grant, "query=", false))
                    .isInstanceOf(RiskOperationDeniedException.class);
            assertThatThrownBy(() -> maintenance.databaseRelations(fixture.first, "a", grant, "depth=9", false))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("层数");
            config.getInitialization().getDatabase().setUsername("REBOUND_SCHEMA");
            store.save(config);
            JsonNode rebound = maintenance.databaseRelations(fixture.first, "a", grant, "query=", false);
            assertThat(rebound.path("schema").asText()).isEqualTo("REBOUND_SCHEMA");
            assertThat(rebound.path("bindingId").asText()).isNotEqualTo(context.path("bindingId").asText());
            config.getInitialization().setDatabaseVerified(false);
            store.save(config);
            assertThatThrownBy(() -> maintenance.databaseRelations(fixture.first, "a", grant, "query=", false))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("验证");
            fixture.nanoClock.set(Duration.ofMinutes(29).toNanos());
            config.getInitialization().setDatabaseVerified(true);
            store.save(config);
            maintenance.databaseRelations(fixture.first, "a", grant, "query=", false);
            fixture.nanoClock.set(Duration.ofMinutes(31).toNanos());
            assertThatThrownBy(() -> maintenance.databaseRelations(fixture.first, "a", grant, "query=", false))
                    .isInstanceOf(RiskOperationDeniedException.class);
        }
    }

    @Test
    void requiresPasswordAndKeepsEachWindowAndSessionSeparateUntilTheLastOneLocks() throws Exception {
        Fixture fixture = new Fixture();
        try (NodeMaintenance maintenance = fixture.maintenance) {
            assertThatThrownBy(() -> maintenance.unlock(fixture.first, "a", "wrong"))
                    .isInstanceOf(SecondaryUnlockService.UnlockDeniedException.class);
            assertThat(fixture.work.resolve("maintenance")).doesNotExist();
            assertThatThrownBy(() -> maintenance.middlewareStatus(fixture.first, "a", "wrong"))
                    .isInstanceOf(RiskOperationDeniedException.class);

            String firstGrant = maintenance.unlock(fixture.first, "a", Fixture.SECONDARY).getToken();
            assertThat(maintenance.isUnlocked(fixture.first, "a", firstGrant)).isTrue();
            assertThat(maintenance.isUnlocked(fixture.first, "b", firstGrant)).isFalse();
            assertThat(maintenance.isUnlocked(fixture.second, "a", firstGrant)).isFalse();
            assertThatThrownBy(() -> maintenance.middlewareStatus(fixture.second, "a", firstGrant))
                    .isInstanceOf(RiskOperationDeniedException.class);

            String secondGrant = maintenance.unlock(fixture.second, "a", Fixture.SECONDARY).getToken();
            maintenance.lock(fixture.first, "a");
            assertThat(maintenance.isUnlocked(fixture.first, "a", firstGrant)).isFalse();
            assertThat(maintenance.middlewareStatus(fixture.second, "a", secondGrant).path("redis")
                    .path("host").asText()).isEqualTo("node.fixture.invalid");
            maintenance.lock(fixture.second, "a");
            assertThat(maintenance.isUnlocked(fixture.second, "a", secondGrant)).isFalse();
        }
    }

    @Test
    void readsCurrentBackupHistoryOnlyInTheAuthorizedWindowAndLeavesRecoveryStateUntouched() throws Exception {
        Fixture fixture = new Fixture();
        Path backup = Files.createDirectory(fixture.work.resolve("database-backup"));
        Path journal = backup.resolve("records.json");
        Path pending = backup.resolve("active-operation.json");
        byte[] marker = "{}".getBytes(StandardCharsets.UTF_8);
        Files.write(pending, marker);
        byte[] file = {1, 2, 3};
        Path dmp = Files.write(backup.resolve("existing.dmp"), file);
        String entry = new ObjectMapper().createObjectNode()
                .put("id", "existing").put("kind", "SCHEMA_MANUAL").put("status", "SUCCEEDED")
                .put("fileName", "existing.dmp").put("filePath", dmp.toString())
                .put("sizeBytes", file.length).put("fileAvailable", true).toString();
        byte[] records = ("[" + entry + "]").getBytes(StandardCharsets.UTF_8);
        Files.write(journal, records);
        try (NodeMaintenance maintenance = fixture.maintenance) {
            assertThatThrownBy(() -> maintenance.backupHistory(fixture.first, "a", null))
                    .isInstanceOf(RiskOperationDeniedException.class);
            String grant = maintenance.unlock(fixture.first, "a", Fixture.SECONDARY).getToken();
            assertThatThrownBy(() -> maintenance.backupHistory(fixture.first, "b", grant))
                    .isInstanceOf(RiskOperationDeniedException.class);
            JsonNode snapshot = maintenance.backupHistory(fixture.first, "a", grant);
            assertThat(snapshot.path("running").asBoolean()).isTrue();
            JsonNode history = snapshot.path("records");
            assertThat(history.size()).isEqualTo(1);
            assertThat(history.get(0).path("id").asText()).isEqualTo("existing");
            assertThat(history.get(0).path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(history.get(0).path("sizeBytes").asLong()).isEqualTo(3L);
            assertThat(history.get(0).path("fileAvailable").asBoolean()).isTrue();
            assertThat(Files.readAllBytes(journal)).isEqualTo(records);
            assertThat(Files.readAllBytes(pending)).isEqualTo(marker);
            assertThat(Files.readAllBytes(dmp)).isEqualTo(file);
            assertThat(backup.resolve("secrets")).doesNotExist();

            Files.write(journal, ("[" + entry + ",{\"id\":\"later\",\"status\":\"FAILED\"}]")
                    .getBytes(StandardCharsets.UTF_8));
            assertThat(maintenance.backupHistory(fixture.first, "a", grant).path("records").size()).isEqualTo(2);
        }
    }

    @Test
    void resolvesOnlyRegisteredBackupArtifactsForAnAuthorizedWindow() throws Exception {
        Fixture fixture = new Fixture();
        Path backup = Files.createDirectory(fixture.work.resolve("database-backup"));
        Path dmp = Files.write(backup.resolve("saved.dmp"), new byte[]{1, 2, 3});
        Path log = Files.write(backup.resolve("saved.log"), new byte[]{4});
        ObjectMapper mapper = new ObjectMapper();
        mapper.writeValue(backup.resolve("records.json").toFile(), mapper.createArrayNode()
                .add(mapper.createObjectNode().put("id", "saved").put("status", "SUCCEEDED")
                        .put("filePath", dmp.toString()).put("logPath", log.toString()).put("fileAvailable", true))
                .add(mapper.createObjectNode().put("id", "deleted").put("status", "SUCCEEDED")
                        .put("filePath", dmp.toString()).put("fileAvailable", false)));
        try (NodeMaintenance maintenance = fixture.maintenance) {
            String grant = maintenance.unlock(fixture.first, "a", Fixture.SECONDARY).getToken();
            assertThat(maintenance.backupArtifact(fixture.first, "a", grant, "saved", false)).isEqualTo(dmp);
            assertThat(maintenance.backupArtifact(fixture.first, "a", grant, "saved", true)).isEqualTo(log);
            assertThatThrownBy(() -> maintenance.backupArtifact(fixture.first, "a", grant, "../saved", false))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> maintenance.backupArtifact(fixture.first, "a", grant, "unknown", false))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> maintenance.backupArtifact(fixture.first, "a", grant, "deleted", false))
                    .isInstanceOf(IllegalArgumentException.class);
            maintenance.lock(fixture.first, "a");
            assertThatThrownBy(() -> maintenance.backupArtifact(fixture.first, "a", grant, "saved", false))
                    .isInstanceOf(RiskOperationDeniedException.class);
        }
    }

    @Test
    void startupDoesNotCreateManualBackupStateAndRejectsWritesBeforeValidation() throws Exception {
        Fixture fixture = new Fixture();
        try (NodeMaintenance maintenance = fixture.maintenance) {
            assertThatThrownBy(() -> maintenance.backupAction(fixture.first, "a", null,
                    "POST", "/backup/schema", "{}".getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(RiskOperationDeniedException.class);
            String grant = maintenance.unlock(fixture.first, "a", Fixture.SECONDARY).getToken();
            assertThat(maintenance.backupHistory(fixture.first, "a", grant).path("records").size()).isZero();
            assertThat(fixture.work.resolve("database-backup")).doesNotExist();
            assertThatThrownBy(() -> maintenance.backupAction(fixture.first, "a", grant,
                    "POST", "/backup/schema", "{}".getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("SSH");
            assertThat(fixture.work.resolve("database-backup/active-operation.json")).doesNotExist();
        }
    }

    @Test
    void actualUseRenewsTheIdleWindowButStatusPollingDoesNot() throws Exception {
        Fixture fixture = new Fixture();
        try (NodeMaintenance maintenance = fixture.maintenance) {
            String grant = maintenance.unlock(fixture.first, "a", Fixture.SECONDARY).getToken();
            fixture.nanoClock.set(Duration.ofMinutes(28).toNanos());
            assertThat(maintenance.middlewareStatus(fixture.first, "a", grant).has("tomcat")).isTrue();
            fixture.nanoClock.set(Duration.ofMinutes(57).toNanos());
            assertThat(maintenance.isUnlocked(fixture.first, "a", grant)).isTrue();
            assertThat(maintenance.backupHistory(fixture.first, "a", grant, true).has("records")).isTrue();

            fixture.nanoClock.set(Duration.ofMinutes(58).toNanos());
            maintenance.collectIdle();
            assertThat(maintenance.isUnlocked(fixture.first, "a", grant)).isFalse();
            assertThatThrownBy(() -> maintenance.middlewareStatus(fixture.first, "a", grant))
                    .isInstanceOf(RiskOperationDeniedException.class);
        }
    }

    @Test
    void aNewSessionCannotReuseAnUnreachableSessionsGrantAndTheWorkerReleasesItsLockOnExpiry() throws Exception {
        Fixture fixture = new Fixture();
        Path workerDirectory = fixture.work.resolve("maintenance");
        try (NodeMaintenance maintenance = fixture.maintenance) {
            String oldGrant = maintenance.unlock(fixture.first, "window", Fixture.SECONDARY).getToken();
            fixture.nanoClock.set(Duration.ofMinutes(29).toNanos());
            assertThatThrownBy(() -> maintenance.backupHistory(fixture.second, "window", oldGrant))
                    .isInstanceOf(RiskOperationDeniedException.class);
            maintenance.unlock(fixture.second, "window", Fixture.SECONDARY);
            maintenance.lock(fixture.second, "window");
            assertThatThrownBy(() -> RuntimeInstanceLock.acquire(workerDirectory))
                    .isInstanceOf(RuntimeInstanceLock.AlreadyRunningException.class);

            fixture.nanoClock.set(Duration.ofMinutes(30).toNanos());
            maintenance.collectIdle();
            assertThat(maintenance.isUnlocked(fixture.first, "window", oldGrant)).isFalse();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (true) {
                try (RuntimeInstanceLock released = RuntimeInstanceLock.acquire(workerDirectory)) {
                    break;
                } catch (RuntimeInstanceLock.AlreadyRunningException running) {
                    if (System.nanoTime() - deadline >= 0) throw running;
                    Thread.sleep(50);
                }
            }
        }
    }

    @Test
    void resettingTheOriginalSecondaryPasswordRevokesEveryWindowOnThisNode() throws Exception {
        Fixture fixture = new Fixture();
        try (NodeMaintenance maintenance = fixture.maintenance) {
            assertThat(maintenance.recoveryQuestion()).isEqualTo("fixture question");
            String firstGrant = maintenance.unlock(fixture.first, "a", Fixture.SECONDARY).getToken();
            String secondGrant = maintenance.unlock(fixture.second, "b", Fixture.SECONDARY).getToken();
            maintenance.resetPassword(fixture.first, "fixture answer", "new-fixture-password", "new-fixture-password");
            assertThat(maintenance.isUnlocked(fixture.first, "a", firstGrant)).isFalse();
            assertThat(maintenance.isUnlocked(fixture.second, "b", secondGrant)).isFalse();
            assertThatThrownBy(() -> maintenance.unlock(fixture.second, "b", Fixture.SECONDARY))
                    .isInstanceOf(SecondaryUnlockService.UnlockDeniedException.class);
            String replacement = maintenance.unlock(fixture.second, "b", "new-fixture-password").getToken();
            assertThat(maintenance.isUnlocked(fixture.second, "b", replacement)).isTrue();
        }
    }

    private final class Fixture {
        static final String SECONDARY = "local-test-secondary";
        final Path work;
        final Session first;
        final Session second;
        final AtomicLong nanoClock = new AtomicLong();
        final NodeMaintenance maintenance;

        Fixture() throws Exception {
            work = Files.createDirectory(directory.resolve("node-work"));
            Path configPath = directory.resolve("toolkit.yml");
            ToolkitConfig config = ToolkitConfig.defaults();
            config.getInitialization().getRedis().setHost("node.fixture.invalid");
            SecretHasher.HashedSecret secret = new SecretHasher().hash(SECONDARY);
            ToolkitConfig.Security security = config.getInitialization().getSecurity();
            security.setSecondaryPasswordSalt(secret.getSalt());
            security.setSecondaryPasswordHash(secret.getHash());
            security.setIterations(secret.getIterations());
            SecretHasher.HashedSecret answer = new SecretHasher().hash("fixture answer");
            security.setSecurityQuestion("fixture question");
            security.setSecurityAnswerSalt(answer.getSalt());
            security.setSecurityAnswerHash(answer.getHash());
            YamlConfigStore store = new YamlConfigStore(configPath);
            store.save(config);

            SessionService sessions = new SessionService("fixture", "local-test-login", Duration.ofMinutes(30), Instant::now);
            first = sessions.login("fixture", "local-test-login").get();
            second = sessions.login("fixture", "local-test-login").get();
            maintenance = new NodeMaintenance(config, store, configPath, work, nanoClock::get);
        }
    }
}
