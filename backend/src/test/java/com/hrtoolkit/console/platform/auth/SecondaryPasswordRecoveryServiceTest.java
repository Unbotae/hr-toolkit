package com.hrtoolkit.console.platform.auth;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecondaryPasswordRecoveryServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void resetsThePasswordPersistsItAndRevokesExistingGrants() throws Exception {
        Fixture fixture = new Fixture(temporaryDirectory);
        Session session = fixture.session();
        String oldGrant = fixture.unlocks.unlock(session, "window-a", "old-password").getToken();

        fixture.recovery.reset(session, "HR3", "new-password", "new-password");

        assertThat(fixture.unlocks.isUnlocked(session, "window-a", oldGrant)).isFalse();
        assertThat(fixture.unlocks.unlock(session, "window-a", "new-password").getToken()).isNotBlank();
        assertThatThrownBy(() -> fixture.unlocks.unlock(session, "window-b", "old-password"))
                .isInstanceOf(SecondaryUnlockService.UnlockDeniedException.class);

        ToolkitConfig persisted = fixture.store.load();
        assertThat(fixture.hasher.matches("new-password",
                persisted.getInitialization().getSecurity().getSecondaryPasswordSalt(),
                persisted.getInitialization().getSecurity().getSecondaryPasswordHash(),
                persisted.getInitialization().getSecurity().getIterations())).isTrue();
    }

    @Test
    void rejectsWrongAnswerAndKeepsTheCurrentPassword() throws Exception {
        Fixture fixture = new Fixture(temporaryDirectory);

        assertThatThrownBy(() -> fixture.recovery.reset(
                fixture.session(), "wrong", "new-password", "new-password"))
                .isInstanceOf(SecondaryPasswordRecoveryService.RecoveryDeniedException.class)
                .hasMessage("安全问题答案错误");

        assertThat(fixture.unlocks.unlock(fixture.session(), "window-a", "old-password").getToken()).isNotBlank();
    }

    @Test
    void validatesNewPasswordBeforeChangingConfiguration() throws Exception {
        Fixture fixture = new Fixture(temporaryDirectory);

        assertThatThrownBy(() -> fixture.recovery.reset(fixture.session(), "HR3", "short", "short"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("二级密码至少需要 8 位");
        assertThatThrownBy(() -> fixture.recovery.reset(
                fixture.session(), "HR3", "new-password", "different"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("两次输入的二级密码不一致");
    }

    private static final class Fixture {
        private final SecretHasher hasher = new SecretHasher();
        private final ToolkitConfig config = ToolkitConfig.defaults();
        private final YamlConfigStore store;
        private final AtomicReference<Instant> now = new AtomicReference<Instant>(Instant.parse("2026-09-24T00:00:00Z"));
        private final SecondaryUnlockService unlocks;
        private final SecondaryPasswordRecoveryService recovery;

        private Fixture(Path directory) throws Exception {
            ToolkitConfig.Security security = config.getInitialization().getSecurity();
            SecretHasher.HashedSecret password = hasher.hash("old-password");
            SecretHasher.HashedSecret answer = hasher.hash("HR3");
            security.setSecondaryPasswordSalt(password.getSalt());
            security.setSecondaryPasswordHash(password.getHash());
            security.setIterations(password.getIterations());
            security.setSecurityQuestion("项目名称");
            security.setSecurityAnswerSalt(answer.getSalt());
            security.setSecurityAnswerHash(answer.getHash());
            store = new YamlConfigStore(directory.resolve("hr-toolkit.yml"));
            store.save(config);
            unlocks = new SecondaryUnlockService(security, hasher, now::get);
            recovery = new SecondaryPasswordRecoveryService(
                    config, store, hasher, unlocks, now::get, 5, Duration.ofSeconds(30));
        }

        private Session session() {
            return new Session("session-a", "csrf", "admin", now.get());
        }
    }
}
