package com.hrtoolkit.console.features.database.upgrade;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmbeddedUpdTabRuntimeTest {
    @TempDir Path temporaryDirectory;

    @Test
    void extractsRegularTarEntriesAndRejectsEscapes() throws Exception {
        Path archive = tar("app/updtab-runner.jar", "runner");
        Path output = temporaryDirectory.resolve("out"); Files.createDirectories(output);
        EmbeddedUpdTabRuntime.extractTarGz(archive, output);
        assertThat(new String(Files.readAllBytes(output.resolve("app/updtab-runner.jar")), StandardCharsets.UTF_8))
                .isEqualTo("runner");

        Path escaping = tar("../escape.txt", "bad");
        assertThatThrownBy(() -> EmbeddedUpdTabRuntime.extractTarGz(escaping, output))
                .hasMessageContaining("越界路径");
    }

    @Test
    void runnerDoesNotCreateOrDeleteACredentialFileInTheJobDirectory() throws Exception {
        Path job = Files.createDirectory(temporaryDirectory.resolve("run"));
        Path sentinel = Files.write(job.resolve("runner-database.json"), "unrelated".getBytes(StandardCharsets.UTF_8));
        com.hrtoolkit.console.platform.config.ToolkitConfig.Database db = new com.hrtoolkit.console.platform.config.ToolkitConfig.Database();
        db.setType("mysql");db.setUsername("fixture");db.setPassword("fixture secret");db.setUrl("jdbc:mysql://127.0.0.1:1/fixture");
        EmbeddedUpdTabRuntime runtime = new EmbeddedUpdTabRuntime(temporaryDirectory);
        runtime.run(new UpdTabRuntime.RunRequest(job.resolve("missing.db"), job, db, "mysql", "", "", true), line -> {});
        assertThat(new String(Files.readAllBytes(sentinel), StandardCharsets.UTF_8)).isEqualTo("unrelated");
    }

    private Path tar(String name, String content) throws Exception {
        Path file = temporaryDirectory.resolve("archive-" + Math.abs(name.hashCode()) + ".tar.gz");
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        try (GZIPOutputStream output = new GZIPOutputStream(Files.newOutputStream(file))) {
            byte[] header = new byte[512]; byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
            byte[] mode = "0000644\0".getBytes(StandardCharsets.US_ASCII); System.arraycopy(mode, 0, header, 100, mode.length);
            byte[] size = String.format("%011o\0", data.length).getBytes(StandardCharsets.US_ASCII); System.arraycopy(size, 0, header, 124, size.length);
            header[156] = '0'; output.write(header); output.write(data);
            output.write(new byte[(int) ((512 - data.length % 512) % 512)]); output.write(new byte[1024]);
        }
        return file;
    }
}
