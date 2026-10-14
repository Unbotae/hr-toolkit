import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.platform.config.YamlConfigStore;
import com.hrtoolkit.console.features.database.terminal.EmbeddedDatabaseTerminalRuntime;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.io.StringReader;

public final class LargeClobFixture {
    public static void main(String[] args) throws Exception {
        ToolkitConfig.Database database = new YamlConfigStore(Paths.get("/opt/hr3/toolkit-appuser.yml"))
                .load().getInitialization().getDatabase();
        try (EmbeddedDatabaseTerminalRuntime runtime = new EmbeddedDatabaseTerminalRuntime(Paths.get("/opt/hr3/toolkit-work"));
             Connection connection = runtime.connect(database, database.getUsername(), database.getPassword());
             Statement statement = connection.createStatement()) {
            boolean exists;
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM USER_TABLES WHERE TABLE_NAME='HR_TOOLKIT_CLOB_ACCEPT_20261015'")) {
                rows.next(); exists = rows.getInt(1) > 0;
            }
            if (!exists) statement.execute("CREATE TABLE HR_TOOLKIT_CLOB_ACCEPT_20261015(ID INT PRIMARY KEY, CONTENT CLOB)");
            statement.executeUpdate("DELETE FROM HR_TOOLKIT_CLOB_ACCEPT_20261015 WHERE ID=1");
            StringBuilder text = new StringBuilder(600000);
            for (int n = 0; n < 300000; n++) text.append("中文");
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO HR_TOOLKIT_CLOB_ACCEPT_20261015 VALUES(1,?)")) {
                insert.setCharacterStream(1, new StringReader(text.toString()), text.length()); insert.executeUpdate();
            }
            try (ResultSet rows = statement.executeQuery("SELECT LENGTH(CONTENT) FROM HR_TOOLKIT_CLOB_ACCEPT_20261015 WHERE ID=1")) {
                rows.next(); if (rows.getLong(1) != 600000) throw new AssertionError("LOB fixture length mismatch");
            }
            System.out.println("CLOB_FIXTURE_READY characters=600000");
        }
    }
}
