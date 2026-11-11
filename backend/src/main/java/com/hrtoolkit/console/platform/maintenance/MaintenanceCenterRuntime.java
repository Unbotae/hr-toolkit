package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.center.CenterRuntime;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.MachineControlServer;
import com.hrtoolkit.console.platform.transport.NodeProbeBroker;
import com.hrtoolkit.console.platform.transport.TlsIdentity;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Composition root for the maintenance center and its fixed machine endpoints. */
public final class MaintenanceCenterRuntime {
    private MaintenanceCenterRuntime() { }

    public static CenterRuntime start(Path work, InetSocketAddress browser, InetSocketAddress machine,
                                      String basePath, BooleanSupplier windowOpen) throws Exception {
        Objects.requireNonNull(windowOpen, "windowOpen");
        return CenterRuntime.startMaintenance(work, browser, machine, basePath, new CenterRuntime.Assembly() {
            @Override public ToolkitDatabase openDatabase(Path directory) throws IOException, SQLException {
                return MaintenanceDatabase.open(directory);
            }

            @Override public MachineControlServer createMachine(TlsIdentity identity, NodeRegistrationService registration,
                                                               NodeProbeBroker probes, ToolkitDatabase database,
                                                               AccountService accounts, JdbcAccountRepository repository) {
                MaintenanceClaimEndpoint claim = new MaintenanceClaimEndpoint(new MaintenanceClaimStore(database));
                MaintenanceResultEndpoint result = new MaintenanceResultEndpoint(new MaintenanceResultStore(accounts, repository));
                return new MachineControlServer(identity, registration, probes, gatedClaim(claim, windowOpen), result, windowOpen);
            }
        });
    }

    private static MachineControlServer.LeasedEndpoint gatedClaim(MaintenanceClaimEndpoint claim,
                                                                   BooleanSupplier windowOpen) {
        return new MachineControlServer.LeasedEndpoint() {
            @Override public String path() {
                return claim.path();
            }

            @Override public JsonNode poll(String nodeId, String centerEpoch, BooleanSupplier leaseCurrent)
                    throws SQLException {
                if (!windowOpen.getAsBoolean()) return NullNode.getInstance();
                return claim.poll(nodeId, centerEpoch, () -> windowOpen.getAsBoolean() && leaseCurrent.getAsBoolean());
            }
        };
    }
}
