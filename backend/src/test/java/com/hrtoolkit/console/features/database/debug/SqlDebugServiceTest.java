package com.hrtoolkit.console.features.database.debug;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SqlDebugServiceTest {
    private final ToolkitConfig config=new ToolkitConfig();
    private final List<String> queries=new ArrayList<String>();
    private boolean monitor=true,failHistory;
    private int rows=1;
    private final java.util.concurrent.atomic.AtomicLong time=new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());

    private SqlDebugService service() {
        config.getInitialization().getDatabase().setType("dm");
        config.getInitialization().getDatabase().setUsername("ONLY_THIS_USER");
        return new SqlDebugService(config,(db,user,password)->proxy(Connection.class,(method,args)-> {
            if(method.equals("createStatement"))return statement(null);
            if(method.equals("prepareStatement"))return statement((String)args[0]);
            return null;
        }),time::get);
    }
    private Object statement(String sql) {
        return proxy(PreparedStatement.class,(method,args)-> {
            if(method.equals("setString"))assertEquals("ONLY_THIS_USER",args[1]);
            if(!method.equals("executeQuery"))return null;
            String query=sql==null?(String)args[0]:sql;queries.add(query);
            assertTrue(query.startsWith("/*hr-toolkit-sql-debug*/ SELECT"));
            if(query.contains("V$SQL_HISTORY")&&failHistory)throw new SQLException("password=do-not-expose","",-9);
            int count=query.contains("V$SQL_HISTORY")?rows:query.contains("WHERE 1=0")?0:1;
            int[] cursor={0};
            return proxy(ResultSet.class,(name,parameters)-> {
                if(name.equals("next"))return ++cursor[0]<=count;
                if(name.equals("getTimestamp"))return new Timestamp(System.currentTimeMillis());
                if(name.equals("getDouble"))return 1200d;
                if(name.equals("getBinaryStream"))return new java.io.ByteArrayInputStream("\u0000customer-2222\u0000".getBytes("US-ASCII"));
                if(name.equals("getString")) {
                    if(query.contains("V$DM_INI"))return monitor?"1":"0";
                    switch((Integer)parameters[0]) {
                        case 1:return "exec-"+cursor[0];case 2:return "session";case 3:return "sequence";
                        case 4:return "2026-10-30 12:00:00";case 5:return "call example(?)";case 6:return "nested-key-only";case 9:return "Y";
                        default:return null;
                    }
                }
                return null;
            });
        });
    }
    @Test void capturesTextParametersButNeverCallsFinishedSqlSuccessful() {
        Map<String,Object> view=service().view("owner","start","2222");
        assertEquals(1,((List<?>)view.get("rows")).size());
        String row=view.get("rows").toString();assertTrue(row.contains("customer-2222"));
        assertTrue(row.contains("成败、提交状态未采集"));
        assertTrue(queries.stream().anyMatch(q->q.contains("S.SESS_SEQ=H.SESS_SEQ AND S.USER_NAME=?")));
    }
    @Test void isolatesBrowserWindowsAndRetainsStoppedRecords() {
        SqlDebugService service=service();service.view("one","start",null);
        assertEquals(0,service.view("two","view",null).get("total"));
        assertEquals(false,service.view("one","stop",null).get("running"));
        int before=queries.size();assertEquals(1,service.view("one","view",null).get("total"));assertEquals(before,queries.size());
    }
    @Test void refusesToEnableMonitoringAndNeverExecutesWrites() {
        SqlDebugService service=service();monitor=false;
        assertTrue(assertThrows(IllegalArgumentException.class,()->service.view("one","start",null)).getMessage().contains("不会自动修改"));
    }
    @Test void stopsWhenBindingChanges() {
        SqlDebugService service=service();service.view("one","start",null);config.getInitialization().getDatabase().setDatabase("DIFFERENT");
        int before=queries.size();assertEquals(false,service.view("one","view",null).get("running"));assertEquals(before,queries.size());
    }
    @Test void capsRecordsAndSanitizesReadErrors() {
        SqlDebugService service=service();rows=1002;Map<String,Object> capped=service.view("one","start",null);
        assertEquals(1000,capped.get("total"));assertEquals(false,capped.get("running"));
        rows=1;failHistory=true;Map<String,Object> failed=service.view("two","start",null);
        assertEquals(false,failed.get("running"));assertFalse(failed.get("message").toString().contains("password"));
    }
    @Test void stopsBeforeReadingAgainWhenTheFiveMinuteWindowHasExpired() {
        SqlDebugService service=service();service.view("one","start",null);int before=queries.size();time.addAndGet(300001);
        assertEquals(false,service.view("one","view",null).get("running"));assertEquals(before,queries.size());
        assertTrue(queries.stream().filter(q->q.contains("V$SQL_HISTORY")).allMatch(q->q.contains("H.START_TIME<?")));
    }
    @Test void includesAlreadyCapturedNestedSqlInSearch() {
        assertEquals(1,((List<?>)service().view("one","start","nested-key-only").get("rows")).size());
    }
    @Test void aBlockedConnectionDoesNotHoldTheServiceWideCaptureLock() throws Exception {
        service();java.util.concurrent.CountDownLatch entered=new java.util.concurrent.CountDownLatch(1),release=new java.util.concurrent.CountDownLatch(1);
        SqlDebugService service=new SqlDebugService(config,(db,user,password)->{entered.countDown();release.await();throw new SQLException("test");});
        java.util.concurrent.ExecutorService executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            executor.submit(()->{try{service.view("slow","start",null);}catch(IllegalArgumentException expected){}});
            assertTrue(entered.await(2,java.util.concurrent.TimeUnit.SECONDS));
            assertTimeoutPreemptively(java.time.Duration.ofMillis(500),()->assertEquals(0,service.view("other","view",null).get("total")));
        }finally{release.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(2,java.util.concurrent.TimeUnit.SECONDS));}
    }
    @Test @SuppressWarnings("unchecked") void stopAlsoCancelsPublishedButNotYetInitializedCaptures() throws Exception {
        SqlDebugService service=service();
        Class<?> type=Class.forName(SqlDebugService.class.getName()+"$Capture");
        java.lang.reflect.Constructor<?> constructor=type.getDeclaredConstructor(long.class);constructor.setAccessible(true);
        java.lang.reflect.Field field=SqlDebugService.class.getDeclaredField("captures");field.setAccessible(true);
        ((Map<String,Object>)field.get(service)).put("pending",constructor.newInstance(time.get()));
        assertEquals(false,service.view("pending","stop",null).get("running"));assertTrue(queries.isEmpty());
    }
    private interface Handler {Object call(String method,Object[] args)throws Throwable;}
    @SuppressWarnings("unchecked") private static <T>T proxy(Class<T> type,Handler handler) {
        return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(object,method,args)-> {
            Object result=handler.call(method.getName(),args);if(result!=null)return result;
            if(method.getReturnType()==boolean.class)return false;if(method.getReturnType()==int.class)return 0;return null;
        });
    }
}
