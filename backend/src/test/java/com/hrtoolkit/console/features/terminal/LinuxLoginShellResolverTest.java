package com.hrtoolkit.console.features.terminal;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LinuxLoginShellResolverTest {
    @Test
    void usesEffectiveNotRealUidOrInheritedIdentityAndLoadsInteractiveLoginShell() throws Exception {
        FakeSystem system = system("/bin/zsh");
        Map<String, String> inherited = new HashMap<String, String>();
        inherited.put("SHELL", "/tmp/untrusted");
        inherited.put("HOME", "/root");
        inherited.put("USER", "root");
        inherited.put("LOGNAME", "root");
        inherited.put("PATH", "/opt/jdk/bin:/usr/bin:/bin");
        inherited.put("LANG", "zh_CN.UTF-8");

        LinuxLoginShellResolver.Launch launch = new LinuxLoginShellResolver(system)
                .resolve(inherited, Paths.get("/toolkit/work"));

        assertThat(launch.command).containsExactly("/bin/zsh", "-i", "-l");
        assertThat(launch.directory).isEqualTo("/home/operator");
        assertThat(launch.environment).containsEntry("HOME", "/home/operator")
                .containsEntry("USER", "operator").containsEntry("LOGNAME", "operator")
                .containsEntry("SHELL", "/bin/zsh").containsEntry("LANG", "zh_CN.UTF-8")
                .containsEntry("PATH", "/opt/jdk/bin:/usr/bin:/bin");
        assertThat(inherited).containsEntry("HOME", "/root");
    }

    @Test
    void usesNssAccountForTheVerifiedUidAndRejectsMismatchedLookup() throws Exception {
        FakeSystem system = system("/bin/sh");
        system.nss = "directory-user:x:1001:1001::/srv/home:/bin/fish\n";
        system.executables.add("/bin/fish");
        system.directories.add("/srv/home");
        assertThat(resolve(system).command).containsExactly("/bin/fish", "-i", "-l");
        system.nss = "root:x:0:0::/root:/bin/bash\n";
        assertThat(resolve(system).environment).containsEntry("USER", "operator");
    }

    @Test
    void refusesDisabledRelativeOrMissingConfiguredShellAndUsesKnownFallbacks() throws Exception {
        for (String invalid : Arrays.asList("/usr/sbin/nologin", "/bin/false", "bash", "/missing/shell", "")) {
            FakeSystem system = system(invalid);
            system.executables.remove("/missing/shell");
            assertThat(resolve(system).command).containsExactly("/bin/bash", "-i", "-l");
            system.executables.remove("/bin/bash");
            assertThat(resolve(system).command).containsExactly("/bin/sh", "-i", "-l");
        }
    }

    @Test
    void keepsAccountHomeWithFallbackShellButUsesWorkDirectoryWhenHomeIsUnavailable() throws Exception {
        FakeSystem system = system("/bin/false");
        LinuxLoginShellResolver.Launch launch = resolve(system);
        assertThat(launch.directory).isEqualTo("/home/operator");
        assertThat(launch.environment).containsEntry("HOME", "/home/operator").containsEntry("SHELL", "/bin/bash");
        system.directories.remove("/home/operator");
        launch = resolve(system);
        assertThat(launch.directory).isEqualTo(Paths.get("/toolkit/work").toAbsolutePath().normalize().toString());
        assertThat(launch.environment).containsEntry("HOME", "/home/operator");
    }

    @Test
    void unknownIdentityDoesNotBorrowRootOrEnvironmentIdentity() throws Exception {
        FakeSystem system = system("/bin/zsh");
        system.files.put("/proc/self/status", "Name:\tjava\n");
        Map<String, String> inherited = new HashMap<String, String>();
        inherited.put("HOME", "/root"); inherited.put("USER", "root"); inherited.put("LOGNAME", "root");
        LinuxLoginShellResolver.Launch launch = new LinuxLoginShellResolver(system)
                .resolve(inherited, Paths.get("/toolkit/work"));
        assertThat(launch.command).containsExactly("/bin/bash", "-i", "-l");
        assertThat(launch.environment).containsEntry("HOME", Paths.get("/toolkit/work").toAbsolutePath().normalize().toString())
                .doesNotContainKeys("USER", "LOGNAME");
    }

    @Test
    void cshLoginFlagMustBeTheOnlyFlagAndMissingAllShellsFailsClearly() throws Exception {
        FakeSystem system = system("/bin/tcsh");
        assertThat(resolve(system).command).containsExactly("/bin/tcsh", "-l");
        system.executables.clear();
        assertThatThrownBy(() -> resolve(system)).hasMessageContaining("Shell");
    }

    private LinuxLoginShellResolver.Launch resolve(FakeSystem system) throws Exception {
        return new LinuxLoginShellResolver(system).resolve(new HashMap<String, String>(), Paths.get("/toolkit/work"));
    }

    private FakeSystem system(String shell) {
        FakeSystem system = new FakeSystem();
        system.files.put("/proc/self/status", "Name:\tjava\nUid:\t0\t1001\t1001\t1001\n");
        system.files.put("/etc/passwd", "root:x:0:0::/root:/bin/bash\noperator:x:1001:1001::/home/operator:" + shell + "\n");
        system.executables.addAll(Arrays.asList("/bin/bash", "/bin/sh", shell));
        system.directories.addAll(Arrays.asList("/toolkit/work", "/home/operator"));
        return system;
    }

    private static final class FakeSystem implements LinuxLoginShellResolver.SystemAccess {
        final Map<String, String> files = new HashMap<String, String>();
        final Set<String> executables = new HashSet<String>();
        final Set<String> directories = new HashSet<String>();
        String nss;
        @Override public String read(String path) throws IOException {
            if (!files.containsKey(path)) throw new IOException("not available");
            return files.get(path);
        }
        @Override public String accountForUid(String uid) { return nss; }
        @Override public boolean executable(String path) { return executables.contains(path); }
        @Override public boolean directory(String path) { return directories.contains(path); }
    }
}
