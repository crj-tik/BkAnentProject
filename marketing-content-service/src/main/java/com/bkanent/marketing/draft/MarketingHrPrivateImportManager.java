package com.bkanent.marketing.draft;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只处理已经归档的同案私图；原作者、授权、共享范围和可发布标识不跟着换。 */
public final class MarketingHrPrivateImportManager {
    @FunctionalInterface public interface CompletedEffect { void require(UUID caseRef,long version,String target,String exactMarketingReceipt); }
    private static final String PREFIX="/marketing/draft-images/library/imports/";
    private final JdbcTemplate jdbc;
    private final CompletedEffect completion;
    private final boolean effectiveOwnerCutoff;
    private final boolean mixed;
    private com.bkanent.marketing.handoff.MarketingHrSuccessorResponsibility successor;
    public void bindSuccessor(com.bkanent.marketing.handoff.MarketingHrSuccessorResponsibility s){this.successor=Objects.requireNonNull(s);}
    public MarketingHrPrivateImportManager(JdbcTemplate jdbc,CompletedEffect completion) { this(jdbc,completion,false); }
    public MarketingHrPrivateImportManager(JdbcTemplate jdbc,CompletedEffect completion,boolean effectiveOwnerCutoff) {
        this(jdbc,completion,effectiveOwnerCutoff,false);
    }
    public MarketingHrPrivateImportManager(JdbcTemplate jdbc,CompletedEffect completion,boolean effectiveOwnerCutoff,boolean mixed) {
        this.jdbc=Objects.requireNonNull(jdbc);this.completion=Objects.requireNonNull(completion);this.effectiveOwnerCutoff=effectiveOwnerCutoff;this.mixed=mixed;
    }
    private record OwnerEffect(String ref,long version,String target,String local,String phase,boolean exactFence) { }

    void requireOriginalPrivateUse(UUID image,long originalAuthor) {
        if(!effectiveOwnerCutoff)return;
        // 先区分尚未办结和已经办结但证据损坏。办结后不能因缺少 v2 成员、围栏或中央回执而退回原作者。
        var rows=jdbc.query("""
            SELECT h.case_ref,h.case_version,h.target_digest,h.domain_receipt,v.phase,
                   EXISTS(SELECT 1 FROM marketing_hr_private_scope_fence f
                    WHERE f.actor_id=h.author_user_id AND f.case_ref=h.case_ref AND f.version_no=h.case_version AND f.target_digest=h.target_digest)
              FROM marketing_hr_private_import_manager h
              LEFT JOIN marketing_hr_case_version v ON v.case_ref=h.case_ref AND v.version_no=h.case_version
                    AND v.original_store_id=h.original_store
             WHERE h.image_uuid=? AND h.author_user_id=? LIMIT 2
            """,(r,n)->new OwnerEffect(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getBoolean(6)),image.toString(),originalAuthor);
        if(rows.isEmpty())return;
        if(rows.size()!=1)throw corrupt();
        var item=rows.get(0);
        if(item.phase()==null)throw corrupt();
        if(!item.phase().equals("COMPLETE"))return; // 准备或已承诺但尚无全域办结时，私图仍由原经办办理。
        if(!item.exactFence()||item.version()<1||!hex(item.target())||!hex(item.local()))throw corrupt();
        UUID ref;
        try{ref=UUID.fromString(item.ref());}catch(IllegalArgumentException invalid){throw corrupt();}
        if(!ref.toString().equals(item.ref()))throw corrupt();
        requireCompletedImage(ref,item.version(),item.target(),image,item.local());
        throw denied();
    }
    private void requireCompletedImage(UUID ref,long version,String target,UUID image,String local){
        String receipt=mixed?new com.bkanent.marketing.handoff.MarketingHrMixedReceipt(jdbc)
                .imageAggregate(ref,version,target,image,local):local;
        completion.require(ref,version,target,receipt);
    }
    private static AuthzException corrupt(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    record Access(UUID id,UUID ref,long version,String target,String receipt,long manager,long broker,long company,long store,long author,String hash) { }
    Access access(UUID image,String requestedHash) {
        var actor=AuthzRequestScope.actorId(); AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.WRITE);
        var auth=AuthzRequestScope.requireCurrent(); var c=auth.context();
        if (!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(auth) || c.orgStoreId()==null || c.companyId()==null || c.businessIdentities().get("BROKER")==null) throw denied();
        var original=AuthzRequestScope.requireOriginalIngress().binding();
        var path=PREFIX+image+(requestedHash==null?"":"/versions/1/"+requestedHash);
        // 必须是这张图的现行私用 HTTP 入口。内部预览、站外或别图调用不能借用此许可。
        if (!"gateway".equals(original.callerService()) || !"marketing-content-service".equals(original.audience()) || !"GET".equals(original.method())
                || !path.equals(original.originalPath()) || !path.equals(original.targetPath()) || !original.query().isEmpty()) throw denied();
        if(successor!=null){
            var head=successor.currentPrivate(image);
            if(head!=null&&head.generation()>1){
                if(head.holder()!=actor||head.broker()!=c.businessIdentities().get("BROKER")||head.company()!=c.companyId()
                     ||head.store()!=c.orgStoreId()||requestedHash!=null&&!head.hash().equals(requestedHash))return null;
                // 已有新经办指针时，不因本案暂未办结而回退到任何前案接手人。
                requireCompletedImage(head.ref(),head.version(),head.target(),image,head.local());
                AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.WRITE);
                return new Access(image,head.ref(),head.version(),head.target(),head.local(),head.holder(),head.broker(),head.company(),head.store(),head.author(),head.hash());
            }
        }
        var rows=jdbc.query("""
                SELECT h.case_ref,h.case_version,h.target_digest,h.domain_receipt,h.manager_user_id,h.manager_broker_id,h.company_id,
                  h.original_store,h.author_user_id,h.private_hash FROM marketing_hr_private_import_manager h
                JOIN marketing_hr_private_import_origin o ON o.image_uuid=h.image_uuid AND o.company_id=h.company_id AND o.original_store_id=h.original_store
                    AND o.original_author_id=h.author_user_id AND o.sanitized_digest=h.private_hash
                JOIN marketing_private_image_import i ON i.image_uuid=h.image_uuid AND i.owner_user_id=h.author_user_id AND i.content_hash=h.private_hash
                    AND i.request_hash=o.submitted_digest
                WHERE h.image_uuid=? AND h.manager_user_id=? AND h.manager_broker_id=? AND h.company_id=? AND h.original_store=?
                  AND NOT EXISTS (SELECT 1 FROM marketing_draft_image_publication p WHERE p.image_uuid=h.image_uuid)
                  AND NOT EXISTS (SELECT 1 FROM marketing_draft_image_share s WHERE s.image_uuid=h.image_uuid)
                LIMIT 2
                """,(r,n)->new Access(image,UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),
                r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10)),image.toString(),actor,c.businessIdentities().get("BROKER"),c.companyId(),c.orgStoreId());
        if (rows.size()!=1) return null;
        var a=rows.get(0); if (requestedHash!=null && !requestedHash.equals(a.hash())) return null;
        requireCompletedImage(a.ref(),a.version(),a.target(),image,a.receipt());
        AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.WRITE);
        return a;
    }
    // 仅从真实 Marketing 域执行事务调用；普通前端既不能造 Author/Receiver，也不能写此映射。
    void installVerified(Target t,UUID image,String hash,long broker,String domainReceipt) {
        if (t==null || image==null || broker<1 || !hex(hash) || !hex(domainReceipt)
                || !TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw denied();
        var original=jdbc.queryForList("""
                SELECT i.image_uuid FROM marketing_private_image_import i JOIN marketing_hr_private_import_origin o ON o.image_uuid=i.image_uuid
                WHERE i.image_uuid=? AND i.owner_user_id=? AND i.content_hash=? AND o.original_author_id=i.owner_user_id
                  AND o.company_id=? AND o.original_store_id=? AND o.sanitized_digest=i.content_hash AND o.submitted_digest=i.request_hash FOR UPDATE
                """,String.class,image.toString(),t.source().outgoing(),hash,t.source().company(),t.originalStore());
        if (!original.equals(List.of(image.toString()))) throw denied();
        if (jdbc.update("""
                INSERT INTO marketing_hr_private_import_manager(image_uuid,case_ref,case_version,target_digest,domain_receipt,manager_user_id,manager_broker_id,
                    company_id,original_store,author_user_id,private_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """,image.toString(),t.source().caseRef().toString(),t.version(),t.binding(),domainReceipt,t.source().receiver(),broker,
                t.source().company(),t.originalStore(),t.source().outgoing(),hash)!=1) throw denied();
    }
    private static boolean hex(String h) { return h!=null && h.matches("[0-9a-f]{64}"); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
