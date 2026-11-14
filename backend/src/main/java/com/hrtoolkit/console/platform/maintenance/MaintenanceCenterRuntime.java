package com.hrtoolkit.console.platform.maintenance;

import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.center.CenterRuntime;
import com.hrtoolkit.console.platform.center.CenterRoutes;
import com.hrtoolkit.console.platform.center.MaintenanceBrowserRoutes;
import com.hrtoolkit.console.platform.registration.NodeRegistrationService;
import com.hrtoolkit.console.platform.store.MaintenanceDatabase;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.BackupDownloadBroker;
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
    private final BackupDownloadBroker downloads;
    private final SqlObservationEndpoint observations;
    private final CenterSqlObservations observationSessions;

    private MaintenanceCenterRuntime(CenterRuntime center, MaintenanceQueueRetirement queue,
                                     String generation, AtomicBoolean closing, BackupDownloadBroker downloads,
                                     SqlObservationEndpoint observations, CenterSqlObservations observationSessions) {
        this.center = center;
        this.queue = queue;
        this.generation = generation;
        this.closing = closing;
        this.downloads = downloads;
        this.observations = observations;
        this.observationSessions = observationSessions;
    }

    public static MaintenanceCenterRuntime start(Path work, InetSocketAddress browser, InetSocketAddress machine,
                                      String basePath, BooleanSupplier windowOpen, Runnable acceptedActivity) throws Exception {
        Objects.requireNonNull(windowOpen, "windowOpen");
        Objects.requireNonNull(acceptedActivity, "acceptedActivity");
        MaintenancePackageStore packages = MaintenancePackageStore.openPrivate(work.resolve("source-packages"));
        String generation = UUID.randomUUID().toString();
        AtomicBoolean closing = new AtomicBoolean();
        BooleanSupplier admissionOpen = () -> !closing.get() && windowOpen.getAsBoolean();
        AtomicReference<CenterSqlObservations> observationSessions = new AtomicReference<>();
        AtomicReference<MaintenanceQueueRetirement> retirement = new AtomicReference<>();
        BackupDownloadBroker downloads = new BackupDownloadBroker();
        SqlObservationEndpoint observations = new SqlObservationEndpoint(admissionOpen, System::nanoTime);
        CenterRuntime center = CenterRuntime.startMaintenance(work, browser, machine, basePath, new CenterRuntime.Assembly() {
            private MachineControlServer machineServer;

            @Override public ToolkitDatabase openDatabase(Path directory) throws IOException, SQLException {
                return MaintenanceDatabase.open(directory);
            }

            @Override public CenterRoutes.BrowserExtension createBrowserExtension(ToolkitDatabase database,
                    AccountService accounts, JdbcAccountRepository repository) {
                MaintenanceQueueRetirement queue = new MaintenanceQueueRetirement(accounts, repository);
                queue.retirePrior(generation);
                retirement.set(queue);
                CenterSqlObservations sessions = new CenterSqlObservations(database, machineServer, observations);
                observationSessions.set(sessions);
                return new MaintenanceBrowserRoutes(database, accounts, repository, admissionOpen, acceptedActivity, generation, downloads, packages,
                        sessions);
            }

            @Override public MachineControlServer createMachine(TlsIdentity identity, NodeRegistrationService registration,
                                                               NodeProbeBroker probes, ToolkitDatabase database,
                                                               AccountService accounts, JdbcAccountRepository repository) {
                MaintenanceOfferEndpoint offers = new MaintenanceOfferEndpoint(
                        new MaintenanceClaimStore(database, generation), admissionOpen, downloads, packages);
                MaintenanceResultEndpoint result = new MaintenanceResultEndpoint(new MaintenanceResultStore(accounts, repository));
                MachineControlServer server = new MachineControlServer(identity, registration, probes, offers, result, admissionOpen);
                server.enableBackupStream(downloads::receive);
                server.enableObservationEndpoint(observations);
                machineServer = server;
                return server;
            }
        });
        return new MaintenanceCenterRuntime(center, Objects.requireNonNull(retirement.get(), "queue"), generation, closing, downloads, observations, observationSessions.get());
    }

    public String machineFingerprint() throws java.security.GeneralSecurityException {
        return center.machineFingerprint();
    }

    public void closeBrowser() {
        observations.close();
        downloads.close();
        center.closeBrowser();
    }

    public int retireExpiredOffers() {
        observations.expire();
        observationSessions.retireUnauthorized();
        return queue.retireExpiredOffers(generation);
    }

    @Override public void close() throws Exception {
        if (!closing.compareAndSet(false, true)) return;
        try (CenterRuntime ignored = center) {
            closeBrowser();
            queue.retireCurrent(generation);
        }
    }

}
