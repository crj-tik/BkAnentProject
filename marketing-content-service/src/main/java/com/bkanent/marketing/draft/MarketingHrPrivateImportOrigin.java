package com.bkanent.marketing.draft;

import com.bkanent.common.authz.*;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 真实本人上传满成功事务的原店管理起点；不改作者、不加阅图或后续授权。 */
@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name=MarketingHrPrivateImportOrigin.SWITCH,havingValue="true")
public final class MarketingHrPrivateImportOrigin {
    public static final String SWITCH="handoff.hr-rehearsal.private-import-origin-enabled";
    private static final String PATH="/marketing/draft-images/library/imports";
    private final JdbcTemplate jdbc;
    private final long company;

    MarketingHrPrivateImportOrigin(JdbcTemplate jdbc,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        this.jdbc=jdbc;
        this.company=env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        if(company<1) throw new IllegalArgumentException("隔离来源要求指定本系统单一公司");
    }

    void record(UUID image,long owner,String requestId,String submitted,String sanitized) {
        var auth=AuthzRequestScope.requireCurrent();
        var ctx=auth.context();
        var store=ctx.orgStoreId();
        var broker=ctx.businessIdentities().get("BROKER");
        // 缺原店、无经纪身份或代办仍走普通上传，不补猜测的交接证。
        if (store==null || store<1 || broker==null || broker<1 || !Objects.equals(ctx.companyId(),company)
                || !com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(auth) || owner!=AuthzRequestScope.actorId()
                || !AuthzRequestScope.hasOperation(MarketingDraftWorkflowHandler.WRITE)) return;
        final RequestBinding ingress;
        try { ingress=AuthzRequestScope.requireOriginalIngress().binding(); }
        catch (AuthzException unavailable) {
            if (unavailable.code()!=AuthzErrorCode.PERMISSION_DENIED) throw unavailable;
            return;
        }
        if (!"gateway".equals(ingress.callerService()) || !"marketing-content-service".equals(ingress.audience())
                || !"POST".equals(ingress.method()) || !PATH.equals(ingress.originalPath()) || !PATH.equals(ingress.targetPath())
                || !submitted.equals(ingress.bodyHash()) || ingress.query().size()!=1
                || !"requestId".equals(ingress.query().get(0).name()) || !requestId.equals(ingress.query().get(0).value())) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))
            throw new IllegalStateException("私图原件和确认过的来源必须同一个事务");
        int count=jdbc.update("""
                INSERT INTO marketing_hr_private_import_origin(image_uuid,company_id,original_store_id,original_author_id,original_broker_id,
                    submitted_digest,sanitized_digest,ingress_digest,signed_scope_digest)
                SELECT image_uuid,?,?,owner_user_id,?,request_hash,content_hash,?,?
                  FROM marketing_private_image_import WHERE image_uuid=? AND owner_user_id=? AND request_id=? AND request_hash=? AND content_hash=?
                """,company,store,broker,AuthzCanonicalHash.requestBindingHash(ingress),AuthzCanonicalHash.signedResponseHash(auth),
                image.toString(),owner,requestId,submitted,sanitized);
        if(count!=1) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
}
