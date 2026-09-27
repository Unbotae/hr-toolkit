package com.hrtoolkit.console.platform.capability;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class CapabilityDecision {
    private final String key;
    private final boolean available;
    private final String reasonCode;
    private final String reason;
    private final String lastVerifiedAt;
    private final List<String> dependencies;

    private CapabilityDecision(CapabilityKey key, boolean available, String reasonCode, String reason,
                               String lastVerifiedAt, List<String> dependencies) {
        this.key = key.value();
        this.available = available;
        this.reasonCode = reasonCode;
        this.reason = reason;
        this.lastVerifiedAt = lastVerifiedAt;
        this.dependencies = Collections.unmodifiableList(new ArrayList<String>(dependencies));
    }

    public static CapabilityDecision available(CapabilityKey key, String lastVerifiedAt,
                                               List<String> dependencies) {
        return new CapabilityDecision(key, true, "AVAILABLE", "可用", lastVerifiedAt, dependencies);
    }

    public static CapabilityDecision unavailable(CapabilityKey key, String reasonCode, String reason,
                                                 String lastVerifiedAt, List<String> dependencies) {
        return new CapabilityDecision(key, false, reasonCode, reason, lastVerifiedAt, dependencies);
    }

    public String getKey() { return key; }
    public boolean isAvailable() { return available; }
    public String getReasonCode() { return reasonCode; }
    public String getReason() { return reason; }
    public String getLastVerifiedAt() { return lastVerifiedAt; }
    public List<String> getDependencies() { return dependencies; }
}
