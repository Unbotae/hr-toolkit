package com.hrtoolkit.console.platform.center;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

class CenterSessionServiceTest {
    @Test void rejectsOldPasswordProofThatFinishesAfterReset() {
        AtomicLong revision = new AtomicLong(1);
        CenterSessionService service = CenterSessionService.revisionChecked((name, password) -> {
            long verified = revision.get();
            revision.incrementAndGet();
            return new CenterSessionService.LoginIdentity("account-id", verified);
        }, id -> true, id -> revision.get(), Duration.ofMinutes(1), () -> Instant.EPOCH);
        assertThatThrownBy(() -> service.login("alice", "old-password")).isInstanceOf(SecurityException.class);
    }

    @Test void passwordResetInvalidatesReadAndCsrfEvenWithoutExplicitCacheRevocation() {
        AtomicLong revision = new AtomicLong(1);
        CenterSessionService service = revisionService(revision);
        CenterSessionService.Session session = service.login("alice", "fixture-password");
        revision.incrementAndGet();
        assertThat(service.verifyCsrf(session, session.getCsrfToken())).isFalse();
        assertThat(service.find(session.getToken())).isEmpty();
    }

    @Test void selfPasswordChangeCanRefreshOnlyTheStillCurrentRevision() {
        AtomicLong revision = new AtomicLong(1);
        CenterSessionService service = revisionService(revision);
        CenterSessionService.Session current = service.login("alice", "fixture-password");
        CenterSessionService.Session other = service.login("alice", "fixture-password");
        revision.set(2);
        assertThat(service.refreshLoginRevision(current, 2)).isTrue();
        service.revokeAccountExcept("account-id", current);
        assertThat(service.find(current.getToken())).isPresent();
        assertThat(service.find(other.getToken())).isEmpty();
        revision.set(4);
        assertThat(service.refreshLoginRevision(current, 3)).isFalse();
        assertThat(service.find(current.getToken())).isEmpty();
    }

    private CenterSessionService revisionService(AtomicLong revision) {
        return CenterSessionService.revisionChecked((name, password) ->
                new CenterSessionService.LoginIdentity("account-id", revision.get()), id -> true,
                id -> revision.get(), Duration.ofMinutes(1), () -> Instant.EPOCH);
    }

    @Test void passwordChangeRevokesOtherDevicesWithoutBreakingCurrentSetup() {
        CenterSessionService service = service(new AtomicReference<>(Instant.EPOCH), new AtomicReference<>(true));
        CenterSessionService.Session current = service.login("alice", "fixture-password");
        CenterSessionService.Session other = service.login("alice", "fixture-password");
        service.revokeAccountExcept("account-id", current);
        assertThat(service.find(other.getToken())).isEmpty();
        assertThat(service.find(current.getToken())).isPresent();
    }
    @Test void devicesStayIndependentAndTokensAreNotAccountIds() {
        AtomicReference<Instant> time = new AtomicReference<>(Instant.EPOCH);
        CenterSessionService service = service(time, new AtomicReference<>(true));
        CenterSessionService.Session first = service.login("alice", "fixture-password");
        CenterSessionService.Session second = service.login("alice", "fixture-password");
        assertThat(first.getToken()).isNotEqualTo(second.getToken()).isNotEqualTo("account-id");
        assertThat(first.getAccountId()).isEqualTo("account-id");
        service.logout(first.getToken());
        assertThat(service.find(first.getToken())).isEmpty();
        assertThat(service.find(second.getToken())).isPresent();
    }

    @Test void admissionRechecksAccountStateAndExpiresAtBoundary() {
        AtomicReference<Instant> time = new AtomicReference<>(Instant.EPOCH);
        AtomicReference<Boolean> active = new AtomicReference<>(true);
        CenterSessionService service = service(time, active);
        String token = service.login("alice", "fixture-password").getToken();
        active.set(false);
        assertThat(service.find(token)).isEmpty();
        active.set(true);
        assertThat(service.find(token)).isEmpty();
        token = service.login("alice", "fixture-password").getToken();
        time.set(Instant.EPOCH.plusSeconds(60));
        assertThat(service.find(token)).isEmpty();
    }

    @Test void backgroundAuthorizationDoesNotExtendLoginIdleTime() {
        AtomicReference<Instant> time = new AtomicReference<>(Instant.EPOCH);
        CenterSessionService service = service(time, new AtomicReference<>(true));
        String token = service.login("alice", "fixture-password").getToken();
        time.set(Instant.EPOCH.plusSeconds(59));
        assertThat(service.findWithoutActivity(token)).isPresent();
        time.set(Instant.EPOCH.plusSeconds(60));
        assertThat(service.findWithoutActivity(token)).isEmpty();
    }

    @Test void csrfAndAccountRevocationAreScoped() {
        CenterSessionService service = service(new AtomicReference<>(Instant.EPOCH), new AtomicReference<>(true));
        CenterSessionService.Session session = service.login("alice", "fixture-password");
        assertThat(service.verifyCsrf(session, session.getCsrfToken())).isTrue();
        assertThat(service.verifyCsrf(session, "wrong")).isFalse();
        service.revokeAccount("account-id");
        assertThat(service.find(session.getToken())).isEmpty();
        assertThat(service.verifyCsrf(session, session.getCsrfToken())).isFalse();
        assertThatThrownBy(() -> service.login("alice", "wrong")).isInstanceOf(SecurityException.class);
    }

    @Test void boundsIdleSessionRetentionWithoutEvictingActiveUploads() {
        AtomicReference<Instant> time = new AtomicReference<>(Instant.EPOCH);
        CenterSessionService service = service(time, new AtomicReference<>(true));
        service.login("alice", "fixture-password");
        service.login("alice", "fixture-password");
        time.set(Instant.EPOCH.plusSeconds(61));
        assertThat(service.expireIdle()).isEqualTo(2);
        assertThat(service.expireIdle()).isZero();
    }

    private CenterSessionService service(AtomicReference<Instant> clock, AtomicReference<Boolean> active) {
        return new CenterSessionService((name, password) -> {
            if (!"alice".equals(name) || !"fixture-password".equals(password)) throw new SecurityException("Invalid credentials");
            return "account-id";
        }, account -> active.get() && "account-id".equals(account), Duration.ofMinutes(1), clock::get);
    }
}
