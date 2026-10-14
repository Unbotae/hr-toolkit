import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.features.database.terminal.EmbeddedDatabaseTerminalRuntime;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.SQLWarning;

public final class DatabaseWarningProbe {
    public static void main(String[] args) throws Exception {
        ToolkitConfig config = new YamlConfigStore(Paths.get(args[0])).load();
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        try (EmbeddedDatabaseTerminalRuntime runtime = new EmbeddedDatabaseTerminalRuntime(Paths.get(args[1]));
             Connection connection = runtime.connect(database, database.getUsername(), database.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE OR REPLACE FUNCTION HR_TOOLKIT_ACCEPT_BAD RETURN INT AS BEGIN RETURN HR_TOOLKIT_UNDEFINED_IDENTIFIER; END;");
            for (SQLWarning warning = statement.getWarnings(); warning != null; warning = warning.getNextWarning())
                System.out.println("STATEMENT_WARNING " + warning.getErrorCode() + " " + warning.getSQLState() + " " + warning.getMessage());
            for (SQLWarning warning = connection.getWarnings(); warning != null; warning = warning.getNextWarning())
                System.out.println("CONNECTION_WARNING " + warning.getErrorCode() + " " + warning.getSQLState() + " " + warning.getMessage());
        }
    }
}
