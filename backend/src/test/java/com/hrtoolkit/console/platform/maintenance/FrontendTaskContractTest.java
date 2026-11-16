package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.util.Collections;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FrontendTaskContractTest {
    private static final String DIGEST = String.join("", Collections.nCopies(64, "a"));

    @Test void dispatchCarriesAnImmutableCanonicalPackageIdentity() {
        ObjectNode source = JsonNodeFactory.instance.objectNode().put("sizeBytes", 4096).put("sha256", DIGEST);
        MaintenanceTaskRequest request = request(source);
        source.put("sizeBytes", 1);
        assertThat(Operation.FRONTEND_PUBLISH.hasParameters()).isTrue();
        assertThat(request.getUpdate().toString()).isEqualTo("{\"sha256\":\"" + DIGEST + "\",\"sizeBytes\":4096}");
        assertThat(request.digest()).isNotEqualTo(request(source).digest());
        MaintenanceDispatch dispatch = new MaintenanceDispatch(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "executor", 2, "web", "resource", Operation.FRONTEND_PUBLISH, UUID.randomUUID().toString(),
                1, DIGEST, request.getUpdate());
        assertThat(dispatch.withContinuousLease(1).getUpdate()).isEqualTo(request.getUpdate());
    }

    @Test void rejectsUnboundPackagesAndAdditionalFileSelectors() {
        assertThatThrownBy(() -> request(null)).isInstanceOf(IllegalArgumentException.class);
        ObjectNode source = JsonNodeFactory.instance.objectNode().put("sha256", DIGEST).put("sizeBytes", 10);
        assertThatThrownBy(() -> request(source.deepCopy().put("path", "local.zip"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(source.deepCopy().put("sizeBytes", 0))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(source.deepCopy().put("sha256", "invalid"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void onlyWarCanRequestRedisCleanupAndCannotSupplyItsOwnEndpoint() {
        ObjectNode source = JsonNodeFactory.instance.objectNode().put("sha256", DIGEST).put("sizeBytes", 10L);
        ObjectNode cleanup = source.deepCopy().put("clearRedis", true);
        assertThat(MaintenanceTaskRequest.canonicalUpdate(Operation.WAR_PUBLISH, cleanup)).isEqualTo(cleanup);
        assertThat(MaintenanceTaskRequest.canonicalUpdate(Operation.WAR_PUBLISH,
                source.deepCopy().put("clearRedis", false))).isEqualTo(source);
        assertThatThrownBy(() -> MaintenanceTaskRequest.canonicalUpdate(Operation.INTERFACE_PUBLISH, cleanup))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaintenanceTaskRequest.canonicalUpdate(Operation.WAR_PUBLISH,
                cleanup.deepCopy().put("redisHost", "127.0.0.1"))).isInstanceOf(IllegalArgumentException.class);
    }

    private static MaintenanceTaskRequest request(ObjectNode source) {
        return new MaintenanceTaskRequest("entry", "site", 1, "request", Operation.FRONTEND_PUBLISH, source);
    }
}
