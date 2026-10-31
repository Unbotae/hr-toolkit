package com.hrtoolkit.console.features.database.debug;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DmCallHistoryTest {
    @Test void buildsNativeMethodHierarchyAndKeepsSqlWithinItsMethod() {
        Map<String,Object> root=root();
        List<Map<String,Object>> raw=Arrays.asList(frame("f",3,"LEAF","FN","METHOD"),frame("sql",2,"OUTER","LEAF","SQL"),frame("l",2,"OUTER","LEAF","METHOD"),frame("o",1,"$$STUB","OUTER","METHOD"));
        List<Map<String,Object>> nodes=DmCallHistory.nodes(root,raw);
        assertEquals("o",node(nodes,"l").get("parentId"));
        assertEquals("l",node(nodes,"f").get("parentId"));
        assertEquals("l",node(nodes,"sql").get("parentId"));
        assertEquals(3,node(nodes,"f").get("count"));
        assertEquals("未采集",node(nodes,"f").get("parameters"));
        assertEquals("未采集",node(nodes,"f").get("returnValue"));
    }
    @Test void refusesToInventParentWhenNativeAggregatesAreAmbiguous() {
        List<Map<String,Object>> nodes=DmCallHistory.nodes(root(),Arrays.asList(frame("a",1,"$$STUB","OUTER","METHOD"),frame("b",1,"$$STUB","OUTER","METHOD"),frame("c",2,"OUTER","LEAF","METHOD")));
        assertEquals("root",node(nodes,"c").get("parentId"));
        assertTrue(node(nodes,"c").get("relationship").toString().contains("无法唯一"));
    }
    @Test void sameLevelRecursiveCallDoesNotCreateCycle() {
        List<Map<String,Object>> nodes=DmCallHistory.nodes(root(),Arrays.asList(frame("a",1,"SELF","SELF","METHOD"),frame("b",2,"SELF","SELF","METHOD")));
        assertEquals("root",node(nodes,"a").get("parentId"));assertEquals("a",node(nodes,"b").get("parentId"));
    }
    private Map<String,Object> root(){Map<String,Object> r=new LinkedHashMap<>();r.put("id","root");r.put("sql","call OUTER(?)");r.put("parameters","入口参数：2222");r.put("durationMs",4d);r.put("errors",Collections.singletonList("数据库异常（可能已处理）：x"));return r;}
    private Map<String,Object> frame(String id,int level,String caller,String method,String kind){Map<String,Object> n=new LinkedHashMap<>();n.put("id",id);n.put("level",level);n.put("caller",caller);n.put("method",method);n.put("kind",kind);n.put("sql",kind.equals("SQL")?"SELECT FN(?)":"");n.put("count",3);n.put("durationMs",1d);return n;}
    private Map<String,Object> node(List<Map<String,Object>> nodes,String id){return nodes.stream().filter(n->id.equals(n.get("id"))).findFirst().get();}
}
