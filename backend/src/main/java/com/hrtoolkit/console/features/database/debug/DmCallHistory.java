package com.hrtoolkit.console.features.database.debug;

import java.util.*;

/** Builds only relationships supported by native level and caller identity. */
final class DmCallHistory {
    static final String UNKNOWN="未采集";
    private DmCallHistory() { }

    static List<Map<String,Object>> nodes(Map<String,Object> root,List<Map<String,Object>> frames) {
        List<Map<String,Object>> result=new ArrayList<Map<String,Object>>();
        Map<String,Object> entry=new LinkedHashMap<String,Object>();
        entry.put("id",root.get("id"));entry.put("parentId",null);entry.put("kind","ENTRY");entry.put("name","入口 SQL");
        entry.put("sql",root.get("sql"));entry.put("level",0);entry.put("count",1);entry.put("durationMs",root.get("durationMs"));
        entry.put("parameters",root.get("parameters"));entry.put("errors",root.getOrDefault("errors",Collections.emptyList()));
        unknownResults(entry);result.add(entry);
        List<Map<String,Object>> ordered=new ArrayList<Map<String,Object>>(frames);
        ordered.sort(Comparator.comparingInt(n->number(n.get("level"))));
        for(Map<String,Object> raw:ordered) {
            if(number(raw.get("level"))==0&&"$$STUB".equals(raw.get("method")))continue;
            Map<String,Object> node=new LinkedHashMap<String,Object>(raw);
            boolean method="METHOD".equals(raw.get("kind"));
            node.put("name",method?text(raw.get("method")):"DYNAMIC SQL".equals(raw.get("kind"))?"动态 SQL":"内部 SQL");
            node.put("parameters",UNKNOWN);node.put("errors",Collections.emptyList());unknownResults(node);
            List<Map<String,Object>> parents=new ArrayList<Map<String,Object>>();
            for(Map<String,Object> candidate:ordered) {
                if(!"METHOD".equals(candidate.get("kind"))||candidate==raw)continue;
                int expected=number(raw.get("level"))-(method?1:0);
                String parentName=method?text(raw.get("caller")):text(raw.get("method"));
                if(expected==number(candidate.get("level"))&&parentName.equals(text(candidate.get("method"))))parents.add(candidate);
            }
            String parent=String.valueOf(root.get("id"));
            if(parents.size()==1 && !(number(parents.get(0).get("level"))==0&&"$$STUB".equals(parents.get(0).get("method"))))parent=text(parents.get(0).get("id"));
            if(parents.size()>1)node.put("relationship","原生聚合记录无法唯一确定父调用，列于入口下");
            else if(parents.isEmpty() && number(raw.get("level"))>1)node.put("relationship","父调用未采集，列于入口下");
            node.put("parentId",parent);result.add(node);
        }
        return result;
    }
    private static void unknownResults(Map<String,Object> node){node.put("returnValue",UNKNOWN);node.put("outputParameters",UNKNOWN);node.put("affectedRows",UNKNOWN);}
    static String text(Object value){return value==null?"":String.valueOf(value);}
    static int number(Object value){if(value instanceof Number)return ((Number)value).intValue();try{return Integer.parseInt(text(value));}catch(NumberFormatException e){return 0;}}
}
