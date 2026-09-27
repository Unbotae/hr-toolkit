package com.hrtoolkit.console.platform.auth;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SessionServiceTest {
    @Test
    void authenticatesCreatesAndInvalidatesServerSideSession() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-09-24T00:00:00Z"));
        SessionService service = new SessionService("admin", "secret", Duration.ofMinutes(30), now::get);

        assertThat(service.login("admin", "wrong")).isEmpty();
        Optional<Session> session = service.login("admin", "secret");
        assertThat(session).isPresent();
        assertThat(service.find(session.get().getToken())).isPresent();

        service.logout(session.get().getToken());
        assertThat(service.find(session.get().getToken())).isEmpty();
    }

    @Test
    void expiresIdleSessionAndChecksCsrfToken() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-09-24T00:00:00Z"));
        SessionService service = new SessionService("admin", "secret", Duration.ofMinutes(10), now::get);
        Session session = service.login("admin", "secret").get();

        assertThat(service.isValidCsrf(session, session.getCsrfToken())).isTrue();
        assertThat(service.isValidCsrf(session, "wrong")).isFalse();

        now.set(now.get().plus(Duration.ofMinutes(11)));
        assertThat(service.find(session.getToken())).isEmpty();
    }
}
