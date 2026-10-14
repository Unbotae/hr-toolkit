import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.features.database.terminal.EmbeddedDatabaseTerminalRuntime;
import org.yaml.snakeyaml.Yaml;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.LinkedHashMap;

/** Small dedicated schema for repeated real native exports, never a production schema. */
public final class SmallBackupFixture {
    public static void main(String[] args) throws Exception {
        String username = "HR_TOOLKIT_AUTO_ACCEPT_20261015";
        ToolkitConfig source = new YamlConfigStore(Paths.get(args[0])).load();
        ToolkitConfig.Database database = source.getInitialization().getDatabase();
        database.setUrl("jdbc:dm://127.0.0.1:25236/" + database.getUsername());
        String password = new String(Files.readAllBytes(Paths.get(args[1])), StandardCharsets.UTF_8).replace("\uFEFF", "").trim();
        if (!password.matches("[A-Za-z0-9_!]{16,80}")) throw new IllegalArgumentException("Invalid lab fixture password");
        try (EmbeddedDatabaseTerminalRuntime runtime = new EmbeddedDatabaseTerminalRuntime(Paths.get(args[2]));
             Connection connection = runtime.connect(database, database.getUsername(), database.getPassword());
             Statement statement = connection.createStatement()) {
            boolean exists;
            try (ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM ALL_USERS WHERE USERNAME='" + username + "'")) {
                result.next(); exists = result.getInt(1) > 0;
            }
            if (!exists) {
                statement.execute("CREATE USER " + username + " IDENTIFIED BY \"" + password + "\"");
                statement.execute("GRANT RESOURCE TO " + username);
                statement.execute("CREATE TABLE " + username + ".T_ACCEPT (ID INT PRIMARY KEY, NOTE VARCHAR(80))");
                statement.execute("INSERT INTO " + username + ".T_ACCEPT VALUES (1,'自动备份验证')");
            }
        }
        Map<String, Object> values = new LinkedHashMap<String, Object>();
        values.put("spring.datasource.url", "jdbc:dm://10.0.2.2:25236/" + username);
        values.put("spring.datasource.username", username);
        values.put("spring.datasource.password", password);
        values.put("spring.redis.host", "10.0.2.2");
        values.put("spring.redis.port", 26380);
        values.put("spring.redis.database", source.getInitialization().getRedis().getDatabase());
        values.put("spring.redis.password", source.getInitialization().getRedis().getPassword());
        values.put("logging.file.path", "/home/appuser/hr-toolkit-aux/logs");
        Files.write(Paths.get(args[3]), new Yaml().dump(values).getBytes(StandardCharsets.UTF_8));
        System.out.println("SMALL_NATIVE_BACKUP_SCHEMA_READY");
    }
}
