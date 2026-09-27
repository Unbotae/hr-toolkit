package com.hrtoolkit.console.platform.capability;

public final class RiskOperationDeniedException extends RuntimeException {
    private final String reasonCode;

    public RiskOperationDeniedException(String reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode;
    }

    public String getReasonCode() {
        return reasonCode;
    }
}
