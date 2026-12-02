package com.hrtoolkit.console.platform.config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

class PrivateStoreTest {
    @TempDir Path dir;
    @Test void encryptedConfigurationIsSharedAcrossWritersWithoutLeakingOrLosingUnrelatedFields() throws Exception {
        Path file = dir.resolve("node.vault");
        new RuntimeLayout(file,dir.resolve("work")).initialize();
        YamlConfigStore first = new YamlConfigStore(file), second = new YamlConfigStore(file);
        ToolkitConfig a = first.load(), b = second.load();
        a.getInitialization().getDatabase().setPassword("sentinel-PRIVATE-Db-339");
        first.save(a);
        b.getInitialization().setApplicationName("应用乙");
        second.save(b);
        ToolkitConfig latest = new YamlConfigStore(file).load();
        assertThat(latest.getInitialization().getDatabase().getPassword()).isEqualTo("sentinel-PRIVATE-Db-339");
        assertThat(latest.getInitialization().getApplicationName()).isEqualTo("应用乙");
        try(java.util.stream.Stream<Path> paths=Files.walk(dir)){
            for(Path p:(Iterable<Path>)paths.filter(Files::isRegularFile)::iterator){
                String text=new String(Files.readAllBytes(p),StandardCharsets.ISO_8859_1);
                assertThat(text).doesNotContain("sentinel-PRIVATE-Db-339","password: admin");
            }
        }
    }
    @Test void twoSessionsCannotSilentlyOverwriteAChangedBinding() throws Exception {
        Path file = dir.resolve("node.vault");new RuntimeLayout(file,dir.resolve("work")).initialize();
        YamlConfigStore first = new YamlConfigStore(file), second = new YamlConfigStore(file);
        ToolkitConfig a=first.load(),b=second.load();
        a.getInitialization().setApplicationName("one");first.save(a);
        b.getInitialization().setApplicationName("two");
        assertThatThrownBy(()->second.save(b)).isInstanceOf(java.io.IOException.class);
        assertThat(first.load().getInitialization().getApplicationName()).isEqualTo("one");
    }
}
