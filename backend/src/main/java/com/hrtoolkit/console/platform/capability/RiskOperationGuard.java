package com.hrtoolkit.console.platform.capability;

import com.hrtoolkit.console.platform.auth.SecondaryUnlockService;
import com.hrtoolkit.console.platform.auth.Session;

public final class RiskOperationGuard {
    private final SecondaryUnlockService unlocks;
    private final CapabilityService capabilities;

    public RiskOperationGuard(SecondaryUnlockService unlocks, CapabilityService capabilities) {
        this.unlocks = unlocks;
        this.capabilities = capabilities;
    }

    public void require(Session session, String windowId, String unlockToken, CapabilityKey capability) {
        if (session == null) {
            throw new RiskOperationDeniedException("AUTH_REQUIRED", "请先登录");
        }
        if (!unlocks.isUnlocked(session, windowId, unlockToken)) {
            throw new RiskOperationDeniedException("SECONDARY_UNLOCK_REQUIRED", "请先输入二级密码解锁运维操作");
        }
        try {
            capabilities.requireAvailable(capability);
        } catch (CapabilityUnavailableException exception) {
            throw new RiskOperationDeniedException(
                    exception.getDecision().getReasonCode(), exception.getDecision().getReason());
        }
    }
}
