package com.hrtoolkit.console.features.host;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LinuxSystemParserTest {
    @Test
    void parsesOsReleaseAndMemoryWithoutAssumingDistribution() {
        String osRelease = "NAME=\"Rocky Linux\"\nVERSION=\"8.10 (Green Obsidian)\"\nID=rocky\n";
        String memInfo = "MemTotal:       32752000 kB\nMemFree:         1200000 kB\nMemAvailable:   12600000 kB\n";

        LinuxSystemParser.OsRelease os = LinuxSystemParser.parseOsRelease(osRelease);
        LinuxSystemParser.MemoryInfo memory = LinuxSystemParser.parseMemoryInfo(memInfo);

        assertThat(os.getName()).isEqualTo("Rocky Linux");
        assertThat(os.getVersion()).isEqualTo("8.10 (Green Obsidian)");
        assertThat(memory.getTotalBytes()).isEqualTo(32752000L * 1024L);
        assertThat(memory.getAvailableBytes()).isEqualTo(12600000L * 1024L);
    }

    @Test
    void normalizesCommonJavaArchitectureNames() {
        assertThat(LinuxSystemParser.normalizeArchitecture("amd64")).isEqualTo("x86_64");
        assertThat(LinuxSystemParser.normalizeArchitecture("arm64")).isEqualTo("aarch64");
        assertThat(LinuxSystemParser.normalizeArchitecture("riscv64")).isEqualTo("riscv64");
    }

    @Test
    void readsCpuModelAcrossX86AndArmProcFormats() {
        assertThat(LinuxSystemParser.parseCpuModel("processor : 0\nmodel name : Intel(R) Xeon(R) Gold 6271C CPU\n"))
                .isEqualTo("Intel(R) Xeon(R) Gold 6271C CPU");
        assertThat(LinuxSystemParser.parseCpuModel("processor : 0\nHardware : Kunpeng-920\n"))
                .isEqualTo("Kunpeng-920");
        assertThat(LinuxSystemParser.parseCpuModel("processor : 0\nCPU architecture : 8\n"))
                .isNull();
    }

    @Test
    void parsesUsableLinuxMountsAndIgnoresVirtualFileSystems() {
        String mounts = "/dev/vda1 / ext4 rw,relatime 0 0\n"
                + "/dev/vdb1 /data\\040files xfs rw,relatime 0 0\n"
                + "tmpfs /run tmpfs rw,nosuid,nodev 0 0\n"
                + "proc /proc proc rw,nosuid,nodev,noexec 0 0\n"
                + "hugetlbfs /dev/hugepages hugetlbfs rw 0 0\n"
                + "systemd-1 /proc/sys/fs/binfmt_misc autofs rw 0 0\n"
                + "none /sys/fs/bpf bpf rw 0 0\n"
                + "/dev/loop0 /mnt/install iso9660 ro 0 0\n";

        List<LinuxSystemParser.Mount> result = LinuxSystemParser.parseMounts(mounts);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).getMountPoint()).isEqualTo("/");
        assertThat(result.get(1).getMountPoint()).isEqualTo("/data files");
        assertThat(result.get(1).getFileSystemType()).isEqualTo("xfs");
    }

    @Test
    void excludesCredentialRamfsAndNamespaceHandlesButKeepsNetworkStorage() {
        String mounts = "none /run/credentials/systemd-sysusers.service ramfs ro 0 0\n"
                + "nsfs /run/snapd/ns/lxd.mnt nsfs rw 0 0\n"
                + "server:/data /data nfs4 rw 0 0\n";

        assertThat(LinuxSystemParser.parseMounts(mounts)).hasSize(1)
                .singleElement().satisfies(mount -> {
                    assertThat(mount.getMountPoint()).isEqualTo("/data");
                    assertThat(mount.getFileSystemType()).isEqualTo("nfs4");
                });
    }
}
