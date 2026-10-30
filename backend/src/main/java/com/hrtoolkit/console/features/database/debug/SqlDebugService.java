package com.hrtoolkit.console.features.database.debug;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import com.hrtoolkit.console.features.database.terminal.DatabaseTerminalRuntime;
import java.sql.*;
import java.util.*;

/** Bounded, read-only DM history observation. Never enables instance monitoring. */
public final class SqlDebugService {
    private final ToolkitConfig config;
    private final DatabaseTerminalRuntime runtime;
    private final java.util.function.LongSupplier clock;
    private final Map<String, Capture> captures = new LinkedHashMap<String, Capture>();
    public SqlDebugService(ToolkitConfig config, DatabaseTerminalRuntime runtime) { this(config,runtime,System::currentTimeMillis); }
    SqlDebugService(ToolkitConfig config, DatabaseTerminalRuntime runtime,java.util.function.LongSupplier clock) { this.config=config; this.runtime=runtime;this.clock=clock; }
    public static boolean matches(String text,String query) { return query==null || query.trim().isEmpty() || text!=null && text.toLowerCase(Locale.ROOT).contains(query.trim().toLowerCase(Locale.ROOT)); }
    static String readableBindings(byte[] bytes) {
        StringBuilder text=new StringBuilder(),part=new StringBuilder();
        for(byte b:bytes){int n=b&255;if(n>=32&&n<127)part.append((char)n);else{if(part.length()>=2){if(text.length()>0)text.append(" | ");text.append(part);}part.setLength(0);}}
        if(part.length()>=2){if(text.length()>0)text.append(" | ");text.append(part);}
        return text.substring(0,Math.min(1024,text.length()));
    }
    public Map<String,Object> view(String owner,String action,String query) {
        ToolkitConfig.Database db=config.getInitialization().getDatabase();
        if (!"dm".equalsIgnoreCase(db.getType())) throw new IllegalArgumentException("体验版暂仅支持达梦数据库");
        long now=clock.getAsLong();
        Capture capture;
        synchronized(captures) {
        captures.entrySet().removeIf(e -> now-e.getValue().created>30*60*1000L);
        capture=captures.get(owner);
        if ("start".equals(action)) {
            if(capture!=null && capture.running) throw new IllegalArgumentException("当前窗口已在观察，请先停止");
            if(captures.size()>=32 && capture==null) throw new IllegalArgumentException("观察窗口过多，请稍后重试");
            capture=new Capture(now); capture.binding=binding(db);captures.put(owner,capture);
        }
        }
        if(capture==null)return snapshot(null,db,query);
        synchronized(capture) {
        if("stop".equals(action)&&capture.start==null){capture.running=false;capture.message="观察已停止";return snapshot(capture,db,query);}
        if("start".equals(action)&&!capture.running)return snapshot(capture,db,query);
        if("start".equals(action)) {
            try(Connection connection=runtime.connect(db,db.getUsername(),db.getPassword());Statement statement=connection.createStatement()) {
                statement.setQueryTimeout(5);
                try(ResultSet r=statement.executeQuery("/*hr-toolkit-sql-debug*/ SELECT SYSDATE FROM DUAL")){if(!r.next())throw new SQLException("database clock unavailable");capture.start=r.getTimestamp(1);}
                try(ResultSet r=statement.executeQuery("/*hr-toolkit-sql-debug*/ SELECT PARA_VALUE FROM V$DM_INI WHERE PARA_NAME='ENABLE_MONITOR'")){if(!r.next() || !"1".equals(r.getString(1).trim()))throw new IllegalArgumentException("数据库未开启历史监控，本功能不会自动修改数据库设置");}
                try(ResultSet r=statement.executeQuery("/*hr-toolkit-sql-debug*/ SELECT BINDDATA FROM V$SQL_BINDDATA_HISTORY WHERE 1=0")){capture.bindings=true;}catch(SQLException unsupported){capture.bindings=false;}
            }catch(Exception error){capture.running=false;capture.failed=true;capture.message="观察启动失败";synchronized(captures){captures.remove(owner,capture);}if(error instanceof SQLException)throw unavailable((SQLException)error);if(error instanceof IllegalArgumentException)throw (IllegalArgumentException)error;throw new IllegalArgumentException("数据库观察连接不可用，请检查绑定和驱动");}
        }
        if(capture!=null && !capture.binding.equals(binding(db))) {capture.running=false;capture.failed=true;capture.message="数据库绑定已改变，请重新开始观察";}
        if(now-capture.created>=5*60*1000L){capture.running=false;capture.message="五分钟观察已结束";}
        if(capture.start!=null && capture.running) {
            collect(capture,db);
            if("stop".equals(action) || capture.rows.size()>=1000) capture.running=false;
        }
        return snapshot(capture,db,query);
        }
    }
    private Map<String,Object> snapshot(Capture capture,ToolkitConfig.Database db,String query) {
        Map<String,Object> result=new LinkedHashMap<String,Object>();
        result.put("running",capture!=null && capture.running);result.put("database",db.getDatabase());result.put("username",db.getUsername());
        result.put("failed",capture!=null && capture.failed);
        result.put("startedAt",capture==null||capture.start==null?null:capture.start.toString());result.put("message",capture==null?null:capture.message);
        result.put("total",capture==null?0:capture.rows.size());
        List<Map<String,Object>> rows=new ArrayList<Map<String,Object>>();
        if(capture!=null)for(Map<String,Object> row:capture.rows.values()) {
            StringBuilder text=new StringBuilder(row.get("sql")+" "+row.get("parameters"));
            for(Object nested:(List<?>)row.get("nestedSql"))if(nested!=null)text.append(' ').append(nested);
            if(matches(text.toString(),query))rows.add(row);
        }
        rows.sort((left,right)->String.valueOf(right.get("time")).compareTo(String.valueOf(left.get("time"))));result.put("rows",rows);return result;
    }
    private void collect(Capture capture,ToolkitConfig.Database db) {
        String sql="/*hr-toolkit-sql-debug*/ SELECT H.EXEC_ID,H.SESS_ID,H.SESS_SEQ,H.START_TIME,H.TOP_SQL_TEXT,H.SEC_SQL_TEXT,H.THRD_SQL_TEXT,H.TIME_USED,H.IS_OVER"+(capture.bindings?",B.BINDDATA":"")+" FROM V$SQL_HISTORY H "+(capture.bindings?"LEFT JOIN V$SQL_BINDDATA_HISTORY B ON B.EXEC_ID=H.EXEC_ID ":"")+"WHERE H.START_TIME>=? AND H.START_TIME<? AND EXISTS (SELECT 1 FROM V$SESSIONS S WHERE S.SESS_ID=H.SESS_ID AND S.SESS_SEQ=H.SESS_SEQ AND S.USER_NAME=?) ORDER BY H.START_TIME DESC";
        try(Connection connection=runtime.connect(db,db.getUsername(),db.getPassword());PreparedStatement statement=connection.prepareStatement(sql)) {
            statement.setQueryTimeout(5);statement.setMaxRows(1000);statement.setTimestamp(1,capture.start);statement.setTimestamp(2,new Timestamp(capture.start.getTime()+5*60*1000L));statement.setString(3,db.getUsername());
            try(ResultSet r=statement.executeQuery()){while(r.next()) {
                String text=r.getString(5);if(text==null || text.contains("hr-toolkit-sql-debug"))continue;
                String id=r.getString(1)+":"+r.getString(2)+":"+r.getString(3)+":"+r.getString(4);
                if(!capture.rows.containsKey(id) && capture.rows.size()>=1000)break;
                Map<String,Object> row=new LinkedHashMap<String,Object>();row.put("id",id);row.put("time",r.getString(4));row.put("session",r.getString(2));row.put("sql",text);
                row.put("nestedSql",Arrays.asList(r.getString(6),r.getString(7)));row.put("durationMs",r.getDouble(8)/1000.0);
                row.put("result","Y".equals(r.getString(9))?"已结束（成败、提交状态未采集）":"执行中");
                String fragments="";
                if(capture.bindings){try(java.io.InputStream input=r.getBinaryStream(10)){if(input!=null){byte[] bytes=new byte[4096];int count=0,n;while(count<bytes.length&&(n=input.read(bytes,count,bytes.length-count))>0)count+=n;fragments=readableBindings(Arrays.copyOf(bytes,count));}}}
                row.put("parameters",fragments.isEmpty()?"未采集到可读绑定参数":"绑定记录的可读文本片段（非完整参数解析）："+fragments);capture.rows.put(id,row);
            }}
            capture.message=capture.rows.size()>=1000?"已达到1000条上限，观察已停止":"有限历史采集；参数仅提供可读文本片段，数值、中文与输出参数未解析。文本截断或断开的会话可能遗漏；成败、提交状态未采集。";
        }catch(SQLException error){capture.running=false;capture.failed=true;capture.message=unavailable(error).getMessage();}catch(Exception error){capture.running=false;capture.failed=true;capture.message="数据库观察连接不可用，请重新验证绑定";}
    }
    private static IllegalArgumentException unavailable(SQLException error){return new IllegalArgumentException("无法读取达梦监控视图，请检查数据库版本、监控开关和读取权限（错误代码 "+error.getErrorCode()+"）");}
    private static String binding(ToolkitConfig.Database db){return db.getUrl()+"|"+db.getHost()+"|"+db.getPort()+"|"+db.getUsername()+"|"+db.getDatabase();}
    private static final class Capture {final long created;Capture(long now){created=now;}Timestamp start;volatile boolean running=true;boolean bindings,failed;String binding,message;final Map<String,Map<String,Object>> rows=new LinkedHashMap<String,Map<String,Object>>();}
}
