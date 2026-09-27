package com.hrtoolkit.spike;

public final class ApplicationStartupState {
    public enum Stage {
        STOPPED,
        CONTAINER_STARTING,
        APPLICATION_STARTING,
        FRONTEND_PENDING,
        READY
    }

    private ApplicationStartupState() {
    }

    public static Stage classify(
            boolean processAlive,
            boolean connectorListening,
            boolean applicationReady,
            boolean frontendReady) {
        if (!processAlive) {
            return Stage.STOPPED;
        }
        if (!connectorListening) {
            return Stage.CONTAINER_STARTING;
        }
        if (!applicationReady) {
            return Stage.APPLICATION_STARTING;
        }
        if (!frontendReady) {
            return Stage.FRONTEND_PENDING;
        }
        return Stage.READY;
    }

    public static boolean probeMatches(int status, String body, String expectedBody) {
        if (status < 200 || status >= 300 || body == null || expectedBody == null) {
            return false;
        }
        String actual = body.trim();
        String expected = expectedBody.trim();
        return !actual.isEmpty() && !expected.isEmpty() && actual.equals(expected);
    }

    public static boolean probeIndicatesStarted(
            int status,
            String body,
            String expectedBody,
            String acceptedApplicationMarker) {
        if (probeMatches(status, body, expectedBody)) {
            return true;
        }
        if (status < 200 || status >= 300 || body == null || acceptedApplicationMarker == null) {
            return false;
        }
        String marker = acceptedApplicationMarker.trim();
        return !marker.isEmpty() && body.contains(marker);
    }
}
