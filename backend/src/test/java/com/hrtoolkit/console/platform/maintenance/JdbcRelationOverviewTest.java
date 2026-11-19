package com.hrtoolkit.console.platform.maintenance;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcRelationOverviewTest {
    @Test void mysqlGraphsKeepIdentifierCaseAndUseOnlyRegisteredSchema() throws Exception {
        String schema = "Hr_Case";
        AtomicBoolean closed = new AtomicBoolean();
        Connection connection = fixture(Connection.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "setReadOnly": assertThat(args[0]).isEqualTo(true); return null;
                case "getCatalog": return schema;
                case "close": closed.set(true); return null;
                case "prepareStatement":
                    String query = (String) args[0];
                    String[][] data;
                    if (query.contains("INFORMATION_SCHEMA.TABLES")) {
                        data = new String[][] {{"Parent", "BASE TABLE"}, {"Child", "BASE TABLE"}, {"V_Parent", "VIEW"}};
                    } else if (query.contains("INFORMATION_SCHEMA.COLUMNS")) {
                        data = new String[][] {{"Parent", "Id"}, {"Child", "ParentId"}, {"Parent", "A"}, {"Parent", "B"}, {"Child", "CA"}, {"Child", "CB"}};
                    } else if (query.contains("INFORMATION_SCHEMA.KEY_COLUMN_USAGE")) {
                        data = new String[][] {{"Child", "ParentId", "Parent", "Id", "CASCADE", "fk_cascade"},
                                {"Child", "CA", "Parent", "A", "SET NULL", "fk_composite"},
                                {"Child", "CB", "Parent", "B", "SET NULL", "fk_composite"}};
                    } else if (query.contains("INFORMATION_SCHEMA.VIEW_TABLE_USAGE")) {
                        data = new String[][] {{"V_Parent", "Parent"}};
                    } else if (query.contains("INFORMATION_SCHEMA.TRIGGERS")) {
                        data = new String[0][];
                    } else {
                        throw new AssertionError(query);
                    }
                    return fixture(PreparedStatement.class, (statement, action, values) -> {
                        switch (action.getName()) {
                            case "setString": assertThat(values[1]).isEqualTo(schema); return null;
                            case "setQueryTimeout": case "setMaxRows": case "close": return null;
                            case "executeQuery":
                                AtomicInteger row = new AtomicInteger(-1);
                                return fixture(ResultSet.class, (result, get, column) -> {
                                    switch (get.getName()) {
                                        case "next": return row.incrementAndGet() < data.length;
                                        case "getString": return data[row.get()][(Integer) column[0] - 1];
                                        case "close": return null;
                                        default: throw new AssertionError(get.getName());
                                    }
                                });
                            default: throw new AssertionError(action.getName());
                        }
                    });
                default: throw new AssertionError(method.getName());
            }
        });
        JdbcRelationOverview reader = JdbcRelationOverview.forMysql(eligible -> connection, schema);
        assertThat(reader.analyze("V_Parent", "both", 1, false, "references", () -> true))
                .containsEntry("databaseType", "MYSQL")
                .hasEntrySatisfying("edges", edges -> assertThat(edges.toString()).contains("VIEW_REFERENCE"));
        assertThat(reader.analyze("Parent.Id", "both", 1, false, "update", () -> true))
                .hasEntrySatisfying("edges", edges -> assertThat(edges.toString()).contains("CASCADE"));
        assertThat(reader.analyze("Parent.a", "both", 1, false, "update", () -> true))
                .hasEntrySatisfying("nodes", nodes -> assertThat(nodes.toString()).contains("Child.CA", "Child.CB"));
        assertThat(reader.analyze("parent.Id", "both", 1, false, "update", () -> true)).containsEntry("rootId", null);
        assertThat(reader.analyze("Other.Parent.Id", "both", 1, false, "update", () -> true)).containsEntry("rootId", null);
        assertThat(closed).isTrue();
    }

    @Test void lockFailureIsConfirmedBeforeOpeningDamengJdbc() {
        JdbcRelationOverview reader = JdbcRelationOverview.forDameng(eligible -> {
            throw new AssertionError("JDBC opened without a lease");
        }, "HR_LOCAL").withReadGuard(() -> {
            throw new IOException("private registry detail");
        });

        assertThatThrownBy(() -> reader.countTables(() -> true))
                .isExactlyInstanceOf(JdbcRelationOverview.ConfirmedReadFailure.class)
                .hasMessage("Local database metadata read failed")
                .hasNoCause();
    }

    @Test void workerKeepsTheDamengLeaseUntilJdbcReturnsAfterCancellation() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch jdbcStarted = new CountDownLatch(1);
        CountDownLatch jdbcInterrupted = new CountDownLatch(1);
        CountDownLatch jdbcCanReturn = new CountDownLatch(1);
        CountDownLatch leaseReleased = new CountDownLatch(1);
        AtomicBoolean leased = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        Connection connection = fixture(Connection.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "setReadOnly":
                    assertThat(leased).isTrue();
                    jdbcStarted.countDown();
                    while (true) {
                        try {
                            if (!jdbcCanReturn.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test did not release JDBC");
                            throw new SQLException("End of fixture read");
                        } catch (InterruptedException cancelled) {
                            jdbcInterrupted.countDown();
                        }
                    }
                case "close":
                    assertThat(leased).isTrue();
                    closed.set(true);
                    return null;
                default: throw new AssertionError(method.getName());
            }
        });
        JdbcRelationOverview reader = JdbcRelationOverview.forDameng(eligible -> {
            assertThat(leased).isTrue();
            return connection;
        }, "HR_LOCAL").withReadGuard(() -> {
            leased.set(true);
            return () -> {
                assertThat(closed).isTrue();
                leased.set(false);
                leaseReleased.countDown();
            };
        });

        try {
            Future<Integer> read = worker.submit(() -> reader.countTables(() -> true));
            assertThat(jdbcStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(read.cancel(true)).isTrue();
            assertThat(jdbcInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(leased).isTrue();
            assertThat(leaseReleased.getCount()).isEqualTo(1);

            jdbcCanReturn.countDown();
            assertThat(leaseReleased.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            jdbcCanReturn.countDown();
            worker.shutdownNow();
        }
    }

    @Test void damengCountsOnlyBaseTablesInTheExactEscapedSchema() throws SQLException {
        String schema = "HR_LOCAL";
        DatabaseMetaData metadata = fixture(DatabaseMetaData.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getSearchStringEscape": return "!";
                case "getSchemas":
                    assertThat(args).containsExactly(null, "HR!_LOCAL");
                    return rows(2, (row, column) -> "TABLE_SCHEM".equals(column)
                            ? (row == 0 ? "hr_local" : schema) : null);
                case "getTables":
                    assertThat(args[0]).isNull();
                    assertThat(args[1]).isEqualTo("HR!_LOCAL");
                    assertThat((String[]) args[3]).containsExactly("TABLE");
                    return rows(4, (row, column) -> {
                        if ("TABLE_SCHEM".equals(column)) return row == 1 ? "HRXLOCAL" : schema;
                        if ("TABLE_TYPE".equals(column)) return row == 2 ? "VIEW" : "TABLE";
                        if ("TABLE_CAT".equals(column)) return row == 3 ? "another-catalog" : null;
                        throw new AssertionError(column);
                    });
                default: throw new AssertionError(method.getName());
            }
        });
        Connection connection = fixture(Connection.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getCatalog": return null;
                case "setReadOnly": assertThat(args).containsExactly(true); return null;
                case "getMetaData": return metadata;
                case "close": return null;
                default: throw new AssertionError(method.getName());
            }
        });
        assertThat(JdbcRelationOverview.forDameng(eligible -> connection, schema).countTables(() -> true)).isEqualTo(1);
    }

    @Test void damengAnalysisUsesRegisteredSchemaAndHoldsLeaseThroughConnectionClose() throws SQLException {
        AtomicBoolean leased = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        AtomicInteger dictionaryReads = new AtomicInteger();
        DatabaseMetaData metadata = fixture(DatabaseMetaData.class, (proxy, method, args) -> {
            if ("getSearchStringEscape".equals(method.getName())) return "!";
            if ("getSchemas".equals(method.getName())) {
                assertThat(args).containsExactly(null, "HR!_LOCAL");
                return rows(1, (row, column) -> "TABLE_SCHEM".equals(column) ? "HR_LOCAL" : null);
            }
            throw new AssertionError(method.getName());
        });
        Connection connection = fixture(Connection.class, (proxy, method, args) -> {
            assertThat(leased).isTrue();
            switch (method.getName()) {
                case "setReadOnly": assertThat(args).containsExactly(true); return null;
                case "getCatalog": return null;
                case "getMetaData": return metadata;
                case "close": closed.set(true); return null;
                case "prepareStatement":
                    dictionaryReads.incrementAndGet();
                    String sql = (String) args[0];
                    return fixture(PreparedStatement.class, (p, operation, values) -> {
                        switch (operation.getName()) {
                            case "setString": assertThat(values[1]).isEqualTo("HR_LOCAL"); return null;
                            case "setQueryTimeout":
                            case "setMaxRows":
                            case "close": return null;
                            case "executeQuery":
                                if (sql.contains("FROM ALL_OBJECTS A")) {
                                    return rows(1, (row, column) -> new String[] {"1", "EMP", "TABLE"}[(Integer) column - 1]);
                                }
                                if (sql.contains("FROM ALL_TAB_COLUMNS")) {
                                    return rows(1, (row, column) -> (Integer) column == 1 ? "EMP" : "ID");
                                }
                                return rows(0, (row, column) -> null);
                            default: throw new AssertionError(operation.getName());
                        }
                    });
                default: throw new AssertionError(method.getName());
            }
        });
        JdbcRelationOverview reader = JdbcRelationOverview.forDameng(eligible -> connection, "HR_LOCAL")
                .withReadGuard(() -> {
                    closed.set(false);
                    leased.set(true);
                    return () -> {
                        assertThat(closed).isTrue();
                        leased.set(false);
                    };
                });

        assertThat(reader.analyze("OTHER.EMP.ID", "both", 1, false, "update", () -> true))
                .containsEntry("schema", "HR_LOCAL");
        assertThat(dictionaryReads).hasValue(0);
        assertThat(reader.analyze("EMP.ID", "both", 1, false, "update", () -> true))
                .containsEntry("schema", "HR_LOCAL").containsEntry("analysis", "update")
                .containsEntry("rootId", "object:1:column:ID");
        assertThat(dictionaryReads).hasValue(5);
        assertThat(leased).isFalse();
    }

    @Test void mysqlSourceOnlyReturnsTheExactRegisteredDatabaseAndObject() throws SQLException {
        String schema = "HR_Registered";
        java.util.concurrent.atomic.AtomicReference<String> returnedSchema = new java.util.concurrent.atomic.AtomicReference<>(schema);
        java.util.concurrent.atomic.AtomicReference<String> returnedName = new java.util.concurrent.atomic.AtomicReference<>("MixedCase");
        AtomicBoolean readOnly = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        JdbcRelationOverview reader = JdbcRelationOverview.forMysql(eligible -> fixture(Connection.class,
                (connection, method, args) -> {
                    switch (method.getName()) {
                        case "getCatalog": return schema;
                        case "setReadOnly":
                            assertThat(args).containsExactly(true);
                            readOnly.set(true);
                            return null;
                        case "setAutoCommit": assertThat(args).containsExactly(false); return null;
                        case "close": closed.set(true); return null;
                        case "prepareStatement":
                            assertThat(readOnly).isTrue();
                            assertThat(args).containsExactly("CALL `Tool_Meta`.hr_toolkit_read_object(?,?)");
                            return fixture(PreparedStatement.class, (statement, action, values) -> {
                                switch (action.getName()) {
                                    case "setString":
                                        assertThat(values[1]).isEqualTo((Integer) values[0] == 1 ? "MixedCase" : "FUNCTION");
                                        return null;
                                    case "setMaxRows": assertThat(values).containsExactly(2); return null;
                                    case "setQueryTimeout": assertThat(values).containsExactly(5); return null;
                                    case "close": return null;
                                    case "executeQuery":
                                        AtomicInteger index = new AtomicInteger();
                                        return fixture(ResultSet.class, (result, step, columns) -> {
                                            switch (step.getName()) {
                                                case "next": return index.getAndIncrement() == 0;
                                                case "getString":
                                                    return new String[]{returnedSchema.get(), returnedName.get(), "FUNCTION"}[(Integer) columns[0] - 1];
                                                case "getObject":
                                                    assertThat(columns).containsExactly(7);
                                                    return "RETURN 1";
                                                case "close": return null;
                                                default: throw new AssertionError(step.getName());
                                            }
                                        });
                                    default: throw new AssertionError(action.getName());
                                }
                            });
                        default: throw new AssertionError(method.getName());
                    }
                }), schema, "Tool_Meta");
        assertThat(reader.objectSource("MixedCase", "FUNCTION", 0, 0, () -> true))
                .containsEntry("text", "RETURN 1\n");
        closed.set(false);
        returnedSchema.set("OtherDatabase");
        assertThatThrownBy(() -> reader.objectSource("MixedCase", "FUNCTION", 0, 0, () -> true))
                .isInstanceOf(JdbcRelationOverview.ConfirmedReadFailure.class);
        assertThat(closed).isTrue();
        returnedSchema.set(schema);
        returnedName.set("mixedcase");
        assertThatThrownBy(() -> reader.objectSource("MixedCase", "FUNCTION", 0, 0, () -> true))
                .isInstanceOf(JdbcRelationOverview.ConfirmedReadFailure.class);
    }

    @Test void objectSourceReadsOnlyTheExactObjectAndResumesInsideALongDictionaryRow() throws SQLException {
        AtomicBoolean guarded = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        AtomicInteger lastLine = new AtomicInteger();
        String full = String.join("", java.util.Collections.nCopies(6999, "测")) + "😀RETURN 1;";
        java.util.concurrent.atomic.AtomicReference<String> definition = new java.util.concurrent.atomic.AtomicReference<>(full);
        DatabaseMetaData metadata = fixture(DatabaseMetaData.class, (proxy, method, args) -> {
            if ("getSearchStringEscape".equals(method.getName())) return "!";
            if ("getSchemas".equals(method.getName())) {
                assertThat(args).containsExactly(null, "HR!_LOCAL");
                return rows(1, (row, column) -> "TABLE_SCHEM".equals(column) ? "HR_LOCAL" : null);
            }
            throw new AssertionError(method.getName());
        });
        JdbcRelationOverview reader = JdbcRelationOverview.forDameng(eligible -> fixture(Connection.class,
                (connection, method, args) -> {
                    assertThat(guarded).isTrue();
                    switch (method.getName()) {
                        case "setReadOnly": assertThat(args).containsExactly(true); return null;
                        case "getCatalog": return null;
                        case "getMetaData": return metadata;
                        case "close": closed.set(true); return null;
                        case "prepareStatement":
                            assertThat(args[0].toString()).contains("FROM ALL_SOURCE S", "FROM ALL_OBJECTS", "COALESCE(S.LINE,0)>=?");
                            return fixture(PreparedStatement.class, (statement, action, values) -> {
                                switch (action.getName()) {
                                    case "setString":
                                        String[] expected = {"HR_LOCAL", "F_CALC", null, "FUNCTION", "FUNCTION", "PROC", "FUNCTION"};
                                        assertThat(values[1]).isEqualTo(expected[(Integer) values[0] - 1]); return null;
                                    case "setInt": lastLine.set((Integer) values[1]); return null;
                                    case "setQueryTimeout":
                                    case "setMaxRows":
                                    case "close": return null;
                                    case "executeQuery":
                                        AtomicInteger index = new AtomicInteger(-1);
                                        return fixture(ResultSet.class, (result, step, columns) -> {
                                            switch (step.getName()) {
                                                case "next": return index.incrementAndGet() == 0;
                                                case "getInt": return 1;
                                                case "getString": return (Integer) columns[0] == 2 ? "HR_LOCAL" : "F_CALC";
                                                case "getObject": return definition.get();
                                                case "close": return null;
                                                default: throw new AssertionError(step.getName());
                                            }
                                        });
                                    default: throw new AssertionError(action.getName());
                                }
                            });
                        default: throw new AssertionError(method.getName());
                    }
                }), "HR_LOCAL").withReadGuard(() -> {
            closed.set(false);
            guarded.set(true);
            return () -> {
                assertThat(closed).isTrue();
                guarded.set(false);
            };
        });

        assertThatThrownBy(() -> reader.objectSource("F_CALC", "TABLE", 0, 0, () -> true))
                .isInstanceOf(IllegalArgumentException.class);
        java.util.Map<String, Object> first = reader.objectSource("F_CALC", "FUNCTION", 0, 0, () -> true);
        assertThat(first).containsEntry("schema", "HR_LOCAL").containsEntry("name", "F_CALC")
                .containsEntry("type", "FUNCTION").containsEntry("nextLine", 1).containsEntry("nextOffset", 6999);
        assertThat(lastLine).hasValue(0);
        String sourceVersion = (String) first.get("sourceVersion");
        assertThat(sourceVersion).matches("[0-9a-f]{64}");
        java.util.Map<String, Object> second = reader.objectSource("F_CALC", "FUNCTION", 1, 6999, sourceVersion, () -> true);
        assertThat(second).containsEntry("nextLine", null).containsEntry("nextOffset", null);
        assertThat(first.get("text").toString() + second.get("text")).isEqualTo(full + "\n");
        assertThat(lastLine).hasValue(0);
        definition.set(full.replace("RETURN 1", "RETURN 2"));
        assertThat(reader.objectSource("F_CALC", "FUNCTION", 1, 6999, sourceVersion, () -> true))
                .containsEntry("changed", true).containsEntry("text", "").containsEntry("nextLine", null);
        java.util.Map<String, Object> refreshed = reader.objectSource("F_CALC", "FUNCTION", 0, 0, () -> true);
        assertThat(refreshed.get("sourceVersion")).isNotEqualTo(sourceVersion);
        assertThat(guarded).isFalse();
    }

    @Test void sourceQueryPrefersExactTypesAndRejectsAmbiguousNativeAliases() throws SQLException {
        org.h2.jdbcx.JdbcDataSource database = new org.h2.jdbcx.JdbcDataSource();
        database.setURL("jdbc:h2:mem:" + java.util.UUID.randomUUID());
        try (Connection setup = database.getConnection(); java.sql.Statement sql = setup.createStatement()) {
            sql.execute("CREATE TABLE ALL_USERS (USERNAME VARCHAR)");
            sql.execute("INSERT INTO ALL_USERS VALUES ('HR'), ('OTHER')");
            sql.execute("CREATE TABLE ALL_OBJECTS (OWNER VARCHAR, OBJECT_NAME VARCHAR, OBJECT_TYPE VARCHAR)");
            sql.execute("CREATE TABLE ALL_SOURCE (OWNER VARCHAR, NAME VARCHAR, TYPE VARCHAR, LINE INT, TEXT VARCHAR)");
            sql.execute("INSERT INTO ALL_OBJECTS VALUES ('HR','F','FUNCTION'), ('HR','P','PROCEDURE'), "
                    + "('HR','T','TRIGGER'), ('HR','CLASH','FUNCTION'), ('HR','CLASH','PROCEDURE'), ('OTHER','F','FUNCTION')");
            sql.execute("INSERT INTO ALL_SOURCE VALUES ('HR','F','FUNCTION',1,'actual function'), "
                    + "('HR','F','PROC',1,'native duplicate'), ('HR','P','PROC',1,'native procedure'), "
                    + "('HR','P','PROC',2,'second line'), ('HR','T','TRIG',NULL,'native trigger'), "
                    + "('HR','CLASH','PROC',1,'ambiguous'), ('OTHER','F','FUNCTION',1,'different owner')");
            DatabaseMetaData metadata = fixture(DatabaseMetaData.class, (proxy, method, args) -> {
                if ("getSearchStringEscape".equals(method.getName())) return "!";
                if ("getSchemas".equals(method.getName())) {
                    assertThat(args).containsExactly(null, "HR");
                    throw new SQLException("Fixture JDBC metadata permission", "28000", -5504);
                }
                throw new AssertionError(method.getName());
            });
            JdbcRelationOverview reader = JdbcRelationOverview.forDameng(eligible -> {
                Connection delegate = database.getConnection();
                return fixture(Connection.class, (proxy, method, args) -> {
                    if ("getMetaData".equals(method.getName())) return metadata;
                    if ("getCatalog".equals(method.getName())) return null;
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
            }, "HR");
            assertThat(reader.objectSource("F", "FUNCTION", 0, 0, () -> true)).containsEntry("text", "actual function\n");
            assertThat(reader.objectSource("P", "PROCEDURE", 0, 0, () -> true))
                    .containsEntry("text", "native procedure\nsecond line\n");
            assertThat(reader.objectSource("T", "TRIGGER", 0, 0, () -> true)).containsEntry("text", "native trigger\n");
            assertThat(reader.objectSource("CLASH", "FUNCTION", 0, 0, () -> true)).containsEntry("text", "");
            assertThat(reader.objectSource("F", "PROCEDURE", 0, 0, () -> true)).containsEntry("text", "");
        }
    }

    @Test void mysqlCountsOnlyBaseTablesWithTheExactCatalogSpelling() throws SQLException {
        Connection connection = mysql("Hr_Local", "hr_local", "Hr_Local");
        assertThat(JdbcRelationOverview.forMysql(eligible -> connection, "Hr_Local").countTables(() -> true)).isEqualTo(2);
    }

    @Test void mysqlRejectsAnInvisibleExactCatalogBeforeQueryingTables() {
        Connection connection = mysql("Hr_Local", "hr_local");
        assertThatThrownBy(() -> JdbcRelationOverview.forMysql(eligible -> connection, "Hr_Local").countTables(() -> true))
                .isInstanceOf(SQLException.class);
    }

    @Test void doesNotStartFetchingRowsWhenMetadataReturnsAfterEligibilityWasLost() {
        AtomicBoolean eligible = new AtomicBoolean(true);
        AtomicInteger fetches = new AtomicInteger();
        AtomicBoolean rowsClosed = new AtomicBoolean();
        AtomicBoolean connectionClosed = new AtomicBoolean();
        ResultSet rows = fixture(ResultSet.class, (proxy, method, args) -> {
            if ("close".equals(method.getName())) { rowsClosed.set(true); return null; }
            if ("next".equals(method.getName())) { fetches.incrementAndGet(); return false; }
            throw new AssertionError(method.getName());
        });
        DatabaseMetaData metadata = fixture(DatabaseMetaData.class, (proxy, method, args) -> {
            if ("getSearchStringEscape".equals(method.getName())) return "\\";
            if ("getSchemas".equals(method.getName())) { eligible.set(false); return rows; }
            throw new AssertionError(method.getName());
        });
        Connection connection = fixture(Connection.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getCatalog": return "FIXTURE";
                case "getMetaData": return metadata;
                case "setReadOnly": return null;
                case "close": connectionClosed.set(true); return null;
                default: throw new AssertionError(method.getName());
            }
        });
        DataSource source = fixture(DataSource.class, (proxy, method, args) -> {
            if ("getConnection".equals(method.getName())) return connection;
            throw new AssertionError(method.getName());
        });
        assertThatThrownBy(() -> new JdbcRelationOverview(source, "FIXTURE", "LOCAL").countTables(eligible::get))
                .isInstanceOf(SQLException.class);
        assertThat(fetches).hasValue(0);
        assertThat(rowsClosed).isTrue();
        assertThat(connectionClosed).isTrue();
    }

    private static <T> T fixture(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler));
    }

    private static Connection mysql(String expectedCatalog, String... visibleCatalogs) {
        AtomicBoolean readOnly = new AtomicBoolean();
        return fixture(Connection.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getCatalog": return expectedCatalog;
                case "setReadOnly": readOnly.set((Boolean) args[0]); return null;
                case "prepareStatement":
                    assertThat(readOnly).isTrue();
                    String sql = (String) args[0];
                    if (sql.equals("SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
                        return mysqlStatement(expectedCatalog, visibleCatalogs);
                    }
                    assertThat(visibleCatalogs).contains(expectedCatalog);
                    assertThat(sql).isEqualTo("SELECT TABLE_SCHEMA FROM information_schema.TABLES "
                            + "WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE'");
                    return mysqlStatement(expectedCatalog, "hr_local", expectedCatalog, expectedCatalog, "other");
                case "close": return null;
                default: throw new AssertionError(method.getName());
            }
        });
    }

    private static PreparedStatement mysqlStatement(String expectedCatalog, String... values) {
        AtomicBoolean bound = new AtomicBoolean();
        return fixture(PreparedStatement.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "setString":
                    assertThat(args).containsExactly(1, expectedCatalog);
                    bound.set(true);
                    return null;
                case "setMaxRows": assertThat(args).containsExactly(MaintenanceResult.MAX_TABLES + 1); return null;
                case "executeQuery":
                    assertThat(bound).isTrue();
                    return rows(values.length, (row, column) -> values[row]);
                case "close": return null;
                default: throw new AssertionError(method.getName());
            }
        });
    }

    private static ResultSet rows(int count, BiFunction<Integer, Object, String> getString) {
        AtomicInteger index = new AtomicInteger(-1);
        return fixture(ResultSet.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "next": return index.incrementAndGet() < count;
                case "getString": return getString.apply(index.get(), args[0]);
                case "close": return null;
                default: throw new AssertionError(method.getName());
            }
        });
    }
}
