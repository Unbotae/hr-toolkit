package com.hrtoolkit.console.features.initialization;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ConfigurationDriftView {
    private final String status;
    private final String checkedAt;
    private final String applicationConfigPath;
    private final List<Component> components;

    public ConfigurationDriftView(String status, String checkedAt, String applicationConfigPath,
                                  List<Component> components) {
        this.status = status;
        this.checkedAt = checkedAt;
        this.applicationConfigPath = applicationConfigPath;
        this.components = Collections.unmodifiableList(new ArrayList<Component>(components));
    }

    public String getStatus() { return status; }
    public String getCheckedAt() { return checkedAt; }
    public String getApplicationConfigPath() { return applicationConfigPath; }
    public List<Component> getComponents() { return components; }

    @JsonIgnore
    public Component component(String key) {
        for (Component component : components) if (component.getKey().equals(key)) return component;
        return null;
    }

    public static final class Component {
        private final String key, label, status, message, savedSummary, currentSummary;
        public Component(String key, String label, String status, String message,
                         String savedSummary, String currentSummary) {
            this.key = key; this.label = label; this.status = status; this.message = message;
            this.savedSummary = savedSummary; this.currentSummary = currentSummary;
        }
        public String getKey() { return key; }
        public String getLabel() { return label; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getSavedSummary() { return savedSummary; }
        public String getCurrentSummary() { return currentSummary; }
    }
}
