package com.hrtoolkit.console.features.notifications;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotificationServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void mergesUpgradeRecoveryAndNewBreachIntoTheExpectedEvents() {
        AtomicReference<Instant> now = new AtomicReference<Instant>(Instant.parse("2026-09-26T10:00:00Z"));
        NotificationService service = service(now);

        service.evaluate(observation(82.0d, 40.0d));
        NotificationEvent first = service.view().getEvents().get(0);
        assertThat(first.getSeverity()).isEqualTo("REMINDER");
        assertThat(first.getState()).isEqualTo("ACTIVE_UNREAD");

        service.markRead(first.getId());
        now.set(Instant.parse("2026-09-26T10:01:00Z"));
        service.evaluate(observation(97.0d, 40.0d));
        NotificationEvent warning = service.view().getEvents().get(0);
        assertThat(warning.getId()).isEqualTo(first.getId());
        assertThat(warning.getSeverity()).isEqualTo("WARNING");
        assertThat(warning.getState()).isEqualTo("ACTIVE_UNREAD");
        assertThat(warning.getTimeline()).hasSize(2);

        service.markRead(first.getId());
        now.set(Instant.parse("2026-09-26T10:02:00Z"));
        service.evaluate(observation(85.0d, 40.0d));
        NotificationEvent downgraded = service.view().getEvents().get(0);
        assertThat(downgraded.getSeverity()).isEqualTo("REMINDER");
        assertThat(downgraded.getState()).isEqualTo("ACTIVE_READ");

        now.set(Instant.parse("2026-09-26T10:03:00Z"));
        service.evaluate(observation(60.0d, 40.0d));
        NotificationEvent resolved = service.view().getEvents().get(0);
        assertThat(resolved.getState()).isEqualTo("RESOLVED_READ");
        service.handle(first.getId());
        assertThat(service.view().getEvents().get(0).getState()).isEqualTo("HANDLED");

        now.set(Instant.parse("2026-09-26T10:04:00Z"));
        service.evaluate(observation(81.0d, 40.0d));
        assertThat(service.view().getEvents()).hasSize(2);
        assertThat(service.view().getUnreadCount()).isEqualTo(1);
    }

    @Test
    void tracksMemoryAndEveryDiskIndependentlyAndRejectsHandlingActiveEvents() {
        AtomicReference<Instant> now = new AtomicReference<Instant>(Instant.parse("2026-09-26T10:00:00Z"));
        NotificationService service = service(now);
        ResourceAlertObservation snapshot = new ResourceAlertObservation(10.0d, 96.0d, Arrays.asList(
                new ResourceAlertObservation.Disk("/dev/vda1@/", "/dev/vda1", "/", 91.0d),
                new ResourceAlertObservation.Disk("/dev/vdb1@/data", "/dev/vdb1", "/data", 81.0d)));

        service.evaluate(snapshot);

        assertThat(service.view().getEvents()).hasSize(3);
        assertThat(service.view().getEvents()).extracting(NotificationEvent::getResourceKey)
                .containsExactlyInAnyOrder("MEMORY", "DISK:/dev/vda1@/", "DISK:/dev/vdb1@/data");
        assertThat(service.view().getEvents()).filteredOn(event -> "WARNING".equals(event.getSeverity())).hasSize(2);
        assertThatThrownBy(() -> service.handle(service.view().getEvents().get(0).getId()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("尚未恢复");
    }

    @Test
    void persistsEventsAcrossRestartAndIgnoresADamagedStore() throws Exception {
        AtomicReference<Instant> now = new AtomicReference<Instant>(Instant.parse("2026-09-26T10:00:00Z"));
        Path file = temporaryDirectory.resolve("notifications/events.json");
        NotificationService first = new NotificationService(new JsonNotificationRepository(file),
                ResourceAlertThresholds.defaults(), now::get);
        first.evaluate(observation(82.0d, 40.0d));

        NotificationService restarted = new NotificationService(new JsonNotificationRepository(file),
                ResourceAlertThresholds.defaults(), now::get);
        assertThat(restarted.view().getEvents()).hasSize(1);
        assertThat(restarted.view().getUnreadCount()).isEqualTo(1);

        Files.write(file, Collections.singletonList("not-json"));
        NotificationService damaged = new NotificationService(new JsonNotificationRepository(file),
                ResourceAlertThresholds.defaults(), now::get);
        assertThat(damaged.view().getEvents()).isEmpty();
        assertThat(damaged.view().getStorageError()).isEqualTo("提醒记录读取失败");
    }

    @Test
    void markAllReadKeepsResolvedAndActiveStatesDistinct() {
        AtomicReference<Instant> now = new AtomicReference<Instant>(Instant.parse("2026-09-26T10:00:00Z"));
        NotificationService service = service(now);
        service.evaluate(new ResourceAlertObservation(82.0d, 82.0d, Collections.<ResourceAlertObservation.Disk>emptyList()));
        now.set(Instant.parse("2026-09-26T10:01:00Z"));
        service.evaluate(new ResourceAlertObservation(60.0d, 82.0d, Collections.<ResourceAlertObservation.Disk>emptyList()));

        service.markAllRead();

        assertThat(service.view().getUnreadCount()).isZero();
        assertThat(service.view().getEvents()).extracting(NotificationEvent::getState)
                .containsExactlyInAnyOrder("RESOLVED_READ", "ACTIVE_READ");
    }

    @Test
    void doesNotRewriteTheNotificationStoreForNormalOrSameSeveritySamples() throws Exception {
        AtomicReference<Instant> now = new AtomicReference<Instant>(Instant.parse("2026-09-26T10:00:00Z"));
        Path file = temporaryDirectory.resolve("notifications/events.json");
        NotificationService service = new NotificationService(new JsonNotificationRepository(file),
                ResourceAlertThresholds.defaults(), now::get);

        service.evaluate(observation(20.0d, 30.0d));
        assertThat(file).doesNotExist();

        service.evaluate(observation(82.0d, 30.0d));
        byte[] created = Files.readAllBytes(file);
        now.set(Instant.parse("2026-09-26T10:01:00Z"));
        service.evaluate(observation(84.0d, 30.0d));
        assertThat(Files.readAllBytes(file)).isEqualTo(created);
        assertThat(service.view().getEvents().get(0).getCurrentPercent()).isEqualTo(84.0d);
    }

    @Test
    void publishesOnePersistentOperationalWarningPerActiveResource() {
        AtomicReference<Instant> now = new AtomicReference<Instant>(Instant.parse("2026-09-26T10:00:00Z"));
        NotificationService service = service(now);

        service.publishWarning("LOG_CLEANUP:app", "日志清理", "应用日志清理失败");
        now.set(Instant.parse("2026-09-26T10:05:00Z"));
        service.publishWarning("LOG_CLEANUP:app", "日志清理", "应用日志清理再次失败");

        assertThat(service.view().getEvents()).hasSize(1);
        NotificationEvent event = service.view().getEvents().get(0);
        assertThat(event.getSeverity()).isEqualTo("WARNING");
        assertThat(event.getState()).isEqualTo("ACTIVE_UNREAD");
        assertThat(event.getTimeline()).hasSize(2);
        assertThat(event.getTimeline().get(1).getMessage()).contains("再次失败");
    }

    private NotificationService service(AtomicReference<Instant> now) {
        return new NotificationService(
                new JsonNotificationRepository(temporaryDirectory.resolve("notifications/events.json")),
                ResourceAlertThresholds.defaults(), now::get);
    }

    private static ResourceAlertObservation observation(double cpu, double memory) {
        return new ResourceAlertObservation(cpu, memory, Collections.<ResourceAlertObservation.Disk>emptyList());
    }
}
