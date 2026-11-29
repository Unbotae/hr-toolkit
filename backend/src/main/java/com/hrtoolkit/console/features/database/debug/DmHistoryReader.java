package com.hrtoolkit.console.features.database.debug;

import java.sql.*;
import java.util.*;

/** Native views are finite histories, not a lossless trace stream. All detail reads use admitted execution IDs. */
final class DmHistoryReader {
    static final String PREFIX="/*hr-toolkit-sql-debug*/ SELECT ";
    static final int MAX_NODES=10000;
    private DmHistoryReader() { }

    static void enrich(Connection connection,Map<String,Map<String,Object>> rows,Timestamp start,Timestamp end,
                       boolean bindings,boolean methods,boolean errors,Set<String> coverage,java.util.function.BooleanSupplier allowed) throws SQLException {
        enrich(connection,rows,start,end,bindings,methods,errors,coverage,allowed,statement->{});
    }

    static void enrich(Connection connection,Map<String,Map<String,Object>> rows,Timestamp start,Timestamp end,
                       boolean bindings,boolean methods,boolean errors,Set<String> coverage,java.util.function.BooleanSupplier allowed,
                       java.util.function.Consumer<Statement> active) throws SQLException {
        Map<String,List<Map<String,Object>>> executions=new LinkedHashMap<String,List<Map<String,Object>>>();
        int retained=0;
        for(Map<String,Object> row:rows.values()) {
            executions.computeIfAbsent(String.valueOf(row.get("executionId")),k->new ArrayList<Map<String,Object>>()).add(row);
            retained+=frames(row).size();
        }
        for(List<Map<String,Object>> roots:executions.values())if(roots.size()>1) {
            coverage.add("同一执行号存在多个入口，相关子调用无法唯一归属，未挂接到调用树");
            for(Map<String,Object> root:roots){frames(root).clear();((Collection<?>)root.get("errors")).clear();root.put("parameters","执行号对应多个入口，参数归属不明，未挂接");}
        }
        List<String> ids=new ArrayList<String>(executions.keySet());
        for(int offset=0;offset<ids.size();offset+=100) {
            if(!allowed.getAsBoolean()){coverage.add("本次采样达到时间预算或已停止，部分明细未采集");break;}
            List<String> batch=ids.subList(offset,Math.min(offset+100,ids.size()));
            String placeholders=String.join(",",Collections.nCopies(batch.size(),"?"));
            if(bindings)readBindings(connection,executions,batch,placeholders,coverage,allowed,active);
            if(!allowed.getAsBoolean())break;
            if(methods) {
                String sql=PREFIX+"D.EXEC_ID,D.TYPE$,D.SEQ,D.LEVEL,D.CALLER,D.METHOD,D.EXEC_CNT,D.TIME_USED,D.SQL_TEXT,D.LINE_NO,D.FIRST_START_TIME FROM V$DMSQL_EXEC_TIME D WHERE D.EXEC_ID IN ("+placeholders+") AND D.FIRST_START_TIME>=? AND D.FIRST_START_TIME<? ORDER BY D.EXEC_ID,D.LEVEL,D.SEQ";
                try(PreparedStatement statement=connection.prepareStatement(sql)) {
                    active.accept(statement);
                    if(!allowed.getAsBoolean())break;
                    statement.setQueryTimeout(5);statement.setMaxRows(MAX_NODES+1);bind(statement,batch);
                    statement.setTimestamp(batch.size()+1,start);statement.setTimestamp(batch.size()+2,end);
                    int read=0;
                    try(ResultSet r=statement.executeQuery()){while(r.next()) {
                        if(!allowed.getAsBoolean())break;
                        if(++read>MAX_NODES){coverage.add("子调用读取达到上限，部分明细未采集");break;}
                        String exec=r.getString(1),kind=text(r,2),seq=text(r,3),level=text(r,4),caller=text(r,5),method=text(r,6),body=text(r,9),line=text(r,10),at=text(r,11);
                        List<Map<String,Object>> roots=executions.getOrDefault(exec,Collections.emptyList());
                        if(roots.size()!=1)continue;
                        for(Map<String,Object> root:roots) {
                            String key=root.get("id")+":frame:"+kind+":"+seq+":"+level+":"+caller+":"+method+":"+line+":"+at;
                            Map<String,Map<String,Object>> frames=frames(root);
                            if(!frames.containsKey(key)&&(frames.size()>=500||retained>=MAX_NODES)){coverage.add("子调用保留达到上限，部分明细未采集");continue;}
                            Map<String,Object> frame=new LinkedHashMap<String,Object>();
                            frame.put("id",key);frame.put("kind",kind);frame.put("level",DmCallHistory.number(level));frame.put("caller",caller);frame.put("method",method);
                            frame.put("count",DmCallHistory.number(r.getString(7)));frame.put("durationMs",r.getDouble(8));frame.put("sql",body);frame.put("line",line);
                            if(!frames.containsKey(key))retained++;frames.put(key,frame);
                        }
                    }}
                }catch(SQLException unavailable){coverage.add("子调用明细读取不可用（错误代码 "+unavailable.getErrorCode()+"）");}
            }
            if(errors&&allowed.getAsBoolean()) {
                String sql=PREFIX+"E.EXEC_ID,E.SESS_ID,E.SESS_SEQ,E.ECPT_CODE,E.ECPT_DESC,E.SQL_TEXT,E.ERR_TIME FROM V$RUNTIME_ERR_HISTORY E WHERE E.EXEC_ID IN ("+placeholders+") AND E.ERR_TIME>=? AND E.ERR_TIME<?";
                try(PreparedStatement statement=connection.prepareStatement(sql)) {
                    active.accept(statement);
                    if(!allowed.getAsBoolean())break;
                    statement.setQueryTimeout(5);statement.setMaxRows(1001);bind(statement,batch);statement.setTimestamp(batch.size()+1,start);statement.setTimestamp(batch.size()+2,end);
                    int count=0;
                    try(ResultSet r=statement.executeQuery()){while(r.next()) {
                        if(!allowed.getAsBoolean())break;
                        if(++count>1000){coverage.add("异常记录达到读取上限");break;}
                        List<Map<String,Object>> roots=executions.getOrDefault(r.getString(1),Collections.emptyList());
                        if(roots.size()!=1){coverage.add("同一执行号存在多个入口，异常无法唯一归属，未挂接到入口");continue;}
                        for(Map<String,Object> root:roots) {
                            if(!Objects.equals(root.get("session"),r.getString(2))||!Objects.equals(root.get("sessionSequence"),r.getString(3)))continue;
                            @SuppressWarnings("unchecked") Set<String> found=(Set<String>)root.get("errors");
                            if(found.size()<100)found.add("数据库异常（可能已被处理，不代表最终失败）："+text(r,4)+" "+text(r,5)+"\n"+text(r,6));
                        }
                    }}
                }catch(SQLException unavailable){coverage.add("异常明细读取不可用（错误代码 "+unavailable.getErrorCode()+"）");}
            }
        }
        for(Map<String,Object> root:rows.values())root.put("nodes",DmCallHistory.nodes(root,new ArrayList<Map<String,Object>>(frames(root).values())));
    }
    private static void readBindings(Connection connection,Map<String,List<Map<String,Object>>> executions,List<String> batch,String placeholders,Set<String> coverage,java.util.function.BooleanSupplier allowed,java.util.function.Consumer<Statement> active) {
        String sql=PREFIX+"B.EXEC_ID,B.BINDDATA FROM V$SQL_BINDDATA_HISTORY B WHERE B.EXEC_ID IN ("+placeholders+")";
        try(PreparedStatement statement=connection.prepareStatement(sql)) {
            active.accept(statement);
            if(!allowed.getAsBoolean())return;
            statement.setQueryTimeout(5);statement.setMaxRows(1000);bind(statement,batch);
            try(ResultSet r=statement.executeQuery()){while(r.next()&&allowed.getAsBoolean()) {
                List<Map<String,Object>> roots=executions.getOrDefault(r.getString(1),Collections.emptyList());
                if(roots.size()!=1)continue;
                try(java.io.InputStream input=r.getBinaryStream(2)) {
                    if(input==null)continue;byte[] bytes=new byte[4096];int size=0,n;
                    while(size<bytes.length&&(n=input.read(bytes,size,bytes.length-size))>0)size+=n;
                    String fragments=SqlDebugService.readableBindings(Arrays.copyOf(bytes,size));
                    if(!fragments.isEmpty())roots.get(0).put("parameters","绑定记录的可读文本片段（非完整参数解析）："+fragments);
                }
            }}
        }catch(Exception error){coverage.add("绑定参数读取不可用，仅保留已采集参数");}
    }
    @SuppressWarnings("unchecked") private static Map<String,Map<String,Object>> frames(Map<String,Object> row){return (Map<String,Map<String,Object>>)row.computeIfAbsent("_frames",k->new LinkedHashMap<String,Map<String,Object>>());}
    private static String text(ResultSet r,int column)throws SQLException {String value=com.hrtoolkit.console.features.database.terminal.JdbcTextReader.read(r,column,10000);return value==null?"":value;}
    private static void bind(PreparedStatement s,List<String> ids)throws SQLException {for(int i=0;i<ids.size();i++)s.setString(i+1,ids.get(i));}
}
