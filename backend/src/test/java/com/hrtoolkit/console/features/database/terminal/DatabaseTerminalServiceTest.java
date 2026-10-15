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
    void readsMysqlCreateSourceFromTheNativeLabeledColumn() {
        for (String kind : new String[]{"FUNCTION", "PROCEDURE", "TRIGGER", "VIEW", "TABLE"}) {
            String label = "TRIGGER".equals(kind) ? "SQL Original Statement" : "Create "
                    + kind.charAt(0) + kind.substring(1).toLowerCase(java.util.Locale.ROOT);
            String source = "CREATE " + kind + " SOURCE_TEST BEGIN END";
            ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(
                    ResultSetMetaData.class.getClassLoader(), new Class<?>[]{ResultSetMetaData.class},
                    (proxy, method, args) -> "getColumnCount".equals(method.getName()) ? 4
                            : "getColumnLabel".equals(method.getName()) ? Integer.valueOf(3).equals(args[0])
                            ? label : "sql_mode" : defaultValue(method.getReturnType()));
            ResultSet rows = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class}, (proxy, method, args) -> {
                        if ("next".equals(method.getName())) return true;
                        if ("getMetaData".equals(method.getName())) return metadata;
                        if ("getString".equals(method.getName())) return Integer.valueOf(3).equals(args[0])
                                || label.equals(args[0]) ? source : "STRICT_TRANS_TABLES";
                        return defaultValue(method.getReturnType());
                    });
            Statement statement = (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(),
                    new Class<?>[]{Statement.class}, (proxy, method, args) -> "executeQuery".equals(method.getName())
                            ? rows : defaultValue(method.getReturnType()));
            Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> "createStatement".equals(method.getName())
                            ? statement : defaultValue(method.getReturnType()));
            ToolkitConfig config = config();
            config.getInitialization().setDatabaseType("MYSQL");
            config.getInitialization().getDatabase().setType("MYSQL");
            DatabaseTerminalService service = new DatabaseTerminalService(config, (db, user, password) -> connection,
                    new ExecutionRecordService(new JsonExecutionRecordRepository(temporaryDirectory.resolve("mysql-" + kind))),
                    Instant::now, temporaryDirectory.resolve("mysql-work-" + kind));
            service.connectDefault("session", "window");
            assertThat(service.definition("session", "window", kind, "SOURCE_TEST")).isEqualTo(source);
        }
    }

    @Test
    void keepsStatusAndCancelIndependentOfTheExecutingJdbcConnectionLock() throws Exception {
        java.util.concurrent.CountDownLatch executing = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean busy = new java.util.concurrent.atomic.AtomicBoolean();
        Statement statement = (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class}, (proxy, method, args) -> {
                    if ("execute".equals(method.getName())) {
                        busy.set(true); executing.countDown();
                        try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                        finally { busy.set(false); }
                        throw new java.sql.SQLException("Query execution was interrupted", "70100", 1317);
                    }
                    if ("cancel".equals(method.getName())) { release.countDown(); return null; }
                    return defaultValue(method.getReturnType());
                });
        Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if ("isClosed".equals(method.getName()) && busy.get())
                        throw new AssertionError("status must not enter the executing JDBC connection lock");
                    return "createStatement".equals(method.getName()) ? statement : defaultValue(method.getReturnType());
                });
        DatabaseTerminalService service = service((db, user, password) -> connection);
        service.connectDefault("session", "window");
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        java.util.concurrent.Future<DatabaseTerminalView> result = executor.submit(() -> service.execute(
                "session", "window", "UPDATE ACCEPT SET ID=1", 50, "admin"));
        try {
            assertThat(executing.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(service.status("session", "window").getConnection().isExecuting()).isTrue();
            service.cancel("session", "window");
            assertThat(result.get(2, java.util.concurrent.TimeUnit.SECONDS).getResult().isCanceled()).isTrue();
        } finally {
            release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    void treatsDmCompilationErrorWarningAsFailureAndKeepsTheNativeMessage() {
        DatabaseTerminalService service = service((database, username, password) -> connection(
                new java.sql.SQLWarning("Warning:Object created with compilation errors", "01000", 125)));
        service.connectDefault("session", "window");
        DatabaseTerminalView result = service.execute("session", "window",
                "CREATE FUNCTION BAD RETURN INT AS BEGIN RETURN MISSING; END;\n/\nSELECT 1 FROM DUAL;", 50, "admin");
        assertThat(result.getResult().getStatus()).isEqualTo("FAILED");
        assertThat(result.getResult().getErrorCode()).isEqualTo(125);
        assertThat(result.getResult().getStatementIndex()).isEqualTo(1);
        assertThat(result.getResult().getMessage()).contains("Object created with compilation errors");
    }

    @Test
    void readsDmRoutineAndTriggerSourceUsingNativeDictionaryTypes() {
        for (String kind : new String[] { "FUNCTION", "PROCEDURE", "TRIGGER" }) {
            String expected = "TRIGGER".equals(kind) ? "TRIG" : "PROC";
            DatabaseTerminalService service = service((database, username, password) -> sourceConnection(expected));
            service.connectDefault("session", "window");
            assertThat(service.definition("session", "window", kind, "SOURCE_TEST")).contains("BEGIN");
        }
    }

    @Test
    void rendersClobContentsInsteadOfTheDriverObjectIdentity() throws Exception {
        DatabaseTerminalService service = service((database, username, password) -> queryConnection(1,
                new javax.sql.rowset.serial.SerialClob("中文大对象".toCharArray())));
        service.connectDefault("session", "window");
        assertThat(service.execute("session", "window", "select clob_text from test", 50, "admin")
                .getResult().getRows().get(0)).containsExactly("中文大对象");
    }

    @Test
    void boundsClobPreviewAndStopsCachingBeforeTheWorkspaceConsumesTheHeap() throws Exception {
        char[] large = new char[1000000]; java.util.Arrays.fill(large, 'x');
        DatabaseTerminalService service = service((database, username, password) -> queryConnection(2000,
                new javax.sql.rowset.serial.SerialClob(large)));
        service.connectDefault("session", "window");
        DatabaseTerminalView first = service.execute("session", "window", "select clob_text from test", 200, "admin");
        String preview = (String) first.getResult().getRows().get(0).get(0);
        assertThat(preview.length()).isLessThan(4200);
        assertThat(preview).contains("预览截断");
        assertThatThrownBy(() -> {
            for (int page = 2; page <= 10; page++) service.page("session", "window", first.getResult().getId(), page);
        }).hasMessageContaining("预览缓存");
    }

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
    void repaginatesAnExhaustedCursorWithoutRepeatingAnyBatchStatementOrTransaction() {
        AtomicInteger reads = new AtomicInteger(), executions = new AtomicInteger();
        DatabaseTerminalService service = service((db, user, password) -> queryConnection(124, null, reads, executions));
        service.connectDefault("session", "window");
        service.setAutoCommit("session", "window", false);
        DatabaseTerminalView first = service.execute("session", "window", "UPDATE A01 SET ID=1; SELECT ID FROM A01", 50, "admin");
        String id = first.getResult().getId();
        service.page("session", "window", id, 2);
        DatabaseTerminalView third = service.page("session", "window", id, 3);
        assertThat(third.getResult().getRows()).hasSize(24);
        int exhaustedReads = reads.get();

        DatabaseTerminalView hundred = service.page("session", "window", id, 1, 100);
        assertThat(hundred.getResult().getPage()).isEqualTo(1);
        assertThat(hundred.getResult().getPageSize()).isEqualTo(100);
        assertThat(hundred.getResult().getRows()).hasSize(100);
        assertThat(hundred.getResult().getRows().get(99)).containsExactly("100");
        assertThat(hundred.getResult().isHasMore()).isTrue();
        DatabaseTerminalView remainder = service.page("session", "window", id, 2);
        assertThat(remainder.getResult().getPageSize()).isEqualTo(100);
        assertThat(remainder.getResult().getRows()).hasSize(24);
        assertThat(remainder.getResult().getRows().get(0)).containsExactly("101");
        assertThat(remainder.getResult().isHasMore()).isFalse();
        DatabaseTerminalView all = service.page("session", "window", id, 1, 200);
        assertThat(all.getResult().getRows()).hasSize(124);
        assertThat(all.getResult().isHasMore()).isFalse();
        service.page("session", "window", id, 1, 50);
        DatabaseTerminalView restored = service.page("session", "window", id, 3);
        assertThat(restored.getResult().getRows()).hasSize(24);
        assertThat(restored.getResult().getRows().get(0)).containsExactly("101");
        assertThat(restored.getResult().getId()).isEqualTo(id);
        assertThat(restored.getResult().getStatementCount()).isEqualTo(2);
        assertThat(restored.getConnection().isTransactionDirty()).isTrue();
        assertThat(executions).hasValue(2);
        assertThat(reads).hasValue(exhaustedReads);
    }

    @Test
    void repaginationOnlyReadsTheRequestedPrefixAndRejectsInvalidSizesAndOverflowBeforeReading() {
        AtomicInteger reads = new AtomicInteger(), executions = new AtomicInteger();
        DatabaseTerminalService service = service((db, user, password) -> queryConnection(10000, null, reads, executions));
        service.connectDefault("session", "window");
        String id = service.execute("session", "window", "SELECT ID FROM A01", 50, "admin").getResult().getId();
        assertThat(reads).hasValue(51);
        service.page("session", "window", id, 1, 100);
        assertThat(reads).hasValue(101);
        service.page("session", "window", id, 1, 200);
        assertThat(reads).hasValue(201);
        service.page("session", "window", id, 1, 50);
        for (int size : new int[]{0, -1, 51, 201})
            assertThatThrownBy(() -> service.page("session", "window", id, 1, size)).hasMessageContaining("每页");
        assertThatThrownBy(() -> service.page("session", "window", id, Integer.MAX_VALUE, 200))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(reads).hasValue(201);
        assertThat(executions).hasValue(1);
        assertThat(service.status("session", "window").getResult().getPageSize()).isEqualTo(50);
    }

    @Test
    void switchingSizesDoesNotDoubleCountCachedCellsAndStillEnforcesThePreviewBudget() throws Exception {
        char[] value = new char[4096]; java.util.Arrays.fill(value, 'x');
        DatabaseTerminalService service = service((db, user, password) -> queryConnection(2000, new String(value)));
        service.connectDefault("session", "window");
        String id = service.execute("session", "window", "SELECT TEXT FROM A01", 50, "admin").getResult().getId();
        for (int i = 0; i < 15; i++) {
            service.page("session", "window", id, 1, 200);
            service.page("session", "window", id, 1, 50);
        }
        assertThatThrownBy(() -> service.page("session", "window", id, 6, 200)).hasMessageContaining("预览缓存");
        assertThat(service.status("session", "window").getResult().getPageSize()).isEqualTo(50);
    }

    @Test
    void repaginationStillStopsAtTheCellLimitForWideResults() {
        DatabaseTerminalService service = service((db, user, password) -> queryConnection(1000, null,
                new AtomicInteger(), new AtomicInteger(), 200));
        service.connectDefault("session", "window");
        String id = service.execute("session", "window", "SELECT * FROM WIDE_TABLE", 50, "admin").getResult().getId();
        service.page("session", "window", id, 1, 200);
        service.page("session", "window", id, 2);
        assertThatThrownBy(() -> service.page("session", "window", id, 3, 200)).hasMessageContaining("预览缓存");
        assertThat(service.status("session", "window").getResult().getPage()).isEqualTo(2);
    }

    @Test
    void repaginatesEmptyAndExactBoundaryResultsWithoutInventingAnExtraPage() {
        for (int count : new int[]{0, 100, 200}) {
            DatabaseTerminalService service = service((db, user, password) -> queryConnection(count));
            service.connectDefault("session", "window");
            String id = service.execute("session", "window", "SELECT ID FROM A01", 50, "admin").getResult().getId();
            DatabaseTerminalView resized = service.page("session", "window", id, 1, 200);
            assertThat(resized.getResult().getRows()).hasSize(count);
            assertThat(resized.getResult().isHasMore()).isFalse();
            assertThatThrownBy(() -> service.page("session", "window", id, 2)).hasMessageContaining("超出范围");
            assertThat(service.page("session", "window", id, 1).getResult().getPageSize()).isEqualTo(200);
        }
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

    @Test
    void recordsDriverRuntimeFailuresAndClosesStatementsWithoutFalseInterruptedMarkers() {
        for (String failureAt : new String[]{"setFetchSize", "execute"}) {
            AtomicInteger closed = new AtomicInteger();
            Statement statement = (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(),
                    new Class<?>[]{Statement.class}, (proxy, method, args) -> {
                        if (failureAt.equals(method.getName())) throw new IllegalStateException("native runtime failure");
                        if ("close".equals(method.getName())) closed.incrementAndGet();
                        return defaultValue(method.getReturnType());
                    });
            Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> "createStatement".equals(method.getName())
                            ? statement : defaultValue(method.getReturnType()));
            ExecutionRecordService records = new ExecutionRecordService(new JsonExecutionRecordRepository(
                    temporaryDirectory.resolve("runtime-records-" + failureAt)));
            Path work = temporaryDirectory.resolve("runtime-work-" + failureAt);
            DatabaseTerminalService service = new DatabaseTerminalService(config(), (db, user, password) -> connection,
                    records, Instant::now, work);
            service.connectDefault("session", "window");
            DatabaseTerminalView failed = service.execute("session", "window", "SELECT 1", 50, "admin");
            assertThat(failed.getResult().getStatus()).isEqualTo("FAILED");
            assertThat(failed.getResult().getMessage()).contains("native runtime failure");
            assertThat(failed.getConnection().isExecuting()).isFalse();
            assertThat(closed).hasValue(1);
            assertThat(work.resolve("active-sql")).isEmptyDirectory();
            assertThat(records.query(null).getRecords()).singleElement().satisfies(record -> {
                assertThat(record.getResult()).isEqualTo("FAILED");
                assertThat(record.getParameters().get("sql")).isEqualTo("SELECT 1");
            });
        }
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
        return connection(null);
    }

    private static Connection connection(java.sql.SQLWarning warning) {
        final boolean[] autoCommit = { true }; final boolean[] closed = { false };
        Statement statement = (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] { Statement.class },
                (proxy, method, args) -> "getWarnings".equals(method.getName()) ? warning : defaultValue(method.getReturnType()));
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
        return queryConnection(rowCount, null);
    }

    private static Connection queryConnection(int rowCount, Object override) {
        return queryConnection(rowCount, override, new AtomicInteger(), new AtomicInteger());
    }

    private static Connection queryConnection(int rowCount, Object override, AtomicInteger reads, AtomicInteger executions) {
        return queryConnection(rowCount, override, reads, executions, 1);
    }

    private static Connection queryConnection(int rowCount, Object override, AtomicInteger reads, AtomicInteger executions,
                                              int columnCount) {
        List<Integer> values = new ArrayList<Integer>();
        for (int value = 1; value <= rowCount; value++) values.add(value);
        final int[] index = { -1 };
        ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(ResultSetMetaData.class.getClassLoader(),
                new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> {
                    if ("getColumnCount".equals(method.getName())) return columnCount;
                    if ("getColumnLabel".equals(method.getName())) return "ID";
                    if ("getColumnTypeName".equals(method.getName())) return "INTEGER";
                    return defaultValue(method.getReturnType());
                });
        ResultSet resultSet = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class }, (proxy, method, args) -> {
                    if ("next".equals(method.getName())) { reads.incrementAndGet(); index[0]++; return index[0] < values.size(); }
                    if ("getMetaData".equals(method.getName())) return metadata;
                    if ("getObject".equals(method.getName())) return override instanceof java.sql.Clob
                            ? new javax.sql.rowset.serial.SerialClob(((java.sql.Clob) override).getSubString(1, (int)((java.sql.Clob)override).length()).toCharArray())
                            : override == null ? values.get(index[0]) : override;
                    if ("getString".equals(method.getName()) && override instanceof java.sql.Clob)
                        return ((java.sql.Clob) override).getSubString(1, (int) ((java.sql.Clob) override).length());
                    return defaultValue(method.getReturnType());
                });
        Statement statement = (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(),
                new Class<?>[] { Statement.class }, (proxy, method, args) -> {
                    if ("execute".equals(method.getName())) {
                        executions.incrementAndGet();
                        return !((String) args[0]).trim().toUpperCase(java.util.Locale.ROOT).startsWith("UPDATE");
                    }
                    if ("getUpdateCount".equals(method.getName())) return 1;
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

    private static Connection sourceConnection(String expectedType) {
        final String[] type = { null };
        final boolean[] read = { false };
        ResultSet rows = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> {
                    if ("next".equals(method.getName())) {
                        boolean present = !read[0] && expectedType.equals(type[0]); read[0] = true; return present;
                    }
                    if ("getString".equals(method.getName())) return "CREATE OR REPLACE PROCEDURE SOURCE_TEST AS BEGIN NULL; END;";
                    return defaultValue(method.getReturnType());
                });
        java.sql.PreparedStatement statement = (java.sql.PreparedStatement) Proxy.newProxyInstance(
                java.sql.PreparedStatement.class.getClassLoader(), new Class<?>[] { java.sql.PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("setString".equals(method.getName()) && Integer.valueOf(3).equals(args[0])) type[0] = (String) args[1];
                    if ("executeQuery".equals(method.getName())) return rows;
                    return defaultValue(method.getReturnType());
                });
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> "prepareStatement".equals(method.getName()) ? statement : defaultValue(method.getReturnType()));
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
