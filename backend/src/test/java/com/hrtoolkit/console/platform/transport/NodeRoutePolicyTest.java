package com.hrtoolkit.console.platform.transport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeRoutePolicyTest {
    @Test
    void scopesBothMethodAndRawPath() {
        assertTrue(NodeRoutePolicy.allows("GET", "/api/metrics"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/metrics/refresh"));
        assertTrue(NodeRoutePolicy.allows("GET", "/api/logs/history/download"));
        assertTrue(NodeRoutePolicy.allows("GET", "/api/records/abc-123/log"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/init/modules/WORKSPACE/verify"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/init/modules/complete"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/terminal/ws"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/terminal/objects"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/files/download"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/logs/custom/validate"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/logs/cleanup/app/run"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/init/modules/TERMINAL/verify"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/init/modules/FILES/verify"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/init/modules/BACKUP/verify"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/%66iles"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/logs/search/a/../../cleanup/app/run"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/metrics"));
    }
}
