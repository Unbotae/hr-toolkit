package com.hrtoolkit.console.features.initialization;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class InitializationModuleView {
    private final String key;
    private final String label;
    private final String status;
    private final String message;
    private final String detail;
    private final String verifiedAt;
    private final List<String> features;

    public InitializationModuleView(String key, String label, String status, String message,
                                    String detail, String verifiedAt, String... features) {
        this.key = key;
        this.label = label;
        this.status = status;
        this.message = message;
        this.detail = detail;
        this.verifiedAt = verifiedAt;
        this.features = Collections.unmodifiableList(Arrays.asList(features == null ? new String[0] : features));
    }
    public String getKey() { return key; }
    public String getLabel() { return label; }
    public String getStatus() { return status; }
    public String getMessage() { return message; }
    public String getDetail() { return detail; }
    public String getVerifiedAt() { return verifiedAt; }
    public List<String> getFeatures() { return features; }
}
