package com.hrtoolkit.console.features.database.debug;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalRuntime;
import java.sql.*;
import java.util.*;

/** Bounded, read-only DM history observation. Never enables instance monitoring. */
public final class SqlDebugService implements AutoCloseable {
    private final ToolkitConfig config;
    private final DatabaseTerminalRuntime runtime;
    private final java.util.function.LongSupplier clock;
    private final Map<String, Capture> captures = new LinkedHashMap<String, Capture>();
    private final java.util.concurrent.ScheduledThreadPoolExecutor scheduler;
    private volatile boolean closed;
    private java.util.function.BooleanSupplier available=()->true;
    private java.util.function.Predicate<String> authorized=owner->true;
    private boolean publishSnapshots;
    public SqlDebugService(ToolkitConfig config, DatabaseTerminalRuntime runtime) { this(config,runtime,System::currentTimeMillis,true); }
    SqlDebugService(ToolkitConfig config, DatabaseTerminalRuntime runtime,java.util.function.LongSupplier clock) { this(config,runtime,clock,false); }
    SqlDebugService(ToolkitConfig config, DatabaseTerminalRuntime runtime,java.util.function.LongSupplier clock,boolean background) {
        this.config=config;this.runtime=runtime;this.clock=clock;
        scheduler=background?new java.util.concurrent.ScheduledThreadPoolExecutor(2,r->{Thread t=new Thread(r,"hr-toolkit-sql-observer");t.setDaemon(true);return t;}):null;
        if(scheduler!=null)scheduler.setRemoveOnCancelPolicy(true);
    }
    public void setAvailability(java.util.function.BooleanSupplier available){this.available=available;}
    public void setCaptureAuthorization(java.util.function.Predicate<String> authorized){this.authorized=authorized;}
    public void enablePublishedSnapshots(){publishSnapshots=true;}
    public static boolean matches(String text,String query) { return query==null || query.trim().isEmpty() || text!=null && text.toLowerCase(Locale.ROOT).contains(query.trim().toLowerCase(Locale.ROOT)); }
    static String readableBindings(byte[] bytes) {
        StringBuilder text=new StringBuilder(),part=new StringBuilder();
        for(byte b:bytes){int n=b&255;if(n>=32&&n<127)part.append((char)n);else{if(part.length()>=2){if(text.length()>0)text.append(" | ");text.append(part);}part.setLength(0);}}
        if(part.length()>=2){if(text.length()>0)text.append(" | ");text.append(part);}
        return text.substring(0,Math.min(1024,text.length()));
    }
    public Map<String,Object> view(String owner,String action,String query) {
        if(closed)throw new IllegalArgumentException("观察服务已关闭");
        ToolkitConfig.Database db=databaseForObservation();
        long now=clock.getAsLong();
        Capture capture;
        synchronized(captures) {
        if(!authorized.test(owner))throw new IllegalArgumentException("观察授权已收回");
        captures.entrySet().removeIf(e -> {if(now-e.getValue().created<=30*60*1000L)return false;e.getValue().running=false;cancel(e.getValue());return true;});
        capture=captures.get(owner);
        if ("start".equals(action)) {
            if(capture!=null && capture.running) throw new IllegalArgumentException("当前窗口已在观察，请先停止");
            if(captures.size()>=32 && capture==null) throw new IllegalArgumentException("观察窗口过多，请稍后重试");
            capture=new Capture(now,owner); capture.binding=binding(db);captures.put(owner,capture);
        }
        }
        if(capture==null)return snapshot(null,db,query);
        synchronized(capture) {
        if("stop".equals(action)&&capture.start==null){capture.running=false;capture.message="观察已停止";return publish(capture,db,query);}
        if("start".equals(action)&&!capture.running)return snapshot(capture,db,query);
        if("start".equals(action)) {
            try(Connection connection=runtime.connect(db,db.getUsername(),db.getPassword());Statement statement=connection.createStatement()) {
                capture.connection=connection;capture.statement=statement;ensureOpen(capture);
                statement.setQueryTimeout(5);
                try(ResultSet r=statement.executeQuery("/*hr-toolkit-sql-debug*/ SELECT CAST(SYSTIMESTAMP AS TIMESTAMP) FROM DUAL")){if(!r.next())throw new SQLException("database clock unavailable");capture.start=r.getTimestamp(1);}
                ensureOpen(capture);
                try(ResultSet r=statement.executeQuery("/*hr-toolkit-sql-debug*/ SELECT PARA_VALUE FROM V$DM_INI WHERE PARA_NAME='ENABLE_MONITOR'")){if(!r.next() || !"1".equals(r.getString(1).trim()))throw new IllegalArgumentException("数据库未开启历史监控，本功能不会自动修改数据库设置");}
                ensureOpen(capture);
                try(ResultSet r=statement.executeQuery("/*hr-toolkit-sql-debug*/ SELECT BINDDATA FROM V$SQL_BINDDATA_HISTORY WHERE 1=0")){capture.bindings=true;}catch(SQLException unsupported){capture.bindings=false;}
                capture.historical=probe(capture,statement,"SESS_ID,SESS_SEQ,USER_NAME FROM V$SESSION_HISTORY");
                capture.methods=probe(capture,statement,"EXEC_ID,TYPE$,SEQ,LEVEL,CALLER,METHOD,EXEC_CNT,TIME_USED,SQL_TEXT,LINE_NO,FIRST_START_TIME FROM V$DMSQL_EXEC_TIME");
                capture.errors=probe(capture,statement,"EXEC_ID,SESS_ID,SESS_SEQ,ECPT_CODE,ECPT_DESC,SQL_TEXT,ERR_TIME FROM V$RUNTIME_ERR_HISTORY");
                if(!capture.historical)capture.coverage.add("会话历史不可用，已断开连接的请求可能遗漏");
                if(!capture.methods)capture.coverage.add("子调用监控视图不可用，仅保留入口请求");
                if(!capture.errors)capture.coverage.add("异常监控视图不可用");
                capture.coverage.add("原生监控为有限历史，触发器、内置函数等子调用可能未记录；次数可能为聚合值");
                capture.coverage.add("参数仅为入口可读片段；返回值、输出参数、影响行数及提交状态未采集");
            }catch(Exception error){capture.running=false;capture.failed=true;capture.message="观察启动失败";synchronized(captures){captures.remove(owner,capture);}if(error instanceof SQLException)throw unavailable((SQLException)error);if(error instanceof IllegalArgumentException)throw new IllegalArgumentException(com.hrtoolkit.console.features.database.DatabaseDiagnostics.mask(error.getMessage(),db.getPassword()));throw new IllegalArgumentException("数据库观察连接不可用，请检查绑定和驱动");}
            finally{capture.connection=null;capture.statement=null;}
        }
        if(capture!=null && (!capture.binding.equals(binding(db))||!available.getAsBoolean())) {capture.running=false;capture.failed=true;capture.message="数据库绑定或验证状态已改变，请重新开始观察";}
        if(now-capture.created>=5*60*1000L&&capture.running){collect(capture,db);capture.running=false;if(!capture.failed)capture.message="五分钟观察已结束";}
        if(capture.start!=null && capture.running && (scheduler==null||!"view".equals(action))) {
            collect(capture,db);
            if("stop".equals(action) || capture.rows.size()>=1000) capture.running=false;
        }
        if(!capture.running)cancel(capture);
        else if("start".equals(action)&&scheduler!=null){final Capture active=capture;capture.task=scheduler.scheduleWithFixedDelay(()->sample(active),2,2,java.util.concurrent.TimeUnit.SECONDS);}
        return publish(capture,db,query);
        }
    }

    /** A browser poll in the maintenance worker never waits for a database connection or sample. */
    public Map<String,Object> latest(String owner, String query) {
        if (closed || !authorized.test(owner)) throw new IllegalArgumentException("观察授权已收回");
        ToolkitConfig.Database db=databaseForObservation();
        Map<String,Object> latest;
        synchronized(captures) {
            Capture capture=captures.get(owner);
            latest=capture==null || clock.getAsLong()-capture.created>30*60*1000L ? null : capture.latest;
        }
        return latest==null ? snapshot(null, db, query) : filter(latest,query);
    }

    private ToolkitConfig.Database databaseForObservation() {
        ToolkitConfig.Database db=config.getInitialization().getDatabase();
        if (!"dm".equalsIgnoreCase(db.getType())) throw new IllegalArgumentException("体验版暂仅支持达梦数据库");
        return db;
    }

    private Map<String,Object> publish(Capture capture, ToolkitConfig.Database db, String query) {
        if (!publishSnapshots) return snapshot(capture,db,query);
        Map<String,Object> latest=snapshot(capture,db,null);
        capture.latest=latest;
        return filter(latest,query);
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Object> filter(Map<String,Object> latest, String query) {
        if (query==null || query.trim().isEmpty()) return latest;
        Map<String,Object> filtered=new LinkedHashMap<>(latest);
        List<Map<String,Object>> rows=new ArrayList<>();
        for (Map<String,Object> row:(List<Map<String,Object>>)latest.get("rows")) {
            if (rowMatches(row, query)) rows.add(row);
        }
        filtered.put("rows",rows);
        return filtered;
    }

    private Map<String,Object> snapshot(Capture capture,ToolkitConfig.Database db,String query) {
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        result.put("running",capture!=null && capture.running);result.put("database",db.getDatabase());result.put("username",db.getUsername());
        result.put("failed",capture!=null && capture.failed);
        result.put("startedAt",capture==null||capture.start==null?null:capture.start.toString());result.put("message",capture==null?null:capture.message);
        result.put("total",capture==null?0:capture.rows.size());
        result.put("coverage",capture==null?Collections.emptyList():new ArrayList<String>(capture.coverage));
        List<Map<String,Object>> rows=new ArrayList<Map<String,Object>>();
        if(capture!=null)for(Map<String,Object> row:capture.rows.values()) {
            Map<String,Object> safe = redactRow(detach(row),db.getPassword());
            if(query==null || query.trim().isEmpty() || rowMatches(safe,query))rows.add(safe);
        }
        rows.sort((left,right)->String.valueOf(right.get("time")).compareTo(String.valueOf(left.get("time"))));result.put("rows",rows);return result;
    }
    private static boolean rowMatches(Map<String,Object> row,String query) {
        StringBuilder text=new StringBuilder(row.get("sql")+" "+row.get("parameters"));
        for(Object nested:(List<?>)row.get("nestedSql"))if(nested!=null)text.append(' ').append(nested);
        return matches(text.append(row.get("nodes")).append(row.get("errors")).toString(),query);
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> detach(Map<String,Object> row) {
        Map<String,Object> copy=new LinkedHashMap<String,Object>(row);copy.remove("_frames");
        copy.put("errors",new ArrayList<Object>((Collection<?>)row.get("errors")));
        List<Map<String,Object>> nodes=new ArrayList<Map<String,Object>>();
        for(Map<String,Object> node:(List<Map<String,Object>>)row.getOrDefault("nodes",Collections.emptyList())) {
            Map<String,Object> item=new LinkedHashMap<String,Object>(node);item.put("errors",new ArrayList<Object>((Collection<?>)node.get("errors")));nodes.add(item);
        }
        copy.put("nodes",nodes);return copy;
    }
    private static Map<String,Object> redactRow(Map<String,Object> row,String password) {
        boolean sensitive=com.hrtoolkit.console.features.database.DatabaseDiagnostics.assignsCredential(String.valueOf(row.get("sql")));
        Map<String,Object> result=new LinkedHashMap<>();
        for(Map.Entry<String,Object> field:row.entrySet()) {
            result.put(field.getKey(),sensitive && "parameters".equals(field.getKey()) ? "***" : redactValue(field.getValue(),password));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Object redactValue(Object value,String password) {
        if(value instanceof String) return com.hrtoolkit.console.features.database.DatabaseDiagnostics.mask((String)value,password);
        if(value instanceof Map) return redactRow((Map<String,Object>)value,password);
        if(value instanceof Collection) {
            List<Object> result=new ArrayList<>();
            for(Object item:(Collection<?>)value) result.add(redactValue(item,password));
            return result;
        }
        return value;
    }

    private void collect(Capture capture,ToolkitConfig.Database db) {
        if(closed||!capture.running||!authorized.test(capture.owner))return;
        final long budget=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        java.util.function.BooleanSupplier allowed=()->!closed&&capture.running&&authorized.test(capture.owner)&&System.nanoTime()<budget;
        String sessions="EXISTS (SELECT 1 FROM V$SESSIONS S WHERE S.SESS_ID=H.SESS_ID AND S.SESS_SEQ=H.SESS_SEQ AND S.USER_NAME=?)";
        if(capture.historical)sessions+=" OR EXISTS (SELECT 1 FROM V$SESSION_HISTORY S WHERE S.SESS_ID=H.SESS_ID AND S.SESS_SEQ=H.SESS_SEQ AND S.USER_NAME=?)";
        String sql="/*hr-toolkit-sql-debug*/ SELECT H.EXEC_ID,H.SESS_ID,H.SESS_SEQ,H.START_TIME,H.TOP_SQL_TEXT,H.SEC_SQL_TEXT,H.THRD_SQL_TEXT,H.TIME_USED,H.IS_OVER,NULL,H.SEQ_NO FROM V$SQL_HISTORY H WHERE H.START_TIME>=? AND H.START_TIME<? AND ("+sessions+") ORDER BY H.START_TIME DESC";
        try(Connection connection=runtime.connect(db,db.getUsername(),db.getPassword());PreparedStatement statement=connection.prepareStatement(sql)) {
            capture.connection=connection;capture.statement=statement;
            if(!allowed.getAsBoolean())return;
            statement.setQueryTimeout(5);statement.setMaxRows(1000);statement.setTimestamp(1,capture.start);statement.setTimestamp(2,new Timestamp(capture.start.getTime()+5*60*1000L));statement.setString(3,db.getUsername());
            if(capture.historical)statement.setString(4,db.getUsername());
            try(ResultSet r=statement.executeQuery()){while(r.next()) {
                if(!allowed.getAsBoolean())break;
                String text=com.hrtoolkit.console.features.database.terminal.JdbcTextReader.read(r,5,10000);
                if(text==null||text.trim().isEmpty()){capture.coverage.add("部分原生记录未提供SQL原文，未展示这些记录");continue;}
                if(text.contains("hr-toolkit-sql-debug"))continue;
                String id=r.getString(1)+":"+r.getString(2)+":"+r.getString(3)+":"+r.getString(4)+":"+r.getString(11);
                if(!capture.rows.containsKey(id) && capture.rows.size()>=1000)break;
                Map<String,Object> row=capture.rows.get(id);if(row==null)row=new LinkedHashMap<String,Object>();row.put("id",id);row.put("time",r.getString(4));row.put("session",r.getString(2));row.put("sessionSequence",r.getString(3));row.put("executionId",r.getString(1));row.put("sql",text.substring(0,Math.min(text.length(),10000)));row.putIfAbsent("errors",new LinkedHashSet<String>());
                row.put("nestedSql",Arrays.asList(com.hrtoolkit.console.features.database.terminal.JdbcTextReader.read(r,6,10000),com.hrtoolkit.console.features.database.terminal.JdbcTextReader.read(r,7,10000)));row.put("durationMs",r.getDouble(8)/1000.0);
                row.put("result","Y".equals(r.getString(9))?"已结束（成败、提交状态未采集）":"执行中");
                row.putIfAbsent("parameters","未采集到可读绑定参数");capture.rows.put(id,row);
            }}
            if(allowed.getAsBoolean())DmHistoryReader.enrich(connection,capture.rows,capture.start,new Timestamp(capture.start.getTime()+5*60*1000L),capture.bindings,capture.methods,capture.errors,capture.coverage,allowed,statementInUse->capture.statement=statementInUse);
            capture.message=capture.rows.size()>=1000?"已达到1000条上限，观察已停止":"";
        }catch(SQLException error){capture.running=false;capture.failed=true;capture.message=unavailable(error).getMessage();}catch(Exception error){capture.running=false;capture.failed=true;capture.message="数据库观察连接不可用，请重新验证绑定";}
        finally{capture.connection=null;capture.statement=null;}
    }
    private void ensureOpen(Capture capture){if(closed||!capture.running||!authorized.test(capture.owner))throw new IllegalArgumentException("观察已关闭");}
    private boolean probe(Capture capture,Statement statement,String projection){ensureOpen(capture);try(ResultSet ignored=statement.executeQuery(DmHistoryReader.PREFIX+projection+" WHERE 1=0")){return true;}catch(SQLException unavailable){return false;}}
    private void sample(Capture capture) {
        synchronized(capture){
            if(!capture.running||closed||!authorized.test(capture.owner)){cancel(capture);return;}
            ToolkitConfig.Database db=config.getInitialization().getDatabase();
            if(!available.getAsBoolean()||!capture.binding.equals(binding(db))){capture.running=false;capture.failed=true;capture.message="数据库绑定或验证状态已改变，请重新开始观察";}
            else if(clock.getAsLong()-capture.created>=5*60*1000L){collect(capture,db);capture.running=false;if(!capture.failed)capture.message="五分钟观察已结束";}
            else {collect(capture,db);if(capture.rows.size()>=1000)capture.running=false;}
            if(!capture.running)cancel(capture);
            if(publishSnapshots)capture.latest=snapshot(capture,db,null);
        }
    }
    private static void cancel(Capture capture){if(capture.task!=null)capture.task.cancel(false);}
    public void discard(String owner) {
        synchronized(captures) {
            Capture capture=captures.remove(owner);
            if(capture!=null) stop(capture);
        }
    }
    @Override public void close(){closed=true;if(scheduler!=null)scheduler.shutdownNow();synchronized(captures){
        captures.values().forEach(SqlDebugService::stop);
        captures.clear();
    }}
    private static void stop(Capture capture) {
        capture.running=false;cancel(capture);
        final Statement active=capture.statement;final Connection connection=capture.connection;
        if(active!=null||connection!=null){Thread cleanup=new Thread(()->{try{if(active!=null)active.cancel();}catch(SQLException ignored){}try{if(connection!=null)connection.close();}catch(SQLException ignored){}},"hr-toolkit-observer-close");cleanup.setDaemon(true);cleanup.start();}
    }
    private static IllegalArgumentException unavailable(SQLException error){return new IllegalArgumentException("无法读取达梦监控视图，请检查数据库版本、监控开关和读取权限（错误代码 "+error.getErrorCode()+"）");}
    private static String binding(ToolkitConfig.Database db){return db.getUrl()+"|"+db.getHost()+"|"+db.getPort()+"|"+db.getUsername()+"|"+db.getDatabase();}
    private static final class Capture {final long created;final String owner;Capture(long now,String owner){created=now;this.owner=owner;}Timestamp start;volatile boolean running=true;boolean bindings,historical,methods,errors,failed;String binding,message;volatile Statement statement;volatile Connection connection;volatile Map<String,Object> latest;java.util.concurrent.ScheduledFuture<?> task;final Set<String> coverage=new LinkedHashSet<String>();final Map<String,Map<String,Object>> rows=new LinkedHashMap<String,Map<String,Object>>();}
}
