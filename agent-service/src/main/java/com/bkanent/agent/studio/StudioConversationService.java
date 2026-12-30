package com.bkanent.agent.studio;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 产品会话不代替工作独占的执行 session。 */
@Service
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioConversationService {
    private final StudioRepository db;
    private final StudioJson json;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private StudioMarketingGenerationReadGuard marketingGenerationGuard;
    StudioConversationService(StudioRepository db,StudioJson json){this.db=db;this.json=json;}

    public Map<String,Object> create(String owner,Map<String,Object> body){
        if(!Set.of("requestId","title").containsAll(body.keySet()))throw StudioException.invalid("会话不接受身份或业务参数");
        String req=json.required(body.get("requestId"),"请求编号",128);
        String title=body.containsKey("title")?json.required(body.get("title"),"会话名称",200):"新会话";
        String hash=json.hash(Map.of("requestId",req,"title",title));
        try{
            return db.transaction(()->{
                var replay=creation(owner,req,hash);
                if(replay!=null)return replay;
                long now=System.currentTimeMillis();String id=json.id();
                db.update("INSERT INTO studio_v3_conversation(conversation_id,owner_id,creation_request_id,creation_hash,title,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?)",id,owner,req,hash,title,now,now);
                return get(owner,id);
            });
        }catch(DuplicateKeyException duplicate){
            var replay=creation(owner,req,hash);
            if(replay==null)throw duplicate;
            return replay;
        }
    }
    private Map<String,Object> creation(String owner,String req,String hash){
        var rows=db.queryForList("SELECT conversation_id,creation_hash FROM studio_v3_conversation WHERE owner_id=? AND creation_request_id=?",owner,req);
        if(rows.isEmpty())return null;
        if(!hash.equals(rows.get(0).get("creation_hash")))throw StudioException.conflict("COMMAND_CONFLICT","同一请求编号不能创建不同会话");
        return get(owner,json.text(rows.get(0).get("conversation_id")));
    }
    private static final String SUMMARY="SELECT c.*,w.work_id AS w_id,w.title AS w_title,w.goal AS w_goal,w.created_at_ms AS w_created,w.updated_at_ms AS w_updated FROM studio_v3_conversation c LEFT JOIN studio_v3_work_link l ON l.link_seq=(SELECT z.link_seq FROM studio_v3_work_link z WHERE z.owner_id=c.owner_id AND z.conversation_id=c.conversation_id ORDER BY z.created_at_ms DESC,z.link_seq DESC LIMIT 1) LEFT JOIN studio_work w ON w.work_id=l.work_id AND w.owner_id=c.owner_id ";
    public Map<String,Object> get(String owner,String id){
        var rows=db.queryForList(SUMMARY+"WHERE c.owner_id=? AND c.conversation_id=?",owner,id);
        if(rows.isEmpty())throw missing();return conversation(rows.get(0));
    }
    static StudioException missing(){return new StudioException(HttpStatus.NOT_FOUND,"CONVERSATION_NOT_FOUND","会话不存在或当前账号无权访问");}
    void requireConversation(String owner,String id,boolean lock){
        if(db.queryForList("SELECT conversation_id FROM studio_v3_conversation WHERE owner_id=? AND conversation_id=?"+(lock?" FOR UPDATE":""),owner,id).isEmpty())throw missing();
    }
    // 只有已校验的原工作才可登记；不通过客户端提供的 owner 或 session 建立关联。
    void linkCreatedWork(String owner,String id,String workId){
        db.transaction(()->{
            requireConversation(owner,id,true);var w=db.work(owner,workId,true);
            var existing=db.queryForList("SELECT owner_id,conversation_id FROM studio_v3_work_link WHERE work_id=?",workId);
            if(!existing.isEmpty()){
                if(!id.equals(existing.get(0).get("conversation_id"))||!owner.equals(existing.get(0).get("owner_id")))throw StudioException.conflict("WORK_LINK_CONFLICT","原工作已绑定其他会话");
                return null;
            }
            db.update("INSERT INTO studio_v3_work_link(work_id,owner_id,conversation_id,created_at_ms) VALUES (?,?,?,?)",workId,owner,id,w.get("created_at_ms"));
            touch(owner,id,json.number(w.get("updated_at_ms")));return null;
        });
    }
    void touch(String owner,String id,long at){db.update("UPDATE studio_v3_conversation SET updated_at_ms=GREATEST(updated_at_ms,?) WHERE owner_id=? AND conversation_id=?",at,owner,id);}
    private Map<String,Object> conversation(Map<String,Object> r){
        Map<String,Object> v=new LinkedHashMap<>();v.put("conversationId",r.get("conversation_id"));v.put("title",r.get("title"));v.put("createdAt",json.instant(json.number(r.get("created_at_ms"))));v.put("updatedAt",json.instant(json.number(r.get("updated_at_ms"))));
        v.put("latestWork",r.get("w_id")==null?null:work(r));return v;
    }
    private Map<String,Object> work(Map<String,Object> r){return Map.of("workId",r.get("w_id"),"title",r.get("w_title"),"goal",r.get("w_goal"),"createdAt",json.instant(json.number(r.get("w_created"))),"updatedAt",json.instant(json.number(r.get("w_updated"))));}
    private record Cursor(long time,String id){}
    private Cursor decode(String raw){
        if(raw==null||raw.isEmpty())return null;
        try{if(raw.length()>260)throw new IllegalArgumentException();String[] p=new String(Base64.getUrlDecoder().decode(raw),StandardCharsets.UTF_8).split("\\|",2);long t=Long.parseLong(p[0]);if(t<0||p[1].isBlank()||p[1].length()>100)throw new IllegalArgumentException();return new Cursor(t,p[1]);}
        catch(RuntimeException invalid){throw StudioException.invalid("分页游标无效");}
    }
    private String enc(Object t,Object i){return Base64.getUrlEncoder().withoutPadding().encodeToString((t+"|"+i).getBytes(StandardCharsets.UTF_8));}
    private int limit(int n){if(n<1||n>100)throw StudioException.invalid("每页数量必须在1至100之间");return n;}
    private Map<String,Object> page(List<Map<String,Object>> rows,int n,String t,String i,Function<Map<String,Object>,Map<String,Object>> convert){
        boolean more=rows.size()>n;var keep=more?rows.subList(0,n):rows;var last=more?keep.get(n-1):null;
        return json.page(keep.stream().map(convert).toList(),more?enc(last.get(t),last.get(i)):null);
    }
    public Map<String,Object> recent(String owner,String raw,int n){
        int l=limit(n);Cursor c=decode(raw);List<Object> args=new ArrayList<>(List.of(owner));
        String filter="";
        if(c!=null){filter=" AND (c.updated_at_ms<? OR (c.updated_at_ms=? AND c.conversation_id<?))";args.addAll(List.of(c.time,c.time,c.id));}
        return page(db.queryForList(SUMMARY+"WHERE c.owner_id=?"+filter+" ORDER BY c.updated_at_ms DESC,c.conversation_id DESC LIMIT "+(l+1),args.toArray()),l,"updated_at_ms","conversation_id",this::conversation);
    }
    public Map<String,Object> works(String owner,String id,String raw,int n){
        requireConversation(owner,id,false);int l=limit(n);Cursor c=decode(raw);List<Object> args=new ArrayList<>(List.of(owner,id));String filter="";
        if(c!=null){long seq;try{seq=Long.parseLong(c.id);if(seq<=0)throw new NumberFormatException();}catch(NumberFormatException ex){throw StudioException.invalid("工作游标无效");}
            filter=" AND (l.created_at_ms<? OR (l.created_at_ms=? AND l.link_seq<?))";args.addAll(List.of(c.time,c.time,seq));}
        String sql="SELECT l.link_seq,w.work_id AS w_id,w.title AS w_title,w.goal AS w_goal,w.created_at_ms AS w_created,w.updated_at_ms AS w_updated FROM studio_v3_work_link l JOIN studio_work w ON w.work_id=l.work_id AND w.owner_id=l.owner_id WHERE l.owner_id=? AND l.conversation_id=?";
        return page(db.queryForList(sql+filter+" ORDER BY l.created_at_ms DESC,l.link_seq DESC LIMIT "+(l+1),args.toArray()),l,"w_created","link_seq",this::work);
    }
    public Map<String,Object> messages(String owner,String id,String raw,int n){
        requireConversation(owner,id,false);int l=limit(n);Cursor c=decode(raw);List<Object> args=new ArrayList<>(List.of(owner,id,owner,id));String filter="";
        if(c!=null){filter=" WHERE p.created_at_ms>? OR (p.created_at_ms=? AND p.message_id>?)";args.addAll(List.of(c.time,c.time,c.id));}
        // 历史消息就地读，关联同一工作、本人、原请求；不复制审批、产物或模型记忆。
        String sql="SELECT p.* FROM (SELECT m.message_id,m.role,m.content,m.created_at_ms,m.work_id,r.run_id FROM studio_v3_work_link l JOIN studio_work w ON w.owner_id=l.owner_id AND w.work_id=l.work_id JOIN studio_message m ON m.work_id=w.work_id LEFT JOIN studio_run r ON r.owner_id=l.owner_id AND r.work_id=m.work_id AND r.request_id=m.request_id WHERE l.owner_id=? AND l.conversation_id=? UNION ALL SELECT m.message_id,m.role,m.content,m.created_at_ms,NULL AS work_id,NULL AS run_id FROM studio_v3_message m WHERE m.owner_id=? AND m.conversation_id=?) p";
        return page(db.queryForList(sql+filter+" ORDER BY p.created_at_ms,p.message_id LIMIT "+(l+1),args.toArray()),l,"created_at_ms","message_id",r->{
            Map<String,Object> out=new LinkedHashMap<>();out.put("messageId",r.get("message_id"));out.put("role",r.get("role"));out.put("content","assistant".equals(r.get("role"))&&marketingGenerationGuard!=null?marketingGenerationGuard.assistantText(owner,json.text(r.get("run_id")),json.text(r.get("content"))):r.get("content"));out.put("createdAt",json.instant(json.number(r.get("created_at_ms"))));out.put("workId",r.get("work_id"));out.put("runId",r.get("run_id"));return out;
        });
    }
}
