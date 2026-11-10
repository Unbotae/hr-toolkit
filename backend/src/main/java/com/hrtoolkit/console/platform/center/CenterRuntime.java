package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.registration.*;
import com.hrtoolkit.console.platform.transport.MachineControlServer;
import com.hrtoolkit.console.platform.transport.TlsIdentity;
import com.hrtoolkit.console.platform.transport.NodeProbeBroker;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.*;
import com.hrtoolkit.console.platform.security.RuntimeEdition;

/** Composition root for the control plane. Deliberately constructs no business executor. */
public final class CenterRuntime implements AutoCloseable {
    private ToolkitDatabase database;
    private CenterHttpServer browser;
    private MachineControlServer machine;
    private TlsIdentity identity;
    private NodeProbeBroker probes;
    private ScheduledExecutorService housekeeping;
    private final CountDownLatch closed = new CountDownLatch(1);
    private boolean closing;

    private CenterRuntime() { }

    public static CenterRuntime start(Path work, InetSocketAddress browserAddress,
                                      InetSocketAddress machineAddress) throws Exception {
        return start(work, browserAddress, machineAddress, "");
    }

    public static CenterRuntime start(Path work, InetSocketAddress browserAddress,
                                      InetSocketAddress machineAddress, String basePath) throws Exception {
        return start(work,browserAddress,machineAddress,basePath,RuntimeEdition.REGULAR);
    }

    public static CenterRuntime start(Path work, InetSocketAddress browserAddress,
                                      InetSocketAddress machineAddress, String basePath, RuntimeEdition edition) throws Exception {
        java.util.Objects.requireNonNull(edition,"edition");
        CenterRuntime runtime = new CenterRuntime();
        try {
            runtime.database = new ToolkitDatabase(work.resolve("data"));
            // The control plane has no terminal sessions to disconnect.
            AccountService accounts = new AccountService(new JdbcAccountRepository(runtime.database),
                    new SecretHasher(), accountId -> { });
            CenterBootstrap bootstrap = new CenterBootstrap(runtime.database, accounts, work);
            bootstrap.initialize();
            CenterSessionService sessions = CenterSessionService.accountBacked(accounts, Duration.ofMinutes(30), Instant::now);
            NodeRegistrationService registration = new NodeRegistrationService(runtime.database);
            runtime.identity = TlsIdentity.loadOrCreate(work.resolve("machine-identity"));
            runtime.probes = new NodeProbeBroker(System::nanoTime);
            runtime.machine = new MachineControlServer(runtime.identity, registration, runtime.probes);
            runtime.browser = new CenterHttpServer(accounts, sessions,
                    new CenterStaticAssets(CenterRuntime.class.getClassLoader(), "web"), () -> {
                        List<CenterNodeDirectory.Node> nodes = new ArrayList<>();
                        try {
                            for (NodeInventoryEntry item : registration.listInventory()) {
                                if (item.getLifecycle() != NodeLifecycle.REVOKED)
                                    nodes.add(new CenterNodeDirectory.Node(item.getNodeId(), item.getName()));
                            }
                        } catch (java.sql.SQLException failure) { throw new IllegalStateException("Node inventory unavailable"); }
                        return nodes;
                    }, basePath, new CenterNodeManagement(accounts, registration, runtime.identity.fingerprint()),
                    registration, new CenterHostProbes(accounts, registration, runtime.probes, Instant::now),edition);
            runtime.browser.start(browserAddress);
            runtime.machine.start(machineAddress);
            runtime.housekeeping = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "center-session-expiry"); thread.setDaemon(true); return thread;
            });
            runtime.housekeeping.scheduleWithFixedDelay(() -> {
                sessions.expireIdle();
                try { bootstrap.removeConsumedCredentials(); }
                catch (Exception failure) {
                    org.slf4j.LoggerFactory.getLogger(CenterRuntime.class).warn("Bootstrap credential cleanup failed; retrying next cycle");
                }
            }, 1, 10, TimeUnit.SECONDS);
            runtime.housekeeping.scheduleWithFixedDelay(runtime.probes::expire, 1, 1, TimeUnit.SECONDS);
            return runtime;
        } catch (Exception | Error failure) {
            try { runtime.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public int browserPort() { return browser.port(); }
    public int machinePort() { return machine.port(); }
    public String machineFingerprint() throws java.security.GeneralSecurityException { return identity.fingerprint(); }
    public void awaitClose() throws InterruptedException { closed.await(); }

    @Override public synchronized void close() throws Exception {
        if (closing) return;
        closing = true;
        Exception failure = null;
        if (housekeeping != null) housekeeping.shutdownNow();
        for (AutoCloseable resource : new AutoCloseable[]{machine, probes, browser, database}) {
            if (resource != null) try { resource.close(); }
            catch (Exception exception) { if (failure == null) failure = exception; else failure.addSuppressed(exception); }
        }
        closed.countDown();
        if (failure != null) throw failure;
    }
}
