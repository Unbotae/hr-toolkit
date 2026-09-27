package com.hrtoolkit.console.features.notifications;

import java.util.List;

public final class NotificationView {
    private final int unreadCount;
    private final List<NotificationEvent> events;
    private final String storageError;

    public NotificationView(int unreadCount, List<NotificationEvent> events, String storageError) {
        this.unreadCount = unreadCount;
        this.events = events;
        this.storageError = storageError;
    }

    public int getUnreadCount() { return unreadCount; }
    public List<NotificationEvent> getEvents() { return events; }
    public String getStorageError() { return storageError; }
}
