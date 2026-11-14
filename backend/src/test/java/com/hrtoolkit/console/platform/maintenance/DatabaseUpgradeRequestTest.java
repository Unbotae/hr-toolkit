package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DatabaseUpgradeRequestTest {
    @Test
    void bindsSourceDateRangeAndModeToTheRequestDigest() {
        ObjectNode payload = payload();
        MaintenanceTaskRequest request = request(payload);
        assertThat(request.operation.getFeature()).isEqualTo("db.update");
        assertThat(request.operation.requiresScopeFingerprint()).isTrue();
        assertThat(request.getUpdate()).isEqualTo(payload);
        assertThat(request(payload.deepCopy().put("dryRun", false)).digest()).isNotEqualTo(request.digest());
        assertThat(request(payload.deepCopy().put("sizeBytes", 2)).digest()).isNotEqualTo(request.digest());
        assertThat(request(payload.deepCopy().put("begin", "2026-11-02 00:00:00")).digest())
                .isNotEqualTo(request.digest());
    }

    @Test
    void rejectsUntrustedPathsTargetsAndInvalidDates() {
        assertThatIllegalArgumentException().isThrownBy(() -> request(payload().put("path", "/tmp/upgrade.db")));
        assertThatIllegalArgumentException().isThrownBy(() -> request(payload().put("schema", "SC")));
        assertThatIllegalArgumentException().isThrownBy(() -> request(payload().put("begin", "2026-02-30 00:00:00")));
        assertThatIllegalArgumentException().isThrownBy(() -> request(payload().put("end", "2026-10-01 00:00:00")));
        assertThatIllegalArgumentException().isThrownBy(() -> request(payload().put("dryRun", "true")));
    }

    private static ObjectNode payload() {
        return JsonNodeFactory.instance.objectNode()
                .put("sha256", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
                .put("sizeBytes", 3L).put("begin", "2026-11-01 00:00:00")
                .put("end", "2026-11-14 00:00:00").put("dryRun", true);
    }

    private static MaintenanceTaskRequest request(ObjectNode payload) {
        return new MaintenanceTaskRequest("app-a", "database", 1, "test",
                MaintenanceTaskRequest.Operation.DATABASE_UPGRADE, payload);
    }
}
