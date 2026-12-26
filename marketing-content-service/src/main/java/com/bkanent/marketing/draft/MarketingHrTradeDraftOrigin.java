package com.bkanent.marketing.draft;

import com.bkanent.common.authz.*;
import java.util.Objects;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
final class MarketingHrTradeDraftOrigin {
    static final String SAVE_PATH="/marketing/drafts/v2/trade";
    private final JdbcTemplate jdbc;
    private final long company;
    private final boolean enabled;
    MarketingHrTradeDraftOrigin(JdbcTemplate jdbc,Environment environment) {
        boolean managed=environment.getProperty("marketing.hr-station-mq.origin-enabled",Boolean.class,false);
        boolean isolated=environment.matchesProfiles(HrHandoffIngress.PROFILE)
                &&environment.getProperty(HrHandoffIngress.SWITCH,Boolean.class,false)
                &&environment.getProperty("handoff.hr-rehearsal.trade-draft-origin-enabled",Boolean.class,false);
        if(isolated)HandoffIsolatedAdminSupport.requireLoopback(environment);
        this.jdbc=jdbc;this.enabled=managed||isolated;
        this.company=!enabled?0:managed?environment.getRequiredProperty("marketing.hr-station-mq.company-id",Long.class)
                :environment.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        if (enabled&&company<=0) throw new IllegalArgumentException("营销商本案必须配置单公司");
        if(managed&&isolated&&!Long.valueOf(company).equals(environment.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class)))
            throw new IllegalArgumentException("两条原店来源启用的公司不同");
    }
    void record(String draft,long version,long actor,byte[] digest) {
        if (!enabled||!AuthzRequestScope.present()) return;
        var a=AuthzRequestScope.requireCurrent(); var c=a.context();
        var store=c.orgStoreId(); var broker=c.businessIdentities().get("BROKER");
        if (store==null || store<=0 || broker==null || broker<=0 || !Long.valueOf(company).equals(c.companyId()) || c.departmentId()!=null
                || actor!=AuthzRequestScope.actorId() || !com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(a) || !AuthzRequestScope.hasOperation(MarketingDraftWorkflowHandler.WRITE)) return;
        final RequestBinding original;
        // 普通内部保存不含 Gateway 原始输入，仍正常保存，但不记前向原店证。
        try { original=AuthzRequestScope.requireOriginalIngress().binding(); }
        catch (AuthzException noOriginal) {
            if (noOriginal.code()!=AuthzErrorCode.PERMISSION_DENIED) throw noOriginal;
            return;
        }
        if (!"gateway".equals(original.callerService()) || !"marketing-content-service".equals(original.audience()) || !"POST".equals(original.method())
                || !SAVE_PATH.equals(original.originalPath()) || !SAVE_PATH.equals(original.targetPath()) || !original.query().isEmpty()) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        // 只延续确证的同办人同店版本；历史无锚或调店导致先前原范围不同，不为当年归属猜补。
        if (version>1 && !Integer.valueOf(1).equals(jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_trade_draft_store_origin WHERE draft_id=? AND revision_no=? AND author_user_id=? AND author_broker_id=? AND company_id=? AND store_id=?",
                Integer.class,draft,version-1,actor,broker,company,store))) return;
        if (jdbc.update("""
                INSERT INTO marketing_hr_trade_draft_store_origin(draft_id,revision_no,author_user_id,author_broker_id,company_id,store_id,content_digest,body_hash,auth_digest)
                SELECT draft_id,revision,actor_user_id,?,?,?,content_digest,?,? FROM marketing_trade_draft_revision
                  WHERE draft_id=? AND revision=? AND actor_user_id=? AND content_digest=?
                """,broker,company,store,original.bodyHash(),AuthzCanonicalHash.signedResponseHash(a),draft,version,actor,digest)!=1)
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
}
