package com.bkanent.common.interview;

import com.bkanent.common.authz.*;
import java.io.Serializable;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.security.PublicKey;
import java.util.*;

/** 原交易明确选择的最小复合引用，不携带参与者凭据或客户联系方式。 */
public final class StudioOwnerTrade {
    private StudioOwnerTrade(){}
    public static final String TYPE="OWNER_TRADE_SOURCE", ELIGIBLE="OWNER_TRADE_ELIGIBILITY", SESSION="OWNER_TRADE_INTERVIEW_SESSION";
    public record Target(long listingId, UUID signingId,UUID completionId,long sellerProfileId,String sourceRef) implements Serializable {
        public Target{ if(listingId<=0||sellerProfileId<=0||signingId==null||completionId==null)throw invalid();OwnerTradeInterview.source(sourceRef);}
        public String id(){
            var b=ByteBuffer.allocate(80).putLong(listingId);put(b,signingId);put(b,completionId);b.putLong(sellerProfileId);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(b.put(HexFormat.of().parseHex(sourceRef.substring(12))).array());
        }
        /** 48位版本只作展示；办理必须比对完整原交易来源摘要。 */
        public long version(){return Long.parseLong(sourceRef.substring(12,24),16);}
        public static Target parse(String id,long version){
            try{if(id==null||id.length()!=107)throw invalid();var b=ByteBuffer.wrap(Base64.getUrlDecoder().decode(id));
                long listing=b.getLong();var s=get(b);var c=get(b);long owner=b.getLong();var bytes=new byte[32];b.get(bytes);
                var t=new Target(listing,s,c,owner,"owner-trade:"+HexFormat.of().formatHex(bytes));
                if(!t.id().equals(id)||version!=t.version())throw invalid();return t;
            }catch(RuntimeException bad){throw invalid();}
        }
        public String hash(){return StudioInterview.hash("studio.owner-trade.v1",id(),sourceRef);}
        public void check(OwnerTradeInterview.Facts f){
            if(f==null||listingId!=f.listingId()||!signingId.equals(f.signingId())||!completionId.equals(f.completionId())
                ||sellerProfileId!=f.sellerProfileId()||!sourceRef.equals(f.sourceRef())||f.outcome()!=OwnerTradeInterview.Outcome.SUCCESS)
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        public String businessKey(String work,String run,String request,String action){
            var h=StudioInterview.hash("studio.owner-trade.open-key.v1",work,run,request,action,hash());return "v3:owner:"+h.substring(0,32)+":"+h.substring(32);
        }
        public String businessKey(StudioScopedAction.Command c){return businessKey(c.workId(),c.runId(),c.requestId(),c.action().name());}
        private static void put(ByteBuffer b,UUID u){b.putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits());}
        private static UUID get(ByteBuffer b){return new UUID(b.getLong(),b.getLong());}
        @Override public String toString(){return "StudioOwnerTradeTarget[受限]";}
    }
    public record Access(Target target,StudioScopedAction.Command command,StudioScopedAction.Delegation delegation) implements Serializable{
        public Access{if(target==null||(command==null)!=(delegation==null))throw invalid();}
        public boolean write(){return command!=null;}
        public void verify(AuthzResponse auth,Map<String,PublicKey> authority,Instant now){
            if(auth==null)throw deny();var c=auth.context();
            AuthzSignature.verifyResponse(auth,"agent-service",c.requestId(),c.requestHash(),c.nonce(),authority,now);
            if(write()){
                if(command.action()!=StudioScopedAction.Action.SELLER_INTERVIEW_ELIGIBILITY&&command.action()!=StudioScopedAction.Action.SELLER_INTERVIEW_START
                        ||!target.id().equals(command.targetId())||command.version()!=target.version()||!target.hash().equals(command.payloadHash())
                        ||!AuthzCanonicalHash.signedResponseHash(auth).equals(AuthzCanonicalHash.signedResponseHash(delegation.bound())))throw deny();
                delegation.verify(command,authority,now);
            }else if(c.runId()!=null||c.sessionId()!=null)throw deny();
            for(var op:List.of(StudioInterview.INITIATE,OwnerTradeInterview.MATERIAL,OwnerTradeInterview.CUSTOMER_READ))
                if(!AuthzOperationPolicy.allows(op,c.allowedOperations(),auth.snapshot().permissions()))throw deny();
            if(c.companyId()==null||c.companyId()<=0||c.businessIdentities().getOrDefault("BROKER",0L)<=0)throw deny();
        }
        public String hash(String purpose,String original){return StudioInterview.hash("studio.owner-trade.source.v1",purpose,target.hash(),command==null?"FETCH":command.digest(),original);}
    }
    public record Result(Target target,Long sessionId,String status) implements Serializable{
        public Result{if(target==null||!(sessionId==null?"ELIGIBLE".equals(status):sessionId>0&&"OPENED".equals(status)))throw invalid();}
        public String hash(){return StudioInterview.hash("studio.owner-trade.result.v1",target.hash(),status,Objects.toString(sessionId,""));}
    }
    public record Reply(Result result,StudioInterview.Proof proof) implements Serializable{}
    public static String inspectHash(Target t,Long sid,String key){
        if(t==null||(sid==null)!=(key==null)||sid!=null&&(sid<=0||!key.matches("v3:owner:[0-9a-f]{32}:[0-9a-f]{32}")))throw invalid();
        return StudioInterview.hash("studio.seller.inspect.v1",t.hash(),Objects.toString(sid,""),Objects.toString(key,""));
    }
    static IllegalArgumentException invalid(){return new IllegalArgumentException("正式卖方原成交引用无效");}
    static AuthzException deny(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
