package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.center.CenterRuntime;
import com.hrtoolkit.console.platform.center.CenterRoutes;
import com.hrtoolkit.console.platform.center.MaintenanceBrowserRoutes;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Composition root for the maintenance center and its fixed machine endpoints. */
public final class MaintenanceCenterRuntime implements AutoCloseable {
    private final CenterRuntime center;
    private final MaintenanceQueueRetirement queue;
    private final String generation;
    private final AtomicBoolean closing;

    private MaintenanceCenterRuntime(CenterRuntime center, MaintenanceQueueRetirement queue,
                                     String generation, AtomicBoolean closing) {
        this.center = center;
        this.queue = queue;
        this.generation = generation;
        this.closing = closing;
    }

    public static MaintenanceCenterRuntime start(Path work, InetSocketAddress browser, InetSocketAddress machine,
                                      String basePath, BooleanSupplier windowOpen, Runnable acceptedActivity) throws Exception {
        Objects.requireNonNull(windowOpen, "windowOpen");
        Objects.requireNonNull(acceptedActivity, "acceptedActivity");
        String generation = UUID.randomUUID().toString();
        AtomicBoolean closing = new AtomicBoolean();
        BooleanSupplier admissionOpen = () -> !closing.get() && windowOpen.getAsBoolean();
        AtomicReference<MaintenanceQueueRetirement> retirement = new AtomicReference<>();
        CenterRuntime center = CenterRuntime.startMaintenance(work, browser, machine, basePath, new CenterRuntime.Assembly() {
            @Override public ToolkitDatabase openDatabase(Path directory) throws IOException, SQLException {
                return MaintenanceDatabase.open(directory);
            }

            @Override public CenterRoutes.BrowserExtension createBrowserExtension(ToolkitDatabase database,
                    AccountService accounts, JdbcAccountRepository repository) {
                MaintenanceQueueRetirement queue = new MaintenanceQueueRetirement(accounts, repository);
                queue.retirePrior(generation);
                retirement.set(queue);
                return new MaintenanceBrowserRoutes(database, accounts, repository, admissionOpen, acceptedActivity, generation);
            }

            @Override public MachineControlServer createMachine(TlsIdentity identity, NodeRegistrationService registration,
                                                               NodeProbeBroker probes, ToolkitDatabase database,
                                                               AccountService accounts, JdbcAccountRepository repository) {
                MaintenanceClaimEndpoint claim = new MaintenanceClaimEndpoint(new MaintenanceClaimStore(database, generation));
                MaintenanceResultEndpoint result = new MaintenanceResultEndpoint(new MaintenanceResultStore(accounts, repository));
                return new MachineControlServer(identity, registration, probes, gatedClaim(claim, admissionOpen), result, admissionOpen);
            }
        });
        return new MaintenanceCenterRuntime(center, Objects.requireNonNull(retirement.get(), "queue"), generation, closing);
    }

    public String machineFingerprint() throws java.security.GeneralSecurityException {
        return center.machineFingerprint();
    }

    public void closeBrowser() {
        center.closeBrowser();
    }

    @Override public void close() throws Exception {
        if (!closing.compareAndSet(false, true)) return;
        try (CenterRuntime ignored = center) {
            center.closeBrowser();
            queue.retireCurrent(generation);
        }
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
