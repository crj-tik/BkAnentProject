package com.bkanent.common.listing;
import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import java.io.Serializable;
import java.time.Instant;
import java.util.*;

/** 唯一允许的动作是核验双方、登记草稿。卖方从房源读取，调用方不可指定。 */
public final class StudioSigningPreparation{
    private StudioSigningPreparation(){}
    public static final String AGENT="agent-service", LISTING="listing-master-service", CUSTOMER="customer-service";
    public static boolean supported(StudioScopedAction.Action a){return a==StudioScopedAction.Action.SIGNING_PRECHECK||a==StudioScopedAction.Action.SIGNING_DRAFT;}
    public static String hash(String... fields){var s=new StringBuilder();for(String f:fields)s.append(f.length()).append(':').append(f);return AuthzCanonicalHash.bodyHash(s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    public static String payloadHash(long listing,long version,long buyer){return hash("studio.signing.object.v1",""+listing,""+version,""+buyer);}
    public static void requireCustomerRead(AuthzResponse a){
        if(!List.of("customer.read","customer.read.all").stream().anyMatch(op->AuthzOperationPolicy.allows(op,a.context().allowedOperations(),a.snapshot().permissions())))throw denied();
    }
    public static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    public static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    public static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    public record Target(String workId,String runId,StudioScopedAction.Action action,long listingId,long listingVersion,long buyerProfileId) implements Serializable{
        public Target{if(!id(workId)||!id(runId)||!supported(action)||listingId<=0||listingVersion<0||buyerProfileId<=0)throw conflict();}
        public String digest(){return hash("studio.signing.prepare.v1",workId,runId,action.name(),payloadHash(listingId,listingVersion,buyerProfileId));}
        public String businessKey(){return "v3-sign:"+hash("studio.signing.key.v1",workId,runId);}
        public void bind(StudioScopedAction.Command c){if(c==null||!workId.equals(c.workId())||!runId.equals(c.runId())||action!=c.action()||!Long.toString(listingId).equals(c.targetId())||listingVersion!=c.version()||!payloadHash(listingId,listingVersion,buyerProfileId).equals(c.payloadHash()))throw conflict();}
    }
    static boolean id(String x){return x!=null&&x.matches("[a-zA-Z0-9][a-zA-Z0-9.:_-]{0,127}");}
    public record Fact(long listingId,long listingVersion,long buyerProfileId,String status,String draftId) implements Serializable{
        public String digest(Target t){if(listingId!=t.listingId()||listingVersion!=t.listingVersion()||buyerProfileId!=t.buyerProfileId()||
            !(t.action()==StudioScopedAction.Action.SIGNING_DRAFT?"DRAFT".equals(status)&&draftId!=null&&UUID.fromString(draftId).toString().equals(draftId)
            :"IDENTITIES_PRECHECKED".equals(status)&&draftId==null))throw conflict();
            return hash("studio.signing.fact.v1",t.digest(),status,Objects.toString(draftId,""));}
    }
    public record Reply(Fact fact,RagAuthEnvelope proof) implements Serializable{}
    public record Read(String requestId,Target target,String authHash) implements Serializable{
        public Read{if(!id(requestId)||target==null||authHash==null||!authHash.matches("[a-f0-9]{64}"))throw conflict();}
        public String digest(){return hash("studio.signing.read.v1",requestId,target.digest(),authHash);}
    }
    public record Parties(String requestId,Target target,long seller,String challenge) implements Serializable{
        public Parties{if(!id(requestId)||target==null||seller<=0||seller==target.buyerProfileId()||challenge==null||!challenge.matches("[a-f0-9]{64}"))throw conflict();}
        public String digest(){return hash("studio.signing.parties.v1",requestId,target.digest(),""+seller,challenge);}
        public String result(ListingSigningIdentityReceipt r){if(r==null||r.contractVersion()!=1||!requestId.equals(r.requestId())||!digest().equals(r.requestHash())||
             r.buyer()==null||r.seller()==null||r.buyer().profileId()!=target.buyerProfileId()||r.seller().profileId()!=seller||
             !UUID.fromString(r.buyer().attestationId()).toString().equals(r.buyer().attestationId())||!UUID.fromString(r.seller().attestationId()).toString().equals(r.seller().attestationId())||
             r.buyer().attestationId().equals(r.seller().attestationId())||r.buyer().identityRevision()<0||r.seller().identityRevision()<0)throw conflict();
            return hash(digest(),r.buyer().attestationId(),""+r.buyer().identityRevision(),r.seller().attestationId(),""+r.seller().identityRevision(),""+r.expiresAtEpochSecond());}
    }
    public record PairReply(ListingSigningIdentityReceipt receipt,RagAuthEnvelope proof)implements Serializable{}
    public static RagAuthEnvelope sign(String kid,byte[] key,String to,String from,RagOperation op,String rid,String h,String actor,long until){
        long n=Instant.now().getEpochSecond();if(n>=until||key==null||key.length<32)throw unavailable();
        return RagRequestSigner.sign(new RagAuthEnvelope(1,kid,to,from,op,rid,h,RagActorMode.USER,actor,n,until,null,null),key);}
    public static void verify(RagAuthEnvelope p,byte[] key,String to,String from,RagOperation op,String rid,String h,String actor,long since,long until){
        if(p==null||p.actorMode()!=RagActorMode.USER||!actor.equals(p.actorId())||!from.equals(p.callerService())||p.issuedAtEpochSecond()<since||p.expiresAtEpochSecond()>until||key==null||key.length<32)throw denied();
        RagRequestSigner.verify(p,h,to,op,rid,null,new RagSigningKey(p.keyId(),from,null,Set.of(op),key),Instant.now());}
    public static long deadline(AuthzResponse a){return AuthzDeadlines.effectiveDeadline(a.context(),a.snapshot(),a.freshness());}
}
