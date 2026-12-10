package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.auth.CenterAdministrator;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.platform.http.CenterHttpServer;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry;
import com.hrtoolkit.console.platform.transport.NodeEnrollmentClient;
import com.hrtoolkit.console.platform.transport.PeerIdentity;

import javax.net.ssl.SSLContext;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

final class CenterProcess {
    private CenterProcess() {
    }

    static void run(RuntimeOptions options) throws Exception {
        SSLContext browserTls = options.getHttpsKeystore() == null ? null
                : CenterBrowserTls.load(options.getHttpsKeystore(), options.getHttpsPasswordFile());
        Path configPath = options.getConfigPath();
        boolean standard = YamlConfigStore.isVault(configPath);
        if (standard) new com.hrtoolkit.console.platform.config.RuntimeLayout(configPath, options.getWorkDir()).initialize();
        if (standard && browserTls == null && "1".equals(System.getenv("HR_TOOLKIT_BROWSER_HTTPS"))) {
            browserTls = SiteBrowserTls.open(new com.hrtoolkit.console.platform.config.PrivateStore(configPath),
                    System.getenv("HR_TOOLKIT_PUBLIC_HOST"));
        }
        ToolkitConfig settings = Files.notExists(configPath, LinkOption.NOFOLLOW_LINKS)
                ? new ToolkitConfig() : new YamlConfigStore(configPath).load();
        if (settings.getInstanceId() == null) {
            settings.setInstanceId(UUID.nameUUIDFromBytes(options.getWorkDir().toString().getBytes(StandardCharsets.UTF_8)).toString());
        }
        CenterAdministrator administrator = standard ? CenterAdministrator.openVault(configPath, settings) : CenterAdministrator.open(options.getWorkDir(), settings);
        String instance = UUID.fromString(settings.getInstanceId()).toString();
        Path channel = options.getWorkDir().resolve("machine-channel");
        PeerIdentity identity = PeerIdentity.loadOrCreate(channel);
        NodeEnrollmentClient client = new NodeEnrollmentClient(identity);
        CenterNodeRegistry registry = new CenterNodeRegistry(channel.resolve(standard ? "center-nodes.vault" : "center-nodes.json"), client);
        InetSocketAddress address = new InetSocketAddress(options.getHost(), options.getPort());
        CountDownLatch finished = new CountDownLatch(1);
        try (CenterHttpServer center = new CenterHttpServer(address, options.getBasePath(), instance,
                administrator, registry, client, browserTls)) {
            if (standard) {
                center.databaseCoordinator(new com.hrtoolkit.console.features.database.CenterDatabaseCoordinator(channel.resolve("database-coordination.vault")));
                Path distribution = java.nio.file.Paths.get(CenterProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent();
                center.nodeInstaller(new com.hrtoolkit.console.platform.transport.NodeInstaller(registry, identity, distribution, channel));
            }
            center.packageRoutes(new com.hrtoolkit.console.features.packages.CenterPackageRoutes(
                    options.getWorkDir(),registry,client,administrator));
            int port = center.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                center.close();
                finished.countDown();
            }, "hr-toolkit-center-shutdown"));
            String scheme = browserTls == null ? "http" : "https";
            String setupCode = administrator.setupCode();
            if (setupCode != null) System.out.println("主控首次设置码 " + setupCode);
            System.out.println("HR 实施工具箱主控已启动 " + options.getHost() + ":" + port + options.getBasePath()
                    + " (" + scheme + ")");
            finished.await();
        }
    }
}
