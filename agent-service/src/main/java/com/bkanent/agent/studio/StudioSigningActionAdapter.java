package com.bkanent.agent.studio;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioSigningPreparation.*;
import static com.bkanent.common.listing.StudioSigningPreparation.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.StudioSigningPreparationRpc;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
/** 只接受本指令点选的受管房源和买方源档，不猜人、不换房、不代确认。 */
@Component @ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioSigningActionAdapter implements StudioScopedActionAdapter{
    final AgentRagConsumerProperties transport;
    @DubboReference(check=false,retries=0,timeout=10000,parameters={"serialization=fastjson2ctor"}) private StudioSigningPreparationRpc listing;
    public StudioSigningActionAdapter(AgentRagConsumerProperties t){transport=t;}
    public boolean acceptsGoal(String g){return "SIGNING_DRAFT".equals(g)||"SIGNING_PRECHECK".equals(g);}
    static boolean affirmative(String g,String s){
        var pattern="SIGNING_PRECHECK".equals(g)?"(?:核验|核对)所选房源和买方的签约资格":"SIGNING_DRAFT".equals(g)?"(?:为|给)所选房源和买方(?:登记|创建)签约草稿":null;
        return pattern!=null&&s!=null&&s.strip().matches("(?:请(?:帮我)?|帮我)?"+pattern+"[。！!]?");
    }
    public Prepared prepare(String owner,String g,String instruction,List<Map<String,Object>> selected,List<Map<String,Object>> resolved){
        if(!affirmative(g,instruction)||selected==null||resolved==null||selected.size()!=2||resolved.size()!=2)return null;
        Long l=null,b=null,v=null;
        for(var e:selected){
            String type=""+e.get("type"),id=""+e.get("id");if(!id.matches("[1-9][0-9]{0,18}"))return null;
            long n;try{n=Long.parseLong(id);}catch(NumberFormatException ex){return null;}
            var found=resolved.stream().filter(x->id.equals(x.get("id"))&&("LISTING".equals(type)?"listing-management":"customer-role-reference").equals(x.get("sourceSystem"))).toList();
            if(found.size()!=1)return null;var r=found.get(0);if(!(""+r.get("readReceipt")).matches("[a-f0-9]{64}"))return null;
            if("LISTING".equals(type)&&l==null&&"managedListing".equals(r.get("type"))&&e.get("version") instanceof Number ver&&ver.longValue()>=0&&("row:"+ver).equals(r.get("sourceRevision"))){l=n;v=ver.longValue();}
            else if("BUYER".equals(type)&&b==null&&"BUYER".equals(r.get("customerRefType"))&&"customer".equals(r.get("type"))&&(""+r.get("sourceRevision")).matches("source:[0-9]+")
                &&(e.get("version")==null||("source:"+e.get("version")).equals(r.get("sourceRevision")))){b=n;}else return null;}
        if(l==null||v==null||b==null)return null;var action=StudioScopedAction.Action.valueOf(g);
        var e=access(owner,action);var s=e.session();s.requirePermission(s.context().allowedOperations().contains("customer.read.all")?"customer.read.all":"customer.read");
        return new Prepared(action,"LISTING",l.toString(),v,Map.of("buyerProfileId",b.toString()),payloadHash(l,v,b));}
    AgentAuthorizationScope.Entry access(String owner,StudioScopedAction.Action a){
        var e=AgentAuthorizationScope.current();if(e==null)throw denied();e.requireActor(owner);for(var op:a.permissions())e.session().requirePermission(op);
        if(e.session().context().companyId()==null||e.session().context().businessIdentities().getOrDefault("BROKER",0L)<=0)throw denied();return e;}
    Target target(Anchor a){var p=a.prepared();return new Target(a.work(),a.run(),p.action(),Long.parseLong(p.targetId()),p.version(),Long.parseLong(""+p.payload().get("buyerProfileId")));}
    public StudioConversationEvents.Outcome invoke(Anchor a,StudioScopedAction.Command c,StudioScopedAction.Delegation d){
        var t=target(a);t.bind(c);var e=access(a.owner(),t.action());e.requireRunAssociation();
        if(!c.sessionId().equals(a.session())||!a.run().equals(e.session().context().runId())||!a.session().equals(e.session().context().sessionId())||!a.owner().equals(d.bound().context().actorId()))throw denied();
        var env=request(a.owner(),c.requestId(),c.digest(),RagOperation.SUBMIT,d.deadline());var out=outcome(t,listing.execute(t,c,d,env),env,c.digest());access(a.owner(),t.action());return out;}
    public StudioConversationEvents.Outcome read(Anchor a,StudioConversationEvents.Outcome stored){
        var t=target(a);var e=access(a.owner(),t.action());var auth=e.response();var q=new Read(UUID.randomUUID().toString(),t,AuthzCanonicalHash.signedResponseHash(auth));
        var env=request(a.owner(),q.requestId(),q.digest(),RagOperation.READ,deadline(auth));var o=outcome(t,listing.read(q,env,auth),env,q.digest());if(!o.equals(stored))throw conflict();return o;}
    byte[] key(){var k=transport.getSigningSecret();if(listing==null||k==null||transport.getKeyId()==null)throw unavailable();return k.getBytes(StandardCharsets.UTF_8);}
    RagAuthEnvelope request(String actor,String rid,String h,RagOperation op,long until){return sign(transport.getKeyId(),key(),LISTING,AGENT,op,rid,h,actor,Math.min(until,Instant.now().getEpochSecond()+20));}
    StudioConversationEvents.Outcome outcome(Target t,Reply r,RagAuthEnvelope env,String h){
        if(r==null||r.fact()==null||r.proof()==null||!env.keyId().equals(r.proof().keyId()))throw unavailable();var f=r.fact();String digest=f.digest(t);
        verify(r.proof(),key(),AGENT,LISTING,env.operation(),env.requestId(),hash(h,digest),env.actorId(),env.issuedAtEpochSecond(),env.expiresAtEpochSecond());
        return new StudioConversationEvents.Outcome("LISTING",""+t.listingId(),t.listingVersion(),"SUCCEEDED",f.draftId()==null?"已核验本次签约双方身份；未建立草稿。":"已登记签约草稿；尚未正式申报、确认或审核。",
            new StudioConversationEvents.BusinessRef(f.draftId()==null?"SIGNING_PRECHECK_RECEIPT":"SIGNING_DRAFT",f.draftId()==null?digest:f.draftId(),t.listingVersion()));}
}
