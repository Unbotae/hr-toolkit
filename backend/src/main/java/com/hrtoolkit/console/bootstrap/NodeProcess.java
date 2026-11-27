package com.hrtoolkit.console.bootstrap;

import com.hrtoolkit.console.platform.transport.NodeEnrollmentServer;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;

final class NodeProcess {
    private NodeProcess() {
    }

    static void run(RuntimeOptions options) throws Exception {
        Path identityDirectory = options.getWorkDir().resolve("machine-channel");
        if (options.getRole() == RuntimeOptions.Role.NODE_RESET) {
            NodeEnrollmentServer.resetBinding(identityDirectory);
            System.out.println("节点已解除原主控绑定，重新启动生成新登记码。");
            return;
        }
        try (NodeEnrollmentServer node = NodeEnrollmentServer.open(
                new InetSocketAddress(options.getHost(), options.getPort()), identityDirectory, Clock.systemUTC())) {
            Runtime.getRuntime().addShutdownHook(new Thread(node::close, "hr-toolkit-node-shutdown"));
            System.out.println("HR 实施工具箱节点已启动 " + node.address());
            node.registrationCode().ifPresent(code -> System.out.println("首次登记码（20 分钟内有效） " + code));
            node.awaitClose();
        }
    }
}
