package com.hrtoolkit.console.platform.auth;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoginPasswordRecoveryServiceTest {
    @TempDir Path directory;

    @Test void acceptsLongAnswersAllowedByExistingInitialization() throws Exception {
        Fixture f = new Fixture(directory);
        String answer = String.join("", java.util.Collections.nCopies(600, "中"));
        SecretHasher.HashedSecret secret = f.hasher.hash(answer);
        f.config.getInitialization().getSecurity().setSecurityAnswerSalt(secret.getSalt());
        f.config.getInitialization().getSecurity().setSecurityAnswerHash(secret.getHash());
        assertThat(f.service.verify("admin", answer)).isNotBlank();
    }

    @Test void doesNotExposePendingPasswordWhileAnotherWriterOwnsConfigStore() throws Exception {
        Fixture f = new Fixture(directory);
        String token = f.service.verify("admin", "四川成都");
        java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
        Thread reset = new Thread(() -> {
            try { f.service.reset("admin", token, "new-password", "new-password"); }
            catch (Throwable exception) { error.set(exception); }
        });
        try {
            synchronized (f.store) {
                reset.start();
                long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (reset.getState() != Thread.State.BLOCKED && reset.isAlive() && System.nanoTime() < until) {
                    Thread.sleep(1);
                }
                assertThat(reset.getState()).isEqualTo(Thread.State.BLOCKED);
                assertThat(f.config.getLogin().getPassword()).isEqualTo("old-password");
            }
        } finally { reset.join(5000); }
        assertThat(error.get()).isNull();
        assertThat(f.store.load().getLogin().getPassword()).isEqualTo("new-password");
    }

    @Test void chineseAnswerResetsPersistentlyWithoutChangingSecondaryPassword() throws Exception {
        Fixture f = new Fixture(directory);
        String previousSecondary = f.config.getInitialization().getSecurity().getSecondaryPasswordHash();
        Session old = f.sessions.login("admin", "old-password").get();
        String unlock = f.unlocks.unlock(old, "test-window", "secondary-password").getToken();
        assertThat(f.service.question("admin")).isEqualTo("你的出生城市是？");
        String token = f.service.verify("admin", " 四川成都 ");
        f.service.reset("admin", token, "new-password", "new-password");
        assertThat(f.sessions.find(old.getToken())).isEmpty();
        assertThat(f.unlocks.isUnlocked(old, "test-window", unlock)).isFalse();
        assertThat(f.sessions.login("admin", "old-password")).isEmpty();
        assertThat(f.sessions.login("admin", "new-password")).isPresent();
        ToolkitConfig saved = f.store.load();
        assertThat(saved.getLogin().getPassword()).isEqualTo("new-password");
        assertThat(saved.getInitialization().getSecurity().getSecondaryPasswordHash()).isEqualTo(previousSecondary);
        assertThat(new SessionService(saved.getLogin().getUsername(), saved.getLogin().getPassword(),
                Duration.ofMinutes(30), f.now::get).login("admin", "new-password")).isPresent();
        assertDenied(() -> f.service.reset("admin", token, "other-password", "other-password"), "验证已失效");
    }

    @Test void requiresConfiguredQuestionAndCorrectAccount() throws Exception {
        Fixture f = new Fixture(directory);
        assertDenied(() -> f.service.question("different-account"), "账号不存在");
        assertDenied(() -> f.service.verify("different-account", "四川成都"), "答案错误");
        f.config.setInitializationState("DRAFT");
        assertDenied(() -> f.service.question("admin"), "尚未设置");
        f.config.setInitializationState("READY");
        f.config.getInitialization().getSecurity().setSecurityAnswerHash(null);
        assertDenied(() -> f.service.verify("admin", "四川成都"), "尚未设置");
    }

    @Test void cooldownDoesNotDependOnBrowserSessionAndExpires() throws Exception {
        Fixture f = new Fixture(directory);
        for (int i = 0; i < 4; i++) assertDenied(() -> f.service.verify("admin", "wrong"), "答案错误");
        assertDenied(() -> f.service.verify("admin", "wrong"), "过于频繁");
        assertDenied(() -> f.service.verify("admin", "四川成都"), "过于频繁");
        f.now.set(f.now.get().plusSeconds(31));
        assertThat(f.service.verify("admin", "四川成都")).isNotBlank();
    }

    @Test void rejectsForgedExpiredWrongAccountAndChangedQuestionGrants() throws Exception {
        Fixture f = new Fixture(directory);
        assertDenied(() -> f.service.reset("admin", "fake", "new-password", "new-password"), "验证已失效");
        String token = f.service.verify("admin", "四川成都");
        assertDenied(() -> f.service.reset("other", token, "new-password", "new-password"), "验证已失效");
        f.now.set(f.now.get().plusSeconds(300));
        assertDenied(() -> f.service.reset("admin", token, "new-password", "new-password"), "验证已失效");
        String current = f.service.verify("admin", "四川成都");
        f.config.getInitialization().getSecurity().setSecurityQuestion("另一个问题");
        assertDenied(() -> f.service.reset("admin", current, "new-password", "new-password"), "验证已失效");
        assertThat(f.sessions.login("admin", "old-password")).isPresent();
    }

    @Test void rejectsPasswordMismatchAndShortPasswordButAllowsRetry() throws Exception {
        Fixture f = new Fixture(directory);
        String token = f.service.verify("admin", "四川成都");
        assertThatThrownBy(() -> f.service.reset("admin", token, "short", "short"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> f.service.reset("admin", token, "new-password", "different"))
                .hasMessageContaining("不一致");
        f.service.reset("admin", token, "new-password", "new-password");
        assertThat(f.sessions.login("admin", "new-password")).isPresent();
    }

    @Test void saveFailureKeepsOldPasswordSessionAndRecoveryGrant() throws Exception {
        Fixture f = new Fixture(directory);
        Session old = f.sessions.login("admin", "old-password").get();
        String token = f.service.verify("admin", "四川成都");
        Path blocked = directory.resolve("hr-toolkit.yml.tmp");
        Files.createDirectory(blocked);
        assertThatThrownBy(() -> f.service.reset("admin", token, "new-password", "new-password"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("保存失败");
        assertThat(f.config.getLogin().getPassword()).isEqualTo("old-password");
        assertThat(f.store.load().getLogin().getPassword()).isEqualTo("old-password");
        assertThat(f.sessions.find(old.getToken())).isPresent();
        Files.delete(blocked);
        f.service.reset("admin", token, "new-password", "new-password");
        assertThat(f.sessions.login("admin", "new-password")).isPresent();
    }

    private static void assertDenied(Runnable action, String message) {
        assertThatThrownBy(action::run).isInstanceOf(LoginPasswordRecoveryService.RecoveryException.class)
                .hasMessageContaining(message);
    }

    private static final class Fixture {
        private final ToolkitConfig config = ToolkitConfig.defaults();
        private final SecretHasher hasher = new SecretHasher();
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-28T00:00:00Z"));
        private final YamlConfigStore store;
        private final SessionService sessions;
        private final SecondaryUnlockService unlocks;
        private final LoginPasswordRecoveryService service;
        private Fixture(Path directory) throws Exception {
            config.setInitializationState("READY"); config.getLogin().setPassword("old-password");
            ToolkitConfig.Security security = config.getInitialization().getSecurity();
            SecretHasher.HashedSecret answer = hasher.hash("四川成都"), secondary = hasher.hash("secondary-password");
            security.setSecurityQuestion("你的出生城市是？");
            security.setSecurityAnswerHash(answer.getHash()); security.setSecurityAnswerSalt(answer.getSalt());
            security.setIterations(answer.getIterations());
            security.setSecondaryPasswordHash(secondary.getHash()); security.setSecondaryPasswordSalt(secondary.getSalt());
            store = new YamlConfigStore(directory.resolve("hr-toolkit.yml")); store.save(config);
            sessions = new SessionService("admin", "old-password", Duration.ofMinutes(30), now::get);
            unlocks = new SecondaryUnlockService(security, hasher, now::get);
            service = new LoginPasswordRecoveryService(config, store, hasher, sessions, unlocks, now::get);
        }
    }
}
