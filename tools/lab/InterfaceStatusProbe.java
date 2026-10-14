import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.features.packages.LinuxInterfacePackageRuntime;
import com.hrtoolkit.console.features.packages.InterfacePackageRuntime;

public final class InterfaceStatusProbe {
    public static void main(String[] args) throws Exception {
        ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
        config.setJarPath("/opt/hr3/interface/never-started-acceptance.jar");
        LinuxInterfacePackageRuntime runtime = new LinuxInterfacePackageRuntime();
        InterfacePackageRuntime.Status status = runtime.status(config);
        if (status.isRunning()) throw new AssertionError("Nonexistent interface is incorrectly running");
        runtime.stop(config, System.out::println);
        System.out.println("PASS absent interface is stopped and stop is harmless");
    }
}
