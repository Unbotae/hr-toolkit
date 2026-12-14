package com.hrtoolkit.console.platform.transport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeRoutePolicyTest {
    @Test
    void allowsOnlyTheOriginalDatabaseUpgradeRoutesUnderMaintenance() {
        String route = "/api/database/upgrade";
        String id = "386c7358-9110-4304-a3b9-7e3fb943ce11";
        assertTrue(NodeRoutePolicy.isMaintenance("GET", route));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", route + "/upload/init"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", route + "/upload/" + id + "/chunk"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", route + "/upload/" + id + "/complete"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", route + "/upload/" + id + "/cancel"));
        assertTrue(NodeRoutePolicy.isMaintenance("DELETE", route + "/file"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", route + "/start"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", route + "/jobs/" + id + "/log"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", route + "/jobs/" + id + "/failures"));
        assertFalse(NodeRoutePolicy.allows("GET", route + "/jobs/" + id + "/runner-database.json"));
        assertFalse(NodeRoutePolicy.allows("POST", route + "/upload/../chunk"));
        assertFalse(NodeRoutePolicy.allows("GET", route + "/upload/" + id + "/chunk"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/terminal/execute"));
    }

    @Test
    void sqlObservationUsesOnlyTheExactMaintenanceRoutes() {
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/debug"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/database/debug"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/debug/start"));
        assertFalse(NodeRoutePolicy.allows("DELETE", "/api/database/debug"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/terminal/execute"));
    }

    @Test
    void databaseRelationsUsesTheMaintenanceChannelWithoutOpeningTheDatabaseTerminal() {
        assertTrue(NodeRoutePolicy.allows("GET", "/api/database/relations"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/relations"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/relations"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/relations/other"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/terminal/objects"));
    }

    @Test
    void scopesBothMethodAndRawPath() {
        assertTrue(NodeRoutePolicy.allows("GET", "/api/metrics"));
        assertTrue(NodeRoutePolicy.allows("GET", "/api/settings/configuration"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/settings/configuration/check"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/settings/configuration/revalidate"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/settings/configuration/revalidate"));
        String verifyDatabase = "/api/settings/initialization/modules/DATABASE/verify";
        assertTrue(NodeRoutePolicy.isMaintenance("POST", verifyDatabase));
        assertFalse(NodeRoutePolicy.allows("GET", verifyDatabase));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/settings/initialization/bind"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/settings/initialization/modules/DATABASE/skip"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/settings/initialization/modules/UNKNOWN/skip"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/metrics/refresh"));
        assertTrue(NodeRoutePolicy.allows("GET", "/api/logs/history/download"));
        assertTrue(NodeRoutePolicy.allows("GET", "/api/records/abc-123/log"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/init/modules/WORKSPACE/verify"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/init/modules/complete"));
        assertTrue(NodeRoutePolicy.allows("GET", "/api/middleware"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/backup"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/backup"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/backup/records/abc/dmp"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/backup/records/abc/log"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/backup/records/%2e%2e/dmp"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/database/backup/schema"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/database/backup/verify"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/backup/verify"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/backup/verify/extra"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/database/backup/table"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/database/backup/records/abc/restore"));
        assertTrue(NodeRoutePolicy.isMaintenance("DELETE", "/api/database/backup/records/abc"));
        assertTrue(NodeRoutePolicy.isMaintenance("PUT", "/api/database/backup/schedule"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/backup/schedule"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/backup/automatic-records"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/backup/automatic-records"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/backup/automatic-records/other"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/backup/automatic-records/12345678-1234-1234-1234-123456789abc/dmp"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/database/backup/automatic-records/12345678-1234-1234-1234-123456789abc/log"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/backup/automatic-records/12345678-1234-1234-1234-123456789abc/dmp"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/backup/automatic-records/a/../plan.yml"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/backup/schedule"));
        assertFalse(NodeRoutePolicy.allows("PUT", "/api/database/backup/schedule/other"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/database/backup/records/abc/dmp"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/security/unlock"));
        assertTrue(NodeRoutePolicy.allows("GET", "/api/security/unlock"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/security/lock"));
        assertTrue(NodeRoutePolicy.allows("GET", "/api/security/recovery-question"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/security/reset"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/security/lock"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/middleware/redis/flush"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/middleware/tomcat/start"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/middleware/tomcat/stop"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/middleware/tomcat/restart"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/middleware/tomcat/arbitrary"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/middleware/redis/flush"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/terminal/ws"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/database/terminal/objects"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/files/download"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/logs/custom/validate"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/logs/cleanup/app/run"));
        assertTrue(NodeRoutePolicy.isMaintenance("PUT", "/api/logs/cleanup/tomcat/rule"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/logs/custom/validate"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/logs/cleanup/other/run"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/init/modules/TERMINAL/verify"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/init/modules/FILES/verify"));
        assertTrue(NodeRoutePolicy.allows("POST", "/api/init/modules/BACKUP/verify"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/%66iles"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/logs/search/a/../../cleanup/app/run"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/metrics"));
    }
    @Test
    void limitsPackageOperationsToTheOriginalMaintenanceRoutes() {
        String id = "12345678-1234-1234-1234-123456789abc";
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/packages"));
        assertTrue(NodeRoutePolicy.isMaintenance("PUT", "/api/packages/interface/settings"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/packages/interface/settings"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/packages/upload/init"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/packages/upload/" + id + "/chunk"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/packages/upload/" + id + "/complete"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/packages/upload/" + id + "/acknowledge"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/packages/upload/" + id + "/cancel"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/packages/FRONTEND/start"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/packages/records/" + id + "/rollback"));
        assertTrue(NodeRoutePolicy.isMaintenance("POST", "/api/packages/records/" + id + "/recover"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/packages/records/" + id + "/recover"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/packages/records/" + id + "/log"));
        assertTrue(NodeRoutePolicy.isMaintenance("GET", "/api/packages/injected/download"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/packages/other/start"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/packages/upload/" + id + "/chunk"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/packages/records/%2e%2e/log"));
        assertFalse(NodeRoutePolicy.allows("POST", "/api/packages/records/" + id + "/log"));
        assertFalse(NodeRoutePolicy.allows("GET", "/api/packages/injected/download/extra"));
    }

}
