package com.bkanent.marketing.draft;

import com.bkanent.common.authz.*;
import com.bkanent.common.model.MediaImageEvidence;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 真实原店签名本人入站和实际素材分别在原业务事务绑定；不从旧作者或账户现店补历史。 */
@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrMediaOrigin.SWITCH},havingValue="true")
final class MarketingHrMediaOrigin {
    static final String SWITCH="handoff.hr-rehearsal.media-origin-enabled";
    static final String BATCH="/marketing/draft-images/batches", EVIDENCE="/marketing/draft-images/evidence", ROOT="/marketing/draft-images/derivative-drafts";
    private final long company;
    private final JdbcTemplate jdbc;
    MarketingHrMediaOrigin(JdbcTemplate jdbc,Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);this.jdbc=jdbc;
        company=env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        if(company<=0)throw new IllegalArgumentException("隔离需配置单一公司");
    }
    private record Actor(long shop,long broker,String ingress,String scope,RequestBinding binding){ }
    private Actor exact(long user,String method,String path){
        var auth=AuthzRequestScope.requireCurrent();var c=auth.context();
        var shop=c.orgStoreId();var broker=c.businessIdentities().get("BROKER");
        if(user!=AuthzRequestScope.actorId()||!Objects.equals(company,c.companyId())||shop==null||shop<=0||broker==null||broker<=0
                ||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(auth)||!AuthzRequestScope.hasOperation(MarketingDraftWorkflowHandler.WRITE))return null;
        final RequestBinding b;
        try{b=AuthzRequestScope.requireOriginalIngress().binding();}
        catch(AuthzException noOriginal){if(noOriginal.code()==AuthzErrorCode.PERMISSION_DENIED)return null;throw noOriginal;}
        if(!"gateway".equals(b.callerService())||!"marketing-content-service".equals(b.audience())
                ||!method.equals(b.method())||!path.equals(b.originalPath())||!path.equals(b.targetPath()))return null;
        return new Actor(shop,broker,AuthzCanonicalHash.requestBindingHash(b),AuthzCanonicalHash.signedResponseHash(auth),b);
    }
    void batch(long user,DraftImageCandidateLedger.Association batch){
        var a=exact(user,"POST",BATCH);if(a==null||!a.binding().query().isEmpty())return;
        tx();
        if(jdbc.update("""
            INSERT INTO marketing_hr_image_batch_origin(batch_id,company_id,original_store,author_user,author_broker,ingress_digest,scope_digest)
            SELECT batch_id,?,?,owner_user_id,?,?,? FROM marketing_draft_image_batch WHERE batch_id=? AND owner_user_id=?
            """,company,a.shop(),a.broker(),a.ingress(),a.scope(),batch.batchId().toString(),user)!=1)throw unavailable();
    }
    void generated(long user,MediaImageEvidence evidence){
        var a=exact(user,"POST",EVIDENCE);if(a==null||!a.binding().query().isEmpty()||evidence.image().version()!=1)return;
        tx();var f=evidence.image();
        var old=jdbc.queryForList("""
            SELECT o.ingress_digest FROM marketing_hr_image_batch_origin o JOIN marketing_draft_image_batch b ON b.batch_id=o.batch_id
            AND b.owner_user_id=o.author_user WHERE o.batch_id=? AND o.company_id=? AND o.original_store=? AND o.author_user=? AND o.author_broker=?
              AND b.listing_id=?
            """,String.class,evidence.batchId(),company,a.shop(),user,a.broker(),evidence.listingId());
        // 无可验证的同原店开批或工序已跨店，原正常结果可保存，交接归属保持未知。
        if(old.size()!=1)return;
        var worker=digest(old.get(0)+"\n"+evidence.signature());
        if(jdbc.update("""
            INSERT INTO marketing_hr_image_origin(image_uuid,kind,producer_ref,company_id,original_store,author_user,author_broker,
                    base_hash,ingress_digest,scope_digest,source_digest)
            SELECT image_uuid,'ORIGINAL',batch_id,?,?,?,?,image_hash,?,?,? FROM marketing_draft_image_success
            WHERE batch_id=? AND item_id=? AND image_uuid=? AND image_revision=1 AND image_hash=?
            """,company,a.shop(),user,a.broker(),a.ingress(),a.scope(),worker,evidence.batchId(),f.itemId(),f.imageUuid(),f.sha256())!=1)throw unavailable();
    }
    void derivative(long user,String request,RootDerivativeDraftService.Draft saved,UUID restoredFrom){
        var a=exact(user,"PUT",restoredFrom==null?ROOT+"/requests/"+request:ROOT+"/"+restoredFrom+"/restore-requests/"+request);
        if(a==null)return;
        var inputs=new HashMap<String,String>();a.binding().query().forEach(x->inputs.put(x.name(),x.value()));
        var source=saved.sourceImage();String grant=saved.directGrant().grantId();
        boolean exact=restoredFrom==null?inputs.equals(Map.of("sourceUuid",source.imageUuid().toString(),"sourceRevision",Long.toString(source.version()),
                "sourceHash",source.contentHash(),"grantId",grant,"requestedUse",inputs.getOrDefault("requestedUse","")))
                && saved.requestedUse().equals(inputs.getOrDefault("requestedUse","").strip())
                :inputs.equals(Map.of("replacementGrantId",grant));
        if(!exact||inputs.size()!=a.binding().query().size())return;
        tx();var image=saved.image();String bound=digest(source.imageUuid()+"\n"+source.version()+"\n"+source.contentHash()+"\n"+grant
                +"\n"+Objects.toString(restoredFrom,"-"));
        if(jdbc.update("""
            INSERT INTO marketing_hr_image_origin(image_uuid,kind,producer_ref,company_id,original_store,author_user,author_broker,
                base_hash,ingress_digest,scope_digest,source_digest)
            SELECT image_uuid,'DERIVATIVE',request_id,?,?,creator_id,?,content_hash,?,?,? FROM marketing_root_derivative_draft
            WHERE image_uuid=? AND creator_id=? AND request_id=? AND source_uuid=? AND source_revision=? AND source_hash=? AND direct_grant_id=?
                AND content_hash=?
            """,company,a.shop(),a.broker(),a.ingress(),a.scope(),bound,image.imageUuid().toString(),user,request,source.imageUuid().toString(),
                source.version(),source.contentHash(),grant,image.contentHash())!=1)throw unavailable();
    }
    private void tx(){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw unavailable();
    }
    private static String digest(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.US_ASCII));}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
