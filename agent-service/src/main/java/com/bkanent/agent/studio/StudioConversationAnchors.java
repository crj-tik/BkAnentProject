package com.bkanent.agent.studio;

import java.util.*;

/** 本人本会话的明确选择索引，不是偏好库，也不给其他用户、会话或其他目标自动装载。 */
final class StudioConversationAnchors {
    static final Set<String> DEMONSTRATIVES=Set.of("刚才那套","刚才那一套","刚才那个","刚才选的","刚才选的那套","刚才选的房源","上面那套","这套房源","这个对象","那套房");
    private final StudioRepository db;private final StudioJson json;
    StudioConversationAnchors(StudioRepository db,StudioJson json){this.db=db;this.json=json;}
    Map<String,Object> lookup(String owner,String cid,String literal,String text){
        if(literal==null||literal.isBlank()||!text.contains(literal))return null;
        boolean deictic=DEMONSTRATIVES.contains(literal);
        String query="SELECT ref_type,ref_id,last_version FROM studio_v3_anchor WHERE owner_id=? AND conversation_id=?";
        List<Map<String,Object>> rows=deictic?db.queryForList(query+" ORDER BY selected_at_ms DESC LIMIT 2",owner,cid):
            db.queryForList(query+" AND (ref_alias=? OR ref_id=? OR CONCAT(ref_type,':',ref_id)=?) LIMIT 2",owner,cid,literal,literal,literal);
        // 非唯一即澄清；最近浏览的结果或别的会话中的同名对象都不能补位。
        if(rows.size()!=1)return null;var row=rows.get(0);var ref=new LinkedHashMap<String,Object>();ref.put("type",row.get("ref_type"));ref.put("id",row.get("ref_id"));if(row.get("last_version")!=null)ref.put("version",json.number(row.get("last_version")));return ref;
    }
    void remember(String owner,String cid,String request,Map<String,Object> ref,Map<String,Object> verified){
        String type=json.text(ref.get("type")),id=json.text(ref.get("id"));if(!id.equals(json.text(verified.get("id"))))throw StudioException.unavailable("业务真源返回了其他对象");
        String alias=verified.get("label") instanceof String s&&s.length()<=160?s:null;long at=System.currentTimeMillis();Object v=ref.get("version");
        if(v==null && "listing-management".equals(verified.get("sourceSystem")) && verified.get("sourceRevision") instanceof String revision && revision.matches("row:[0-9]{1,19}"))
            v=Long.parseLong(revision.substring(4));
        if(v==null&&"customer-role-reference".equals(verified.get("sourceSystem"))&&verified.get("sourceRevision") instanceof String sv && sv.matches("source:[1-9][0-9]{0,18}"))v=Long.parseLong(sv.substring(7));
        var rows=db.queryForList("SELECT ref_id FROM studio_v3_anchor WHERE owner_id=? AND conversation_id=? AND ref_type=? AND ref_id=?",owner,cid,type,id);
        if(rows.isEmpty())db.update("INSERT INTO studio_v3_anchor(owner_id,conversation_id,ref_type,ref_id,last_version,ref_alias,request_id,selected_at_ms) VALUES (?,?,?,?,?,?,?,?)",owner,cid,type,id,v,alias,request,at);
        else db.update("UPDATE studio_v3_anchor SET last_version=?,ref_alias=?,request_id=?,selected_at_ms=? WHERE owner_id=? AND conversation_id=? AND ref_type=? AND ref_id=?",v,alias,request,at,owner,cid,type,id);
    }
}
