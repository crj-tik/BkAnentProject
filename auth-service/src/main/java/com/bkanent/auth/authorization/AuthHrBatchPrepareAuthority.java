package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;

/** 只为真实原案当前批准和本库已核整根中的准确一页签技术准备短证。未接外部或一般业务入口。 */
final class AuthHrBatchPrepareAuthority implements HrHandoffBatchPrepareRpc {
    private final AuthHrInventoryEvidenceStore evidence;
    private final Pin marketing,auth;
    private final PrivateKey signer;
    private final Clock clock;
    AuthHrBatchPrepareAuthority(AuthHrInventoryEvidenceStore evidence,Pin marketing,Pin auth,PrivateKey signer,Clock clock){
        this.evidence=Objects.requireNonNull(evidence);this.marketing=Objects.requireNonNull(marketing);this.auth=Objects.requireNonNull(auth);
        this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
        if(marketing.key().equals(auth.key()))throw denied();
    }
    @Override public Reply authorize(Request q){
        if(q==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw denied();
        q.verify(marketing,clock.instant());
        var actual=evidence.preparationPage(q.target(),q.attempt(),q.originalRequest(),q.command(),q.domain(),q.page(),q.approval());
        var now=clock.instant();q.verify(marketing,now);
        if(!q.target().equals(actual.target())||!q.attempt().equals(actual.attempt())||q.domain()!=actual.domain()
                ||!q.approval().equals(actual.approval())||!q.page().equals(actual.page())||actual.expires()<=now.getEpochSecond())throw denied();
        return Reply.sign(q,actual.capture(),actual.source(),actual.recipientBroker(),actual.expires(),now,auth.id(),signer);
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
