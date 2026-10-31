package com.hrtoolkit.console.features.database.debug;

import org.junit.jupiter.api.Test;
import java.sql.*;
import java.lang.reflect.Proxy;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DmHistoryReaderTest {
    private final List<String> queries=new ArrayList<>();
    private final List<Timestamp> bounds=new ArrayList<>();
    private String errorSession="OTHER_SESSION";
    private Map<String,Object> root(String id,String session){Map<String,Object> root=new LinkedHashMap<>();root.put("id",id);root.put("executionId","7");root.put("session",session);root.put("sessionSequence","4");root.put("sql","CALL OUTER()");root.put("parameters","未采集");root.put("durationMs",2d);root.put("errors",new LinkedHashSet<String>());return root;}
    @Test void doesNotAttachAnExecutionDetailToSeveralDifferentRoots()throws Exception {
        Map<String,Map<String,Object>> rows=new LinkedHashMap<>();rows.put("a",root("a","1"));rows.put("b",root("b","1"));Set<String> warnings=new LinkedHashSet<>();
        rows.get("a").put("parameters","previously-cached-bind-2222");
        errorSession="1";DmHistoryReader.enrich(connection(),rows,new Timestamp(10),new Timestamp(20),false,true,true,warnings,()->true);
        assertEquals(1,((List<?>)rows.get("a").get("nodes")).size());assertEquals(1,((List<?>)rows.get("b").get("nodes")).size());
        assertTrue(warnings.toString().contains("无法唯一归属"));
        assertTrue(((Collection<?>)rows.get("a").get("errors")).isEmpty());assertTrue(((Collection<?>)rows.get("b").get("errors")).isEmpty());
        assertFalse(rows.get("a").toString().contains("previously-cached-bind-2222"));
    }
    @Test void constrainsNativeDetailsToTimeWindowAndDoesNotLinkOtherSessionErrors()throws Exception {
        Map<String,Map<String,Object>> rows=new LinkedHashMap<>();rows.put("a",root("a","1"));
        DmHistoryReader.enrich(connection(),rows,new Timestamp(10),new Timestamp(20),false,true,true,new LinkedHashSet<>(),()->true);
        assertEquals(2,((List<?>)rows.get("a").get("nodes")).size());assertTrue(((Set<?>)rows.get("a").get("errors")).isEmpty());
        assertEquals(Arrays.asList(new Timestamp(10),new Timestamp(20),new Timestamp(10),new Timestamp(20)),bounds);
        assertTrue(queries.get(0).contains("D.FIRST_START_TIME>=? AND D.FIRST_START_TIME<?"));
    }
    @Test void cancellationPreventsAnyFurtherDatabaseReads()throws Exception {
        Map<String,Map<String,Object>> rows=new LinkedHashMap<>();rows.put("a",root("a","1"));
        DmHistoryReader.enrich(connection(),rows,new Timestamp(10),new Timestamp(20),false,true,true,new LinkedHashSet<>(),()->false);
        assertTrue(queries.isEmpty());
    }
    private Connection connection(){return proxy(Connection.class,(method,args)->{
        if(!method.equals("prepareStatement"))return null;String sql=(String)args[0];queries.add(sql);
        return proxy(PreparedStatement.class,(op,params)->{
            if(op.equals("setTimestamp")){bounds.add((Timestamp)params[1]);return null;}
            if(!op.equals("executeQuery"))return null;
            String[] row=sql.contains("DMSQL")?new String[]{"7","METHOD","12","1","$$STUB","OUTER","2","5","","1","time"}:new String[]{"7",errorSession,"4","-1","error","sql","time"};int[] position={0};
            return proxy(ResultSet.class,(read,columns)->{if(read.equals("next"))return position[0]++==0;if(read.equals("getString"))return row[(Integer)columns[0]-1];if(read.equals("getDouble"))return Double.parseDouble(row[(Integer)columns[0]-1]);return null;});
        });
    });}
    private interface Handler{Object call(String name,Object[] args)throws Throwable;}
    @SuppressWarnings("unchecked")private static <T>T proxy(Class<T> type,Handler handler){return(T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(p,m,a)->{Object r=handler.call(m.getName(),a);if(r!=null)return r;if(m.getReturnType()==boolean.class)return false;if(m.getReturnType()==int.class)return 0;return null;});}
}
