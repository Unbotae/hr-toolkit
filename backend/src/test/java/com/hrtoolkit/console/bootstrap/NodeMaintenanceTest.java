package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.capability.RiskOperationDeniedException;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    void actualUseRenewsTheIdleWindowButStatusPollingDoesNot() throws Exception {
        Fixture fixture = new Fixture();
        try (NodeMaintenance maintenance = fixture.maintenance) {
            String grant = maintenance.unlock(fixture.first, "a", Fixture.SECONDARY).getToken();
            fixture.nanoClock.set(Duration.ofMinutes(28).toNanos());
            assertThat(maintenance.middlewareStatus(fixture.first, "a", grant).has("tomcat")).isTrue();
            fixture.nanoClock.set(Duration.ofMinutes(57).toNanos());
            assertThat(maintenance.isUnlocked(fixture.first, "a", grant)).isTrue();

            fixture.nanoClock.set(Duration.ofMinutes(58).toNanos());
            maintenance.collectIdle();
            assertThat(maintenance.isUnlocked(fixture.first, "a", grant)).isFalse();
            assertThatThrownBy(() -> maintenance.middlewareStatus(fixture.first, "a", grant))
                    .isInstanceOf(RiskOperationDeniedException.class);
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
