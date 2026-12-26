package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;

/** 仅正式交接原属/人工办理使用的 Auth 当次纯角色事实，不授予任何操作。 */
public record HrRolePolicyEvidence(String originalResponseHash,long issued,long expires,String keyId,String signature)
        implements Serializable {
    private static final String PURPOSE="bkanent:auth:hr-role-only-policy:v1";
    public HrRolePolicyEvidence {
        AuthzContract.hash(originalResponseHash);
        AuthzContract.period(issued,expires,AuthzDeadlines.REQUEST_SECONDS);
        AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
    }
    public static HrRolePolicyEvidence sign(AuthzResponse original,Instant now,String keyId,PrivateKey signer){
        long at=now.getEpochSecond();
        long until=AuthzDeadlines.effectiveDeadline(original.context(),original.snapshot(),original.freshness());
        AuthzContract.check(original.hrRolePolicy()==null&&original.snapshot().businessAdmin()&&at<until,AuthzErrorCode.CONTEXT_CONFLICT);
        var u=new HrRolePolicyEvidence(AuthzCanonicalHash.baseSignedResponseHash(original),at,until,keyId,null);
        return new HrRolePolicyEvidence(u.originalResponseHash,u.issued,u.expires,u.keyId,ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,u.bytes(),signer)));
    }
    void verify(AuthzResponse original,Map<String,PublicKey> keys,Instant now){
        var key=keys.get(keyId);
        AuthzContract.check(original.snapshot().businessAdmin()&&originalResponseHash.equals(AuthzCanonicalHash.baseSignedResponseHash(original))
                &&issued>=original.context().issuedAtEpochSecond()&&expires<=AuthzDeadlines.effectiveDeadline(original.context(),original.snapshot(),original.freshness())
                &&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires&&key!=null&&signature!=null
                &&ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                AuthzErrorCode.PERMISSION_DENIED);
    }
    byte[] bytes(){return (originalResponseHash+"\n"+issued+"\n"+expires+"\n"+keyId).getBytes(StandardCharsets.US_ASCII);}
    /** 参数只能来自既有已验签入站或已验签并绑定的原 Entry；缺证的旧兼任主体不能放行。 */
    public static boolean permitsVerified(AuthzResponse verified){
        return !verified.snapshot().businessAdmin()||verified.hrRolePolicy()!=null&&Instant.now().getEpochSecond()<verified.hrRolePolicy().expires();
    }
    public static boolean permitsBoundVerified(AuthzResponse ingress,AuthorizationContext current,AuthorizationSnapshot snapshot){
        if(!snapshot.businessAdmin())return true;
        return ingress.snapshot().businessAdmin()&&permitsVerified(ingress)&&current.actorId().equals(ingress.context().actorId())
                &&current.permissionRevision()==ingress.context().permissionRevision()&&current.credentialEpoch()==ingress.context().credentialEpoch()
                &&current.permissionHash().equals(ingress.context().permissionHash());
    }
    @Override public String toString(){return "HrRolePolicyEvidence[REDACTED]";}
}
