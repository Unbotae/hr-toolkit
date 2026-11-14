package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.features.database.debug.SqlDebugService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.nodes.NodeLeaseCoordinator;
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

    SqlDebugService open(NodeLeaseCoordinator coordinator, NodeLeaseCoordinator.Lease lease,
                         BooleanSupplier windowOpen) {
        Objects.requireNonNull(coordinator, "coordinator");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(windowOpen, "windowOpen");
        BooleanSupplier eligible = () -> windowOpen.getAsBoolean() && coordinator.isActive(lease);
        if (!eligible.getAsBoolean()) throw new IllegalStateException("SQL observation lease is unavailable");
        ToolkitConfig config = new ToolkitConfig();
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        database.setType("dm");
        database.setUsername(observedUsername);
        database.setDatabase(observedUsername);
        return new SqlDebugService(config,
                ignored -> MaintenanceRelationDrivers.openDamengObservation(endpoint, username, password, eligible),
                eligible);
    }
}
