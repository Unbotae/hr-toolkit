package com.hrtoolkit.console.features.database.terminal;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmbeddedDatabaseTerminalRuntimeTest {
    @Test
    void mapsOnlySupportedDatabaseDrivers() {
        assertThat(EmbeddedDatabaseTerminalRuntime.driverResource("DM")).contains("dmjdbc.jar");
        assertThat(EmbeddedDatabaseTerminalRuntime.driverResource("mysql")).contains("mysql-connector.jar");
        assertThatThrownBy(() -> EmbeddedDatabaseTerminalRuntime.driverResource("oracle"))
                .hasMessageContaining("DM").hasMessageContaining("MySQL");
    }
}
