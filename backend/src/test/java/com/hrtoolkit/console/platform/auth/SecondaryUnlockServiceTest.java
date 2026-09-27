package com.hrtoolkit.console.platform.auth;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecondaryUnlockServiceTest {

    @Test
    void grantsOnlyTheMatchingSessionAndBrowserWindow() {
        Fixture fixture = new Fixture();
        Session firstSession = fixture.session("session-a");
        Session secondSession = fixture.session("session-b");

        SecondaryUnlockService.UnlockGrant grant = fixture.service.unlock(
                firstSession, "window-a", "secondary-secret");

        assertThat(grant.getToken()).isNotBlank();
        assertThat(fixture.service.isUnlocked(firstSession, "window-a", grant.getToken())).isTrue();
        assertThat(fixture.service.isUnlocked(firstSession, "window-b", grant.getToken())).isFalse();
        assertThat(fixture.service.isUnlocked(secondSession, "window-a", grant.getToken())).isFalse();
        assertThat(fixture.service.isUnlocked(firstSession, "window-a", "wrong-token")).isFalse();
    }

    @Test
    void rejectsWrongPasswordWithoutCreatingAGrant() {
        Fixture fixture = new Fixture();
        Session session = fixture.session("session-a");

        assertThatThrownBy(() -> fixture.service.unlock(session, "window-a", "wrong"))
                .isInstanceOf(SecondaryUnlockService.UnlockDeniedException.class)
                .hasMessage("二级密码错误");
        assertThat(fixture.service.isUnlocked(session, "window-a", "anything")).isFalse();
    }

    @Test
    void activeLockAndSessionRevocationInvalidateGrants() {
        Fixture fixture = new Fixture();
        Session session = fixture.session("session-a");
        String first = fixture.service.unlock(session, "window-a", "secondary-secret").getToken();
        String second = fixture.service.unlock(session, "window-b", "secondary-secret").getToken();

        fixture.service.lock(session, "window-a");

        assertThat(fixture.service.isUnlocked(session, "window-a", first)).isFalse();
        assertThat(fixture.service.isUnlocked(session, "window-b", second)).isTrue();

        fixture.service.revokeSession(session.getToken());
        assertThat(fixture.service.isUnlocked(session, "window-b", second)).isFalse();
    }

    @Test
    void repeatedFailuresTriggerShortBackoffAndSuccessClearsFailures() {
        Fixture fixture = new Fixture();
        Session session = fixture.session("session-a");

        for (int attempt = 0; attempt < 4; attempt++) {
            assertThatThrownBy(() -> fixture.service.unlock(session, "window-a", "wrong"))
                    .isInstanceOf(SecondaryUnlockService.UnlockDeniedException.class)
                    .hasMessage("二级密码错误");
        }
        assertThatThrownBy(() -> fixture.service.unlock(session, "window-a", "wrong"))
                .isInstanceOf(SecondaryUnlockService.UnlockDeniedException.class)
                .hasMessage("尝试过于频繁，请稍后再试");
        assertThatThrownBy(() -> fixture.service.unlock(session, "window-a", "secondary-secret"))
                .isInstanceOf(SecondaryUnlockService.UnlockDeniedException.class)
                .hasMessage("尝试过于频繁，请稍后再试");

        fixture.now.set(fixture.now.get().plusSeconds(31));
        assertThat(fixture.service.unlock(session, "window-a", "secondary-secret").getToken()).isNotBlank();

        assertThatThrownBy(() -> fixture.service.unlock(session, "window-a", "wrong"))
                .isInstanceOf(SecondaryUnlockService.UnlockDeniedException.class)
                .hasMessage("二级密码错误");
    }

    private static final class Fixture {
        private final AtomicReference<Instant> now = new AtomicReference<Instant>(Instant.parse("2026-09-24T00:00:00Z"));
        private final SecondaryUnlockService service;

        private Fixture() {
            SecretHasher hasher = new SecretHasher();
            SecretHasher.HashedSecret secret = hasher.hash("secondary-secret");
            ToolkitConfig.Security security = new ToolkitConfig.Security();
            security.setSecondaryPasswordSalt(secret.getSalt());
            security.setSecondaryPasswordHash(secret.getHash());
            security.setIterations(secret.getIterations());
            service = new SecondaryUnlockService(security, hasher, now::get, 5, Duration.ofSeconds(30));
        }

        private Session session(String token) {
            return new Session(token, "csrf-" + token, "admin", now.get());
        }
    }
}
