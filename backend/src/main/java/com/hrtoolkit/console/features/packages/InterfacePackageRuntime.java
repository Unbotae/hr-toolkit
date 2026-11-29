package com.hrtoolkit.console.features.packages;

import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.nio.file.Path;

public interface InterfacePackageRuntime {
    Status status(ToolkitConfig.InterfacePackage config);
    void stop(ToolkitConfig.InterfacePackage config, LineListener listener) throws Exception;
    default void validateStartup(ToolkitConfig.InterfacePackage config) { }
    void start(ToolkitConfig.InterfacePackage config, Path workingDirectory, LineListener listener) throws Exception;
    interface LineListener { void onLine(String line); }
    final class Status {
        private final boolean running, portListening, healthy;
        private final String detail;
        public Status(boolean running, boolean portListening, boolean healthy, String detail) {
            this.running=running;this.portListening=portListening;this.healthy=healthy;this.detail=detail;
        }
        public boolean isRunning(){return running;} public boolean isPortListening(){return portListening;}
        public boolean isHealthy(){return healthy;} public String getDetail(){return detail;}
    }
}
