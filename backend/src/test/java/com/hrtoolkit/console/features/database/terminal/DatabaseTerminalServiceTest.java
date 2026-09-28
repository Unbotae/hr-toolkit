package com.hrtoolkit.console.features.database.terminal;

import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.JsonExecutionRecordRepository;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseTerminalServiceTest {
    @TempDir Path temporaryDirectory;

    @Test
    void keepsConnectionsIsolatedByLoginSessionAndBrowserWindow() {
        AtomicInteger opened = new AtomicInteger();
        DatabaseTerminalService service = service((database, username, password) -> {
            opened.incrementAndGet(); return connection();
        });

        DatabaseTerminalView first = service.connectDefault("session-a", "window-a");
        DatabaseTerminalView second = service.connectDefault("session-a", "window-b");

        assertThat(first.getConnection().isConnected()).isTrue();
        assertThat(second.getConnection().isConnected()).isTrue();
        assertThat(opened).hasValue(2);
        assertThat(service.status("session-a", "window-a").getConnection().getMode()).isEqualTo("HR3");
    }

    @Test
    void switchesTransactionModeAndCommitsWithoutPersistingTemporaryPassword() {
        DatabaseTerminalService service = service((database, username, password) -> connection());
        service.connectTemporary("session-a", "window-a", "SYSDBA", "secret");

        DatabaseTerminalView manual = service.setAutoCommit("session-a", "window-a", false);
        DatabaseTerminalView committed = service.commit("session-a", "window-a");

        assertThat(manual.getConnection().isAutoCommit()).isFalse();
        assertThat(committed.getConnection().isTransactionDirty()).isFalse();
        assertThat(committed.toString()).doesNotContain("secret");
    }

    @Test
    void rejectsExecutionWithoutAnActiveConnectionOrSql() {
        DatabaseTerminalService service = service((database, username, password) -> connection());
        assertThatThrownBy(() -> service.execute("session-a", "window-a", "select 1", 50, "admin"))
                .hasMessageContaining("连接");
        service.connectDefault("session-a", "window-a");
        assertThatThrownBy(() -> service.execute("session-a", "window-a", "  ", 50, "admin"))
                .hasMessageContaining("SQL");
    }

    @Test
    void keepsAQueryCursorForForwardAndBackwardResultPages() {
        DatabaseTerminalService service = service((database, username, password) -> queryConnection(125));
        service.connectDefault("session-a", "window-a");

        DatabaseTerminalView first = service.execute("session-a", "window-a", "select id from A01", 50, "admin");
        DatabaseTerminalView second = service.page("session-a", "window-a", first.getResult().getId(), 2);
        DatabaseTerminalView third = service.page("session-a", "window-a", first.getResult().getId(), 3);
        DatabaseTerminalView cachedFirst = service.page("session-a", "window-a", first.getResult().getId(), 1);

        assertThat(first.getResult().getRows()).hasSize(50);
        assertThat(first.getConnection().isExecuting()).isFalse();
        assertThat(first.getResult().isHasMore()).isTrue();
        assertThat(second.getResult().getRows()).hasSize(50);
        assertThat(second.getResult().getRows().get(0)).containsExactly("51");
        assertThat(third.getResult().getRows()).hasSize(25);
        assertThat(third.getResult().isHasMore()).isFalse();
        assertThat(cachedFirst.getResult().getRows().get(0)).containsExactly("1");
        assertThat(temporaryDirectory.resolve("database-terminal/active-sql")).isEmptyDirectory();
    }

    @Test
    void recordsSqlThatWasInterruptedByAProcessRestart() throws Exception {
        Path work = temporaryDirectory.resolve("database-terminal");
        Path markers = work.resolve("active-sql");
        Files.createDirectories(markers);
        Files.write(markers.resolve("sql-1.json"), ("{\"id\":\"sql-1\",\"startedAt\":\"2026-09-27T10:00:00Z\"," +
                "\"executor\":\"admin\",\"username\":\"HR3\",\"schema\":\"HR3\"," +
                "\"autoCommit\":\"true\",\"sql\":\"update A01 set A0101='changed' where A0190='1'\"}")
                .getBytes(StandardCharsets.UTF_8));
        ToolkitConfig config = config();
        ExecutionRecordService records = new ExecutionRecordService(
                new JsonExecutionRecordRepository(temporaryDirectory.resolve("records-interrupted")));

        new DatabaseTerminalService(config, (database, username, password) -> connection(), records,
                () -> Instant.parse("2026-09-27T10:05:00Z"), work);

        assertThat(records.query(null).getRecords()).singleElement().satisfies(record -> {
            assertThat(record.getFeature()).isEqualTo("数据库终端");
            assertThat(record.getResult()).isEqualTo("INTERRUPTED");
            assertThat(record.getErrorCategory()).isEqualTo("INTERRUPTED");
            assertThat(record.getParameters().get("sql")).contains("update A01");
            assertThat(record.getSummary()).contains("实际执行结果未知");
        });
        assertThat(markers.resolve("sql-1.json")).doesNotExist();
    }

    private DatabaseTerminalService service(DatabaseTerminalRuntime runtime) {
        ToolkitConfig config = config();
        return new DatabaseTerminalService(config, runtime,
                new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("records"))),
                Instant::now, temporaryDirectory.resolve("database-terminal"));
    }

    private static ToolkitConfig config() {
        ToolkitConfig config = ToolkitConfig.defaults();
        config.setInitializationState("READY"); config.getInitialization().setDatabaseVerified(true);
        config.getInitialization().setDatabaseType("DM");
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        database.setType("DM"); database.setUrl("jdbc:dm://127.0.0.1:5236/HR3");
        database.setHost("127.0.0.1"); database.setPort(5236); database.setDatabase("DM8");
        database.setUsername("HR3"); database.setPassword("configured-secret");
        return config;
    }

    private static Connection connection() {
        final boolean[] autoCommit = { true }; final boolean[] closed = { false };
        Statement statement = (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] { Statement.class },
                (proxy, method, args) -> defaultValue(method.getReturnType()));
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("setAutoCommit".equals(method.getName())) { autoCommit[0] = (Boolean) args[0]; return null; }
                    if ("getAutoCommit".equals(method.getName())) return autoCommit[0];
                    if ("close".equals(method.getName())) { closed[0] = true; return null; }
                    if ("isClosed".equals(method.getName())) return closed[0];
                    if ("createStatement".equals(method.getName())) return statement;
                    if ("commit".equals(method.getName()) || "rollback".equals(method.getName())) return null;
                    return defaultValue(method.getReturnType());
                });
    }

    private static Connection queryConnection(int rowCount) {
        List<Integer> values = new ArrayList<Integer>();
        for (int value = 1; value <= rowCount; value++) values.add(value);
        final int[] index = { -1 };
        ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(ResultSetMetaData.class.getClassLoader(),
                new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> {
                    if ("getColumnCount".equals(method.getName())) return 1;
                    if ("getColumnLabel".equals(method.getName())) return "ID";
                    if ("getColumnTypeName".equals(method.getName())) return "INTEGER";
                    return defaultValue(method.getReturnType());
                });
        ResultSet resultSet = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class }, (proxy, method, args) -> {
                    if ("next".equals(method.getName())) { index[0]++; return index[0] < values.size(); }
                    if ("getMetaData".equals(method.getName())) return metadata;
                    if ("getObject".equals(method.getName())) return values.get(index[0]);
                    return defaultValue(method.getReturnType());
                });
        Statement statement = (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(),
                new Class<?>[] { Statement.class }, (proxy, method, args) -> {
                    if ("execute".equals(method.getName())) return true;
                    if ("getResultSet".equals(method.getName())) return resultSet;
                    return defaultValue(method.getReturnType());
                });
        final boolean[] closed = { false };
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) { closed[0] = true; return null; }
                    if ("isClosed".equals(method.getName())) return closed[0];
                    if ("createStatement".equals(method.getName())) return statement;
                    if ("setAutoCommit".equals(method.getName())) return null;
                    return defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false; if (type == int.class) return 0;
        if (type == long.class) return 0L; if (type == double.class) return 0d;
        if (type == float.class) return 0f; if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0; if (type == char.class) return (char) 0;
        return null;
    }
}
