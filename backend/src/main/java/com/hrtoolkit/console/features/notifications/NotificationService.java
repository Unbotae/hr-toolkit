package com.hrtoolkit.console.features.notifications;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

public final class NotificationService implements ResourceAlertObserver {
    private final JsonNotificationRepository repository;
    private volatile ResourceAlertThresholds thresholds;
    private volatile Duration retention = Duration.ofDays(180);
    private final Supplier<Instant> clock;
    private final List<NotificationEvent> events = new ArrayList<NotificationEvent>();
    private String storageError;

    public NotificationService(JsonNotificationRepository repository, ResourceAlertThresholds thresholds,
                               Supplier<Instant> clock) {
        this.repository = repository;
        this.thresholds = thresholds;
        this.clock = clock;
        try {
            events.addAll(repository.load());
        } catch (IOException exception) {
            storageError = "提醒记录读取失败";
        }
    }

    @Override
    public void observe(ResourceAlertObservation observation) {
        evaluate(observation);
    }

    public synchronized void evaluate(ResourceAlertObservation observation) {
        Instant now = clock.get();
        boolean changed = false;
        if (observation.getCpuOneMinuteAverage() != null) {
            changed |= apply("CPU", "CPU", observation.getCpuOneMinuteAverage(), thresholds.getCpu(), now);
        }
        if (observation.getMemoryPercent() != null) {
            changed |= apply("MEMORY", "内存", observation.getMemoryPercent(), thresholds.getMemory(), now);
        }
        for (ResourceAlertObservation.Disk disk : observation.getDisks()) {
            changed |= apply("DISK:" + disk.getId(), disk.getDevice() + " · " + disk.getMountPoint(),
                    disk.getUsedPercent(), thresholds.getDisk(), now);
        }
        changed |= cleanup(now);
        if (changed) persist();
    }

    public synchronized NotificationView view() {
        List<NotificationEvent> result = new ArrayList<NotificationEvent>(events);
        Collections.sort(result, Comparator
                .comparing((NotificationEvent event) -> "WARNING".equals(event.getSeverity()) ? 0 : 1)
                .thenComparing(NotificationEvent::getLastChangedAt, Comparator.reverseOrder()));
        int unread = 0;
        for (NotificationEvent event : result) if (event.isUnread()) unread++;
        return new NotificationView(unread, result, storageError);
    }

    public synchronized void updateSettings(ResourceAlertThresholds thresholds, int retentionDays) {
        if (thresholds == null) throw new IllegalArgumentException("资源阈值不能为空");
        if (retentionDays < 1 || retentionDays > 3650) {
            throw new IllegalArgumentException("提醒保留天数应为 1 至 3650");
        }
        this.thresholds = thresholds;
        this.retention = Duration.ofDays(retentionDays);
        if (cleanup(clock.get())) persist();
    }

    public synchronized void publishWarning(String resourceKey, String resourceLabel, String message) {
        publish(resourceKey, resourceLabel, "WARNING", message, true);
    }

    public synchronized void publishWarningOnce(String resourceKey, String resourceLabel, String message) {
        publish(resourceKey, resourceLabel, "WARNING", message, false);
    }

    public synchronized void publishReminder(String resourceKey, String resourceLabel, String message) {
        publish(resourceKey, resourceLabel, "REMINDER", message, false);
    }

    public synchronized void resolve(String resourceKey, String message) {
        NotificationEvent active = active(resourceKey);
        if (active == null) return;
        Instant now = clock.get();
        replaceDirect(active.getId(), transition(active, active.isUnread() ? "RESOLVED_UNREAD" : "RESOLVED_READ",
                active.getSeverity(), active.getCurrentPercent(), now, "RESOLVED", message));
        persist();
    }

    private void publish(String resourceKey, String resourceLabel, String severity, String message, boolean repeat) {
        if (resourceKey == null || resourceKey.trim().isEmpty()) {
            throw new IllegalArgumentException("提醒资源不能为空");
        }
        Instant now = clock.get();
        NotificationEvent active = active(resourceKey);
        if (active == null) {
            List<NotificationTimelineEntry> timeline = Collections.singletonList(
                    new NotificationTimelineEntry(now.toString(), severity, message));
            events.add(new NotificationEvent(UUID.randomUUID().toString(), resourceKey, resourceLabel,
                    severity, "ACTIVE_UNREAD", 0.0d, 0.0d, 0.0d,
                    now.toString(), now.toString(), timeline));
        } else if (!severity.equals(active.getSeverity()) || repeat) {
            replaceDirect(active.getId(), transition(active, "ACTIVE_UNREAD", severity, 0.0d,
                    now, severity, message));
        } else {
            return;
        }
        persist();
    }

    public synchronized void markRead(String id) {
        replace(id, event -> withState(event, event.isActive() ? "ACTIVE_READ" :
                (event.getState().startsWith("RESOLVED_") ? "RESOLVED_READ" : event.getState())));
        persist();
    }

    public synchronized void markAllRead() {
        for (int index = 0; index < events.size(); index++) {
            NotificationEvent event = events.get(index);
            if (event.isUnread()) {
                events.set(index, withState(event, event.isActive() ? "ACTIVE_READ" : "RESOLVED_READ"));
            }
        }
        persist();
    }

    public synchronized void handle(String id) {
        replace(id, event -> {
            if (event.isActive()) throw new IllegalArgumentException("活动提醒尚未恢复，不能标记为已处理");
            Instant now = clock.get();
            return transition(event, "HANDLED", event.getSeverity(), event.getCurrentPercent(), now,
                    "HANDLED", "提醒已标记为处理完成");
        });
        persist();
    }

    private boolean apply(String key, String label, double value, ResourceAlertThresholds.Threshold threshold, Instant now) {
        NotificationEvent active = active(key);
        String severity = value >= threshold.getWarning() ? "WARNING"
                : value >= threshold.getReminder() ? "REMINDER" : null;
        if (severity == null) {
            if (active == null) return false;
            replaceDirect(active.getId(), transition(active, active.isUnread()
                    ? "RESOLVED_UNREAD" : "RESOLVED_READ", active.getSeverity(), value, now,
                    "RESOLVED", "使用率已恢复至 " + percent(value)));
            return true;
        }
        if (active == null) {
            List<NotificationTimelineEntry> timeline = Collections.singletonList(
                    new NotificationTimelineEntry(now.toString(), severity,
                            label + "使用率达到 " + percent(value)));
            events.add(new NotificationEvent(UUID.randomUUID().toString(), key, label, severity,
                    "ACTIVE_UNREAD", value, threshold.getReminder(), threshold.getWarning(),
                    now.toString(), now.toString(), timeline));
            return true;
        }
        if (!severity.equals(active.getSeverity())) {
            String state = "WARNING".equals(severity) && "ACTIVE_READ".equals(active.getState())
                    ? "ACTIVE_UNREAD" : active.getState();
            replaceDirect(active.getId(), transition(active, state, severity, value, now, severity,
                    "使用率变为 " + percent(value)));
            return true;
        } else {
            replaceDirect(active.getId(), copy(active, active.getSeverity(), active.getState(), value,
                    active.getLastChangedAt(), active.getTimeline()));
            return false;
        }
    }

    private NotificationEvent active(String key) {
        for (NotificationEvent event : events) {
            if (key.equals(event.getResourceKey()) && event.isActive()) return event;
        }
        return null;
    }

    private NotificationEvent transition(NotificationEvent event, String state, String severity, double value,
                                         Instant now, String action, String message) {
        List<NotificationTimelineEntry> timeline = new ArrayList<NotificationTimelineEntry>(event.getTimeline());
        timeline.add(new NotificationTimelineEntry(now.toString(), action, message));
        return copy(event, severity, state, value, now.toString(), timeline);
    }

    private NotificationEvent withState(NotificationEvent event, String state) {
        return copy(event, event.getSeverity(), state, event.getCurrentPercent(), event.getLastChangedAt(), event.getTimeline());
    }

    private NotificationEvent copy(NotificationEvent event, String severity, String state, double value,
                                   String changedAt, List<NotificationTimelineEntry> timeline) {
        return new NotificationEvent(event.getId(), event.getResourceKey(), event.getResourceLabel(), severity, state,
                value, event.getReminderThreshold(), event.getWarningThreshold(), event.getFirstAt(), changedAt, timeline);
    }

    private void replace(String id, EventTransform transform) {
        for (int index = 0; index < events.size(); index++) {
            if (id.equals(events.get(index).getId())) {
                events.set(index, transform.apply(events.get(index)));
                return;
            }
        }
        throw new IllegalArgumentException("提醒记录不存在");
    }

    private void replaceDirect(String id, NotificationEvent replacement) {
        replace(id, ignored -> replacement);
    }

    private boolean cleanup(Instant now) {
        Instant oldest = now.minus(retention);
        boolean changed = false;
        Iterator<NotificationEvent> iterator = events.iterator();
        while (iterator.hasNext()) {
            NotificationEvent event = iterator.next();
            if (!event.isActive() && Instant.parse(event.getLastChangedAt()).isBefore(oldest)) {
                iterator.remove();
                changed = true;
            }
        }
        return changed;
    }

    private void persist() {
        try {
            repository.save(events);
            storageError = null;
        } catch (IOException exception) {
            storageError = "提醒记录写入失败";
        }
    }

    private static String percent(double value) {
        return String.format(java.util.Locale.ROOT, "%.1f%%", value);
    }

    private interface EventTransform {
        NotificationEvent apply(NotificationEvent event);
    }
}
