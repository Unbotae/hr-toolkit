package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.database.debug.SqlDebugService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Local connection details for observing one Dameng business account. */
final class MaintenanceSqlObservationTarget {
    private final String endpoint;
    private final String observedUsername;
    private final String username;
    private final String password;

    MaintenanceSqlObservationTarget(String endpoint, String observedUsername, String username, String password) {
        this.endpoint = endpoint;
        this.observedUsername = observedUsername;
        this.username = username;
        this.password = password;
    }

    SqlDebugService open(BooleanSupplier eligible) {
        Objects.requireNonNull(eligible, "eligible");
        ToolkitConfig config = new ToolkitConfig();
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        database.setType("dm");
        database.setUsername(observedUsername);
        database.setDatabase(observedUsername);
        SqlDebugService service = new SqlDebugService(config,
                ignored -> MaintenanceRelationDrivers.openDamengObservation(endpoint, username, password, eligible));
        service.setAvailability(eligible);
        return service;
    }
}
