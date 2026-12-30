package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.registry.RegisteredAgentDescriptor;
import com.bkanent.common.agent.AgentTaskInvokeRequest;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.common.marketing.StudioMarketingGeneration;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import java.util.*;
import static com.bkanent.common.marketing.StudioMarketingGeneration.*;

/** 独立纯生成目标准入：真实原 Work、经纪、单房源、管理行版本和平台均不可由模型更换。 */
@Component
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.marketing-generation-enabled:false}")
public final class StudioMarketingGenerationAdmission {
    public static final String GOAL="MARKETING_DRAFT_GENERATE";
    static final String KIND="V3_MARKETING_GENERATION_GOAL",PREFIX="v3.internal.marketing-generation:",
            CALL_KIND="V3_MARKETING_GENERATION_CALL",CALL_PREFIX="v3.internal.marketing-generation-call:";
    private final StudioRepository db;private final StudioJson json;private final ObjectMapper mapper;
    private final StudioManagedListingAdapter management;
    public StudioMarketingGenerationAdmission(StudioRepository db,StudioJson json,ObjectMapper mapper,StudioManagedListingAdapter management){
        this.db=db;this.json=json;this.mapper=mapper;this.management=management;
    }
    static AuthzException deny(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static StudioException changed(){return StudioException.conflict("SOURCE_VERSION_CONFLICT","本次选定房源或生成范围已经变化，请明确重选");}
    public static String platform(String instruction){
        if(instruction==null)return null;
        var matcher=java.util.regex.Pattern.compile("(?:请(?:你)?(?:帮我)?|麻烦(?:你)?(?:帮我)?|帮我)?(?:为|给)(?:选中的|这套|该|本套)(?:在售)?房源(?:生成|撰写)(小红书|抖音|微信|朋友圈)(?:营销)?(?:文案|草稿)[。！!]?").matcher(instruction.strip());
        if(!matcher.matches())return null;
        return switch(matcher.group(1)){case "小红书"->"XIAOHONGSHU";case "抖音"->"DOUYIN";default->"WECHAT";};
    }
    public static boolean eligible(String text,List<Map<String,Object>> refs,List<Map<String,Object>> resolved){
        if(platform(text)==null||refs.size()!=1||resolved.size()!=1)return false;
        var r=refs.get(0);var fact=resolved.get(0);
        return "LISTING".equals(r.get("type"))&&r.get("version") instanceof Number&&Objects.equals(r.get("id"),fact.get("id"))
            &&"managedListing".equals(fact.get("type"))&&"listing-management".equals(fact.get("sourceSystem"))
            &&"ON_SALE".equals(fact.get("managedStatus"))&&Objects.equals("row:"+r.get("version"),fact.get("sourceRevision"));
    }
    static AgentAuthorizationScope.Entry require(String owner){
        var e=AgentAuthorizationScope.current();if(e==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        e.requireActor(owner);var s=e.session();for(String permission:List.of(OPERATION,"listing.read","agent.workflow.read","agent.workflow.artifact.read"))s.requirePermission(permission);
        var ids=s.context().businessIdentities();for(String k:List.of("COMPANY","ORG_STORE","BROKER"))if(ids.getOrDefault(k,0L)<=0)throw deny();
        return e;
    }
    public void requireAllowed(String owner){require(owner);}
    public record Anchor(String owner,String cid,String work,String run,String session,long context,String listing,long rowVersion,String platform,
                         String sourceRevision,String contentHash,long company,long store,long broker){}
    private String key(String run){return goalKey(json,run);}
    static String goalKey(StudioJson json,String run){return PREFIX+json.hash(run);}
    private String callKey(Anchor a){return CALL_PREFIX+json.hash(a.run());}
    private Map<String,Object> scope(String owner,String cid,String work,String run,String session){
        var rows=db.queryForList("""
             SELECT w.context_revision,r.context_revision AS run_context FROM studio_run r JOIN studio_work w
             ON r.owner_id=w.owner_id AND r.work_id=w.work_id JOIN studio_v3_work_link l
             ON w.owner_id=l.owner_id AND w.work_id=l.work_id
             WHERE r.owner_id=? AND r.work_id=? AND r.run_id=? AND w.session_id=? AND l.conversation_id=?
             """,owner,work,run,session,cid);
        if(rows.size()!=1||json.number(rows.get(0).get("context_revision"))!=json.number(rows.get(0).get("run_context")))throw changed();
        return rows.get(0);
    }
    public Anchor find(String owner,String work,String run,String session){
        var mark=stored(owner,work,key(run),KIND);if(mark==null)return null;
        String cid=json.text(mark.get("cid"));
        var row=scope(owner,cid,work,run,session);
        if(!work.equals(mark.get("work"))||!run.equals(mark.get("run"))||!session.equals(mark.get("session"))
                ||json.number(mark.get("context"))!=json.number(row.get("context_revision")))throw changed();
        return new Anchor(owner,cid,work,run,session,json.number(mark.get("context")),json.text(mark.get("listing")),
                json.number(mark.get("rowVersion")),json.text(mark.get("platform")),json.text(mark.get("sourceRevision")),json.text(mark.get("contentHash")),
                json.number(mark.get("company")),json.number(mark.get("store")),json.number(mark.get("broker")));
    }
    private void signed(Anchor a,boolean mustBound,boolean reference){
        var e=require(a.owner());var c=e.session().context();var ids=c.businessIdentities();
        if(!Long.valueOf(a.company()).equals(ids.get("COMPANY"))||!Long.valueOf(a.store()).equals(ids.get("ORG_STORE"))
                ||!Long.valueOf(a.broker()).equals(ids.get("BROKER")))throw deny();
        if(!reference&&(mustBound||c.runId()!=null||c.sessionId()!=null)&&(!a.run().equals(c.runId())||!a.session().equals(c.sessionId())))throw deny();
    }
    private Source facts(String owner,String work,String run,String session,String listing,long rowVersion,String platform){
        var before=management.resolveOwn(owner,listing,rowVersion);
        var ref=new ListingRef("legacy-local",listing);
        if(!"ON_SALE".equals(before.get("managedStatus"))||!(before.get("generationSource") instanceof ListingSourceSnapshot s)
                ||!ref.equals(s.listingRef())||!("listing-v"+rowVersion).equals(s.revision())
                ||!(s.dataMode()==ListingDataMode.REAL||s.dataMode()==ListingDataMode.UNKNOWN)
                ||!"ON_SALE".equals(s.facts().attributes().get("status"))
                ||!s.contentHash().equals(ListingSnapshotFactory.contentHash(ref,s.dataMode(),s.datasetId(),s.facts())))throw changed();
        var facts=new LinkedHashMap<String,String>();put(facts,"title",s.facts().title());put(facts,"layout",s.facts().attributes().get("layout"));
        put(facts,"areaSquareMetres",s.facts().areaSquareMetres());if(s.facts().totalPrice()!=null&&"CNY".equals(s.facts().totalPrice().currency()))put(facts,"askingPriceYuan",s.facts().totalPrice().amount());
        facts.put("status","ON_SALE");
        var after=management.resolveOwn(owner,listing,rowVersion);
        if(!"ON_SALE".equals(after.get("managedStatus"))||!(after.get("generationSource") instanceof ListingSourceSnapshot other)
                ||!s.revision().equals(other.revision())||!s.contentHash().equals(other.contentHash()))throw changed();
        return new Source(work,run,session,listing,rowVersion,platform,s.revision(),s.contentHash(),facts);
    }
    private static void put(Map<String,String> facts,String key,String value){
        if(value==null)return;String safe=value.replaceAll("[\\p{Cc}]"," ").strip();if(!safe.isBlank()&&safe.length()<=300)facts.put(key,safe);
    }
    public void register(String owner,String cid,Map<String,Object> receipt,String instruction,Map<String,Object> ref){
        var e=require(owner);String platform=platform(instruction),work=json.text(receipt.get("workId")),run=json.text(receipt.get("runId"));
        if(!"NEW_WORK".equals(receipt.get("intent"))||platform==null||!"managedListing".equals(ref.get("type"))
                ||!json.text(ref.get("sourceRevision")).matches("row:[0-9]{1,19}"))throw changed();
        var w=db.work(owner,work,false);String session=json.text(w.get("session_id"));var row=scope(owner,cid,work,run,session);
        String listing=json.text(ref.get("id"));long version=Long.parseLong(json.text(ref.get("sourceRevision")).substring("row:".length()));
        var source=facts(owner,work,run,session,listing,version,platform);
        var ids=e.session().context().businessIdentities();var value=new LinkedHashMap<String,Object>();
        value.put("cid",cid);value.put("work",work);value.put("run",run);value.put("session",session);value.put("context",row.get("context_revision"));
        value.put("listing",listing);value.put("rowVersion",version);value.put("platform",platform);
        value.put("sourceRevision",source.sourceRevision());value.put("contentHash",source.contentHash());
        value.put("company",ids.get("COMPANY"));value.put("store",ids.get("ORG_STORE"));value.put("broker",ids.get("BROKER"));
        var old=stored(owner,work,key(run),KIND);if(old!=null){if(!json.hash(old).equals(json.hash(value)))throw changed();return;}
        insert(owner,work,key(run),KIND,"ACCEPTED",value);
    }
    public Source source(Anchor a,boolean bound){return source(a,bound,false);}
    /** 本人以现有成果权限明确读取原工件，允许同会话新工作只读引用，不授原运行执行权限。 */
    Source referenceSource(Anchor a){return source(a,false,true);}
    private Source source(Anchor a,boolean bound,boolean reference){
        signed(a,bound,reference);
        var s=facts(a.owner(),a.work(),a.run(),a.session(),a.listing(),a.rowVersion(),a.platform());
        if(!a.sourceRevision().equals(s.sourceRevision())||!a.contentHash().equals(s.contentHash()))throw changed();
        signed(a,bound,reference);return s;
    }
    public void requireCard(RegisteredAgentDescriptor descriptor){
        if(descriptor==null||!AGENT.equals(descriptor.agentId())||descriptor.agentCard()==null)throw deny();
        var extensions=descriptor.agentCard().capabilities().get("extensions");
        if(!(extensions instanceof List<?> ext))throw deny();
        int matched=0;
        for(var item:ext){
            var entry=mapper.convertValue(item,Map.class);
            if(!com.bkanent.common.agent.SkillPublication.EXTENSION_URI.equals(entry.get("uri")))continue;
            if(!(entry.get("params") instanceof Map<?,?> p)||!"1".equals(p.get("contractVersion"))||!(p.get("skills") instanceof List<?> rows))throw deny();
            for(var raw:rows){
                var pub=mapper.convertValue(raw,com.bkanent.common.agent.SkillPublication.class);
                if(!SKILL.equals(pub.name()))continue;
                if(!SELECTION.equals(pub.selection())||!("bk-skill/marketing/"+SKILL).equals(pub.cardSkillId())
                        ||descriptor.agentCard().skillDescriptors().stream().noneMatch(s->pub.cardSkillId().equals(s.id())))throw deny();
                matched++;
            }
        }
        if(matched!=1)throw deny();
    }
    public Source verifyRequest(RegisteredAgentDescriptor descriptor,AgentTaskInvokeRequest request){
        Source input=StudioMarketingGeneration.verify(request);requireCard(descriptor);
        var e=AgentAuthorizationScope.current();if(e==null)throw deny();String owner=e.requireActor(null);
        var anchor=find(owner,input.workId(),input.runId(),input.sessionId());if(anchor==null)throw deny();
        var original=source(anchor,true);if(!original.equals(input))throw changed();
        var claim=stored(owner,anchor.work(),callKey(anchor),CALL_KIND);
        if(claim==null||!request.idempotencyKey().equals(claim.get("callId"))||!request.taskId().equals(claim.get("taskId"))
                ||!json.hash(input.fields()).equals(claim.get("sourceHash")))throw deny();
        return original;
    }
    public AgentTaskInvokeRequest begin(Anchor a,RegisteredAgentDescriptor descriptor,String call,String trace){
        requireCard(descriptor);var s=source(a,true);
        String child="studio-mkg-"+json.hash(List.of(a.run(),call));
        var data=Map.<String,Object>of("callId",call,"taskId",child,"sourceHash",json.hash(s.fields()));
        db.transaction(()->{
            db.work(a.owner(),a.work(),true);
            if(stored(a.owner(),a.work(),callKey(a),CALL_KIND)!=null)throw StudioException.conflict("REQUEST_IN_PROGRESS","已有本次原生成请求，不重复生成");
            insert(a.owner(),a.work(),callKey(a),CALL_KIND,"ACCEPTED",data);return null;
        });
        return new AgentTaskInvokeRequest(s.sessionId(),child,s.runId(),trace,"supervisor-agent",AGENT,INTENT,OWNER,INSTRUCTION,
                Map.of(KEY,s.fields()),List.of(),List.of(),"json",call,false,SELECTION);
    }
    public void record(Anchor a,AgentTaskInvokeRequest request,Map<String,Object> result){
        var mark=stored(a.owner(),a.work(),callKey(a),CALL_KIND);
        if(mark==null||!request.idempotencyKey().equals(mark.get("callId"))||!request.taskId().equals(mark.get("taskId")))throw changed();
        var value=new LinkedHashMap<String,Object>(mark);value.put("outputHash",json.hash(result));
        if(db.update("UPDATE studio_command SET status='COMPLETED',request_hash=?,receipt_json=?,updated_at_ms=? WHERE owner_id=? AND work_id=? AND request_id=? AND kind=? AND status='ACCEPTED'",
                json.hash(value),json.write(value),System.currentTimeMillis(),a.owner(),a.work(),callKey(a),CALL_KIND)!=1)throw changed();
    }
    public String completedHash(Anchor a){
        var row=db.command(a.owner(),a.work(),callKey(a));
        var value=stored(a.owner(),a.work(),callKey(a),CALL_KIND);
        if(row==null||!"COMPLETED".equals(row.get("status"))||value==null)return null;
        String hash=json.text(value.get("outputHash"));return hash.matches("[a-f0-9]{64}")?hash:null;
    }
    private void insert(String owner,String work,String key,String kind,String status,Map<String,Object> value){
        long now=System.currentTimeMillis();if(db.update("INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?)",
                work,owner,key,json.hash(value),kind,status,json.write(value),now,now)!=1)throw changed();
    }
    private Map<String,Object> stored(String owner,String work,String key,String kind){
        var row=db.command(owner,work,key);if(row==null)return null;var value=json.read(json.text(row.get("receipt_json")));
        if(!kind.equals(row.get("kind"))||!Set.of("ACCEPTED","COMPLETED").contains(row.get("status"))||!json.hash(value).equals(row.get("request_hash")))throw changed();
        return value;
    }
}
