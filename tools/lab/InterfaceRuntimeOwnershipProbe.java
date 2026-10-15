package com.hrtoolkit.console.features.packages;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

public final class InterfaceRuntimeOwnershipProbe {
    public static void main(String[] args) throws Exception {
        if (!"appuser".equals(System.getProperty("user.name"))) throw new IllegalStateException("Isolated appuser only");
        ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
        config.setJarPath("/opt/hr3/interface/longshine-api-1.0.4.jar");
        config.setPort(19095);
        LinuxInterfacePackageRuntime runtime = new LinuxInterfacePackageRuntime();
        InterfacePackageRuntime.Status own = runtime.status(config);
        require(own.isRunning() && own.isPortListening(), "Target interface must own port 19095");
        System.out.println("PASS NATIVE_APPUSER_TARGET_OWNS_19095");
        config.setPort(8080);
        InterfacePackageRuntime.Status foreign = runtime.status(config);
        require(foreign.isRunning() && !foreign.isPortListening(), "Tomcat port must not prove interface readiness");
        System.out.println("PASS NATIVE_FOREIGN_TOMCAT_LISTENER_NOT_ACCEPTED");
        config.setPort(null);
        config.setStartCommand("exit 79");
        try {
            runtime.start(config, Paths.get("/opt/hr3/interface"), line -> { });
            throw new IllegalStateException("Missing port was accepted");
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains("端口"), "Unexpected missing-port failure");
        }
        System.out.println("PASS NATIVE_MISSING_PORT_FAILS_BEFORE_COMMAND");
        Process command = new ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start();
        long started = System.nanoTime();
        try {
            LinuxInterfacePackageRuntime.command(command, 1500);
            throw new IllegalStateException("Silent foreground command did not time out");
        } catch (IllegalStateException expected) {
            require(expected.getMessage().contains("超时"), "Unexpected command failure");
            require(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 10000, "Output read was unbounded");
            require(command.waitFor(5, TimeUnit.SECONDS), "Own command did not terminate");
        } finally {
            if (command.isAlive()) command.destroyForcibly();
        }
        System.out.println("PASS NATIVE_SILENT_COMMAND_TIMEOUT_AND_OWN_PROCESS_CLEANUP");
    }

    private static void require(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }
}
