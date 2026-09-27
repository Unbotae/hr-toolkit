package com.hrtoolkit.console.features.notifications;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public final class NotificationTimelineEntry {
    private final String occurredAt;
    private final String action;
    private final String message;

    @JsonCreator
    public NotificationTimelineEntry(@JsonProperty("occurredAt") String occurredAt,
                                     @JsonProperty("action") String action,
                                     @JsonProperty("message") String message) {
        this.occurredAt = occurredAt;
        this.action = action;
        this.message = message;
    }

    public String getOccurredAt() { return occurredAt; }
    public String getAction() { return action; }
    public String getMessage() { return message; }
}
