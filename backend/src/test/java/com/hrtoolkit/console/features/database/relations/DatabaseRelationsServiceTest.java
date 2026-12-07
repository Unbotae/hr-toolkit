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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class DatabaseRelationsServiceTest {
    @Test void sourceLookupReadsOrderedTextOnlyFromTheBoundSchemaAndSupportedObject() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:relationSource");
             Statement setup = db.createStatement()) {
            setup.execute("CREATE TABLE ALL_OBJECTS (OWNER VARCHAR, OBJECT_ID BIGINT, OBJECT_NAME VARCHAR, OBJECT_TYPE VARCHAR)");
            setup.execute("CREATE TABLE ALL_SOURCE (OWNER VARCHAR, NAME VARCHAR, TYPE VARCHAR, LINE INT, TEXT VARCHAR)");
            setup.execute("INSERT INTO ALL_OBJECTS VALUES ('HR',1,'P','PROCEDURE'),('HR',2,'T','TRIGGER'),('HR',3,'F','FUNCTION'),('HR',4,'V','VIEW')");
            setup.execute("INSERT INTO ALL_SOURCE VALUES ('HR','P','PROC',2,'END;'),('HR','P','PROC',1,'BEGIN'),('OTHER','P','PROC',1,'private'),('HR','T','TRIG',1,'trigger'),('HR','F','FUNCTION',1,'function'),('HR','V','VIEW',1,'view')");
            assertThat(RelationMetadata.objectSource(db,"HR",1)).containsEntry("source","BEGIN\nEND;").containsEntry("truncated",false);
            assertThat(RelationMetadata.objectSource(db,"HR",2)).containsEntry("source","trigger");
            assertThat(RelationMetadata.objectSource(db,"HR",3)).containsEntry("source","function");
            assertThat(RelationMetadata.objectSource(db,"HR",4)).containsEntry("source","");
        }
    }

    @Test void blankDoesNotConnect() {
        Fixture f = new Fixture();
        Map<String, Object> graph = f.inspect(" ", "both");
        assertThat(list(graph, "nodes")).isEmpty();
        assertThat(f.connections).isZero();
        assertThat(graph).containsEntry("schema", "HR3").containsEntry("databaseType", "DM").containsEntry("truncated", false);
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

    @Test void ordinaryDmUserUsesOwnerScopedDeclaredDependenciesWhenSystemCatalogIsDenied() {
        Fixture f = new Fixture(); f.denyCatalog = true;
        Map<String, Object> graph = f.inspect("P", "downstream");
        assertThat(list(graph, "edges")).anySatisfy(e -> assertThat(e).containsEntry("source","object:2")
                .containsEntry("target","object:1").containsEntry("kind","DEPENDENCY")
                .containsEntry("evidence","ALL_DEPENDENCIES").containsEntry("confidence","resolved"));
        assertThat(graph.get("warnings").toString()).doesNotContain("无法完整读取原生依赖字典");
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
        assertThat(graph.get("warnings").toString()).contains("5000 个上限");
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
        Map<String, Object> context = f.inspect("", "both");
        assertThat(context).containsEntry("databaseType", "MYSQL");
        assertThat(list(context, "nodes")).isEmpty();
        Map<String, Object> graph = f.inspect("EMP", "both");
        assertThat(graph).containsEntry("databaseType", "MYSQL");
        assertThat(graph.get("warnings").toString()).contains("仅支持达梦");
        assertThat(f.connections).isZero();
    }

    @Test void contextUsesEffectiveDatabaseTypeForLegacyFallbackAndDmAliases() {
        for (String type : Arrays.asList("", "DAMENG", "达梦")) {
            Fixture f = new Fixture();
            f.config.getInitialization().setDatabaseType("DM");
            f.config.getInitialization().getDatabase().setType(type);
            assertThat(f.inspect("", "both")).as(type).containsEntry("databaseType", "DM");
            assertThat(f.connections).isZero();
        }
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
        assertThat(list(downstream, "edges")).containsAll(incoming);
        assertThat(list(downstream, "nodes")).extracting(n -> n.get("name")).contains("P", "EMP", "EMP.ID");
        assertThat(list(f.inspect("P", "both"), "edges")).containsAll(incoming);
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

    @Test void depthIsBoundedBfsWithCyclesAndDefaultIsDirect() {
        Fixture f = new Fixture(); f.sources.clear();
        f.objects.add(row(5, "P2", "PROCEDURE")); f.objects.add(row(6, "P3", "PROCEDURE"));
        f.dependencies = rows(row(2, 1), row(5, 2), row(6, 5), row(1, 2));
        assertThat(list(f.inspect("EMP", "upstream"), "nodes")).extracting(n -> n.get("name"))
                .containsExactly("EMP", "P");
        Map<String, Object> graph = options(f, "EMP", "upstream", 2, false, false);
        assertThat(graph).containsEntry("rootId", "object:1").containsEntry("cached", true);
        assertThat(list(graph, "nodes")).extracting(n -> n.get("name")).containsExactly("EMP", "P", "P2");
        assertThat(list(graph, "nodes")).extracting(n -> n.get("distance")).containsExactly(0, 1, 2);
        assertThat(list(graph, "edges")).hasSize(3);
        assertThat(list(options(f, "EMP", "upstream", 3, false, false), "nodes")).hasSize(4);
        assertThatThrownBy(() -> options(f, "EMP", "both", 0, false, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> options(f, "EMP", "both", 4, false, true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void refreshCoverageAndCandidatesHaveStableSnapshotContract() {
        Fixture f = new Fixture();
        Map<String, Object> first = options(f, "P", "downstream", 1, false, false);
        assertThat(first).containsEntry("cached", false);
        java.time.Instant.parse(first.get("snapshotAt").toString());
        assertThat(list(first, "edges")).allSatisfy(e -> assertThat(e.get("confidence")).isNotEqualTo("potential"));
        assertThat(coverage(first)).containsEntry("objects", 4).containsEntry("sourceComplete", true);
        Map<String, Object> second = options(f, "P", "downstream", 1, false, true);
        assertThat(second).containsEntry("cached", true).containsEntry("snapshotAt", first.get("snapshotAt"));
        assertThat(list(second, "nodes")).extracting(n -> n.get("name")).contains("EMP.ID");
        options(f, "P", "downstream", 1, true, true);
        assertThat(f.connections).isEqualTo(2);
        f.failConnection = true;
        assertThatThrownBy(() -> options(f, "P", "both", 1, true, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(options(f, "P", "both", 1, false, true)).containsEntry("cached", true);
        assertThat(f.connections).isEqualTo(3);
    }

    @Test void completeSourceBeyondOldObjectAndLineCapsHasExactCoverageAndNativeSnippet() {
        Fixture f = new Fixture(); f.objects.clear(); f.sources.clear(); f.dependencies.clear(); f.columns.clear();
        f.objects.add(row(1, "EMP", "TABLE"));
        String large = spaces(162578) + "SELECT ID FROM EMP;";
        assertThat(large).hasSize(162597);
        String small = "BEGIN NULL; END;" + spaces(2807 - 16);
        for (int i = 0; i < 873; i++) {
            f.objects.add(row(i + 2, "P" + i, "PROCEDURE"));
            f.sources.add(row("P" + i, "PROC", 7, i == 872 ? large : i == 0 ? small + spaces(237) : small));
        }
        f.dependencies.add(row(874, 1));
        Map<String, Object> graph = options(f, "EMP", "upstream", 1, false, true);
        Map<String, Object> coverage = coverage(graph);
        assertThat(coverage).containsEntry("sources", 873).containsEntry("sourceCharacters", 2610538L)
                .containsEntry("sourceComplete", true).containsEntry("nativeComplete", true);
        assertThat(graph).containsEntry("truncated", false);
        assertThat(list(graph, "edges")).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("line", 7).containsEntry("kind", "DEPENDENCY"));
        assertThat(list(graph, "edges").get(0).get("code").toString()).contains("FROM EMP");
        assertThat(f.sql).noneMatch(s -> s.contains("SUBSTR"));
    }

    @Test void fieldsNeedTableBindingAndRejectObviousOtherQualifiers() {
        Fixture f = new Fixture(); f.dependencies.clear();
        f.sources = rows(row("P", "PROC", 1, "SELECT ID FROM OTHER.DEPT; -- EMP\n x := 'EMP';"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
        f = new Fixture(); f.sources = rows(row("P", "PROC", 1,
                "SELECT DEPT.ID, OTHER.EMP.ID FROM EMP;"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
    }

    @Test void oversizedSourceIsHonestAndOffsetLineIndexTracksNativeLines() {
        Fixture f = new Fixture();
        char[] chars = new char[262145]; Arrays.fill(chars, ' ');
        f.sources = rows(row("P", "PROC", 1, new String(chars)));
        Map<String, Object> graph = f.inspect("EMP", "both");
        assertThat(graph).containsEntry("truncated", true);
        assertThat(coverage(graph)).containsEntry("sourceComplete", false);
        RelationMetadata.Source source = new RelationMetadata.Source(new RelationMetadata.Node("p", "P", "PROCEDURE", null));
        source.append(10, "abc\ndef\n"); source.append(30, "ghi");
        assertThat(lineAt(source, 0)).isEqualTo(10);
        assertThat(lineAt(source, 4)).isEqualTo(11);
        assertThat(lineAt(source, 8)).isEqualTo(30);
    }

    @Test void evidenceUsesOriginalTextAndTriggerMetadataIsNotAnExecutionClaim() {
        Fixture f = new Fixture();
        f.sources = rows(row("P", "PROC", 11, "SELECT ID, 'original literal' FROM EMP; -- original comment"));
        Map<String, Object> edge = list(f.inspect("EMP", "upstream"), "edges").get(0);
        assertThat(edge.get("code").toString()).contains("'original literal'", "-- original comment");
        assertThat(edge).containsEntry("line", 11);
        Fixture trigger = new Fixture(); trigger.objects.add(row(5, "T", "TRIGGER"));
        trigger.triggers.add(row("T", "EMP", "INSERT OR UPDATE", "ENABLED", "BEFORE EACH ROW"));
        assertThat(list(trigger.inspect("T", "downstream"), "edges")).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("triggerEvent", "INSERT OR UPDATE").containsEntry("triggerStatus", "ENABLED")
                .containsEntry("triggerTiming", "BEFORE EACH ROW"));
    }

    @Test void mirrorsMixedLiteralExternalAndExplicitTableSourceCases() {
        Fixture f = new Fixture(); f.dependencies.clear();
        f.objects.add(row(5, "OTHER", "TABLE")); f.columns.add(row("OTHER", "ID"));
        f.sources = rows(row("P", "PROC", 1, "SELECT OTHER.ID FROM EMP, OTHER;"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
        assertThat(list(f.inspect("OTHER.ID", "upstream"), "edges")).hasSize(1);
        f = new Fixture(); f.dependencies.clear();
        f.sources = rows(row("P", "PROC", 1, "/* " + spaces(6000) + " EMP.ID */\n SELECT EMP.ID FROM EMP;"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).singleElement()
                .satisfies(e -> assertThat(e).containsEntry("line", 2));
        f = new Fixture(); f.dependencies.clear();
        f.sources = rows(row("P", "PROC", 1, "SELECT EMP.ID FROM EMP@REMOTE; x := q'[EMP.ID]'; -- EMP.ID"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
        f = new Fixture(); f.dependencies.clear();
        f.sources = rows(row("P", "PROC", 1, "SELECT EMP.ID;"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).hasSize(1);
    }

    @Test void fieldSourceBindingDoesNotInventTableFromColumnQualifierOnExternalLink() {
        Fixture f = new Fixture(); f.dependencies.clear();
        f.sources = rows(row("P", "PROC", 1, "SELECT x.ID FROM OTHER.EMP x;"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
    }

    @Test void failedSourceReadIsSeparateFromNativeCoverageAndClobIsFreed() throws Exception {
        Fixture f = new Fixture(); f.failSource = true;
        assertThat(coverage(f.inspect("EMP", "both"))).containsEntry("sourceComplete", false).containsEntry("nativeComplete", true);
        f = new Fixture();
        AtomicBoolean freed = new AtomicBoolean();
        java.io.StringReader reader = new java.io.StringReader(spaces(6000) + "SELECT ID FROM EMP;");
        Clob clob = f.proxy(Clob.class, (p, m, a) -> {
            if (m.getName().equals("getCharacterStream")) return reader;
            if (m.getName().equals("free")) { freed.set(true); return null; }
            throw new AssertionError(m.getName());
        });
        f.sources = rows(row("P", "PROC", 5, clob));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).hasSize(1);
        assertThat(freed.get()).isTrue();
        assertThatThrownBy(reader::read).isInstanceOf(java.io.IOException.class);
    }

    @Test void rejectsBindingDriftAndRevocationDuringRefreshWithoutPublishingSnapshot() {
        Fixture f = new Fixture();
        DatabaseRelationsService service = new DatabaseRelationsService(f.config, (db, u, p) -> {
            db.setUsername("CHANGED"); return f.connection();
        });
        try {
            assertThatThrownBy(() -> service.inspect("EMP", "both")).isInstanceOf(IllegalArgumentException.class);
        } finally { service.close(); }
        Fixture revoked = new Fixture(); AtomicBoolean allowed = new AtomicBoolean(true);
        DatabaseRelationsService reauth = new DatabaseRelationsService(revoked.config, (db, u, p) -> {
            allowed.set(false); return revoked.connection();
        });
        try {
            assertThatThrownBy(() -> reauth.inspect("EMP", "both", 1, true, true, allowed::get))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally { reauth.close(); }
    }

    @Test void maximumHeapBudgetsAreStableForCharactersAndIndexedTokens() throws Exception {
        Method method;
        try { method = RelationMetadata.class.getDeclaredMethod("sourceBudget", long.class); }
        catch (NoSuchMethodException e) { throw new AssertionError("Stable source budget must exist", e); }
        assertThat(method.invoke(null, 1024L * 1024 * 1024)).isEqualTo(8000000);
        assertThat(method.invoke(null, 64L * 1024 * 1024)).isEqualTo(1398101);
        assertThat(method.invoke(null, 128L * 1024 * 1024)).isEqualTo(2796202);
        assertThat(method.invoke(null, 256L * 1024 * 1024)).isEqualTo(5592405);
        assertThat(method.invoke(null, 16L * 1024 * 1024)).isEqualTo(0);
        Method tokens;
        try { tokens = RelationMetadata.class.getDeclaredMethod("tokenBudget", long.class); }
        catch (NoSuchMethodException e) { throw new AssertionError("Snapshot token budget must exist", e); }
        assertThat(tokens.invoke(null, 256L * 1024 * 1024)).isEqualTo(349525);
        assertThat(tokens.invoke(null, 64L * 1024 * 1024)).isEqualTo(87381);
        assertThat(tokens.invoke(null, 16L * 1024 * 1024)).isEqualTo(0);
    }

    @Test void deniedFinalAuthorizationDoesNotPublishNewSnapshot() {
        Fixture f = new Fixture(); f.inspect("", "both");
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> ((DatabaseRelationsService) f.service).inspect("EMP", "both", 1, true, true,
                () -> checks.incrementAndGet() < 5)).isInstanceOf(IllegalArgumentException.class);
        assertThat(f.inspect("EMP", "both")).containsEntry("cached", false);
        assertThat(f.connections).isEqualTo(2);
    }

    @Test void unmatchedAccessibleSourceMakesCoverageExplicitlyPartial() {
        Fixture f = new Fixture(); f.objects.clear();
        Map<String, Object> graph = f.inspect("P", "both");
        assertThat(graph).containsEntry("truncated", true);
        assertThat(coverage(graph)).containsEntry("sourceComplete", false);
        assertThat(graph.get("warnings").toString()).contains("源码");
    }

    @Test void perObjectAndTotalBudgetsNeverOverstateSourceCharacters() {
        Fixture f = new Fixture(); f.sources = rows(row("P", "PROC", 1, spaces(200000)), row("P", "PROC", 20, spaces(100000)));
        Map<String, Object> graph = f.inspect("P", "both");
        assertThat(graph).containsEntry("truncated", true);
        assertThat(coverage(graph)).containsEntry("sourceCharacters", 262144L).containsEntry("sourceComplete", false);
        Fixture total = new Fixture(); total.objects.clear(); total.sources.clear(); total.columns.clear(); total.dependencies.clear();
        String chunk = spaces(250000);
        for (int i = 0; i < 34; i++) {
            total.objects.add(row(i + 1, "P" + i, "PROCEDURE")); total.sources.add(row("P" + i, "PROC", 1, chunk));
        }
        Map<String, Object> capped = options(total, "P0", "both", 1, false, false);
        assertThat(capped).containsEntry("truncated", true);
        assertThat((Long) coverage(capped).get("sourceCharacters")).isPositive().isLessThanOrEqualTo(8000000L);
        assertThat(coverage(capped)).containsEntry("sourceComplete", false);
    }

    @Test void bothDirectionUsesShortestMixedHopsAndStableOrdering() {
        Fixture f = new Fixture(); f.sources.clear();
        f.objects.add(row(5, "P2", "PROCEDURE"));
        f.dependencies = rows(row(2, 1), row(2, 5), row(5, 1), row(1, 2));
        Map<String, Object> direct = options(f, "EMP", "both", 1, false, false);
        assertThat(list(direct, "nodes")).extracting(n -> n.get("distance")).containsExactly(0, 1, 1);
        assertThat(list(options(f, "EMP", "both", 2, false, false), "nodes")).containsExactlyElementsOf(list(direct, "nodes"));
        Collections.reverse(f.dependencies);
        assertThat(list(options(f, "EMP", "both", 1, true, false), "edges")).containsExactlyElementsOf(list(direct, "edges"));
    }

    @Test void edgesRespectDirectionAndHopBudgetNotJustReachedEndpoints() {
        Fixture f = new Fixture(); f.sources.clear();
        f.dependencies = rows(row(2, 1), row(3, 1), row(2, 3), row(1, 2));
        List<Map<String, Object>> upstream = list(options(f, "EMP", "upstream", 1, false, false), "edges");
        assertThat(upstream).hasSize(2).allSatisfy(e -> assertThat(e)
                .containsEntry("target", "object:1").containsEntry("distance", 1));
        List<Map<String, Object>> both = list(options(f, "EMP", "both", 1, false, false), "edges");
        assertThat(both).hasSize(3).allSatisfy(e -> assertThat(e).containsEntry("distance", 1));
        assertThat(list(options(f, "EMP", "both", 2, false, false), "edges")).hasSize(4)
                .anySatisfy(e -> assertThat(e).containsEntry("source", "object:2").containsEntry("target", "object:3").containsEntry("distance", 2));
        assertThat(list(options(f, "EMP", "downstream", 1, false, false), "edges")).singleElement()
                .satisfies(e -> assertThat(e).containsEntry("source", "object:1").containsEntry("target", "object:2").containsEntry("distance", 1));
        assertThat(list(options(f, "EMP", "upstream", 2, false, false), "edges")).hasSize(4)
                .anySatisfy(e -> assertThat(e).containsEntry("source", "object:1").containsEntry("target", "object:2").containsEntry("distance", 2));
    }

    @Test void triggerPseudoRecordsBelongOnlyToItsActualAttachmentTable() {
        Fixture f = new Fixture(); f.objects.add(row(5, "TRG_EMP", "TRIGGER"));
        f.triggers.add(row("TRG_EMP", "EMP", "UPDATE", "ENABLED", "BEFORE EACH ROW"));
        f.dependencies.add(row(5, 4));
        f.sources = rows(row("TRG_EMP", "TRIG", 1, "BEGIN :NEW.ID := :OLD.ID; END;"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("source", "object:5").containsEntry("confidence", "potential"));
        assertThat(list(f.inspect("DEPT.ID", "upstream"), "edges")).isEmpty();
        Fixture procedure = new Fixture();
        procedure.sources = rows(row("P", "PROC", 1, "BEGIN :NEW.ID := :OLD.ID; END;"));
        assertThat(list(procedure.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
    }

    @Test void aliasesCannotLeakAcrossStatementsOrResolveAmbiguousDeclarations() {
        Fixture f = new Fixture();
        f.sources = rows(row("P", "PROC", 1, "SELECT e.NAME FROM EMP e; SELECT e.ID FROM DEPT e;"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
        assertThat(list(f.inspect("DEPT.ID", "upstream"), "edges")).hasSize(1);
        Fixture positive = new Fixture();
        positive.sources = rows(row("P", "PROC", 1, "SELECT e.ID FROM EMP e; SELECT e.NAME FROM DEPT e;"));
        assertThat(list(positive.inspect("EMP.ID", "upstream"), "edges")).hasSize(1);
        Fixture ambiguous = new Fixture();
        ambiguous.sources = rows(row("P", "PROC", 1, "SELECT e.ID FROM EMP e JOIN DEPT e ON 1=1;"));
        assertThat(list(ambiguous.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
        Fixture foreign = new Fixture();
        foreign.sources = rows(row("P", "PROC", 1, "SELECT e.NAME FROM HR3.EMP AS e; SELECT e.ID FROM OTHER.EMP AS e;"));
        assertThat(list(foreign.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
    }

    @Test void bindingIdentityExistsWithoutDatabaseReadsAndRotatesOnlyWithContext() {
        Fixture f = new Fixture();
        String initial = bindingId(f.inspect("", "both"));
        assertThat(UUID.fromString(initial).version()).isEqualTo(4);
        assertThat(bindingId(f.inspect(" ", "both"))).isEqualTo(initial);
        assertThat(f.connections).isZero();
        assertThat(bindingId(f.inspect("EMP", "both"))).isEqualTo(initial);
        assertThat(bindingId(options(f, "EMP", "both", 1, true, false))).isEqualTo(initial);
        f.config.getInitialization().setApplicationConfigFingerprint("changed");
        String changed = bindingId(f.inspect("", "both"));
        assertThat(changed).isNotEqualTo(initial);
        f.config.getInitialization().setApplicationConfigFingerprint(null);
        String restored = bindingId(f.inspect("", "both"));
        assertThat(restored).isNotIn(initial, changed);
        assertThat(f.inspect("EMP", "both")).containsEntry("cached", false);
        Fixture restarted = new Fixture();
        assertThat(bindingId(restarted.inspect("", "both"))).isNotIn(initial, changed, restored);
        f.config.getInitialization().getDatabase().setPassword("changed-password");
        assertThat(bindingId(f.inspect("", "both"))).isNotEqualTo(restored).doesNotContain("secret", "password");
        f.config.getInitialization().getDatabase().setType("MYSQL");
        assertThat(bindingId(f.inspect("EMP", "both"))).isNotEmpty();
    }

    @Test void failedMidReadContextCannotPublishSnapshotOrReusePreviousIdentity() {
        Fixture f = new Fixture(); f.inspect("", "both");
        String initial = bindingId(f.inspect("", "both"));
        String fingerprint = f.config.getInitialization().getApplicationConfigFingerprint();
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> ((DatabaseRelationsService) f.service).inspect("EMP", "both", 1, true, true, () -> {
            if (checks.incrementAndGet() == 4) f.config.getInitialization().setApplicationConfigFingerprint("mid-read");
            return true;
        })).isInstanceOf(IllegalArgumentException.class);
        f.config.getInitialization().setApplicationConfigFingerprint(fingerprint);
        Map<String, Object> next = f.inspect("EMP", "both");
        assertThat(next).containsEntry("cached", false);
        assertThat(bindingId(next)).isNotEqualTo(initial);
        assertThat(f.connections).isEqualTo(2);
    }

    @Test void matcherBudgetsInterruptEvenCachedQualifiedLookup() throws Exception {
        SqlIdentifiers scanner = new SqlIdentifiers("SELECT EMP.ID FROM OTHER.EMP; SELECT x.ID FROM EMP x;");
        assertThat(scanner.match("EMP", "HR3", false)).isNotNull();
        assertThat(scanner.matchField("ID", "EMP", "HR3", false)).isNotNull();
        Method match, field;
        try {
            match = SqlIdentifiers.class.getDeclaredMethod("match", String.class, String.class, boolean.class, long.class);
            field = SqlIdentifiers.class.getDeclaredMethod("matchField", String.class, String.class, String.class, boolean.class, long.class);
        } catch (NoSuchMethodException e) { throw new AssertionError("Matchers must accept the caller's deadline", e); }
        assertThatThrownBy(() -> match.invoke(scanner, "EMP", "HR3", false, System.nanoTime() - 1))
                .isInstanceOf(InvocationTargetException.class).hasCauseInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> field.invoke(scanner, "ID", "EMP", "HR3", false, System.nanoTime() - 1))
                .isInstanceOf(InvocationTargetException.class).hasCauseInstanceOf(RuntimeException.class);
    }

    @Test void evidenceAttachmentBudgetRetainsNativeEdgesButReportsPartialEvidence() throws Exception {
        RelationMetadata data = new RelationMetadata();
        RelationMetadata.Node owner = new RelationMetadata.Node("p", "P", "PROCEDURE", null);
        RelationMetadata.Node table = new RelationMetadata.Node("t", "EMP", "TABLE", null);
        data.objects.put("p", owner); data.objects.put("t", table);
        RelationMetadata.Source source = new RelationMetadata.Source(owner); source.append(1, "SELECT ID FROM EMP;"); source.scan();
        data.sources.put("p", source);
        data.edges.add(RelationMetadata.edge("p", "t", "DEPENDENCY", "SYS.SYSDEPENDENCIES", "", null, "resolved"));
        Method attach;
        try { attach = RelationMetadata.class.getDeclaredMethod("attachEvidence", String.class, long.class); }
        catch (NoSuchMethodException e) { throw new AssertionError("Evidence attachment must have a deadline", e); }
        attach.invoke(data, "HR3", System.nanoTime() - 1);
        assertThat(data.edges).hasSize(1);
        assertThat(data.truncated).isTrue();
        assertThat(data.nativeComplete).isTrue();
        assertThat(data.sourceComplete).isFalse();
    }

    @Test void objectCatalogDoesNotRequireSystemObjectPrivilegeAndTriggerTimingUsesDmColumn() {
        Fixture f = new Fixture(); f.inspect("EMP", "both");
        assertThat(f.sql).filteredOn(sql -> sql.contains("ALL_OBJECTS") && !sql.contains("SYS.SYSDEPENDENCIES"))
                .singleElement().satisfies(sql -> assertThat(sql).doesNotContain("SYS.SYSOBJECTS").contains("A.OWNER=?"));
        assertThat(f.sql).filteredOn(sql -> sql.contains("ALL_TRIGGERS"))
                .singleElement().satisfies(sql -> assertThat(sql).contains("TRIGGERING_TYPE").doesNotContain(",TRIGGER_TYPE"));
    }

    @Test void repeatedForeignQualifiedTokensAreLinearAndCacheIsSchemaSpecific() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 5000; i++) text.append("SELECT EMP.ID FROM OTHER.EMP;");
        SqlIdentifiers scanner = new SqlIdentifiers(text.toString());
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () -> {
            assertThat(scanner.match("EMP", "HR3", false)).isNull();
            assertThat(scanner.matchField("ID", "EMP", "HR3", false)).isNull();
            assertThat(scanner.match("EMP", "OTHER", false)).isNotNull();
            assertThat(scanner.matchField("ID", "EMP", "OTHER", false)).isNotNull();
            assertThat(scanner.match("EMP", "HR3", false)).isNull();
        });
    }

    @Test void unmappedInternalSourcesAreCountedOnceWithoutInventingBusinessNodes() {
        Fixture f = new Fixture();
        for (int i = 0; i < 191; i++) {
            f.sources.add(row("REF_CON_TRIG" + i, "TRIG", 1, "BEGIN NULL; END;"));
            f.sources.add(row("REF_CON_TRIG" + i, "TRIG", 2, "-- second row"));
        }
        Map<String, Object> graph = f.inspect("EMP", "upstream");
        assertThat(coverage(graph)).containsEntry("unmappedSources", 191).containsEntry("sources", 1)
                .containsEntry("sourceCharacters", 30L).containsEntry("sourceComplete", false);
        assertThat(graph.get("warnings").toString()).contains("191");
        assertThat(list(graph, "nodes")).allSatisfy(n -> assertThat(n.get("name").toString()).doesNotContain("REF_CON_TRIG"));
        assertThat(coverage(f.inspect("", "both"))).containsEntry("unmappedSources", 0);
    }

    @Test void ordinarySchemaStillHasLexicalObjectAndFieldCandidatesWithoutNativeDictionaryPrivilege() {
        Fixture f = new Fixture(); f.failDependencies = true;
        Map<String, Object> graph = f.inspect("EMP", "upstream");
        assertThat(coverage(graph)).containsEntry("nativeComplete", false).containsEntry("sourceComplete", true);
        assertThat(list(graph, "edges")).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("source", "object:2").containsEntry("target", "object:1").containsEntry("confidence", "potential"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("source", "object:2").containsEntry("target", "object:1:column:ID").containsEntry("confidence", "potential"));
    }

    @Test void denseIdentifiersAtObjectCapKeepEvidenceAcrossForcedRefreshes() {
        String suffix = " SELECT ID FROM EMP;";
        char[] dense = new char[RelationMetadata.OBJECT_CHAR_LIMIT - suffix.length()];
        for (int i = 0; i < dense.length; i++) dense[i] = i % 2 == 0 ? 'A' : ' ';
        String source = new String(dense) + suffix;
        Fixture f = new Fixture(); f.sources = rows(row("P", "PROC", 1, source));
        try {
            for (int i = 0; i < 3; i++) {
                Map<String, Object> graph = options(f, "EMP.ID", "upstream", 1, true, true);
                assertThat(graph).containsEntry("cached", false).containsEntry("truncated", false);
                assertThat(coverage(graph)).containsEntry("sourceCharacters", (long) RelationMetadata.OBJECT_CHAR_LIMIT)
                        .containsEntry("sourceComplete", true);
                assertThat(list(graph, "edges")).singleElement().satisfies(e -> {
                    assertThat(e).containsEntry("source", "object:2").containsEntry("line", 1);
                    assertThat(e.get("code").toString()).contains("SELECT ID FROM EMP");
                });
            }
            assertThat(f.connections).isEqualTo(3);
        } finally { if (f.service != null) ((DatabaseRelationsService) f.service).close(); }
    }

    @Test void bareFieldsRequireLocalTableInTheSameStatementButExplicitAndTriggerQualifiersRemainValid() {
        Fixture f = new Fixture();
        f.sources = rows(row("P", "PROC", 1, "SELECT NAME FROM EMP; SELECT ID FROM DEPT;"));
        assertThat(list(f.inspect("EMP.ID", "upstream"), "edges")).isEmpty();
        assertThat(list(f.inspect("DEPT.ID", "upstream"), "edges")).hasSize(1);
        Fixture explicit = new Fixture(); explicit.dependencies.clear();
        explicit.sources = rows(row("P", "PROC", 1, "SELECT NAME FROM EMP; SELECT EMP.ID;"));
        assertThat(list(explicit.inspect("EMP.ID", "upstream"), "edges")).hasSize(1);
    }

    @Test void tokenizerStopsAtItsTokenLimitOnlyWhenAnAdditionalRealTokenExists() throws Exception {
        SqlIdentifiers limited = boundedScanner("A A A A", 3, System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
        assertThat(limited.tokens).hasSize(3);
        assertThat(scannerComplete(limited)).isFalse();
        SqlIdentifiers exact = boundedScanner("A A A -- ignored A\n/* ignored A */ 'ignored A'", 3,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
        assertThat(exact.tokens).hasSize(3);
        assertThat(scannerComplete(exact)).isTrue();
        SqlIdentifiers expired = boundedScanner("/*" + spaces(262100) + "*/ A", 100, System.nanoTime() - 1);
        assertThat(expired.tokens).isEmpty();
        assertThat(scannerComplete(expired)).isFalse();
    }

    @Test void tokenBudgetIsSharedAcrossObjectsAndIndependentOfUncollectedPreviousSnapshots() throws Exception {
        Fixture f = new Fixture(); f.objects.add(row(5, "P2", "PROCEDURE"));
        char[] dense = new char[100000];
        for (int i = 0; i < dense.length; i++) dense[i] = i % 2 == 0 ? 'A' : ' ';
        String text = new String(dense) + "SELECT ID FROM EMP;";
        f.sources = rows(row("P", "PROC", 1, text), row("P2", "PROC", 1, text));
        Method load;
        try { load = RelationMetadata.class.getDeclaredMethod("load", Connection.class, String.class, long.class); }
        catch (NoSuchMethodException e) { throw new AssertionError("Metadata loading must use a stable maximum-heap budget", e); }
        List<RelationMetadata> retained = new ArrayList<RelationMetadata>();
        for (int refresh = 0; refresh < 3; refresh++) {
            RelationMetadata data = (RelationMetadata) load.invoke(null, f.connection(), "HR3", 64L * 1024 * 1024);
            retained.add(data);
            int indexed = 0;
            for (RelationMetadata.Source source : data.sources.values()) if (source.scanned != null) indexed += source.scanned.tokens.size();
            assertThat(indexed).isEqualTo(87381);
            assertThat(data.coverage()).containsEntry("sources", 2).containsEntry("sourceCharacters", (long) text.length() * 2)
                    .containsEntry("sourceComplete", false).containsEntry("nativeComplete", true);
            assertThat(data.truncated).isTrue();
            assertThat(data.warnings.toString()).contains("token");
        }
        assertThat(retained).hasSize(3);
    }

    static SqlIdentifiers boundedScanner(String text, int tokenLimit, long deadline) throws Exception {
        try { return SqlIdentifiers.class.getDeclaredConstructor(String.class, int.class, long.class).newInstance(text, tokenLimit, deadline); }
        catch (NoSuchMethodException e) { throw new AssertionError("Tokenizer must bound tokens and time during construction", e); }
    }
    static boolean scannerComplete(SqlIdentifiers scanner) throws Exception {
        try { return scanner.getClass().getDeclaredField("complete").getBoolean(scanner); }
        catch (NoSuchFieldException e) { throw new AssertionError("Tokenizer truncation must be explicit", e); }
    }

    static String bindingId(Map<String, Object> graph) {
        assertThat(graph.get("bindingId")).isInstanceOf(String.class);
        return (String) graph.get("bindingId");
    }

    @Test void closeDuringConnectClosesLateConnectionAndRejectsFutureInspection() throws Exception {
        Fixture f = new Fixture(); CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), closed = new CountDownLatch(1);
        DatabaseRelationsService service = new DatabaseRelationsService(f.config, (db, u, p) -> {
            entered.countDown();
            while (true) { try { release.await(); break; } catch (InterruptedException ignored) { } }
            return f.proxy(Connection.class, (proxy, method, args) -> {
                if (method.getName().equals("close")) { closed.countDown(); return null; }
                throw new AssertionError("Closed service must never read a late connection");
            });
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> attempt = executor.submit(() -> service.inspect("EMP", "both"));
        try {
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue(); service.close(); release.countDown();
            assertThat(closed.await(1, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> attempt.get(6, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
            assertThatThrownBy(() -> service.inspect("EMP", "both")).isInstanceOf(IllegalArgumentException.class);
        } finally { release.countDown(); service.close(); executor.shutdownNow(); }
    }

    static String spaces(int length) { char[] chars = new char[length]; Arrays.fill(chars, ' '); return new String(chars); }

    static int lineAt(RelationMetadata.Source source, int offset) {
        try { return (Integer) source.getClass().getDeclaredMethod("lineAt", int.class).invoke(source, offset); }
        catch (ReflectiveOperationException e) { throw new AssertionError("Offset line index must exist", e); }
    }
    @SuppressWarnings("unchecked") static Map<String, Object> coverage(Map<String, Object> graph) {
        return (Map<String, Object>) graph.get("coverage");
    }
    @SuppressWarnings("unchecked") static Map<String, Object> options(Fixture f, String query, String direction, int depth, boolean refresh, boolean candidates) {
        if (f.service == null) f.inspect("", "both");
        try {
            return (Map<String, Object>) f.service.getClass().getMethod("inspect", String.class, String.class,
                    int.class, boolean.class, boolean.class, java.util.function.BooleanSupplier.class)
                    .invoke(f.service, query, direction, depth, refresh, candidates, (java.util.function.BooleanSupplier) () -> true);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException) throw (RuntimeException) e.getCause();
            throw new AssertionError(e.getCause());
        } catch (ReflectiveOperationException e) { throw new AssertionError("Options inspect contract must exist", e); }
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
        boolean denyCatalog, failDependencies, failConnection, failSource;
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
                            if (denyCatalog) throw new SQLException("denied", "42000", -5504);
                            if (failDependencies) throw new SQLException("secret");
                            return result(dependencies);
                        }
                        if (query.contains("ALL_DEPENDENCIES")) {
                            assertThat(query).contains("OWNER=?", "REFERENCED_OWNER=?");
                            return result(rows(row("P","PROCEDURE","EMP","TABLE")));
                        }
                        if (query.contains("ALL_TAB_COLUMNS")) return result(columns);
                        if (query.contains("ALL_TRIGGERS")) {
                            assertThat(query).contains("OWNER=?", "TABLE_OWNER=?"); return result(triggers);
                        }
                        if (query.contains("ALL_SOURCE")) {
                            if (failSource) throw new SQLException("secret");
                            return result(sources);
                        }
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
                    case "getObject": return data.get(cursor[0])[(Integer) a[0] - 1];
                    case "getString":
                        int index = (Integer) a[0] - 1;
                        if (index >= data.get(cursor[0]).length) return null;
                        Object value = data.get(cursor[0])[index];
                        return value == null ? null : String.valueOf(value);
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
