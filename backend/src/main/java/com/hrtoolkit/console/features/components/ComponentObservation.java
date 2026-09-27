package com.hrtoolkit.console.features.components;

public final class ComponentObservation {
    private final String status;
    private final String version;
    private final String error;

    public ComponentObservation(String status, String version, String error) {
        this.status = status;
        this.version = version;
        this.error = error;
    }

    public static ComponentObservation available(String version) {
        return new ComponentObservation("AVAILABLE", version, null);
    }

    public String getStatus() { return status; }
    public String getVersion() { return version; }
    public String getError() { return error; }
}
