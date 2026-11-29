package com.hrtoolkit.console.features.packages;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeInterfaceCommandTest {
    @TempDir Path directory;

    @Test void keepsOrdinaryJavaArgumentsAndUsesTheVerifiedArtifact() {
        ToolkitConfig.InterfacePackage config = selected();
        config.setStartCommand("nohup java -Xms256m -Xmx1g -Dfile.encoding=UTF-8 -jar service.jar "
                + "--server.port=8088 > nohup.out 2>&1 &");
        assertThat(NodeInterfaceCommand.arguments(config)).containsExactly(
                java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toAbsolutePath().toString(),
                "-Xms256m", "-Xmx1g", "-Dfile.encoding=UTF-8",
                "-jar", config.getJarPath(), "--server.port=8088");
    }

    @Test void rejectsCommandsThatLeaveTheConfiguredJavaService() {
        ToolkitConfig.InterfacePackage config = selected();
        for (String value : new String[] {"sh start.sh", "java -jar wrong.jar", "java -jar service.jar; id",
                "java -Dspring.config.location=unrelated.yml -jar service.jar",
                "java -javaagent:agent.jar -jar service.jar", "java -jar service.jar --server.port=8888"}) {
            config.setStartCommand(value);
            assertThatThrownBy(() -> NodeInterfaceCommand.arguments(config)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private ToolkitConfig.InterfacePackage selected() {
        ToolkitConfig.InterfacePackage config = new ToolkitConfig.InterfacePackage();
        config.setJarPath(directory.resolve("service.jar").toString());
        config.setConfigPath(directory.resolve("application.yml").toString());
        config.setPort(8088);
        return config;
    }
}
