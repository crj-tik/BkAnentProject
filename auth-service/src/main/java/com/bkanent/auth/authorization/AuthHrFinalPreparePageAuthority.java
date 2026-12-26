package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Objects;

/** 最终真源只用当前原案实际授权和Auth两套独立已核整根，签原同页最终复核短证。 */
final class AuthHrFinalPreparePageAuthority implements HrHandoffFinalPreparePageRpc {
    private final AuthHrInventoryEvidenceStore source;
    private final Pin market,auth;
    private final PrivateKey key;
    private final Clock clock;
    AuthHrFinalPreparePageAuthority(AuthHrInventoryEvidenceStore source,Pin market,Pin auth,PrivateKey key,Clock clock){
        this.source=Objects.requireNonNull(source);this.market=Objects.requireNonNull(market);this.auth=Objects.requireNonNull(auth);
        this.key=Objects.requireNonNull(key);this.clock=Objects.requireNonNull(clock);
        if(market.key().equals(auth.key()))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }
    public Reply authorize(Request q){
        if(q==null||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        q.verify(market,clock.instant());
        var f=source.finalPreparationPage(q.target(),q.preparedAttempt(),q.finalAttempt(),q.originalRequest(),q.command(),q.domain(),q.page(),q.approval());
        var now=clock.instant();q.verify(market,now);
        return Reply.sign(q,f.preparedCapture(),f.finalCapture(),f.source(),f.broker(),f.expires(),now,auth.id(),key);
    }
}
