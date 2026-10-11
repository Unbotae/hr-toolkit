package com.hrtoolkit.console.features.initialization;

public final class InitializationBindingResult {
    private final InitializationView view;
    private final ApplicationConfigDetection detection;

    public InitializationBindingResult(InitializationView view, ApplicationConfigDetection detection) {
        this.view = view;
        this.detection = detection;
    }
    public InitializationView getView() { return view; }
    public ApplicationConfigDetection getDetection() { return detection; }
}
