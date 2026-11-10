package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.security.RuntimeEdition;
import org.junit.jupiter.api.Test;
import java.nio.file.Paths;
import static org.assertj.core.api.Assertions.*;

class SecurityRuntimeOptionsTest {
    @Test void defaultsToRegularAndSeparatesMaintenanceStateAndConfiguration() {
        RuntimeOptions regular=RuntimeOptions.parse(new String[0],Paths.get("."));
        RuntimeOptions maintenance=RuntimeOptions.parse(new String[]{"--edition=maintenance"},Paths.get("."));
        assertThat(regular.getEdition()).isEqualTo(RuntimeEdition.REGULAR);
        assertThat(maintenance.getEdition()).isEqualTo(RuntimeEdition.MAINTENANCE);
        assertThat(regular.getWorkDir()).isNotEqualTo(maintenance.getWorkDir());
        assertThat(regular.getConfigPath()).isNotEqualTo(maintenance.getConfigPath());
    }
    @Test void legacyUnknownAndAmbiguousOptionsAreRejectedBeforeAnyListenerStarts() {
        for (String[] args : new String[][]{{"--role=legacy"},{"--edition=unknown"},
                {"--edition=regular","--edition=maintenance"},{"--role=center","--role=node"}})
            assertThatThrownBy(() -> RuntimeOptions.parse(args,Paths.get("."))).isInstanceOf(IllegalArgumentException.class);
    }
}
