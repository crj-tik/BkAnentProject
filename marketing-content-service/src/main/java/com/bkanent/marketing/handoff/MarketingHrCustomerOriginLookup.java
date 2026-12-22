package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** HR 发起身份不延伸；仅 Marketing 内部对已提交的原案请求一份自有领域来源证据。 */
final class MarketingHrCustomerOriginLookup {
    private final JdbcTemplate jdbc;
    private final HrHandoffCustomerOriginRpc customer;
    private final long company;
    private final String marketingId,customerId;
    private final PrivateKey marketingKey;
    private final PublicKey customerKey;
    private final Clock clock;

    MarketingHrCustomerOriginLookup(JdbcTemplate jdbc,HrHandoffCustomerOriginRpc customer,long company,
            String marketingId,PrivateKey marketingKey,String customerId,PublicKey customerKey,Clock clock) {
        if (company<1) throw new IllegalArgumentException("须配置单一公司");
        this.jdbc=jdbc; this.customer=customer; this.company=company; this.marketingId=marketingId;
        this.marketingKey=marketingKey; this.customerId=customerId; this.customerKey=customerKey; this.clock=clock;
    }

    Observation observe(UUID caseRef) {
        if (caseRef==null || TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
        var exact=load(caseRef);
        var challenge=HrHandoffCustomerOriginRpc.Challenge.issue(exact,UUID.randomUUID(),clock.instant(),marketingId,marketingKey);
        final HrHandoffCustomerOriginRpc.ChallengeResult answer;
        try { answer=customer.read(challenge); }
        catch (AuthzException failed) { throw failed; }
        catch (RuntimeException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
        if (answer==null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        // 请求必须来自真实已提交案；来源发生漂移时拒旧，不把其它案或旧短票解释为原店证据。
        if (!exact.equals(load(caseRef))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        answer.verify(challenge,customerId,customerKey,clock.instant());
        return new Observation(answer.status(),answer.observedStore(),answer.boundedMatches());
    }

    VersionObservation observeVersions(UUID caseRef) {
        if (caseRef==null || TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
        var exact=load(caseRef);
        var challenge=HrHandoffCustomerOriginRpc.VersionChallenge.issue(exact,UUID.randomUUID(),clock.instant(),marketingId,marketingKey);
        final HrHandoffCustomerOriginRpc.VersionResult answer;
        try { answer=customer.readVersions(challenge); }
        catch (AuthzException failed) { throw failed; }
        catch (RuntimeException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
        if (answer==null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if (!exact.equals(load(caseRef))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        answer.verify(challenge,customerId,customerKey,clock.instant());
        return new VersionObservation(answer.status(),answer.observedStore(),answer.items());
    }

    boolean sameObservedVersions(UUID caseRef,VersionObservation frozen) {
        if (frozen==null || frozen.status()!=HrHandoffCustomerOriginRpc.VersionStatus.OBSERVED_VERSION_SET) return false;
        // 只比较本域已观测集合；即使完全一致也不能确认整案。
        var live=observeVersions(caseRef);
        return live.status()==HrHandoffCustomerOriginRpc.VersionStatus.OBSERVED_VERSION_SET && frozen.equals(live);
    }

    AssetObservation observeAssets(UUID caseRef) {
        if (caseRef==null || TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
        var exact=load(caseRef);
        var challenge=HrHandoffCustomerOriginRpc.AssetChallenge.issue(exact,UUID.randomUUID(),clock.instant(),marketingId,marketingKey);
        final HrHandoffCustomerOriginRpc.AssetResult answer;
        try { answer=customer.readAssetVersions(challenge); }
        catch (AuthzException failed) { throw failed; }
        catch (RuntimeException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
        if (answer==null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if (!exact.equals(load(caseRef))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        answer.verify(challenge,customerId,customerKey,clock.instant());
        return new AssetObservation(answer.status(),answer.observedStore(),answer.profiles(),answer.inquiries());
    }

    record AssetObservation(HrHandoffCustomerOriginRpc.AssetStatus status,Long observedStore,
            java.util.List<HrHandoffCustomerOriginRpc.ItemVersion> profiles,
            java.util.List<HrHandoffCustomerOriginRpc.ItemVersion> inquiries) { }

    private HrHandoffCustomerOriginRpc.CaseSource load(UUID ref) {
        return loadPendingCase(jdbc,company,ref);
    }

    static HrHandoffCustomerOriginRpc.CaseSource loadPendingCase(JdbcTemplate jdbc,long company,UUID ref) {
        try {
            var rows=jdbc.query("""
                    SELECT company_id,outgoing_user_id,proposed_receiver_user_id,body_digest FROM marketing_hr_handoff_request
                    WHERE case_ref=? AND caller=? AND company_id=? AND case_state='PENDING_SOURCE_VERIFICATION' LIMIT 2
                    """,(r,n)->new HrHandoffCustomerOriginRpc.CaseSource(ref,r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4)),
                    ref.toString(),HrHandoffIngress.CALLER,company);
            if (rows.size()!=1) throw denied();
            return rows.get(0);
        } catch (DataAccessException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    record VersionObservation(HrHandoffCustomerOriginRpc.VersionStatus status,Long observedStore,
            java.util.List<HrHandoffCustomerOriginRpc.ItemVersion> items) { }
    record Observation(HrHandoffCustomerOriginRpc.OriginStatus status,Long observedStore,int boundedMatches) { }
}
