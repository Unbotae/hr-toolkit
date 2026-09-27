package com.hrtoolkit.console.features.components;

public final class TomcatObservation {
    private final Integer port;
    private final String status;
    private final String error;

    public TomcatObservation(Integer port, String status, String error) {
        this.port = port;
        this.status = status;
        this.error = error;
    }

    public Integer getPort() { return port; }
    public String getStatus() { return status; }
    public String getError() { return error; }
}
