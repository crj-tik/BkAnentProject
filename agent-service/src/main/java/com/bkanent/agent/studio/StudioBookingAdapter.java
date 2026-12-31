package com.bkanent.agent.studio;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.viewing.*;
import static com.bkanent.common.viewing.StudioBookingTarget.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
/** 预约参数只能来自当前会话显式选择的单一对象；模型仅识别目标，不生成业务标识或预约时间。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioBookingAdapter implements StudioConversationIngress.RefAdapter,StudioScopedActionAdapter{
    private final AgentRagConsumerProperties transport;private final StudioViewingGoalSource reader;
    @DubboReference(check=false,retries=0,timeout=5000,parameters={"serialization=fastjson2ctor"}) private StudioBookingRpc peer;
    public StudioBookingAdapter(AgentRagConsumerProperties transport,StudioViewingGoalSource reader){this.transport=transport;this.reader=reader;}
    public boolean accepts(String type){return TYPE.equals(type);}
    public boolean acceptsGoal(String goal){return GOAL.equals(goal);}
    public Map<String,Object> resolve(String owner,String type,String id,Long version){
        if(!accepts(type))throw StudioException.invalid("预约引用类型无效");var t=StudioBookingTarget.parse(id,version);allowed(owner,t);
        // 这里仅接收待核参数，不把选中值当作来源证明，不写入会话历史锚。
        return Map.of("type","viewingBookingTarget","sourceType",TYPE,"sourceSystem","listing-viewing-booking-input","id",t.id(),"label","选定的预约目标","selectedVersion",t.listingVersion());
    }
    private static long version(Object v){try{String s=Objects.toString(v,"");if(s.matches("0|[1-9][0-9]{0,18}"))return Long.parseLong(s);}catch(NumberFormatException ignored){}throw StudioException.invalid("房源版本无效");}
    public Prepared prepare(String owner,String goal,String instruction,List<Map<String,Object>> chosen,List<Map<String,Object>> facts){
        if(!acceptsGoal(goal)||instruction==null||chosen.size()!=1||facts.size()!=1||!instruction.strip().matches("(?:请(?:你)?(?:帮我)?|帮我)?(?:按(?:选定|选中)时间)?预约(?:本次)?带看[。！!]?"))return null;
        var e=chosen.get(0);var r=facts.get(0);if(!TYPE.equals(e.get("type"))||!"viewingBookingTarget".equals(r.get("type"))||!"listing-viewing-booking-input".equals(r.get("sourceSystem"))||
                !Objects.equals(e.get("id"),r.get("id"))||version(e.get("version"))!=version(r.get("selectedVersion")))return null;
        var t=StudioBookingTarget.parse(Objects.toString(e.get("id")),version(e.get("version")));allowed(owner,t);
        if(t.plannedMs()<=System.currentTimeMillis())throw StudioException.invalid("请明确选择未来的预约时间");
        return new Prepared(t.action(),TYPE,t.id(),t.listingVersion(),Map.of("target",t.id(),"version",t.listingVersion()),t.payloadHash());
    }
    private static void allowed(String owner,StudioBookingTarget t){
        var e=AgentAuthorizationScope.current();if(e==null)throw denied();e.requireActor(owner);var s=e.session();
        t.action().permissions().forEach(s::requirePermission);s.requirePermission(StudioViewingAppointment.READ);
        for(var acl:List.of("customer.read","listing.read"))s.requirePermission(s.context().allowedOperations().contains(acl+".all")?acl+".all":acl);
        for(var key:List.of("COMPANY","ORG_STORE","BROKER"))if(s.context().businessIdentities().getOrDefault(key,0L)<=0)throw denied();
    }
    static StudioBookingTarget target(Anchor a){var p=a.prepared();var t=StudioBookingTarget.parse(p.targetId(),p.version());
        if(!TYPE.equals(p.targetType())||p.action()!=t.action()||!t.payloadHash().equals(p.payloadHash()))throw denied();return t;}
    public StudioConversationEvents.Outcome invoke(Anchor a,Command c,Delegation d){
        var t=target(a);t.require(c);allowed(a.owner(),t);if(!a.work().equals(c.workId())||!a.run().equals(c.runId())||!a.session().equals(c.sessionId())||!a.owner().equals(d.ingress().context().actorId()))throw denied();
        if(peer==null||transport.getKeyId()==null||transport.getSigningSecret()==null)throw StudioException.unavailable("原预约服务暂不可用");
        byte[] k=transport.getSigningSecret().getBytes(StandardCharsets.UTF_8);long until=Math.min(Instant.now().getEpochSecond()+25,d.deadline());
        var call=sign(transport.getKeyId(),k,LISTING,AGENT,RagOperation.SUBMIT,c.requestId(),c.digest(),a.owner(),until);var r=peer.book(c,call,d);
        if(r==null||r.proof()==null||!call.keyId().equals(r.proof().keyId())||r.proof().expiresAtEpochSecond()!=until)throw denied();
        String id=t.receiptId(r.appointmentId());verify(r.proof(),k,AGENT,LISTING,RagOperation.SUBMIT,c.requestId(),hash("studio.viewing.book.result.v1",c.digest(),id),a.owner(),call.issuedAtEpochSecond(),until);
        return new StudioConversationEvents.Outcome(TYPE,t.id(),t.listingVersion(),"SUCCEEDED","已登记原预约，不代表实际带看。",new StudioConversationEvents.BusinessRef(StudioViewingGoalSource.TYPE,id,t.listingVersion()));
    }
    public StudioConversationEvents.Outcome read(Anchor a,StudioConversationEvents.Outcome stored){
        var t=target(a);allowed(a.owner(),t);
        if(stored==null||!TYPE.equals(stored.type())||!t.id().equals(stored.id())||!Long.valueOf(t.listingVersion()).equals(stored.version())||
                !"SUCCEEDED".equals(stored.status())||stored.receiptRef()==null||!StudioViewingGoalSource.TYPE.equals(stored.receiptRef().type())||!stored.version().equals(stored.receiptRef().version()))throw denied();
        var ref=StudioViewingAppointment.Ref.parse(stored.receiptRef().id());if(ref.source()!=t.source()||ref.listingId()!=t.listingId())throw denied();
        var current=reader.resolve(a.owner(),StudioViewingGoalSource.TYPE,ref.id(),t.listingVersion());
        if(!ref.id().equals(current.get("id"))||!Set.of("SCHEDULED","CANCELLED").contains(current.get("appointmentStatus")))throw denied();
        return stored;
    }
}
