package com.hrtoolkit.console.features.database.relations;

import java.util.*;

/** Extracts bounded, explicit write/call evidence; does not evaluate PL/SQL or dynamic SQL. */
final class ImpactStatements {
    static final class Write {
        String operation, target, schema, code, predicate="";
        int line;
        boolean external;
        final List<String> columns=new ArrayList<String>();
        final Map<String,String> assignments=new LinkedHashMap<String,String>();
    }
    static final class Call {
        String target, schema, code;
        int line;
        final List<String> arguments=new ArrayList<String>();
    }
    final List<Write> writes=new ArrayList<Write>();
    final List<Call> calls=new ArrayList<Call>();
    final List<String> warnings=new ArrayList<String>();
    boolean conditional;
    private final RelationMetadata.Source source;
    private final List<SqlIdentifiers.Token> t;
    private final String raw;
    private final Set<String> routines;
    private final long deadline;
    private int body;
    private int work=250000;

    ImpactStatements(RelationMetadata.Source source,Set<String> routines,long deadline) {
        this.source=source;this.routines=routines;this.deadline=deadline;
        if(source.scanned==null){t=Collections.emptyList();raw="";warn("源码未建立索引，无法展开");return;}
        t=source.scanned.tokens;raw=source.scanned.originalText();
        if(!source.scanned.complete)warn("源码索引不完整，以下不是完整影响范围");
        try {
        body=find("BEGIN",0,t.size());
        if(body<0){warn("未识别到过程体，无法展开");return;}
        int declarations=0;
        for(int i=0;i<body;i++)if(is(i,"PROCEDURE")||is(i,"FUNCTION"))declarations++;
        if(declarations>1){warn("包含局部过程/函数声明，调用作用域尚未展开，不能将局部过程体当成主过程路径");return;}
        for(int i=body+1;i<t.size();i++){
            step();
            if(System.nanoTime()>deadline||writes.size()+calls.size()>=500){warn("影响语句读取达到时间或数量上限");break;}
            if(is(i,"IF")||is(i,"CASE")||is(i,"LOOP"))conditional=true;
            if(is(i,"EXECUTE")&&is(i+1,"IMMEDIATE")){warn("含动态 SQL，字符串或变量生成的写入/调用未展开");continue;}
            if(is(i,"UPDATE")||is(i,"INSERT")||is(i,"DELETE")||is(i,"MERGE"))write(i);
            if(is(i,":")&&is(i+1,"NEW")&&is(i+2,".")&&i+5<t.size()&&t.get(i+3).identifier&&is(i+4,":")&&is(i+5,"=")){
                Write w=new Write();w.operation="ROW_ASSIGNMENT";w.target=":NEW";w.line=source.lineAt(t.get(i).offset);
                int end=statementEnd(i);w.code=clip(slice(i,end),2000);w.columns.add(t.get(i+3).name);w.assignments.put(t.get(i+3).name,clip(after(i+5,end),600));writes.add(w);
            }
            if(t.get(i).identifier&&routines.contains(t.get(i).name))call(i);
            if((is(i,"CALL")||is(i,"EXECUTE"))&&!is(i+1,"IMMEDIATE")){
                Name n=name(i+1);if(n!=null&&!routines.contains(n.target))warn("未解析的显式调用 "+n.full());
            }
        }
        } catch(Budget exhausted){warn("源码分析达到时间或工作量上限，余下路径未展开");}
    }

    private void write(int i){
        String op=t.get(i).name;int start=i+1;
        if("INSERT".equals(op)||"MERGE".equals(op)){if(!is(start,"INTO")){warn("未展开的 "+op+" 写入语法");return;}start++;}
        else if("DELETE".equals(op)&&is(start,"FROM"))start++;
        Name n=name(start);if(n==null){warn("未解析的 "+op+" 写入目标");return;}
        int end=statementEnd(i),set=-1;
        if("UPDATE".equals(op)){set=findTop("SET",n.end,end);if(set<0)return;}
        Write w=new Write();w.operation=op;w.target=n.target;w.schema=n.schema;w.external=n.external;w.line=source.lineAt(t.get(i).offset);w.code=clip(slice(i,end),2000);
        int where=findTop("WHERE",n.end,end);
        if(where>=0){int stop=findTop("RETURNING",where+1,end);w.predicate=clip(after(where,stop<0?end:stop),1200);}
        if("UPDATE".equals(op)){
            for(int[] range:parts(set+1,where<0?end:where)){
                int eq=findTop("=",range[0],range[1]);
                if(eq<=range[0]||!t.get(eq-1).identifier){warn("存在未展开的复合字段赋值");continue;}
                String col=t.get(eq-1).name;w.columns.add(col);w.assignments.put(col,clip(after(eq,range[1]),600));
            }
        }else if("INSERT".equals(op)&&is(n.end,"(")){
            int close=close(n.end,end);
            if(close>n.end){
                for(int[] p:parts(n.end+1,close))if(p[1]==p[0]+1&&t.get(p[0]).identifier)w.columns.add(t.get(p[0]).name);
                int values=findTop("VALUES",close+1,end),select=findTop("SELECT",close+1,end);
                List<int[]> expressions=Collections.emptyList();
                if(values>=0&&is(values+1,"(")){int c=close(values+1,end);if(c>values)expressions=parts(values+2,c);}
                else if(select>=0){int from=findTop("FROM",select+1,end);expressions=parts(select+1,from<0?end:from);}
                if(expressions.size()==w.columns.size())for(int k=0;k<expressions.size();k++)w.assignments.put(w.columns.get(k),clip(partText(expressions.get(k)),600));
            }
        }else if("MERGE".equals(op))warn("MERGE 的更新/新增分支及具体字段尚未展开，请查看语句");
        if(writes.size()<500)writes.add(w);
    }

    private void call(int i){
        if(i>0&&(is(i-1,"PROCEDURE")||is(i-1,"FUNCTION")))return;
        String schema=null;
        if(is(i-1,".")){
            if(i<2||!t.get(i-2).identifier)return;
            schema=t.get(i-2).name;
        }
        int end=i+1;Call call=new Call();
        if(is(i+1,"(")){
            int close=close(i+1,t.size());if(close<0){warn("调用参数未完整解析");return;}
            for(int[] p:parts(i+2,close))call.arguments.add(clip(partText(p),600));
            end=close+1;
        }else {
            int before=schema==null?i-1:i-3;
            if(!(is(i+1,";")&&(is(before,";")||is(before,"BEGIN")||is(before,"THEN")||is(before,"ELSE")||is(before,"CALL")||is(before,"EXECUTE"))))return;
        }
        call.target=t.get(i).name;call.schema=schema;call.line=source.lineAt(t.get(i).offset);call.code=clip(slice(schema==null?i:i-2,end),1600);calls.add(call);
    }

    List<String> parameters(){
        try {
        for(int i=0;i<body;i++)if(t.get(i).identifier&&source.owner.name.equals(t.get(i).name)&&is(i+1,"(")){
            int close=close(i+1,body);if(close<0)break;List<String> names=new ArrayList<String>();
            for(int[] p:parts(i+2,close))for(int j=p[0];j<p[1];j++)if(t.get(j).identifier&&!Arrays.asList("IN","OUT","INOUT").contains(t.get(j).name)){names.add(t.get(j).name);break;}
            return names;
        }
        }catch(Budget exhausted){warn("形参读取达到工作量上限");}
        return Collections.emptyList();
    }

    private Name name(int i){
        if(i>=t.size()||!t.get(i).identifier)return null;
        Name n=new Name();n.target=t.get(i).name;n.end=i+1;
        if(is(i+1,".")&&i+2<t.size()&&t.get(i+2).identifier){n.schema=n.target;n.target=t.get(i+2).name;n.end=i+3;}
        if(is(n.end,"@")){
            n.external=true;StringBuilder link=new StringBuilder("@");n.end++;
            if(n.end<t.size()&&t.get(n.end).identifier){link.append(t.get(n.end++).name);while(is(n.end,".")&&n.end+1<t.size()&&t.get(n.end+1).identifier){link.append('.').append(t.get(n.end+1).name);n.end+=2;}}
            n.target+=link.toString();
        }
        return n;
    }
    private int statementEnd(int i){int level=0;for(int j=i;j<t.size();j++){step();if(is(j,"("))level++;else if(is(j,")"))level--;if(is(j,";")&&level<=0)return j;}return t.size();}
    private int close(int i,int end){int level=0;for(int j=i;j<end;j++){step();if(is(j,"("))level++;else if(is(j,")")&&--level==0)return j;}return -1;}
    private int find(String name,int start,int end){for(int i=start;i<end;i++){step();if(is(i,name))return i;}return -1;}
    private int findTop(String name,int start,int end){int level=0;for(int i=start;i<end;i++){step();if(is(i,name)&&level==0)return i;if(is(i,"("))level++;else if(is(i,")"))level--;}return -1;}
    private List<int[]> parts(int start,int end){List<int[]> r=new ArrayList<int[]>();int p=start,level=0;for(int i=start;i<end;i++){step();if(is(i,"("))level++;else if(is(i,")"))level--;else if(is(i,",")&&level==0){r.add(new int[]{p,i});p=i+1;}}if(end>p||!after(start-1,end).isEmpty())r.add(new int[]{p,end});return r;}
    private boolean is(int i,String name){return i>=0&&i<t.size()&&name.equals(t.get(i).name);}
    private String slice(int start,int end){if(start>=end||start>=t.size())return "";int a=t.get(start).offset,b=end<t.size()?t.get(end).offset:raw.length();return raw.substring(a,Math.max(a,b)).trim();}
    private String after(int delimiter,int end){if(delimiter<0||delimiter>=t.size())return "";int a=t.get(delimiter).offset+t.get(delimiter).name.length(),b=end<t.size()?t.get(end).offset:raw.length();return raw.substring(Math.min(a,b),b).trim();}
    private String partText(int[] p){return after(p[0]-1,p[1]);}
    private void warn(String message){String value=source.owner.name+"："+message;if(!warnings.contains(value))warnings.add(value);}
    private void step(){if(--work<0||System.nanoTime()>deadline)throw new Budget();}
    private static final class Budget extends RuntimeException {private static final long serialVersionUID=1L;}
    static String clip(String text,int limit){return text.length()>limit?text.substring(0,limit)+"…":text;}
    private static final class Name {String schema,target;int end;boolean external;String full(){return schema==null?target:schema+"."+target;}}
}
