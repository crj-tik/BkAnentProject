package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;

/** 不复制人会话；原批准身份、原接手人与原请求全部来自Auth持久事实，当前真实准备/当前源/权限全核后才短签旧ACTIVATE语义。 */
final class AuthHrFinalActivateAuthority implements HrHandoffFinalActivateRpc {
    private final AuthHrInventoryEvidenceStore source;private final Pin market,auth;private final PrivateKey signer;private final Clock clock;
    AuthHrFinalActivateAuthority(AuthHrInventoryEvidenceStore source,Pin market,Pin auth,PrivateKey signer,Clock clock){
        this.source=Objects.requireNonNull(source);this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);
        this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(market.key().equals(auth.key()))throw denied();
    }
    public Reply authorize(Request q){
        if(q==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw denied();
        q.verify(market,clock.instant());var f=source.activationFacts(q,market,auth);
        var now=clock.instant();q.verify(market,now);
        var original=f.original();if(!f.fence().equals(q.fence()))throw denied();
        long deadline=Math.min(f.deadline(),q.expires());if(deadline<=now.getEpochSecond())throw new AuthzException(AuthzErrorCode.EXPIRED);
        var u=new UserSeal(Action.ACTIVATE,q.target().binding(),HrHandoffAuthorityRpc.activationKey(q.target(),original.request()),
                original.reviewer(),original.recipientBroker(),original.original(),f.fence(),now.getEpochSecond(),deadline,auth.id(),null);
        var seal=new UserSeal(u.action(),u.target(),u.request(),u.actor(),u.recipientBroker(),u.originalRequestDigest(),u.previousStep(),u.issued(),u.expires(),u.keyId(),
                ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:auth:"+purposeToken(u.action()),
                        AuthzContract.ALGORITHM,u.bytes(),signer)));
        return Reply.sign(q,seal,now,auth.id(),signer);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
