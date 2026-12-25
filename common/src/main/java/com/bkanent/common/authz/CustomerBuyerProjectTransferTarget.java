package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;

/** 独立楼盘经办转交的当前目标人员资格证明；不是目标身份、授权委托或客户原档读取票。 */
public record CustomerBuyerProjectTransferTarget(long relationId,long expectedVersion,String bindingRef,
        long previousActor,long targetUserId,long company,long originalStore,String requestId) implements Serializable {
    public static final String CALLER="customer-service";
    public static final String TRANSFER="customer.buyer.project.transfer";
    public static final String READ_ALL="customer.read.all";
    public static final String TARGET_OPERATION="customer.inquiry.write.own";
    private static final String DOMAIN="bkanent:auth:customer-buyer-project-transfer-target:v1";
    public CustomerBuyerProjectTransferTarget {
        AuthzContract.require(relationId>0&&expectedVersion>0&&previousActor>0&&targetUserId>0&&previousActor!=targetUserId
                &&company>0&&originalStore>0&&requestId!=null&&requestId.matches("[A-Za-z0-9._:-]{1,96}"));
        AuthzContract.hash(bindingRef);
    }
    public static String path(long id) {return "/customers/buyer-project-relations/"+id+"/transfer";}
    public String callerHash(AuthzResponse authorization,RequestBinding original) {
        return hash(DOMAIN+"\n"+AuthzCanonicalHash.signedResponseHash(authorization)+"\n"
                +AuthzCanonicalHash.requestBindingHash(original)+"\n"+relationId+"\n"+expectedVersion+"\n"+bindingRef+"\n"
                +previousActor+"\n"+targetUserId+"\n"+company+"\n"+originalStore+"\n"+requestId);
    }
    public void requireOriginal(AuthzResponse authorization,RequestBinding original,String credentialDigest,Instant at) {
        var ctx=authorization.context();String path=path(relationId);
        AuthzContract.check(original!=null&&"gateway".equals(original.callerService())&&CALLER.equals(original.audience())
                &&CALLER.equals(ctx.audience())&&"PUT".equals(original.method())&&path.equals(original.originalPath())
                &&path.equals(original.targetPath())&&original.query().isEmpty()
                &&original.runId()==null&&original.sessionId()==null&&ctx.runId()==null&&ctx.sessionId()==null
                &&original.requestId().equals(ctx.requestId())&&original.nonce().equals(ctx.nonce())
                &&original.policyDigest().equals(ctx.policyDigest())
                &&ctx.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original))
                &&Long.valueOf(company).equals(ctx.companyId())
                &&AuthzOperationPolicy.allows(TRANSFER,ctx.allowedOperations(),authorization.snapshot().permissions())
                &&AuthzOperationPolicy.allows(READ_ALL,ctx.allowedOperations(),authorization.snapshot().permissions())
                &&at.getEpochSecond()<original.expiresAtEpochSecond(),AuthzErrorCode.PERMISSION_DENIED);
    }
    public record Receipt(long targetUserId,long broker,long company,long originalStore,long permissionRevision,
            long issuedAt,long expiresAt,String keyId,String signature) implements Serializable {
        public Receipt {
            AuthzContract.require(targetUserId>0&&broker>0&&company>0&&originalStore>0&&permissionRevision>0);
            AuthzContract.period(issuedAt,expiresAt,5);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public void requireLive(Instant now) {
            if(now.getEpochSecond()<issuedAt||now.getEpochSecond()>=expiresAt)throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
        private byte[] payload(CallerProof proof) {
            return String.join("\n",proof.requestHash(),proof.nonce(),Long.toString(targetUserId),Long.toString(broker),
                    Long.toString(company),Long.toString(originalStore),Long.toString(permissionRevision),
                    Long.toString(issuedAt),Long.toString(expiresAt),keyId).getBytes(StandardCharsets.UTF_8);
        }
        public void verify(CustomerBuyerProjectTransferTarget exact,AuthzResponse auth,RequestBinding original,
                String credentialDigest,CallerProof proof,Map<String,PublicKey> keys,Instant now) {
            exact.requireOriginal(auth,original,credentialDigest,now);
            var key=keys.get(keyId);
            AuthzContract.check(key!=null&&signature!=null&&targetUserId==exact.targetUserId&&company==exact.company
                    &&originalStore==exact.originalStore&&CALLER.equals(proof.callerService())&&"auth-service".equals(proof.audience())
                    &&proof.operation()==AuthzRpcOperation.CHECK_CUSTOMER_BUYER_PROJECT_TRANSFER
                    &&proof.requestHash().equals(exact.callerHash(auth,original))&&issuedAt>=proof.issuedAtEpochSecond()
                    &&expiresAt<=deadline(auth,original,proof)
                    &&ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,payload(proof),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
            requireLive(now);
        }
    }
    public static long deadline(AuthzResponse auth,RequestBinding original,CallerProof proof) {
        return Math.min(original.expiresAtEpochSecond(),Math.min(proof.expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness())));
    }
    public Receipt issue(long broker,long revision,long targetDeadline,AuthzResponse auth,RequestBinding original,
            CallerProof proof,Instant now,String keyId,PrivateKey key) {
        long second=now.getEpochSecond(),until=Math.min(targetDeadline,Math.min(second+5,deadline(auth,original,proof)));
        if(until<=second)throw new AuthzException(AuthzErrorCode.EXPIRED);
        var unsigned=new Receipt(targetUserId,broker,company,originalStore,revision,second,until,keyId,null);
        return new Receipt(targetUserId,broker,company,originalStore,revision,second,until,keyId,
                ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(proof),key)));
    }
    private static String hash(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.UTF_8));}
}
