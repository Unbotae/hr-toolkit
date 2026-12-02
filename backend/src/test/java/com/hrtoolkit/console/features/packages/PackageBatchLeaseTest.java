package com.hrtoolkit.console.features.packages;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.auth.*;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PackageBatchLeaseTest {
    @TempDir Path root;
    @Test
    void batchAuthorizationIsBoundToWindowSessionAndBatchAndExpiresAfterThirtyIdleMinutes() throws Exception {
        String id = UUID.randomUUID().toString(), node = UUID.randomUUID().toString(), password = "fixture-second-only";
        PackageBatchService store = new PackageBatchService(root);
        store.create(id, "WAR", "test.war", 3, Collections.singletonList(new PackageBatchService.Target(node, "fixture", "127.0.0.1")));
        CenterAdministrator admin = CenterAdministrator.openVault(root.resolve("settings.vault"), new ToolkitConfig());
        admin.setup(admin.setupCode(), "fixture", "fixture-login-only", password);
        Session first = admin.sessions().login("fixture", "fixture-login-only").get();
        Session second = admin.sessions().login("fixture", "fixture-login-only").get();
        AtomicLong time = new AtomicLong();
        try (CenterPackageRoutes routes = new CenterPackageRoutes(root, new CenterNodeRegistry(root.resolve("registry.json"), null),
                null, admin, time::get)) {
            String path = "batches/" + id + "/action";
            ObjectNode body = new ObjectMapper().createObjectNode().put("nodeId", node).put("windowId", "window").put("command",
                    "END").put("password", password);
            routes.serve("POST", path, first, body, null);
            body.remove("password");
            time.set(TimeUnit.MINUTES.toNanos(29));
            routes.serve("POST", path, first, body, null);
            assertThrows(IllegalArgumentException.class, () -> routes.serve("POST", path, second, body, null));
            body.put("windowId", "different");
            assertThrows(IllegalArgumentException.class, () -> routes.serve("POST", path, first, body, null));
            body.put("windowId", "window");
            time.set(TimeUnit.MINUTES.toNanos(59));
            assertThrows(IllegalArgumentException.class, () -> routes.serve("POST", path, first, body, null));
            body.put("password", password);
            routes.serve("POST", path, first, body, null);
            String other = UUID.randomUUID().toString();
            store.create(other, "WAR", "other.war", 2, Collections.singletonList(new PackageBatchService.Target(node, "fixture",
                    "127.0.0.1")));
            body.remove("password");
            assertThrows(IllegalArgumentException.class, () -> routes.serve("POST", "batches/" + other + "/action", first, body, null));
        }
    }

}
