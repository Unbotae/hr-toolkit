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

    @Test
    void packagedDamengHistoryExcludesLongFailureMessagesAndRefusesUnreadableHistory() throws Exception {
        Path archive = temporaryDirectory.resolve("runtime.tar.gz");
        try (java.io.InputStream resource = EmbeddedUpdTabRuntime.class.getResourceAsStream("/embedded/updtab-runner-runtime.tar.gz")) {
            Files.copy(resource, archive);
        }
        Path runtime = Files.createDirectory(temporaryDirectory.resolve("runtime"));
        EmbeddedUpdTabRuntime.extractTarGz(archive, runtime);
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[]{runtime.resolve("app/updtab-runner.jar").toUri().toURL()}, getClass().getClassLoader());
             java.sql.Connection db = java.sql.DriverManager.getConnection("jdbc:h2:mem:runnerhistory");
             java.sql.Statement sql = db.createStatement()) {
            Class<?> runner = loader.loadClass("com.longshine.updtab.UpdTabRunner");
            java.lang.reflect.Method history = runner.getDeclaredMethod("loadExecutedMd5",java.sql.Connection.class,String.class,boolean.class);
            history.setAccessible(true);
            assertThatThrownBy(() -> history.invoke(null,db,"dm",false)).hasCauseInstanceOf(java.sql.SQLException.class);
            sql.execute("CREATE TABLE YSYSSQLUPDATELOG(MD5CODE varchar(64), MSG clob)");
            sql.execute("INSERT INTO YSYSSQLUPDATELOG VALUES ('ok',NULL),('empty',''),('failed',repeat('e',18000))");
            assertThat((java.util.Set<?>)history.invoke(null,db,"dm",false)).isEqualTo(new java.util.HashSet<>(java.util.Arrays.asList("ok","empty")));
            sql.execute("CREATE TABLE YSYSSQLUPDATETIME(EXETIME timestamp,SQL_DATE timestamp)");
            sql.execute("INSERT INTO YSYSSQLUPDATETIME VALUES (current_timestamp,TIMESTAMP '2026-11-10 14:07:10')");
            java.lang.reflect.Method advance = runner.getDeclaredMethod("advanceDmWatermark",java.sql.Connection.class,String.class);
            advance.setAccessible(true); advance.invoke(null,db,"2026-09-20 10:00:00");
            try (java.sql.ResultSet old = sql.executeQuery("SELECT SQL_DATE FROM YSYSSQLUPDATETIME")) {
                assertThat(old.next()).isTrue();
                assertThat(old.getTimestamp(1)).isEqualTo(java.sql.Timestamp.valueOf("2026-11-10 14:07:10"));
            }
            advance.invoke(null,db,"2026-11-18 10:00:00");
            try (java.sql.ResultSet newer = sql.executeQuery("SELECT SQL_DATE FROM YSYSSQLUPDATETIME")) {
                assertThat(newer.next()).isTrue();
                assertThat(newer.getTimestamp(1)).isEqualTo(java.sql.Timestamp.valueOf("2026-11-18 10:00:00"));
                assertThat(newer.next()).isFalse();
            }
        }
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
