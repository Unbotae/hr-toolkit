import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import org.yaml.snakeyaml.Yaml;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.LinkedHashMap;

public final class PrepareMysqlLab {
    public static void main(String[] args) throws Exception {
        ToolkitConfig source = new YamlConfigStore(Paths.get(args[0])).load();
        String password = new String(Files.readAllBytes(Paths.get(args[1])), StandardCharsets.UTF_8).replace("\uFEFF", "").trim();
        if (!password.matches("[A-Za-z0-9_!]{16,80}")) throw new IllegalArgumentException("Invalid lab password");
        Map<String, Object> application = new LinkedHashMap<String, Object>();
        application.put("spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/hr_toolkit_acceptance?useUnicode=true&characterEncoding=UTF-8&allowMultiQueries=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
        application.put("spring.datasource.username", "toolkit_accept");
        application.put("spring.datasource.password", password);
        application.put("spring.redis.host", "10.0.2.2");
        application.put("spring.redis.port", 26380);
        application.put("spring.redis.database", source.getInitialization().getRedis().getDatabase());
        application.put("spring.redis.password", source.getInitialization().getRedis().getPassword());
        application.put("logging.file.path", "/home/appuser/hr-toolkit-aux/logs");
        Files.write(Paths.get(args[2]), new Yaml().dump(application).getBytes(StandardCharsets.UTF_8));
        String sql = "CREATE DATABASE IF NOT EXISTS hr_toolkit_acceptance CHARACTER SET utf8mb4;\n"
                + "CREATE USER IF NOT EXISTS 'toolkit_accept'@'127.0.0.1' IDENTIFIED BY '" + password + "';\n"
                + "GRANT ALL PRIVILEGES ON *.* TO 'toolkit_accept'@'127.0.0.1';\n"
                + "CREATE DATABASE IF NOT EXISTS hr_toolkit_unrelated CHARACTER SET utf8mb4;\n"
                + "CREATE TABLE IF NOT EXISTS hr_toolkit_unrelated.UNRELATED_TABLE(ID INT);\n";
        Files.write(Paths.get(args[3]), sql.getBytes(StandardCharsets.UTF_8));
        System.out.println("MYSQL_PRIVATE_FIXTURES_PREPARED");
    }
}
