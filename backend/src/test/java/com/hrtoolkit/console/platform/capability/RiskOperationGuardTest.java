package com.hrtoolkit.console.platform.capability;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.Session;
import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class RiskOperationGuardTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void requiresAnUnlockGrantForTheSameSessionAndBrowserWindow() {
        Fixture fixture = fixture(true);

        RiskOperationDeniedException missing = catchThrowableOfType(
                () -> fixture.guard.require(fixture.session, "window-a", null, CapabilityKey.DB_UPDATE),
                RiskOperationDeniedException.class);
        assertThat(missing.getReasonCode()).isEqualTo("SECONDARY_UNLOCK_REQUIRED");

        String token = fixture.unlocks.unlock(fixture.session, "window-a", "secondary-secret").getToken();
        RiskOperationDeniedException wrongWindow = catchThrowableOfType(
                () -> fixture.guard.require(fixture.session, "window-b", token, CapabilityKey.DB_UPDATE),
                RiskOperationDeniedException.class);
        assertThat(wrongWindow.getReasonCode()).isEqualTo("SECONDARY_UNLOCK_REQUIRED");

        fixture.guard.require(fixture.session, "window-a", token, CapabilityKey.DB_UPDATE);
    }

    @Test
    void rejectsAnUnlockedOperationWhenItsCapabilityIsUnavailable() {
        Fixture fixture = fixture(false);
        String token = fixture.unlocks.unlock(fixture.session, "window-a", "secondary-secret").getToken();

        RiskOperationDeniedException failure = catchThrowableOfType(
                () -> fixture.guard.require(fixture.session, "window-a", token, CapabilityKey.DB_UPDATE),
                RiskOperationDeniedException.class);

        assertThat(failure.getReasonCode()).isEqualTo("DATABASE_NOT_VERIFIED");
        assertThat(failure.getMessage()).contains("数据库连接");
    }

    private Fixture fixture(boolean databaseVerified) {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY");
        config.getInitialization().setDatabaseVerified(databaseVerified);
        SecretHasher hasher = new SecretHasher();
        SecretHasher.HashedSecret password = hasher.hash("secondary-secret");
        config.getInitialization().getSecurity().setSecondaryPasswordSalt(password.getSalt());
        config.getInitialization().getSecurity().setSecondaryPasswordHash(password.getHash());
        config.getInitialization().getSecurity().setIterations(password.getIterations());
        SessionService sessions = new SessionService("admin", "secret", Duration.ofMinutes(30), Instant::now);
        Session session = sessions.login("admin", "secret").get();
        SecondaryUnlockService unlocks = new SecondaryUnlockService(config.getInitialization().getSecurity(), hasher, Instant::now);
        CapabilityService capabilities = new CapabilityService(config, temporaryDirectory.resolve("hr-toolkit.yml"));
        return new Fixture(session, unlocks, new RiskOperationGuard(unlocks, capabilities));
    }

    private static final class Fixture {
        private final Session session;
        private final SecondaryUnlockService unlocks;
        private final RiskOperationGuard guard;

        private Fixture(Session session, SecondaryUnlockService unlocks, RiskOperationGuard guard) {
            this.session = session;
            this.unlocks = unlocks;
            this.guard = guard;
        }
    }
}
