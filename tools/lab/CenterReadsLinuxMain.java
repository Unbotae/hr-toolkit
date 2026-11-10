package com.hrtoolkit.console.platform.center;

import java.nio.file.*;

/** Offline runner for the production center/HTTP/two-node subprocess integration on a non-root Linux account. */
public final class CenterReadsLinuxMain {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !System.getProperty("os.name").equals("Linux") || System.getProperty("user.name").equals("root"))
            throw new IllegalArgumentException("Use the isolated Linux non-root acceptance directory");
        CenterNodeRuntimeHttpTest test = new CenterNodeRuntimeHttpTest();
        test.root = Files.createTempDirectory(Paths.get(args[0]), "http-read-");
        test.browserEnrollmentAndTwoProductionNodeProcessesReturnOnlyTheirOwnSamples();
        System.out.println("CENTER_NODE_HTTP_ACCEPTED real center browser HTTP, pinned TLS, two actual NodeRuntime subprocesses, scoped log bytes and metrics; non-root; all owned processes exited");
    }
}
