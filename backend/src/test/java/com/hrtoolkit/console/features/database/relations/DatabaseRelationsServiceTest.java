package com.hrtoolkit.console.features.database.relations;

import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalRuntime;
import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;

class DatabaseRelationsServiceTest {
    @Test void blankDoesNotConnect() {
        Fixture f = new Fixture();
        Map<String, Object> graph = f.inspect(" ", "both");
        assertThat(list(graph, "nodes")).isEmpty();
        assertThat(f.connections).isZero();
        assertThat(graph).containsEntry("schema", "HR3").containsEntry("truncated", false);
    }

    @Test void nativeEdgesArePrimaryAndNeverClaimReadWrite() {
        Fixture f = new Fixture();
        Map<String, Object> graph = f.inspect("EMP", "both");
        assertThat(list(graph, "nodes")).extracting(n -> n.get("name")).contains("EMP", "P", "V");
        assertThat(list(graph, "edges")).anySatisfy(e -> {
            assertThat(e).containsEntry("source", "object:2").containsEntry("target", "object:1")
                    .containsEntry("kind", "DEPENDENCY").containsEntry("confidence", "resolved")
                    .containsEntry("evidence", "SYS.SYSDEPENDENCIES");
            assertThat(e.keySet()).contains("code", "line");
        });
        assertThat(list(graph, "edges")).allSatisfy(e -> assertThat(e.get("kind")).isNotIn("READ", "WRITE", "CALL"));
        assertThat(f.sql).anySatisfy(sql -> assertThat(sql).contains("REFED_ID", "SYS.SYSOBJECTS", "ALL_OBJECTS"));
        assertThat(f.sql).allSatisfy(sql -> assertThat(sql).doesNotContain("SYS.SYSUSERS", "U.NAME"));
    }

    @Test void directionFollowsDependencyArrowAndKeepsSelectedNode() {
        Fixture f = new Fixture();
        assertThat(list(f.inspect("EMP", "downstream"), "nodes")).hasSize(1);
        assertThat(list(f.inspect("EMP", "upstream"), "nodes")).hasSize(3);
        assertThat(list(f.inspect("P", "downstream"), "nodes")).extracting(n -> n.get("name")).contains("P", "EMP");
        assertThat(f.connections).isEqualTo(1);
    }

    @Test void bareColumnReturnsCandidatesWithoutPretendingToResolveOwnership() {
        Fixture f = new Fixture();
        Map<String, Object> graph = f.inspect("ID", "both");
        assertThat(list(graph, "nodes")).extracting(n -> n.get("name")).containsExactly("EMP.ID", "DEPT.ID");
        assertThat(list(graph, "edges")).isEmpty();
        assertThat(graph.get("warnings").toString()).contains("多个候选");
    }

    @Test void fieldEvidenceIsPotentialWithLineAndSanitizedCode() {
        Fixture f = new Fixture();
        f.sources = rows(row("P", "PROC", 1, "BEGIN\nSELECT e.ID FROM EMP e;\nEND;"));
        Map<String, Object> graph = f.inspect("EMP.ID", "upstream");
        assertThat(list(graph, "nodes")).extracting(n -> n.get("name")).contains("EMP.ID", "P");
        assertThat(list(graph, "edges")).singleElement().satisfies(e -> {
            assertThat(e).containsEntry("kind", "POTENTIAL_REFERENCE").containsEntry("confidence", "potential")
                    .containsEntry("line", 2).containsEntry("evidence", "ALL_SOURCE");
            assertThat(e.get("code").toString()).contains("e.ID");
        });
    }

    @Test void excludesCommentsStringsSubstringsAndForeignQualifiedReferences() {
        Fixture f = new Fixture(); f.dependencies.clear();
        f.sources = rows(row("P", "PROC", 1, "BEGIN\n-- EMP ID\n/* EMP\n ID */\nx := 'EMP ID';\nx := q'[EMP ID]';\nSELECT EMPLOYEE_ID FROM OTHER.EMP;\nEND;"));
        assertThat(list(f.inspect("EMP", "upstream"), "edges")).isEmpty();
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
    }

    @Test void recognizesQuotedIdentifiersButKeepsTextEvidencePotential() {
        Fixture f = new Fixture(); f.dependencies.clear();
        f.sources = rows(row("P", "PROC", 1, "SELECT \"EMP\".\"ID\" FROM \"HR3\".\"EMP\";"));
        assertThat(list(f.inspect("\"HR3\".\"EMP\".\"ID\"", "upstream"), "edges"))
                .singleElement().satisfies(e -> assertThat(e).containsEntry("confidence", "potential"));
    }

    @Test void rejectsOtherSchemasAndSqlInputWithoutScanning() {
        Fixture f = new Fixture();
        assertThat(list(f.inspect("OTHER.EMP.ID", "both"), "nodes")).isEmpty();
        assertThat(list(f.inspect("EMP; DROP TABLE EMP", "both"), "nodes")).isEmpty();
        assertThatThrownBy(() -> f.inspect("EMP", "sideways")).isInstanceOf(IllegalArgumentException.class);
        assertThat(f.connections).isZero();
    }

    @Test void failureIsExplicitPartialAndDoesNotLeakJdbcSecrets() {
        Fixture f = new Fixture(); f.failDependencies = true;
        Map<String, Object> graph = f.inspect("EMP", "both");
        assertThat(graph).containsEntry("truncated", true);
        assertThat(graph.get("warnings").toString()).contains("无法完整读取原生依赖字典").doesNotContain("secret");
        assertThat(list(graph, "nodes")).isNotEmpty();
    }

    @Test void capsObjectsAndSourceCoverageAndCachesThePartialSnapshot() {
        Fixture f = new Fixture(); f.objects.clear(); f.sources.clear();
        for (int i = 1; i <= 5001; i++) f.objects.add(row(i, "P" + i, "PROCEDURE"));
        for (int i = 1; i <= 501; i++) f.sources.add(row("P" + i, "PROC", 1, "BEGIN NULL; END;"));
        Map<String, Object> graph = f.inspect("P1", "both");
        assertThat(graph).containsEntry("truncated", true);
        assertThat(graph.get("warnings").toString()).contains("5000 个上限", "500 个对象上限");
        f.inspect("P2", "both");
        assertThat(f.connections).isEqualTo(1);
        assertThat(f.timeouts).isNotEmpty().allMatch(t -> t == 5);
        assertThat(f.timeouts).hasSize(f.sql.size());
        assertThat(f.maxRows).hasSize(f.sql.size()).allMatch(n -> n > 0 && n <= 100001);
        assertThat(f.sql).hasSize(5);
    }

    @Test void nativeEndpointsOutsideLoadedSchemaCannotLeakIntoGraph() {
        Fixture f = new Fixture(); f.dependencies.add(row(2, 9999));
        assertThat(list(f.inspect("EMP", "both"), "edges"))
                .allSatisfy(e -> assertThat(e.get("target")).isNotEqualTo("object:9999"));
    }

    @Test void bindingChangeInvalidatesCacheAndUsesOnlyConfiguredCredentials() {
        Fixture f = new Fixture(); f.inspect("EMP", "both");
        f.config.getInitialization().getDatabase().setUsername("NEXT");
        assertThat(f.inspect("EMP", "both")).containsEntry("schema", "NEXT");
        assertThat(f.connections).isEqualTo(2);
        assertThat(f.users).containsExactly("HR3", "NEXT");
    }

    @Test void refusesNonDmWithoutConnecting() {
        Fixture f = new Fixture(); f.config.getInitialization().getDatabase().setType("MYSQL");
        assertThat(f.inspect("EMP", "both").get("warnings").toString()).contains("仅支持达梦");
        assertThat(f.connections).isZero();
    }

    @Test void connectionFailureIsSanitizedWithoutRetainingItsCause() {
        Fixture f = new Fixture(); f.failConnection = true;
        assertThatThrownBy(() -> f.inspect("EMP", "both")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("数据库元数据连接失败，请检查连接配置和权限").hasNoCause();
    }

    @Test void returnedCollectionsCannotPoisonTheCachedSnapshot() {
        Fixture f = new Fixture();
        Map<String, Object> first = f.inspect("EMP", "upstream");
        list(first, "edges").get(0).put("target", "foreign");
        list(first, "nodes").clear();
        assertThat(list(f.inspect("EMP", "upstream"), "edges"))
                .allSatisfy(e -> assertThat(e.get("target")).isNotEqualTo("foreign"));
    }

    @Test void routineIncludesFieldCandidatesOnlyFromItsNativeTableDependencies() {
        Fixture f = new Fixture();
        Map<String, Object> graph = f.inspect("P", "downstream");
        assertThat(list(graph, "nodes")).extracting(n -> n.get("name")).contains("EMP.ID").doesNotContain("DEPT.ID");
        assertThat(list(graph, "edges")).anySatisfy(e -> assertThat(e).containsEntry("source", "object:2")
                .containsEntry("target", "object:1:column:ID").containsEntry("confidence", "potential")
                .containsEntry("kind", "POTENTIAL_REFERENCE"));
    }

    @Test void sourceOnlyObjectCandidateIsConsistentFromEitherEndWithoutInventingFields() {
        Fixture f = new Fixture(); f.dependencies.clear();
        f.sources = rows(row("P", "PROC", 1,
                "BEGIN SELECT ID FROM EMP; -- V\n x := 'DEPT'; SELECT ID FROM OTHER.DEPT; END;"));
        List<Map<String, Object>> incoming = list(f.inspect("EMP", "upstream"), "edges");
        Map<String, Object> downstream = f.inspect("P", "downstream");
        assertThat(incoming).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("source", "object:2").containsEntry("target", "object:1")
                .containsEntry("kind", "POTENTIAL_REFERENCE").containsEntry("confidence", "potential")
                .containsEntry("evidence", "ALL_SOURCE").containsEntry("line", 1));
        assertThat(list(downstream, "edges")).containsExactlyElementsOf(incoming);
        assertThat(list(downstream, "nodes")).extracting(n -> n.get("name")).containsExactly("P", "EMP");
        assertThat(list(f.inspect("P", "both"), "edges")).containsExactlyElementsOf(incoming);
        assertThat(list(f.inspect("P", "upstream"), "edges")).isEmpty();
    }

    @Test void triggerAttachmentAndNativeDependencyRetainTheirDistinctSemantics() {
        Fixture f = new Fixture();
        f.objects.add(row(5, "T", "TRIGGER")); f.triggers.add(row("T", "EMP"));
        Map<String, Object> graph = f.inspect("T", "downstream");
        assertThat(list(graph, "edges")).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("kind", "TRIGGER_ATTACHMENT").containsEntry("confidence", "configured")
                .containsEntry("evidence", "ALL_TRIGGERS"));
        Fixture nativeTrigger = new Fixture(); nativeTrigger.objects.add(row(5, "T", "TRIGGER"));
        nativeTrigger.triggers.add(row("T", "EMP")); nativeTrigger.triggers.add(row("T", "EMP"));
        nativeTrigger.dependencies.add(row(5, 1));
        List<Map<String, Object>> edges = list(nativeTrigger.inspect("T", "downstream"), "edges");
        assertThat(edges).hasSize(2).allSatisfy(e -> assertThat(e)
                .containsEntry("source", "object:5").containsEntry("target", "object:1"));
        assertThat(edges).anySatisfy(e -> assertThat(e).containsEntry("kind", "DEPENDENCY")
                .containsEntry("confidence", "resolved").containsEntry("evidence", "SYS.SYSDEPENDENCIES"));
        assertThat(edges).anySatisfy(e -> assertThat(e).containsEntry("kind", "TRIGGER_ATTACHMENT")
                .containsEntry("confidence", "configured").containsEntry("evidence", "ALL_TRIGGERS"));
    }

    @Test void checksAuthorizationBeforeMetadataAndAgainBeforeReturningCachedGraph() {
        Fixture f = new Fixture();
        DatabaseRelationsService service = new DatabaseRelationsService(f.config, (db, u, p) -> f.connection());
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> service.inspect("EMP", "both", () -> calls.incrementAndGet() < 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(calls.get()).isEqualTo(3);
        service.close();
    }

    @Test void waitingInspectionHasBoundedLockWaitAndRechecksAuthorizationAfterAcquiringIt() throws Exception {
        Fixture f = new Fixture();
        DatabaseRelationsService service = new DatabaseRelationsService(f.config, (db, u, p) -> f.connection());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> first = executor.submit(() -> service.inspect("EMP", "both", () -> {
            entered.countDown(); try { release.await(2, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return true;
        }));
        try {
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();
            assertThatThrownBy(() -> service.inspect("EMP", "both")).isInstanceOf(IllegalArgumentException.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1500);
            release.countDown(); first.get(3, TimeUnit.SECONDS);
            assertThatThrownBy(() -> service.inspect("EMP", "both", () -> false)).isInstanceOf(IllegalArgumentException.class);
        } finally { release.countDown(); executor.shutdownNow(); service.close(); }
    }

    @Test void connectTimeoutClosesLateConnectionAndDoesNotCacheFailure() throws Exception {
        Fixture f = new Fixture();
        CountDownLatch release = new CountDownLatch(1), closed = new CountDownLatch(1);
        DatabaseRelationsService service = new DatabaseRelationsService(f.config, (db, u, p) -> {
            while (true) {
                try { release.await(); break; } catch (InterruptedException ignored) { }
            }
            return f.proxy(Connection.class, (proxy, method, args) -> {
                if (method.getName().equals("close")) { closed.countDown(); return null; }
                throw new AssertionError("Late connection must only be closed");
            });
        });
        try {
            long start = System.nanoTime();
            assertThatThrownBy(() -> service.inspect("EMP", "both")).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("数据库元数据连接失败，请检查连接配置和权限").hasNoCause();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(6500);
            release.countDown(); assertThat(closed.await(1, TimeUnit.SECONDS)).isTrue();
        } finally { release.countDown(); service.close(); }
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Map<String, Object> graph, String name) {
        return (List<Map<String, Object>>) graph.get(name);
    }
    static Object[] row(Object... values) { return values; }
    static List<Object[]> rows(Object[]... values) { return new ArrayList<Object[]>(Arrays.asList(values)); }

    static class Fixture {
        final ToolkitConfig config = ToolkitConfig.defaults();
        final List<String> sql = new ArrayList<>(), users = new ArrayList<>();
        final List<Integer> timeouts = new ArrayList<>(), maxRows = new ArrayList<>();
        List<Object[]> objects = rows(row(1, "EMP", "TABLE"), row(2, "P", "PROCEDURE"), row(3, "V", "VIEW"), row(4, "DEPT", "TABLE"));
        List<Object[]> dependencies = rows(row(2, 1), row(3, 1));
        List<Object[]> columns = rows(row("EMP", "ID"), row("DEPT", "ID"));
        List<Object[]> triggers = rows();
        List<Object[]> sources = rows(row("P", "PROC", 1, "BEGIN SELECT ID FROM EMP; END;"));
        boolean failDependencies, failConnection;
        int connections;
        Object service;
        Fixture() {
            ToolkitConfig.Database db = config.getInitialization().getDatabase();
            db.setType("DM"); db.setUsername("HR3"); db.setPassword("secret");
        }
        @SuppressWarnings("unchecked") Map<String, Object> inspect(String query, String direction) {
            try {
                if (service == null) {
                    Class<?> type;
                    try { type = Class.forName("com.hrtoolkit.console.features.database.relations.DatabaseRelationsService"); }
                    catch (ClassNotFoundException e) { throw new AssertionError("DatabaseRelationsService entry point must exist", e); }
                    DatabaseTerminalRuntime runtime = (db, user, password) -> {
                        connections++; users.add(user); assertThat(password).isEqualTo("secret");
                        if (failConnection) throw new SQLException("password=secret");
                        return connection();
                    };
                    service = type.getConstructor(ToolkitConfig.class, DatabaseTerminalRuntime.class).newInstance(config, runtime);
                }
                return (Map<String, Object>) service.getClass().getMethod("inspect", String.class, String.class).invoke(service, query, direction);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException) throw (RuntimeException) e.getCause();
                if (e.getCause() instanceof Error) throw (Error) e.getCause();
                throw new AssertionError(e.getCause());
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }
        Connection connection() {
            return proxy(Connection.class, (p, m, a) -> {
                if (m.getName().equals("prepareStatement")) return statement((String) a[0]);
                if (m.getName().equals("close")) return null;
                throw new AssertionError("Unexpected JDBC action: " + m.getName());
            });
        }
        PreparedStatement statement(String query) {
            assertThat(query).startsWith("SELECT "); sql.add(query);
            return proxy(PreparedStatement.class, (p, m, a) -> {
                switch (m.getName()) {
                    case "setQueryTimeout": timeouts.add((Integer) a[0]); return null;
                    case "setMaxRows": maxRows.add((Integer) a[0]); return null;
                    case "setString": assertThat(a[1]).isEqualTo(config.getInitialization().getDatabase().getUsername()); return null;
                    case "close": return null;
                    case "executeQuery":
                        if (query.contains("SYS.SYSDEPENDENCIES")) {
                            assertThat(query).contains("A.OWNER=?", "B.OWNER=?");
                            if (failDependencies) throw new SQLException("secret");
                            return result(dependencies);
                        }
                        if (query.contains("ALL_TAB_COLUMNS")) return result(columns);
                        if (query.contains("ALL_TRIGGERS")) {
                            assertThat(query).contains("OWNER=?", "TABLE_OWNER=?"); return result(triggers);
                        }
                        if (query.contains("ALL_SOURCE")) return result(sources);
                        assertThat(query).contains("ALL_OBJECTS", "A.OWNER=?"); return result(objects);
                    default: throw new AssertionError("Unexpected statement action: " + m.getName());
                }
            });
        }
        ResultSet result(List<Object[]> data) {
            int[] cursor = {-1};
            return proxy(ResultSet.class, (p, m, a) -> {
                switch (m.getName()) {
                    case "next": return ++cursor[0] < data.size();
                    case "getString": return String.valueOf(data.get(cursor[0])[(Integer) a[0] - 1]);
                    case "getInt": return ((Number) data.get(cursor[0])[(Integer) a[0] - 1]).intValue();
                    case "close": return null;
                    default: throw new AssertionError("Unexpected result action: " + m.getName());
                }
            });
        }
        @SuppressWarnings("unchecked") <T> T proxy(Class<T> type, InvocationHandler handler) {
            return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
        }
    }
}
