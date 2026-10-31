package com.hrtoolkit.console.features.database.relations;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class ChangeImpactGraphTest {
    @Test void updateTraversesOnlyEnabledUpdateTriggersAndExplicitCallsToWrittenColumns() {
        RelationMetadata m=new RelationMetadata();
        RelationMetadata.Node emp=node(m,"1","EMP","TABLE"), accounts=node(m,"2","ACCOUNTS","TABLE");
        RelationMetadata.Node field=new RelationMetadata.Node("column:1:NAME","EMP.NAME","COLUMN",emp);m.fields.add(field);
        RelationMetadata.Node trigger=node(m,"3","TR_EMP","TRIGGER"), proc=node(m,"4","P_SYNC","PROCEDURE");
        node(m,"5","TR_DELETE","TRIGGER");node(m,"6","P_SEARCH","PROCEDURE");node(m,"7","TR_DISABLED","TRIGGER");
        source(m,trigger,"CREATE TRIGGER TR_EMP AFTER UPDATE ON EMP FOR EACH ROW BEGIN P_SYNC(:NEW.ID,:NEW.NAME); END;");
        source(m,proc,"CREATE PROCEDURE P_SYNC(p_id INT,p_name VARCHAR(50)) AS BEGIN UPDATE ACCOUNTS SET FULL_NAME=p_name WHERE PERSON_ID=p_id; END;");
        attach(m,"object:3",emp,"UPDATE","Y",null);attach(m,"object:5",emp,"DELETE","Y",null);attach(m,"object:7",emp,"UPDATE","N",null);
        Map<String,Object> result=analyze(m,field);
        assertThat(nodes(result)).extracting(n->n.get("name")).contains("EMP.NAME","TR_EMP","P_SYNC","ACCOUNTS").doesNotContain("TR_DELETE","TR_DISABLED","P_SEARCH");
        Map<String,Object> write=edges(result).stream().filter(e->"WRITE_UPDATE".equals(e.get("kind"))).findFirst().get();
        assertThat(write.get("columns").toString()).contains("FULL_NAME");
        assertThat(write.get("predicate").toString()).contains("PERSON_ID=p_id");
        assertThat(((Map<?,?>)write.get("assignments")).containsKey("FULL_NAME")).isTrue();
        assertThat(edges(result)).anyMatch(e->"CALL".equals(e.get("kind")));
    }

    @Test void updateOfOtherColumnDoesNotFireButGenericUpdateStillDoes() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node table=node(m,"1","EMP","TABLE");
        RelationMetadata.Node field=new RelationMetadata.Node("column:1:NAME","EMP.NAME","COLUMN",table);m.fields.add(field);
        RelationMetadata.Node t=node(m,"2","TR_ID","TRIGGER");source(m,t,"CREATE TRIGGER TR_ID AFTER UPDATE OF ID ON EMP BEGIN NULL; END;");
        attach(m,t.id,table,"UPDATE","Y","ID");
        assertThat(nodes(analyze(m,field))).hasSize(1);
    }

    @Test void literalAndCommentSqlAreNotWritesAndConditionalWritesStayPotential() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE");node(m,"2","T","TABLE");
        source(m,p,"CREATE PROCEDURE P AS BEGIN /* UPDATE T SET X=1; */ v:='DELETE FROM T'; IF x=1 THEN UPDATE T SET X=2 WHERE ID=3; END IF; EXECUTE IMMEDIATE v; END;");
        Map<String,Object> result=analyze(m,p);
        assertThat(edges(result).stream().filter(e->String.valueOf(e.get("kind")).startsWith("WRITE_")).count()).isEqualTo(1);
        assertThat(edges(result).get(0).get("confidence")).isNotEqualTo("executed");
        assertThat(result.get("warnings").toString()).contains("动态");
    }

    @Test void preservesLiteralValuesAndCallArgumentsAndFormalBindings() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE"),q=node(m,"2","Q","PROCEDURE");node(m,"3","T","TABLE");
        source(m,p,"CREATE PROCEDURE P AS BEGIN Q('张三', :NEW.NAME, ''); UPDATE T SET NAME='Alice', REMARK=concat('x', :NEW.NAME), FLAG=NULL WHERE 'x'=NAME; INSERT INTO T (NAME,FLAG) VALUES ('Bob', ''); END;");
        source(m,q,"CREATE PROCEDURE Q(p1 VARCHAR(50),p2 VARCHAR(50),p3 VARCHAR(50)) AS BEGIN NULL; END;");
        Map<String,Object> result=analyze(m,p);
        Map<String,Object> call=edges(result).stream().filter(e->"CALL".equals(e.get("kind"))).findFirst().get();
        assertThat(call.get("arguments").toString()).contains("'张三'",":NEW.NAME","''");
        assertThat(call.get("parameterBindings").toString()).contains("P1='张三'","P2=:NEW.NAME");
        Map<?,?> assignments=(Map<?,?>)edges(result).stream().filter(e->"WRITE_UPDATE".equals(e.get("kind"))).findFirst().get().get("assignments");
        assertThat(assignments.get("NAME")).isEqualTo("'Alice'");assertThat(assignments.get("REMARK")).isEqualTo("concat('x', :NEW.NAME)");
        Map<?,?> insert=(Map<?,?>)edges(result).stream().filter(e->"WRITE_INSERT".equals(e.get("kind"))).findFirst().get().get("assignments");
        assertThat(insert.get("NAME")).isEqualTo("'Bob'");assertThat(insert.get("FLAG")).isEqualTo("''");
        assertThat(edges(result).stream().filter(e->"WRITE_UPDATE".equals(e.get("kind"))).findFirst().get().get("predicate")).isEqualTo("'x'=NAME");
    }

    @Test void parsesUpdateOfFromSourceWhenNativeColumnListIsAbsent() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node table=node(m,"1","EMP","TABLE"),trigger=node(m,"2","TR_ID","TRIGGER");
        RelationMetadata.Node field=new RelationMetadata.Node("field","EMP.NAME","COLUMN",table);m.fields.add(field);
        source(m,trigger,"CREATE TRIGGER TR_ID AFTER UPDATE OF ID ON EMP FOR EACH ROW BEGIN NULL; END;");attach(m,trigger.id,table,"UPDATE","Y",null);
        assertThat(nodes(analyze(m,field))).hasSize(1);
    }

    @Test void cascadesFollowWrittenColumnsAndTerminateCycles() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE"),t=node(m,"2","T","TABLE"),trigger=node(m,"3","TR_T","TRIGGER");
        source(m,p,"CREATE PROCEDURE P AS BEGIN UPDATE T SET NAME='x' WHERE ID=1; END;");
        source(m,trigger,"CREATE TRIGGER TR_T AFTER UPDATE OF NAME ON T FOR EACH ROW BEGIN P(); END;");attach(m,trigger.id,t,"UPDATE","Y",null);
        Map<String,Object> result=analyze(m,p);
        assertThat(nodes(result)).hasSize(3);assertThat(edges(result)).anyMatch(e->"TRIGGER_CASCADE".equals(e.get("kind")));
        assertThat(edges(result).size()).isEqualTo(3);
    }

    @Test void crossSchemaWritesAreVisibleButNeverResolvedToSameNamedLocalTable() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE");node(m,"2","T","TABLE");
        source(m,p,"CREATE PROCEDURE P AS BEGIN UPDATE OTHER.T SET X=1 WHERE ID=2; END;");
        Map<String,Object> result=analyze(m,p);
        assertThat(nodes(result)).anyMatch(n->"OTHER.T".equals(n.get("name"))&&"EXTERNAL_TABLE".equals(n.get("type")));
        assertThat(nodes(result)).noneMatch(n->"object:2".equals(n.get("id")));
    }

    @Test void dynamicSqlShowsUnresolvedLeafInsteadOfFabricatedStaticWrite() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE");node(m,"2","T","TABLE");
        source(m,p,"CREATE PROCEDURE P AS BEGIN v_sql:='UPDATE T SET X=1'; EXECUTE IMMEDIATE v_sql; END;");
        Map<String,Object> result=analyze(m,p);
        assertThat(nodes(result)).anyMatch(n->"UNRESOLVED".equals(n.get("type")));
        assertThat(edges(result)).noneMatch(e->"WRITE_UPDATE".equals(e.get("kind")));
    }

    @Test void deeplyNestedKnownCallsAreBoundedAndExplicitlyPartial() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE");
        StringBuilder sql=new StringBuilder("CREATE PROCEDURE P AS BEGIN x:=");for(int i=0;i<3000;i++)sql.append("P(");sql.append("1");for(int i=0;i<3000;i++)sql.append(")");sql.append("; END;");source(m,p,sql.toString());
        long started=System.nanoTime();Map<String,Object> result=analyze(m,p);
        assertThat((System.nanoTime()-started)/1_000_000).isLessThan(2000);
        assertThat(result.get("warnings").toString()).contains("上限");
    }

    @Test void shallowerCallsCanExpandAnObjectPreviouslyReachedWithLessRemainingDepth() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node root=node(m,"1","ROOT_PROC","PROCEDURE"),a=node(m,"2","A","PROCEDURE"),shared=node(m,"3","SHARED_PROC","PROCEDURE"),table=node(m,"4","T","TABLE"),trigger=node(m,"5","TR_T","TRIGGER");
        source(m,root,"CREATE PROCEDURE ROOT_PROC AS BEGIN A(); SHARED_PROC(); END;");source(m,a,"CREATE PROCEDURE A AS BEGIN SHARED_PROC(); END;");
        source(m,shared,"CREATE PROCEDURE SHARED_PROC AS BEGIN UPDATE T SET X=1; END;");source(m,trigger,"CREATE TRIGGER TR_T AFTER UPDATE ON T BEGIN NULL; END;");attach(m,trigger.id,table,"UPDATE","Y",null);
        Map<String,Object> result=analyze(m,root,3);assertThat(nodes(result)).anyMatch(n->"TR_T".equals(n.get("name")));
        assertThat(nodes(result).stream().filter(n->"SHARED_PROC".equals(n.get("name"))).findFirst().get().get("distance")).isEqualTo(1);
    }

    @Test void databaseLinksDoNotFabricateLocalTriggerChains() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE"),t=node(m,"2","T","TABLE"),trigger=node(m,"3","TR_T","TRIGGER");
        source(m,p,"CREATE PROCEDURE P AS BEGIN UPDATE S.T@REMOTE SET X=1; END;");source(m,trigger,"CREATE TRIGGER TR_T AFTER UPDATE ON T BEGIN NULL; END;");attach(m,trigger.id,t,"UPDATE","Y",null);
        Map<String,Object> result=analyze(m,p);assertThat(nodes(result)).anyMatch(n->"S.T@REMOTE".equals(n.get("name")));
        assertThat(nodes(result)).noneMatch(n->"TR_T".equals(n.get("name"))||"object:2".equals(n.get("id")));
    }

    @Test void quotedUpdateOfRetainsExactLowercaseIdentifier() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node t=node(m,"1","T","TABLE"),trigger=node(m,"2","TR_T","TRIGGER");
        RelationMetadata.Node field=new RelationMetadata.Node("f","T.a0190","COLUMN",t);m.fields.add(field);
        source(m,trigger,"CREATE TRIGGER TR_T AFTER UPDATE OF \"a0190\" ON T BEGIN NULL; END;");attach(m,trigger.id,t,"UPDATE","Y",null);
        assertThat(nodes(analyze(m,field))).anyMatch(n->"TR_T".equals(n.get("name")));
    }

    @Test void uncalledLocalDeclarationsAreNotFabricatedAsOuterWrites() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE");node(m,"2","T","TABLE");
        source(m,p,"CREATE PROCEDURE P AS PROCEDURE UNUSED AS BEGIN UPDATE T SET X=1; END; BEGIN NULL; END;");
        Map<String,Object> result=analyze(m,p);assertThat(edges(result)).noneMatch(e->"WRITE_UPDATE".equals(e.get("kind")));
        assertThat(nodes(result)).anyMatch(n->"UNRESOLVED".equals(n.get("type")));
    }

    @Test void qualifiedParameterlessCallsUseTheWholeStatementBoundary() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE"),q=node(m,"2","Q","PROCEDURE");
        source(m,p,"CREATE PROCEDURE P AS BEGIN S.Q; END;");source(m,q,"CREATE PROCEDURE Q AS BEGIN NULL; END;");
        assertThat(edges(analyze(m,p))).anyMatch(e->"CALL".equals(e.get("kind")));
    }

    @Test void mergeLeavesItsDownstreamBranchExplicitlyUnresolved() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE");node(m,"2","T","TABLE");
        source(m,p,"CREATE PROCEDURE P AS BEGIN MERGE INTO T USING SRC ON(T.ID=SRC.ID) WHEN MATCHED THEN UPDATE SET X=SRC.X; END;");
        Map<String,Object> result=analyze(m,p);assertThat(nodes(result)).anyMatch(n->String.valueOf(n.get("name")).contains("MERGE 分支"));
        assertThat(edges(result)).anyMatch(e->"WRITE_MERGE".equals(e.get("kind")));
    }

    @Test void beforeTriggerNewRowAssignmentsRemainRowChangesNotASecondUpdateEvent() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node t=node(m,"1","EMP","TABLE"),trigger=node(m,"2","TR_EMP","TRIGGER");
        RelationMetadata.Node f=new RelationMetadata.Node("f","EMP.NAME","COLUMN",t);m.fields.add(f);
        source(m,trigger,"CREATE TRIGGER TR_EMP BEFORE UPDATE ON EMP FOR EACH ROW BEGIN :NEW.REMARK:=:NEW.NAME; END;");attach(m,trigger.id,t,"UPDATE","Y",null);
        Map<String,Object> result=analyze(m,f);assertThat(edges(result)).anyMatch(e->"WRITE_ROW_ASSIGNMENT".equals(e.get("kind"))&&String.valueOf(e.get("columns")).contains("REMARK"));
        assertThat(edges(result)).noneMatch(e->"TRIGGER_CASCADE".equals(e.get("kind")));
    }

    @Test void mixedWriteOperationsStayVisibleInsteadOfKeepingOnlyTheLastOne() {
        RelationMetadata m=new RelationMetadata();RelationMetadata.Node p=node(m,"1","P","PROCEDURE");node(m,"2","T","TABLE");
        source(m,p,"CREATE PROCEDURE P AS BEGIN INSERT INTO T(ID) VALUES(1); UPDATE T SET NAME='x' WHERE ID=1; DELETE FROM T WHERE ID=2; END;");
        Map<String,Object> result=analyze(m,p);Map<String,Object> table=nodes(result).stream().filter(n->"T".equals(n.get("name"))).findFirst().get();
        assertThat(table.get("operation")).isEqualTo("MULTIPLE");assertThat(table.get("operations").toString()).contains("INSERT","UPDATE","DELETE");
        assertThat(edges(result)).allMatch(e->"static".equals(e.get("confidence")));
    }

    static Map<String,Object> analyze(RelationMetadata m,RelationMetadata.Node root){
        return analyze(m,root,6);
    }
    static Map<String,Object> analyze(RelationMetadata m,RelationMetadata.Node root,int depth){
        Map<String,RelationMetadata.Node> all=new LinkedHashMap<>(m.objects);for(RelationMetadata.Node f:m.fields)all.put(f.id,f);
        Map<String,Object> result=new LinkedHashMap<>();List<Map<String,Object>> nodes=new ArrayList<>(),edges=new ArrayList<>();List<String>warnings=new ArrayList<>();
        result.put("nodes",nodes);result.put("edges",edges);result.put("warnings",warnings);result.put("truncated",false);
        ChangeImpactGraph.expand(m,all,root,"S",depth,nodes,edges,warnings,result);return result;
    }
    static RelationMetadata.Node node(RelationMetadata m,String id,String name,String type){RelationMetadata.Node n=new RelationMetadata.Node("object:"+id,name,type,null);m.objects.put(n.id,n);return n;}
    static void source(RelationMetadata m,RelationMetadata.Node n,String sql){RelationMetadata.Source s=new RelationMetadata.Source(n);s.append(1,sql);s.scan(10000,System.nanoTime()+5_000_000_000L);m.sources.put(n.id,s);}
    static void attach(RelationMetadata m,String from,RelationMetadata.Node to,String event,String status,String columns){Map<String,Object> e=RelationMetadata.edge(from,to.id,"TRIGGER_ATTACHMENT","ALL_TRIGGERS","",null,"configured");e.put("triggerEvent",event);e.put("triggerStatus",status);e.put("triggerTiming","AFTER ROW");e.put("triggerColumns",columns);m.edges.add(e);}
    @SuppressWarnings("unchecked") static List<Map<String,Object>> nodes(Map<String,Object> r){return (List<Map<String,Object>>)r.get("nodes");}
    @SuppressWarnings("unchecked") static List<Map<String,Object>> edges(Map<String,Object> r){return (List<Map<String,Object>>)r.get("edges");}
}
