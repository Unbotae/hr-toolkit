package com.hrtoolkit.console.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;

class NodeReadPolicyTest {
    @TempDir Path directory;
    @Test void readScopeIsExplicitSeparateAndStrictAndNeverComesFromEnrollment() throws Exception {
        assertThat(NodeReadPolicy.load(null)).isEmpty();
        Path policy = directory.resolve("scope.yml");
        String path = directory.resolve("logs").toString().replace("\\", "/");
        Files.write(policy, ("logRoots:\n  application: '" + path + "'\n").getBytes(StandardCharsets.UTF_8));
        assertThat(NodeReadPolicy.load(policy)).containsEntry("application", directory.resolve("logs"));
        for (String invalid : new String[]{"edition: maintenance\n", "logRoots:\n  app: relative/logs\n",
                "logRoots:\n  app: '/tmp/logs'\n  app: '/etc'\n", "logRoots: []\n", "logRoots:\n  '../escape': '/tmp'\n"}) {
            Files.write(policy, invalid.getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> NodeReadPolicy.load(policy)).isInstanceOf(java.io.IOException.class);
        }
        assertThatThrownBy(() -> NodeReadPolicy.load(directory.resolve("missing.yml"))).isInstanceOf(java.io.IOException.class);
    }

    @Test void scopeFlagIsLocalStartupOnlyAndDefaultsToNoConfiguredLogRoots() {
        assertThat(RuntimeOptions.parse(new String[]{"--role=node"}, directory).getScopeConfigPath()).isNull();
        assertThat(RuntimeOptions.parse(new String[]{"--role=node", "--scope-config=scope.yml"}, directory).getScopeConfigPath())
                .isEqualTo(directory.resolve("scope.yml"));
        assertThatThrownBy(() -> RuntimeOptions.parse(new String[]{"--scope-config=scope.yml"}, directory))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
