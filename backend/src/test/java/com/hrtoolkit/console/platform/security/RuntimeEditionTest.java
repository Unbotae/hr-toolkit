package com.hrtoolkit.console.platform.security;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.*;

class RuntimeEditionTest {
    @Test void regularContainsOnlyServerStatusAndLogReads() {
        assertThat(RuntimeEdition.REGULAR.features()).containsExactlyInAnyOrder("host.read", "metrics.read", "logs.read");
        assertThatThrownBy(() -> RuntimeEdition.REGULAR.requireFeatures(Arrays.asList("logs.read", "db.update")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuntimeEdition.REGULAR.features().add("db.update"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
    @Test void maintenanceSupportsSixModulesButNeverGenericTerminalsOrFileAccess() {
        assertThat(RuntimeEdition.MAINTENANCE.features()).contains("db.debug", "db.relations", "db.update",
                "package.frontend", "package.war", "package.interface", "db.backup.mode", "db.backup.schedule", "tomcat.control");
        for (String feature : Arrays.asList("shell.open", "db.terminal", "file.browse", "file.write", "logs.cleanup.app", "unknown")) {
            assertThatThrownBy(() -> RuntimeEdition.MAINTENANCE.requireFeatures(Arrays.asList(feature)))
                    .as(feature).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void editionIsExplicitAndInvalidInputDoesNotFallBackToMaintenance() {
        assertThat(RuntimeEdition.parse("regular")).isEqualTo(RuntimeEdition.REGULAR);
        assertThat(RuntimeEdition.parse("maintenance")).isEqualTo(RuntimeEdition.MAINTENANCE);
        for (String invalid : new String[]{null, "", "legacy", "other", "maintenance,regular"})
            assertThatThrownBy(() -> RuntimeEdition.parse(invalid)).isInstanceOf(IllegalArgumentException.class);
    }
}
