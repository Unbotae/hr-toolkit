package com.hrtoolkit.console.features.notifications;

public interface ResourceAlertObserver {
    ResourceAlertObserver NONE = observation -> { };

    void observe(ResourceAlertObservation observation);
}
