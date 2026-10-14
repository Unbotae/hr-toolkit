import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.yaml.snakeyaml.Yaml;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** Creates isolated, private cross-node fixtures without printing credentials. */
public final class PrepareAuxiliaryLab {
    public static void main(String[] args) throws Exception {
        ToolkitConfig source = new YamlConfigStore(Paths.get(args[0])).load();
        Map<String, Object> values = new LinkedHashMap<String, Object>();
        values.put("spring.datasource.url", "jdbc:dm://10.0.2.2:25236/" + source.getInitialization().getDatabase().getUsername());
        values.put("spring.datasource.username", source.getInitialization().getDatabase().getUsername());
        values.put("spring.datasource.password", source.getInitialization().getDatabase().getPassword());
        values.put("spring.datasource.driver-class-name", "dm.jdbc.driver.DmDriver");
        values.put("spring.redis.host", "10.0.2.2");
        // The source fixture listens on loopback; the host lab SSH relay exposes only this Redis endpoint.
        values.put("spring.redis.port", 26380);
        values.put("spring.redis.database", source.getInitialization().getRedis().getDatabase());
        values.put("spring.redis.password", source.getInitialization().getRedis().getPassword());
        values.put("logging.file.path", "/home/appuser/hr-toolkit-aux/logs");
        Yaml yaml = new Yaml();
        Files.write(Paths.get(args[1]), yaml.dump(values).getBytes(StandardCharsets.UTF_8));
        values.put("spring.datasource.url", "jdbc:dm://10.0.2.2:1/" + source.getInitialization().getDatabase().getUsername());
        Files.write(Paths.get(args[2]), yaml.dump(values).getBytes(StandardCharsets.UTF_8));
        System.out.println("AUXILIARY_PRIVATE_FIXTURES_READY");
    }
}
