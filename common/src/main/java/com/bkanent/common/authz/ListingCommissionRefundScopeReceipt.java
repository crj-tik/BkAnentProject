package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import static com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store;

/** 独立退款签名仅证明该侧原已确认佣金、当前真实经办及本次申请/实退款的精确版本；不授旧佣金或费率权限。 */
public record ListingCommissionRefundScopeReceipt(Target target,long actor,long company,Store handlerStore,Store operatorStore,
        boolean reviewEligible,String requestHash,String proofHash,String keyId,
        long issuedAt,long expiresAt,String signature) implements Serializable {
    public static final String CALLER=ListingRegistrationStoreReceipt.CALLER;
    public static final String READ_OWN="listing.commission.refund.read.own",REQUEST_OWN="listing.commission.refund.request.own",
        REGISTER_OWN="listing.commission.refund.register.own",READ_STORE="listing.commission.refund.read.store",
        REVIEW_STORE="listing.commission.refund.review.store";
    public static final AuthzRpcOperation RPC=AuthzRpcOperation.CHECK_LISTING_COMMISSION_REFUND_SCOPE;
    private static final String DOMAIN="bkanent:auth:listing-commission-refund-scope:v1";
    private static final String REFUNDS="/listings/commission-refunds";
    private static final String EMPTY_BODY=AuthzCanonicalHash.bodyHash(new byte[0]);
    private static final int MAX_SECONDS=5;

    public enum Mode{
        READ_OWN,REQUEST_OWN,REGISTER_OWN,READ_STORE,REVIEW_STORE;
        public boolean own(){return this==READ_OWN||this==REQUEST_OWN||this==REGISTER_OWN;}
        public boolean review(){return this==REVIEW_STORE;}
        public String operation(){return switch(this){
            case READ_OWN -> ListingCommissionRefundScopeReceipt.READ_OWN;
            case REQUEST_OWN -> ListingCommissionRefundScopeReceipt.REQUEST_OWN;
            case REGISTER_OWN -> ListingCommissionRefundScopeReceipt.REGISTER_OWN;
            case READ_STORE -> ListingCommissionRefundScopeReceipt.READ_STORE;
            case REVIEW_STORE -> ListingCommissionRefundScopeReceipt.REVIEW_STORE;
        };}
    }

    public record Target(Mode mode,long listingId,String commissionId,long commissionVersion,String commissionDataHash,long companyId,
            String feeSide,long handlerActor,long handlerBroker,String refundRequestId,long refundVersion,String refundRequestHash,
            String refundId,String refundDataHash) implements Serializable {
        public Target{
            AuthzContract.require(mode!=null&&listingId>0&&uuid(commissionId)&&commissionVersion>0&&companyId>0
                    &&("BUYER".equals(feeSide)||"SELLER".equals(feeSide))&&handlerActor>0&&handlerBroker>0);
            AuthzContract.hash(commissionDataHash);
            if(refundRequestId==null)AuthzContract.require((mode==Mode.READ_OWN||mode==Mode.REQUEST_OWN)
                    &&refundVersion==0&&refundRequestHash==null&&refundId==null&&refundDataHash==null);
            else{
                AuthzContract.require(uuid(refundRequestId)&&refundVersion>0&&mode!=Mode.REQUEST_OWN);
                AuthzContract.hash(refundRequestHash);
                if(refundId==null)AuthzContract.require(refundDataHash==null);
                else{AuthzContract.require(uuid(refundId));AuthzContract.hash(refundDataHash);}
            }
        }
        public String operation(){return mode.operation();}
        private String canonical(){return String.join(":",mode.name(),Long.toString(listingId),commissionId,Long.toString(commissionVersion),commissionDataHash,
                Long.toString(companyId),feeSide,Long.toString(handlerActor),Long.toString(handlerBroker),String.valueOf(refundRequestId),
                Long.toString(refundVersion),String.valueOf(refundRequestHash),String.valueOf(refundId),String.valueOf(refundDataHash));}
        @Override public String toString(){return "CommissionRefundTarget[受限]";}
    }

    public ListingCommissionRefundScopeReceipt{
        AuthzContract.require(target!=null&&actor>0&&company==target.companyId()&&handlerStore!=null);
        AuthzContract.require(operatorStore!=null&&handlerStore.organization()==operatorStore.organization()
                &&handlerStore.business()==operatorStore.business()&&handlerStore.mappingVersion()==operatorStore.mappingVersion());
        if(target.mode().own())AuthzContract.require(actor==target.handlerActor()&&handlerStore.equals(operatorStore)&&!reviewEligible);
        if(target.mode().review())AuthzContract.require(actor!=target.handlerActor()&&reviewEligible);
        AuthzContract.hash(requestHash);AuthzContract.hash(proofHash);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        AuthzContract.period(issuedAt,expiresAt,MAX_SECONDS);
    }

    public static String callerHash(Target target,AuthzResponse authorization,RequestBinding original){
        return hash(DOMAIN+"\n"+AuthzCanonicalHash.signedResponseHash(authorization)+"\n"
                +AuthzCanonicalHash.requestBindingHash(original)+"\n"+target.canonical());
    }
    public static void requireOriginal(Target target,AuthzResponse authorization,RequestBinding original,String credentialDigest,Instant now){
        check(target!=null&&authorization!=null&&original!=null&&credentialDigest!=null&&now!=null);
        var c=authorization.context();String side="/listings/commissions/"+target.commissionId()+"/refunds";
        String exact=REFUNDS+"/"+target.refundRequestId();String path=original.targetPath();
        boolean matched=switch(target.mode()){
            case READ_OWN -> "GET".equals(original.method())&&
                (target.refundRequestId()==null?(side+"/v1").equals(path)&&queueQuery(original):
                    (exact+"/v1").equals(path)&&original.query().isEmpty()||(REFUNDS+"/mine/v1").equals(path)&&queueQuery(original));
            case REQUEST_OWN -> "POST".equals(original.method())&&(side+"/requests/v1").equals(path)&&original.query().isEmpty();
            case REGISTER_OWN -> "POST".equals(original.method())&&(exact+"/actual/v1").equals(path)&&original.query().isEmpty();
            case READ_STORE -> "GET".equals(original.method())&&((REFUNDS+"/store/v1").equals(path)&&queueQuery(original)
                    ||(exact+"/store/v1").equals(path)&&original.query().isEmpty());
            case REVIEW_STORE -> "POST".equals(original.method())&&(exact+"/decision/v1").equals(path)&&original.query().isEmpty();
        };
        check(matched&&"gateway".equals(original.callerService())&&CALLER.equals(original.audience())&&CALLER.equals(c.audience())
                &&path.equals(original.originalPath())&&("GET".equals(original.method())?EMPTY_BODY.equals(original.bodyHash()):!EMPTY_BODY.equals(original.bodyHash()))
                &&original.runId()==null&&original.sessionId()==null&&c.runId()==null&&c.sessionId()==null
                &&original.requestId().equals(c.requestId())&&original.nonce().equals(c.nonce())&&original.policyDigest().equals(c.policyDigest())
                &&c.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original))
                &&now.getEpochSecond()>=original.issuedAtEpochSecond()&&now.getEpochSecond()<original.expiresAtEpochSecond()
                &&Long.valueOf(target.companyId()).equals(c.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                &&AuthzOperationPolicy.allows(target.operation(),c.allowedOperations(),authorization.snapshot().permissions()));
        if(target.mode().review())
            check(!Long.toString(target.handlerActor()).equals(c.actorId()));
        if(target.mode().own())check(Long.toString(target.handlerActor()).equals(c.actorId())
                &&Long.valueOf(target.handlerBroker()).equals(c.businessIdentities().get("BROKER")));
    }

    private static boolean queueQuery(RequestBinding original){
        var names=new HashSet<String>();
        for(var q:original.query()){
            if(!names.add(q.name()))return false;
            if("limit".equals(q.name())){if(!q.value().matches("[1-9][0-9]{0,2}")||Integer.parseInt(q.value())>100)return false;}
            else if("before".equals(q.name())){if(q.value().isBlank()||q.value().length()>256)return false;}
            else return false;
        }
        return true;
    }

    public static ListingCommissionRefundScopeReceipt issue(Target target,AuthzResponse authorization,RequestBinding original,CallerProof proof,
            long actor,long company,Store handlerStore,Store operatorStore,boolean reviewEligible,
            Instant now,long authorityDeadline,String keyId,PrivateKey key){
        long second=now.getEpochSecond(),until=Math.min(authorityDeadline,Math.min(second+MAX_SECONDS,deadline(authorization,original,proof)));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var unsigned=new ListingCommissionRefundScopeReceipt(target,actor,company,handlerStore,operatorStore,reviewEligible,
                callerHash(target,authorization,original),hash(proof.signature()),keyId,second,until,null);
        unsigned.requireBound(authorization,original,proof);
        return new ListingCommissionRefundScopeReceipt(target,actor,company,handlerStore,operatorStore,reviewEligible,
                unsigned.requestHash,unsigned.proofHash,keyId,second,until,
                ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
    }

    public void verify(Target expected,AuthzResponse authorization,RequestBinding original,String credentialDigest,CallerProof proof,
            Map<String,PublicKey> keys,Instant now){
        var key=keys.get(keyId);
        check(signature!=null&&key!=null&&ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,payload(),ServiceIdentityCrypto.decodeSignature(signature),key));
        check(target.equals(expected));requireOriginal(expected,authorization,original,credentialDigest,now);requireBound(authorization,original,proof);
        if(now.getEpochSecond()<issuedAt||now.getEpochSecond()>=expiresAt)throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private void requireBound(AuthzResponse authorization,RequestBinding original,CallerProof proof){
        var c=authorization.context();var ids=c.businessIdentities();
        check(CALLER.equals(c.audience())&&CALLER.equals(proof.callerService())&&"auth-service".equals(proof.audience())
                &&RPC==proof.operation()&&requestHash.equals(callerHash(target,authorization,original))&&requestHash.equals(proof.requestHash())
                &&proofHash.equals(hash(proof.signature()))&&issuedAt>=proof.issuedAtEpochSecond()&&expiresAt<=deadline(authorization,original,proof)
                &&Long.toString(actor).equals(c.actorId())&&Long.valueOf(company).equals(ids.get(AuthzContract.COMPANY_IDENTITY))
                &&AuthzOperationPolicy.allows(target.operation(),c.allowedOperations(),authorization.snapshot().permissions()));
        check(Long.valueOf(operatorStore.organization()).equals(ids.get(AuthzContract.ORG_STORE_IDENTITY))
                &&Long.valueOf(operatorStore.business()).equals(ids.get("STORE")));
        if(target.mode().own())check(Long.valueOf(target.handlerBroker()).equals(ids.get("BROKER")));
    }
    private static long deadline(AuthzResponse a,RequestBinding original,CallerProof proof){
        return Math.min(original.expiresAtEpochSecond(),Math.min(proof.expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(a.context(),a.snapshot(),a.freshness())));
    }
    private byte[] payload(){return String.join("\n",keyId,requestHash,proofHash,Long.toString(issuedAt),Long.toString(expiresAt),Long.toString(actor),Long.toString(company),
            store(handlerStore),store(operatorStore),Boolean.toString(reviewEligible),target.canonical()).getBytes(StandardCharsets.US_ASCII);}
    private static String store(Store s){return s.membership()+":"+s.organization()+":"+s.business()+":"+s.mappingVersion();}
    private static String hash(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.US_ASCII));}
    private static boolean uuid(String s){try{return s!=null&&UUID.fromString(s).toString().equals(s);}catch(IllegalArgumentException invalid){return false;}}
    private static void check(boolean ok){AuthzContract.check(ok,AuthzErrorCode.PERMISSION_DENIED);}
    @Override public String toString(){return "ListingCommissionRefundScopeReceipt[受限]";}
}
