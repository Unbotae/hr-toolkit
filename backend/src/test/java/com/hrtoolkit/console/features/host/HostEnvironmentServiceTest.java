package com.hrtoolkit.console.features.host;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

class HostEnvironmentServiceTest {
    @Test
    void collectsSystemHardwareJavaAndStableCommandReference() {
        HostEnvironmentService service = new HostEnvironmentService(new HostEnvironmentService.Source() {
            @Override
            public HostEnvironmentSnapshot.SystemInfo system() {
                return new HostEnvironmentSnapshot.SystemInfo(
                        "hr3", "openEuler", "22.03 LTS", "5.10.0", "aarch64",
                        Arrays.asList("10.0.0.8", "192.168.1.8"), "appuser", null);
            }

            @Override
            public HostEnvironmentSnapshot.HardwareInfo hardware() {
                return new HostEnvironmentSnapshot.HardwareInfo(
                        "Kunpeng-920", 8, 32L, Collections.singletonList(
                        new HostEnvironmentSnapshot.DiskInfo("/dev/vda1", "/", 100L, 40L)), null);
            }

            @Override
            public HostEnvironmentSnapshot.JavaInfo javaRuntime() {
                return new HostEnvironmentSnapshot.JavaInfo(
                        "1.8.0_412", "BiSheng", "/usr/lib/jvm/java-8", "OpenJDK 64-Bit Server VM",
                        "-Xms256m -Xmx1024m", null);
            }
        }, () -> Instant.parse("2026-09-26T08:30:00Z"));

        HostEnvironmentSnapshot snapshot = service.collect();

        assertThat(snapshot.getCollectedAt()).isEqualTo("2026-09-26T08:30:00Z");
        assertThat(snapshot.getSystem().getArchitecture()).isEqualTo("aarch64");
        assertThat(snapshot.getHardware().getCpuModel()).isEqualTo("Kunpeng-920");
        assertThat(snapshot.getJavaRuntime().getVersion()).isEqualTo("1.8.0_412");
        assertThat(snapshot.getCommands()).extracting(HostEnvironmentSnapshot.CommandReference::getCommand)
                .contains("cat /etc/os-release", "uname -srmo", "java -version");
        assertThat(snapshot.getCommands()).allSatisfy(command -> assertThat(command.getComment()).startsWith("# "));
    }

    @Test
    void preservesOtherSectionsWhenOneCollectorFails() {
        HostEnvironmentService service = new HostEnvironmentService(new HostEnvironmentService.Source() {
            @Override
            public HostEnvironmentSnapshot.SystemInfo system() {
                return new HostEnvironmentSnapshot.SystemInfo(
                        "hr3", "Linux", "1", "5.10", "x86_64",
                        Collections.singletonList("127.0.0.1"), "root", null);
            }

            @Override
            public HostEnvironmentSnapshot.HardwareInfo hardware() {
                throw new IllegalStateException("proc unreadable");
            }

            @Override
            public HostEnvironmentSnapshot.JavaInfo javaRuntime() {
                return new HostEnvironmentSnapshot.JavaInfo("1.8", "OpenJDK", "/java", "JVM", "", null);
            }
        }, Instant::now);

        HostEnvironmentSnapshot snapshot = service.collect();

        assertThat(snapshot.getSystem().getHostname()).isEqualTo("hr3");
        assertThat(snapshot.getHardware().getError()).contains("硬件信息读取失败");
        assertThat(snapshot.getJavaRuntime().getVersion()).isEqualTo("1.8");
    }
}
