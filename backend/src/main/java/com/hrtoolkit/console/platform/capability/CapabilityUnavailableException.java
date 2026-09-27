package com.hrtoolkit.console.platform.capability;

public final class CapabilityUnavailableException extends RuntimeException {
    private final CapabilityDecision decision;

    public CapabilityUnavailableException(CapabilityDecision decision) {
        super(decision.getReason());
        this.decision = decision;
    }

    public CapabilityDecision getDecision() {
        return decision;
    }
}
