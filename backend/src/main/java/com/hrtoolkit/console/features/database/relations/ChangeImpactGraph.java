package com.hrtoolkit.console.features.database.relations;

import java.util.*;

/** Potential cause -> effect paths. Dictionary/source evidence is never a runtime assertion. */
final class ChangeImpactGraph {
    private static final int NODE_LIMIT=150,EDGE_LIMIT=400;
    private final RelationMetadata data;
    private final Map<String,RelationMetadata.Node> all;
    private final Map<String,RelationMetadata.Node> names=new HashMap<String,RelationMetadata.Node>();
    private final Map<String,ImpactStatements> parsed=new HashMap<String,ImpactStatements>();
    private final Set<String> routines=new HashSet<String>();
    private final Map<String,Integer> visited=new HashMap<String,Integer>();
    private final Map<String,Map<String,Object>> edgeKeys=new HashMap<String,Map<String,Object>>();
    private final Map<String,Map<String,Object>> visible=new LinkedHashMap<String,Map<String,Object>>();
    private final List<Map<String,Object>> nodes,edges;
    private final List<String> warnings;
    private final Map<String,Object> result;
    private final String schema;
    private final int depth;
    private final long deadline=System.nanoTime()+5_000_000_000L;

    static void expand(RelationMetadata data,Map<String,RelationMetadata.Node> all,RelationMetadata.Node root,String schema,int depth,
                       List<Map<String,Object>> nodes,List<Map<String,Object>> edges,List<String>warnings,Map<String,Object>result){
        ChangeImpactGraph graph=new ChangeImpactGraph(data,all,schema,depth,nodes,edges,warnings,result);
        graph.show(root,0,"start");result.put("analysis","update");result.put("startOperation",root.table!=null||root.table()?"UPDATE":"CALL");
        graph.visible.get(root.id).put("operation",result.get("startOperation"));
        if(root.table!=null)graph.triggers(root,root.table,"UPDATE",Collections.singletonList(root.name.substring(root.table.name.length()+1)),0);
        else if(root.table())graph.triggers(root,root,"UPDATE",Collections.<String>emptyList(),0);
        else graph.routine(root,0);
        if(edges.isEmpty())graph.warn("未发现可展开的启用 UPDATE 触发器或显式写入路径；这不包含应用层另外发起的 SQL。");
        graph.warn("按源码展示潜在影响；分支、动态 SQL、行数及最终写入值不在此执行验证。");
    }
    private ChangeImpactGraph(RelationMetadata d,Map<String,RelationMetadata.Node>a,String s,int depth,List<Map<String,Object>>n,List<Map<String,Object>>e,List<String>w,Map<String,Object>r){
        data=d;all=a;schema=s;this.depth=depth;nodes=n;edges=e;warnings=w;result=r;
        for(RelationMetadata.Node node:d.objects.values()){
            names.put(node.type+"|"+node.name,node);
            if("PROCEDURE".equals(node.type)||"FUNCTION".equals(node.type))routines.add(node.name);
        }
    }
    private void triggers(RelationMetadata.Node from,RelationMetadata.Node table,String event,List<String> columns,int level){
        if(!room(level))return;
        String key=table.id+"|"+event+"|"+new TreeSet<String>(columns);if(!visit(key,level))return;
        for(Map<String,Object> attachment:data.edges){
            if(!"TRIGGER_ATTACHMENT".equals(attachment.get("kind"))||!table.id.equals(attachment.get("target")))continue;
            String status=String.valueOf(attachment.get("triggerStatus")).toUpperCase(Locale.ROOT);
            if(!Arrays.asList("Y","ENABLED").contains(status)){RelationMetadata.Node skipped=all.get(attachment.get("source"));warn(table.name+"：未展开停用或状态不明的触发器 "+(skipped==null?"（名称不可读）":skipped.name));continue;}
            if(!String.valueOf(attachment.get("triggerEvent")).toUpperCase(Locale.ROOT).contains(event))continue;
            RelationMetadata.Node trigger=all.get(attachment.get("source"));if(trigger==null)continue;
            Set<String> limit=null;String of=String.valueOf(attachment.get("triggerColumns"));
            if(!of.isEmpty()&&!"null".equals(of)){limit=new HashSet<String>();for(SqlIdentifiers.Token token:new SqlIdentifiers(of).tokens)if(token.identifier)limit.add(token.name);}
            else if(data.sources.containsKey(trigger.id))limit=updateColumns(data.sources.get(trigger.id));
            if("UPDATE".equals(event)&&!columns.isEmpty()&&limit!=null&&!limit.isEmpty()){
                if(Collections.disjoint(limit,columns))continue;
            }
            Map<String,Object> edge=link(from,trigger,level+1,level==0?"UPDATE_TRIGGER":"TRIGGER_CASCADE","ALL_TRIGGERS","",null);
            if(edge!=null){edge.put("operation",event);edge.put("triggerEvent",attachment.get("triggerEvent"));edge.put("triggerTiming",attachment.get("triggerTiming"));edge.put("triggerStatus",attachment.get("triggerStatus"));edge.put("columns",new ArrayList<String>(columns));}
            routine(trigger,level+1);
        }
    }
    private Set<String> updateColumns(RelationMetadata.Source source){
        if(source.scanned==null)return null;List<SqlIdentifiers.Token> t=source.scanned.tokens;
        for(int i=0;i+1<t.size();i++){
            if("BEGIN".equals(t.get(i).name))break;
            if("UPDATE".equals(t.get(i).name)&&"OF".equals(t.get(i+1).name)){
                Set<String> columns=new HashSet<String>();for(int j=i+2;j<t.size();j++){if("ON".equals(t.get(j).name))return columns;if(t.get(j).identifier)columns.add(t.get(j).name);}return null;
            }
        }return null;
    }
    private void routine(RelationMetadata.Node node,int level){
        if(!room(level)||!visit("routine|"+node.id,level))return;
        ImpactStatements statements=parse(node);
        if(statements==null){warn(node.name+"：未取得可读源码，后续影响未展开");unresolved(node,"对象源码不可读（未展开）",level+1);return;}
        for(String warning:statements.warnings)warn(warning);
        for(ImpactStatements.Call call:statements.calls){
            if(call.schema!=null&&!schema.equals(call.schema)){warn(node.name+"：跨模式调用 "+call.schema+"."+call.target+" 未展开");continue;}
            RelationMetadata.Node target=names.get("PROCEDURE|"+call.target);if(target==null)target=names.get("FUNCTION|"+call.target);
            if(target==null)continue;
            Map<String,Object> edge=link(node,target,level+1,"CALL","ALL_SOURCE",call.code,call.line);
            if(edge!=null){
                edge.put("arguments",call.arguments);Map<String,String> bindings=new LinkedHashMap<String,String>();ImpactStatements child=parse(target);
                List<String> parameters=child==null?Collections.<String>emptyList():child.parameters();
                for(int i=0;i<Math.min(parameters.size(),call.arguments.size());i++)bindings.put(parameters.get(i),call.arguments.get(i));
                edge.put("parameterBindings",bindings);condition(edge,statements);
            }routine(target,level+1);
        }
        for(ImpactStatements.Write write:statements.writes){
            RelationMetadata.Node target=null;
            if("ROW_ASSIGNMENT".equals(write.operation))for(Map<String,Object> attachment:data.edges)if("TRIGGER_ATTACHMENT".equals(attachment.get("kind"))&&node.id.equals(attachment.get("source"))){target=all.get(attachment.get("target"));break;}
            if(target==null&&!write.external&&(write.schema==null||schema.equals(write.schema))){target=names.get("TABLE|"+write.target);if(target==null)target=names.get("VIEW|"+write.target);}
            if(target==null){String name=write.schema==null?write.target:write.schema+"."+write.target;target=new RelationMetadata.Node("unresolved-table:"+name,name,"EXTERNAL_TABLE",null);warn(node.name+"：写入目标 "+name+" 未在当前模式字典解析，不展开其触发器");}
            Map<String,Object> edge=link(node,target,level+1,"WRITE_"+write.operation,"ALL_SOURCE",write.code,write.line);
            if(edge!=null){edge.put("operation",write.operation);edge.put("columns",write.columns);edge.put("predicate",write.predicate);edge.put("assignments",write.assignments);condition(edge,statements);mergeColumns(target,write.columns,write.operation);}
            if("MERGE".equals(write.operation))unresolved(target,"MERGE 分支及后续触发器（未展开）",level+2);
            else if(!"EXTERNAL_TABLE".equals(target.type)&&!"ROW_ASSIGNMENT".equals(write.operation))triggers(target,target,write.operation,write.columns,level+1);
        }
        if(statements.warnings.toString().contains("动态 SQL")){
            RelationMetadata.Node unresolved=new RelationMetadata.Node("dynamic:"+node.id,"动态 SQL（未展开）","UNRESOLVED",null);
            Map<String,Object> edge=link(node,unresolved,level+1,"UNRESOLVED","ALL_SOURCE","",null);if(edge!=null)edge.put("condition","目标及字段可能由运行参数拼接，未执行推测。");
        }
        if(statements.warnings.toString().contains("局部过程"))unresolved(node,"局部调用（未展开）",level+1);
        if(statements.warnings.toString().contains("上限")||statements.warnings.toString().contains("不完整")||statements.warnings.toString().contains("未识别到"))unresolved(node,"其余源码路径（未展开）",level+1);
    }
    private ImpactStatements parse(RelationMetadata.Node n){
        if(parsed.containsKey(n.id))return parsed.get(n.id);RelationMetadata.Source source=data.sources.get(n.id);
        ImpactStatements value=source==null?null:new ImpactStatements(source,routines,deadline);parsed.put(n.id,value);return value;
    }
    private void condition(Map<String,Object> e,ImpactStatements s){if(s.conditional)e.put("condition","对象含条件或循环；本语句是否执行须结合源码和输入确认。");}
    @SuppressWarnings("unchecked") private void mergeColumns(RelationMetadata.Node node,List<String> columns,String operation){
        Map<String,Object> v=visible.get(node.id);if(v==null)return;
        if(!"start".equals(v.get("stage"))){
            Set<String> operations=new LinkedHashSet<String>((List<String>)v.getOrDefault("operations",Collections.emptyList()));operations.add(operation);
            v.put("operations",new ArrayList<String>(operations));v.put("operation",operations.size()>1?"MULTIPLE":operation);
        }
        Set<String> names=new LinkedHashSet<String>((List<String>)v.getOrDefault("columns",Collections.emptyList()));names.addAll(columns);v.put("columns",new ArrayList<String>(names));
    }
    private Map<String,Object> link(RelationMetadata.Node from,RelationMetadata.Node to,int level,String kind,String evidence,String code,Integer line){
        if(!room(level-1)||!show(to,level,"effect"))return null;
        String key=from.id+"|"+to.id+"|"+kind+"|"+line+"|"+code;Map<String,Object> existing=edgeKeys.get(key);
        if(existing!=null){if(level<((Number)existing.get("distance")).intValue())existing.put("distance",level);return existing;}
        String confidence="UNRESOLVED".equals(kind)?"potential":"ALL_TRIGGERS".equals(evidence)?"configured":"static";
        Map<String,Object> edge=RelationMetadata.edge(from.id,to.id,kind,evidence,code,line,confidence);edge.put("distance",level);edges.add(edge);edgeKeys.put(key,edge);return edge;
    }
    private boolean show(RelationMetadata.Node n,int level,String stage){
        if(visible.containsKey(n.id)){Map<String,Object> old=visible.get(n.id);if(level<((Number)old.get("distance")).intValue())old.put("distance",level);return true;}if(nodes.size()>=NODE_LIMIT){partial();return false;}
        Map<String,Object> view=n.view();view.put("distance",level);view.put("stage",stage);nodes.add(view);visible.put(n.id,view);return true;
    }
    private boolean room(int level){if(level>=depth||System.nanoTime()>deadline||nodes.size()>=NODE_LIMIT||edges.size()>=EDGE_LIMIT){partial();return false;}return true;}
    private void partial(){result.put("truncated",true);warn("影响链路达到深度、数量或时间上限；可调整深度，或以具体过程为起点查询。");}
    private boolean visit(String key,int level){Integer old=visited.get(key);if(old!=null&&old<=level)return false;visited.put(key,level);return true;}
    private void unresolved(RelationMetadata.Node from,String title,int level){RelationMetadata.Node n=new RelationMetadata.Node("unresolved:"+from.id+":"+title,title,"UNRESOLVED",null);Map<String,Object> edge=link(from,n,level,"UNRESOLVED","ALL_SOURCE","",null);if(edge!=null)edge.put("condition",title);}
    private void warn(String message){if(warnings.size()<80&&!warnings.contains(message))warnings.add(message);}
}
