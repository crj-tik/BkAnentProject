package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/** 每域实际原源签名和实际接手范围签名的短锚；原全清单稍后只能靠该域签名页独立重建。 */
public record HrHandoffDomainAnchor(Domain domain,String caseKey,UUID capture,String root,long observed,long expires,
             String sourceKeyId,String sourceSignature,HrHandoffAuthorityRpc.RightsSeal rights) implements Serializable {
    public HrHandoffDomainAnchor {
        AuthzContract.require(domain!=null&&capture!=null&&sourceSignature!=null&&rights!=null);
        AuthzContract.hash(caseKey);AuthzContract.hash(root);
        AuthzContract.period(observed,expires,10);AuthzContract.signature(AuthzContract.ALGORITHM,sourceKeyId,sourceSignature);
    }
    public static HrHandoffDomainAnchor from(SourceSeal source,HrHandoffAuthorityRpc.RightsSeal rights){
        return new HrHandoffDomainAnchor(source.domain(),source.caseKey(),source.nonce(),source.stableDigest(),source.issued(),source.expires(),
                source.keyId(),source.signature(),rights);
    }
    public void verify(Target target,Pin pin,Instant now){
        try{
            AuthzContract.check(target!=null&&pin!=null&&caseKey.equals(HrHandoffCompletionEvidence.caseKey(target.source(),target.originalStore()))
                    &&sourceKeyId.equals(pin.id())&&now.getEpochSecond()>=observed&&now.getEpochSecond()<expires
                    &&rights.issued()>=observed,AuthzErrorCode.PERMISSION_DENIED);
            var bytes=(root+"\n"+capture+"\n"+observed+"\n"+expires+"\n"+sourceKeyId).getBytes(StandardCharsets.US_ASCII);
            AuthzContract.check(ServiceIdentityCrypto.verify("bkanent:hr-handoff:completion:v1:source:"+purposeToken(domain),
                    AuthzContract.ALGORITHM,bytes,ServiceIdentityCrypto.decodeSignature(sourceSignature),pin.key()),AuthzErrorCode.PERMISSION_DENIED);
            rights.verifyCapturedRoot(target,domain,root,capture,expires,pin,now);
        }catch(IllegalArgumentException bad){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
    public boolean matches(HrHandoffManifestPage page){
        return page!=null&&domain==page.domain()&&capture.equals(page.capture())&&root.equals(page.sourceRoot())&&observed==page.observed();
    }
}
