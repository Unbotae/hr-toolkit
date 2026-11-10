package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.bootstrap.NodeRuntime;
import java.nio.file.Paths;

/** Test process harness; collector and runtime are the real production implementations. */
public final class NodeRuntimeChild {
    public static void main(String[] args) throws Exception {
        try (NodeRuntime runtime = NodeRuntime.start(Paths.get(args[0]), com.hrtoolkit.console.platform.security.RuntimeEdition.REGULAR,
                args.length > 1 ? Paths.get(args[1]) : null)) {
            System.out.println("NODE_RUNTIME_READY pid=" + java.lang.management.ManagementFactory.getRuntimeMXBean().getName()
                    + " marker=" + System.getProperty("user.name"));
            while (System.in.read() != -1) { }
        } catch (Exception failure) {
            System.err.println("Node child startup or shutdown failed");
            System.exit(1);
        }
    }
}
