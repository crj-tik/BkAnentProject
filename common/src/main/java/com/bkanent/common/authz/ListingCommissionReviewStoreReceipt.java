package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;

/** 佣金异议仅核当前经办和当前有权经理同店；冻结的原日业绩门店不授予管理权限。 */
public record ListingCommissionReviewStoreReceipt(Target target,long manager,long company,long storeOrg,long storeBusiness,
        String requestHash,String proofHash,String keyId,long issuedAt,long expiresAt,String signature) implements Serializable {
    public static final String CALLER=ListingRegistrationStoreReceipt.CALLER;
    public static final String OPERATION="listing.commission.issue.review.store";
    public static final AuthzRpcOperation RPC=AuthzRpcOperation.CHECK_LISTING_COMMISSION_ISSUE_REVIEW_STORE;
    private static final String DOMAIN="bkanent:auth:listing-commission-issue-review-store:v1";
    private static final String BASE="/listings/commissions";
    private static final int MAX_SECONDS=5;

    public record Target(String commissionId,long version,String commissionDataHash,long handlerActor,long handlerBroker,long company) implements Serializable {
        public Target {
            AuthzContract.require(commissionId!=null&&commissionId.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    &&version>0&&handlerActor>0&&handlerBroker>0&&company>0);
            AuthzContract.hash(commissionDataHash);
        }
        private String canonical(){return commissionId+":"+version+":"+commissionDataHash+":"+handlerActor+":"+handlerBroker+":"+company;}
        @Override public String toString(){return "ListingCommissionReviewTarget[受限]";}
    }
    public ListingCommissionReviewStoreReceipt {
        AuthzContract.require(target!=null&&manager>0&&manager!=target.handlerActor()&&company==target.company()&&storeOrg>0&&storeBusiness>0);
        AuthzContract.hash(requestHash);AuthzContract.hash(proofHash);
        AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        AuthzContract.period(issuedAt,expiresAt,MAX_SECONDS);
    }
    public static String callerHash(Target target,AuthzResponse authorization,RequestBinding original) {
        return hash(DOMAIN+"\n"+AuthzCanonicalHash.signedResponseHash(authorization)+"\n"
                +AuthzCanonicalHash.requestBindingHash(original)+"\n"+target.canonical());
    }
    public static void requireOriginal(Target target,AuthzResponse authorization,RequestBinding original,String credentialDigest,Instant now) {
        check(target!=null&&authorization!=null&&original!=null&&credentialDigest!=null&&now!=null);
        var c=authorization.context();
        String exact=BASE+"/"+target.commissionId();
        var path=original.targetPath();
        boolean queue="GET".equals(original.method())&& (BASE+"/issues/store/v1").equals(path);
        boolean read="GET".equals(original.method())&&(exact+"/v1").equals(path)&&original.query().isEmpty();
        boolean review="POST".equals(original.method())&&(exact+"/review-issue/v1").equals(path)&&original.query().isEmpty();
        // 所有路径与查询来自 Gateway 原签名；列表逐单核权，不根据列表请求直接扩为全公司。
        check((queue||read||review)&&"gateway".equals(original.callerService())&&CALLER.equals(original.audience())
                &&CALLER.equals(c.audience())&&path.equals(original.originalPath())
                &&(!"GET".equals(original.method())||AuthzCanonicalHash.bodyHash(new byte[0]).equals(original.bodyHash()))
                &&original.runId()==null&&original.sessionId()==null&&c.runId()==null&&c.sessionId()==null
                &&original.requestId().equals(c.requestId())&&original.nonce().equals(c.nonce())
                &&original.policyDigest().equals(c.policyDigest())
                &&c.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original))
                &&now.getEpochSecond()<original.expiresAtEpochSecond()
                &&Long.valueOf(target.company()).equals(c.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                &&!Long.toString(target.handlerActor()).equals(c.actorId())
                &&AuthzOperationPolicy.allows(OPERATION,c.allowedOperations(),authorization.snapshot().permissions()));
    }
    public static ListingCommissionReviewStoreReceipt issue(Target target,AuthzResponse authorization,RequestBinding original,CallerProof proof,
            long manager,long company,long storeOrg,long storeBusiness,Instant now,long authorityDeadline,String keyId,PrivateKey key) {
        long second=now.getEpochSecond(),until=Math.min(authorityDeadline,Math.min(second+MAX_SECONDS,deadline(authorization,original,proof)));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var unsigned=new ListingCommissionReviewStoreReceipt(target,manager,company,storeOrg,storeBusiness,callerHash(target,authorization,original),
                hash(proof.signature()),keyId,second,until,null);
        unsigned.requireBound(authorization,original,proof);
        return new ListingCommissionReviewStoreReceipt(target,manager,company,storeOrg,storeBusiness,unsigned.requestHash,unsigned.proofHash,
                keyId,second,until,ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
    }
    public void verify(Target expected,AuthzResponse authorization,RequestBinding original,String credentialDigest,CallerProof proof,
            Map<String,PublicKey> keys,Instant now) {
        var key=keys.get(keyId);
        check(signature!=null&&key!=null&&ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,payload(),ServiceIdentityCrypto.decodeSignature(signature),key));
        check(target.equals(expected));
        requireOriginal(expected,authorization,original,credentialDigest,now);
        requireBound(authorization,original,proof);
        if(now.getEpochSecond()<issuedAt||now.getEpochSecond()>=expiresAt)throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private void requireBound(AuthzResponse authorization,RequestBinding original,CallerProof proof) {
        var c=authorization.context();
        var identities=c.businessIdentities();
        check(CALLER.equals(c.audience())&&CALLER.equals(proof.callerService())&&"auth-service".equals(proof.audience())
                &&RPC==proof.operation()&&requestHash.equals(callerHash(target,authorization,original))&&requestHash.equals(proof.requestHash())
                &&proofHash.equals(hash(proof.signature()))&&issuedAt>=proof.issuedAtEpochSecond()&&expiresAt<=deadline(authorization,original,proof)
                &&Long.toString(manager).equals(c.actorId())&&Long.valueOf(company).equals(identities.get(AuthzContract.COMPANY_IDENTITY))
                &&Long.valueOf(storeOrg).equals(identities.get(AuthzContract.ORG_STORE_IDENTITY))
                &&Long.valueOf(storeBusiness).equals(identities.get("STORE"))
                &&AuthzOperationPolicy.allows(OPERATION,c.allowedOperations(),authorization.snapshot().permissions()));
    }
    private static long deadline(AuthzResponse a,RequestBinding original,CallerProof proof) {
        return Math.min(original.expiresAtEpochSecond(),Math.min(proof.expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(a.context(),a.snapshot(),a.freshness())));
    }
    private byte[] payload(){return String.join("\n",keyId,requestHash,proofHash,Long.toString(issuedAt),Long.toString(expiresAt),
            Long.toString(manager),Long.toString(company),Long.toString(storeOrg),Long.toString(storeBusiness),target.canonical()).getBytes(StandardCharsets.US_ASCII);}
    private static String hash(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.US_ASCII));}
    private static void check(boolean ok){AuthzContract.check(ok,AuthzErrorCode.PERMISSION_DENIED);}
    @Override public String toString(){return "ListingCommissionReviewStoreReceipt[受限]";}
}
