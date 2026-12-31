package com.bkanent.interview.service;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.interview.*;
import com.bkanent.common.interview.StudioOwnerTrade.*;
import com.bkanent.common.rag.*;
import java.util.*;
import java.time.Instant;
import java.security.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 原访谈事务与 HTTP 回读；main 再核实际两来源库，不将受控回包标为完整联验。 */
public class StudioOwnerTradeDelegationTest{
    OwnerTradeInterviewHttpTest f;StudioOwnerTradeProvider provider;Target t;KeyPair agent,interview;static final String AK="v3-agent",IK="v3-interview",POL="a".repeat(64);
    static KeyPair pair()throws Exception{return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();}
    @BeforeEach void setup()throws Exception{
        agent=pair();interview=pair();f=new OwnerTradeInterviewHttpTest();f.setup();
        t=new Target(f.facts.listingId(),f.signing,f.completion,f.facts.sellerProfileId(),f.facts.sourceRef());provider=StudioOwnerTradeRealFixture.provider(f,AK,agent,IK,interview);
        when(f.listing.studioOwnerTradeSource(any(),any(),any(),any())).thenAnswer(i->{
            OwnerTradeInterview.TradeRequest q=i.getArgument(0);RagAuthEnvelope p=i.getArgument(1);AuthzResponse auth=i.getArgument(2);Access a=i.getArgument(3);
            upstream("listing",OwnerTradeInterview.LISTING,f.listingKey,q.hash(),p,a,auth);a.target().check(f.facts);
            return new OwnerTradeInterview.TradeReply(f.facts,response(p,OwnerTradeInterview.LISTING,f.facts.proofHash(p.requestHash()),f.listingKey));
        });
        when(f.customer.verifyStudioOwnerTradeSource(any(),any(),any(),any())).thenAnswer(i->{
            OwnerTradeInterview.OwnerRequest q=i.getArgument(0);RagAuthEnvelope p=i.getArgument(1);AuthzResponse auth=i.getArgument(2);Access a=i.getArgument(3);
            upstream("customer",OwnerTradeInterview.CUSTOMER,f.customerKey,q.hash(),p,a,auth);
            assertEquals(t.sellerProfileId(),q.ownerProfileId());assertEquals(a.target().sourceRef(),q.sourceRef());
            return new OwnerTradeInterview.OwnerReply(f.ownerVerified,response(p,OwnerTradeInterview.CUSTOMER,OwnerTradeInterview.ownerProofHash(p.requestHash(),f.ownerVerified),f.customerKey));
        });
    }
    void upstream(String domain,String aud,byte[] secret,String hash,RagAuthEnvelope p,Access a,AuthzResponse auth){
        a.verify(auth,Map.of(f.keyId,f.keys.getPublic()),Instant.now());
        RagRequestSigner.verify(p,a.hash(domain,hash),aud,RagOperation.READ,p.requestId(),null,new RagSigningKey(InterviewOwnerTradeSourceClient.KEY,"interview-service",null,Set.of(RagOperation.READ),secret),Instant.now());
        if(!"123".equals(auth.context().actorId())||!p.actorId().equals(auth.context().actorId()))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }
    RagAuthEnvelope response(RagAuthEnvelope p,String issuer,String hash,byte[] key){
        return RagRequestSigner.sign(new RagAuthEnvelope(1,p.keyId(),"interview-service",issuer,RagOperation.READ,p.requestId(),hash,RagActorMode.USER,p.actorId(),now(),p.expiresAtEpochSecond(),null,null),key);
    }
    static String id(){return UUID.randomUUID().toString();}static long now(){return Instant.now().getEpochSecond();}
    static String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));}
    record Bound(Command c,Delegation d){}
    AuthzResponse sign(String actor,List<String> roles,List<String> ops,String id,String run,String session,String hash,String nonce,long n){
        var ids=Map.of("BROKER",41L,"COMPANY",101L,"ORG_STORE",51L);var k=f.keys.getPrivate();var alg=AuthzContract.ALGORITHM;
        var sn=AuthzSignature.sign(new AuthorizationSnapshot(actor,1,1,false,roles,null,ids,alg,f.keyId,null),k);var ph=AuthzCanonicalHash.snapshotHash(sn);
        var ctx=AuthzSignature.sign(new AuthorizationContext(actor,1,1,ph,ops,"agent-service",id,run,session,POL,hash,nonce,n,n+30,n+60,ids,alg,f.keyId,null),k);
        var fresh=AuthzSignature.sign(new AuthzFreshness(actor,1,1,AuthorizationStatus.ACTIVE,ph,n,n+30,nonce,alg,f.keyId,null),k);return new AuthzResponse(sn,ctx,fresh);
    }
    Bound grant(Action a,Target target,String who){
        long n=now();var roles=AuthzOperationPolicy.contextOperations(f.ops);var raw=sign(who,roles,roles,id(),null,null,POL,nonce(),n);
        var c=new Command(id(),id(),id(),id(),a,target.id(),target.version(),target.hash(),AuthzCanonicalHash.signedResponseHash(raw));
        var e=new ExecutionBinding("agent-service",who,c.runId(),c.sessionId(),a.permissions(),raw.context().requestHash(),c.digest(),POL,id(),nonce(),n,n+30,AuthzContract.ALGORITHM);
        var bound=sign(who,roles,e.operations(),e.requestId(),c.runId(),c.sessionId(),AuthzCanonicalHash.executionBindingRequestHash(raw,e),e.nonce(),n);
        var g=StudioScopedAction.issue(c,raw,e,bound,Instant.ofEpochSecond(n),n+30,f.keyId,f.keys.getPrivate(),null,POL);return new Bound(c,new Delegation(raw,e,bound,g.issuerProof()));
    }
    StudioInterview.Proof proof(String p,String digest,AuthzResponse auth,long deadline){
        return StudioInterview.sign("agent-service","interview-service",p,id(),auth.context().actorId(),StudioInterview.requestHash(p,digest,auth),now(),Math.min(now()+15,deadline),AK,agent.getPrivate());
    }
    Result verify(StudioInterview.Proof p,Reply r){
        StudioInterview.verify(r.proof(),"interview-service","agent-service",p.purpose()+"-reply",p.id(),p.actor(),StudioInterview.replyHash(p,r.result().hash()),Map.of(IK,interview.getPublic()),Instant.now());return r.result();
    }
    Result invoke(Target target,Bound b){
        var d=b.d();var p=proof("seller-apply",b.c().digest(),d.bound(),d.deadline());return verify(p,provider.apply(new Access(target,b.c(),d),d.bound(),p));
    }
    Result read(Long sid,String key,List<String> ops){
        var sorted=AuthzOperationPolicy.contextOperations(ops);var raw=sign("123",sorted,sorted,id(),null,null,"c".repeat(64),nonce(),now());
        var p=proof("seller-inspect",StudioOwnerTrade.inspectHash(t,sid,key),raw,raw.freshness().notAfterEpochSecond());return verify(p,provider.inspect(t,sid,key,raw,p));
    }
    int count(String table){return f.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    @Test void exactOriginalEligibilityStartReplayAndSignedOriginalHttpRead()throws Exception{
        assertEquals(t,Target.parse(t.id(),t.version()));
        var eligible=invoke(t,grant(Action.SELLER_INTERVIEW_ELIGIBILITY,t,"123"));assertEquals(eligible,read(null,null,f.ops));assertNull(eligible.sessionId());assertEquals(0,count("interview_session"));
        var b=grant(Action.SELLER_INTERVIEW_START,t,"123");var accepted=invoke(t,b);long sid=accepted.sessionId();assertEquals("OPENED",accepted.status());
        assertEquals(accepted,invoke(t,b));assertEquals(accepted,read(sid,t.businessKey(b.c()),f.ops));assertEquals(1,count("interview_session"));assertEquals(1,count("interview_owner_trade_binding"));
        var old=f.ok("GET","/interviews/"+sid+"/owner-trade",null,"123",f.ops);assertEquals(t.sourceRef(),old.path("sourceRef").asText());
        assertEquals(t.sourceRef(),old.path("currentSourceRef").asText());assertEquals(t.completionId().toString(),old.path("completionId").asText());
        assertEquals("DRAFT",f.jdbc.queryForObject("SELECT status FROM interview_session WHERE id=?",String.class,sid));
        assertEquals(0,count("interview_owner_invitation"));assertEquals(0,count("interview_owner_respond_lease"));
        assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM interview_participant WHERE relation='RESPOND'",Integer.class));
        assertThrows(AuthzException.class,()->read(sid,t.businessKey(grant(Action.SELLER_INTERVIEW_START,t,"123").c()),f.ops));
        assertThrows(AuthzException.class,()->read(sid,t.businessKey(b.c()),b.c().action().permissions()));
    }
    @Test void wrongActorMissingPermissionStaleSourceInvalidGrantAndCrossRunNeverOpen(){
        var b=grant(Action.SELLER_INTERVIEW_START,t,"123");var c=b.c();var d=b.d();assertThrows(AuthzException.class,()->invoke(t,grant(c.action(),t,"124")));
        assertThrows(AuthzException.class,()->invoke(t,new Bound(c,new Delegation(d.ingress(),d.execution(),d.bound()))));
        var wrong=new Command(c.requestId(),c.workId(),id(),c.sessionId(),c.action(),c.targetId(),c.version(),c.payloadHash(),c.authHash());
        assertThrows(AuthzException.class,()->invoke(t,new Bound(wrong,d)));assertThrows(AuthzException.class,()->d.verify(c,Map.of(f.keyId,f.keys.getPublic()),Instant.ofEpochSecond(d.deadline())));
        var h=t.sourceRef();var stale=new Target(t.listingId(),t.signingId(),t.completionId(),t.sellerProfileId(),h.substring(0,h.length()-1)+(h.endsWith("0")?"1":"0"));
        assertEquals(t.version(),stale.version());assertNotEquals(t.id(),stale.id());assertThrows(AuthzException.class,()->invoke(stale,grant(c.action(),stale,"123")));
        assertThrows(AuthzException.class,()->read(null,null,List.of("customer.read","interview.initiate")));
        f.ownerVerified=false;assertThrows(AuthzException.class,()->invoke(t,b));assertEquals(0,count("interview_session"));
    }
    public static void main(String[] args)throws Exception{
        var t=new StudioOwnerTradeDelegationTest();t.agent=pair();t.interview=pair();
        try(var suite=StudioOwnerTradeRealFixture.open("v3-auth",pair(),AK,t.agent,IK,t.interview)){
            t.t=suite.target;t.f=suite.f;t.provider=suite.provider;t.exactOriginalEligibilityStartReplayAndSignedOriginalHttpRead();
            var b=t.grant(Action.SELLER_INTERVIEW_START,t.t,"123");suite.voidCompletion();assertThrows(AuthzException.class,()->t.invoke(t.t,b));
            assertEquals(1,suite.counts().get("sessions"));assertEquals(0,suite.counts().get("invitations"));
            System.out.println("STUDIO_V3_OWNER_TRADE_THREE_REAL_DOMAINS_CURRENT_SOURCE_DRAFT_REPLAY_VOID_NO_INVITATION_OK");
        }
    }
}
