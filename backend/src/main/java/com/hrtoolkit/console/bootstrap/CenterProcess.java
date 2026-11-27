package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.auth.SessionService;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.platform.http.CenterHttpServer;
import com.hrtoolkit.console.platform.transport.CenterNodeRegistry;
import com.hrtoolkit.console.platform.transport.NodeEnrollmentClient;
import com.hrtoolkit.console.platform.transport.PeerIdentity;

import javax.net.ssl.SSLContext;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

final class CenterProcess {
    private CenterProcess() {
    }

    static void run(RuntimeOptions options) throws Exception {
        SSLContext browserTls = options.getHttpsKeystore() == null ? null
                : CenterBrowserTls.load(options.getHttpsKeystore(), options.getHttpsPasswordFile());
        ToolkitConfig settings = new YamlConfigStore(options.getConfigPath()).load();
        String username = settings.getLogin().getUsername();
        String password = settings.getLogin().getPassword();
        if (username == null || username.trim().isEmpty() || password == null || password.trim().isEmpty()
                || "admin".equals(password)) {
            throw new IllegalArgumentException("请先在主控配置中设置登录账户和自定义密码");
        }
        String instance = UUID.fromString(settings.getInstanceId()).toString();
        SessionService sessions = new SessionService(username, password,
                Duration.ofMinutes(Math.max(1, settings.getSessionIdleMinutes())), Instant::now);
        Path channel = options.getWorkDir().resolve("machine-channel");
        PeerIdentity identity = PeerIdentity.loadOrCreate(channel);
        NodeEnrollmentClient client = new NodeEnrollmentClient(identity);
        CenterNodeRegistry registry = new CenterNodeRegistry(channel.resolve("center-nodes.json"), client);
        InetSocketAddress address = new InetSocketAddress(options.getHost(), options.getPort());
        CountDownLatch finished = new CountDownLatch(1);
        try (CenterHttpServer center = new CenterHttpServer(address, options.getBasePath(), instance,
                sessions, registry, client, browserTls)) {
            int port = center.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                center.close();
                finished.countDown();
            }, "hr-toolkit-center-shutdown"));
            String scheme = browserTls == null ? "http" : "https";
            System.out.println("HR 实施工具箱主控已启动 " + options.getHost() + ":" + port + options.getBasePath()
                    + " (" + scheme + ")");
            finished.await();
        }
    }
}
