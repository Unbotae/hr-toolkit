package com.hrtoolkit.console.features.notifications;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class NotificationEvent {
    private final String id;
    private final String resourceKey;
    private final String resourceLabel;
    private final String severity;
    private final String state;
    private final double currentPercent;
    private final double reminderThreshold;
    private final double warningThreshold;
    private final String firstAt;
    private final String lastChangedAt;
    private final List<NotificationTimelineEntry> timeline;

    @JsonCreator
    public NotificationEvent(@JsonProperty("id") String id,
                             @JsonProperty("resourceKey") String resourceKey,
                             @JsonProperty("resourceLabel") String resourceLabel,
                             @JsonProperty("severity") String severity,
                             @JsonProperty("state") String state,
                             @JsonProperty("currentPercent") double currentPercent,
                             @JsonProperty("reminderThreshold") double reminderThreshold,
                             @JsonProperty("warningThreshold") double warningThreshold,
                             @JsonProperty("firstAt") String firstAt,
                             @JsonProperty("lastChangedAt") String lastChangedAt,
                             @JsonProperty("timeline") List<NotificationTimelineEntry> timeline) {
        this.id = id;
        this.resourceKey = resourceKey;
        this.resourceLabel = resourceLabel;
        this.severity = severity;
        this.state = state;
        this.currentPercent = currentPercent;
        this.reminderThreshold = reminderThreshold;
        this.warningThreshold = warningThreshold;
        this.firstAt = firstAt;
        this.lastChangedAt = lastChangedAt;
        this.timeline = timeline == null ? Collections.<NotificationTimelineEntry>emptyList()
                : Collections.unmodifiableList(new ArrayList<NotificationTimelineEntry>(timeline));
    }

    public String getId() { return id; }
    public String getResourceKey() { return resourceKey; }
    public String getResourceLabel() { return resourceLabel; }
    public String getSeverity() { return severity; }
    public String getState() { return state; }
    public double getCurrentPercent() { return currentPercent; }
    public double getReminderThreshold() { return reminderThreshold; }
    public double getWarningThreshold() { return warningThreshold; }
    public String getFirstAt() { return firstAt; }
    public String getLastChangedAt() { return lastChangedAt; }
    public List<NotificationTimelineEntry> getTimeline() { return timeline; }

    @JsonIgnore
    public boolean isActive() { return state.startsWith("ACTIVE_"); }
    @JsonIgnore
    public boolean isUnread() { return state.endsWith("_UNREAD"); }
}
