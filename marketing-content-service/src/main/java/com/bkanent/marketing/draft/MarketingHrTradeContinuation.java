package com.bkanent.marketing.draft;

import com.bkanent.common.authz.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 在既有 POST 中明确另存同案新人的私稿；不复制旧稿正文/素材或继承旧审核。 */
public final class MarketingHrTradeContinuation {
    public record Request(UUID caseRef,long caseVersion,String manifestDigest,String originalDraft,long originalRevision,String originalContentDigest) {
        public Request {
            if(caseRef==null || caseVersion<=0 || originalDraft==null || !originalDraft.matches("mtd-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                    || originalRevision<=0 || !hex(manifestDigest) || !hex(originalContentDigest)) throw invalid();
        }
    }
    record Scope(UUID ref,long version,String manifest,String target,long company,long store,long broker,String receipt,long outgoing,String sourceSystem,
                 String sourceId,String use,String original,long originalRevision,String digest,String listingVersion,String basis) { }
    @FunctionalInterface public interface CompletedSource {
        com.bkanent.common.listing.ListingMarketingCandidatePage.Item read(UUID ref,long version,String target,long actor,long company,
            long store,long broker,long listing,long listingVersion,String basis);
    }
    private final CompletedSource completedSource;
    private com.bkanent.marketing.handoff.MarketingHrSuccessorMember successor;
    public void bindSuccessor(com.bkanent.marketing.handoff.MarketingHrSuccessorMember s){this.successor=Objects.requireNonNull(s);}
    private final JdbcTemplate jdbc;
    private final MarketingHrPrivateImportManager.CompletedEffect complete;
    public MarketingHrTradeContinuation(JdbcTemplate jdbc,MarketingHrPrivateImportManager.CompletedEffect complete) {
        this(jdbc,complete,null);
    }
    public MarketingHrTradeContinuation(JdbcTemplate jdbc,MarketingHrPrivateImportManager.CompletedEffect complete,CompletedSource source) {
        this.jdbc=Objects.requireNonNull(jdbc);this.complete=Objects.requireNonNull(complete);this.completedSource=source;
    }
    com.bkanent.common.listing.ListingMarketingCandidatePage.Item readCompletedSource(Scope s,long actor,
            com.bkanent.common.listing.ListingMarketingCandidateCheckInput request,
            java.util.function.Function<com.bkanent.common.listing.ListingMarketingCandidateCheckInput,
                com.bkanent.common.listing.ListingMarketingCandidatePage.Item> ordinary){
        if(completedSource==null||!"COMPLETED_CASE".equals(s.use()))return ordinary.apply(request);
        if(!s.listingVersion().equals(request.expectedListingVersion())||!s.basis().equals(request.expectedBasisRef())
                ||!s.listingVersion().matches("listing-v(?:0|[1-9][0-9]{0,18})")||!s.sourceId().matches("[1-9][0-9]{0,18}"))throw denied();
        try{
            return completedSource.read(s.ref(),s.version(),s.target(),actor,s.company(),s.store(),s.broker(),
                    Long.parseLong(s.sourceId()),Long.parseLong(s.listingVersion().substring("listing-v".length())),s.basis());
        }catch(NumberFormatException malformed){throw denied();}
    }
    Scope precheck(TradeMarketingDraftService.SaveRequest input,long actor) {
        var r=input.handoff();
        if (input.draftId()!=null || input.expectedRevision()==null || input.expectedRevision()!=0 || input.candidate()==null) throw invalid();
        requireOriginalRoute();
        var scope=load(r,actor,false);
        complete.require(scope.ref(),scope.version(),scope.target(),scope.receipt());
        if (!scope.sourceSystem().equals(input.candidate().listingRef().sourceSystem()) || !scope.sourceId().equals(input.candidate().listingRef().sourceId())
                || !scope.use().equals(input.candidate().marketingUse())) throw denied();
        return scope;
    }
    void recheckInWrite(TradeMarketingDraftService.SaveRequest i,long actor,Scope before) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw denied();
        requireOriginalRoute();
        if (!before.equals(load(i.handoff(),actor,true))) throw conflict();
    }
    // 同一旧稿准备之后不要让原作者的普通另改或送审静默跨过本次整案，仍可查历史。
    void requireOriginalEditable(String draft) {
        if (draft==null) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
        var active=jdbc.queryForList("SELECT case_ref FROM marketing_hr_trade_draft_handler WHERE old_draft_id=? LIMIT 1 FOR UPDATE",String.class,draft);
        if (!active.isEmpty()) throw conflict();
    }
    void record(Scope from,String newId,long actor,byte[] requestHash) {
        if (jdbc.update("""
                INSERT INTO marketing_hr_trade_draft_continuation(old_draft_id,old_revision,case_ref,case_version,successor_draft_id,successor_revision,actor_id,request_hash)
                VALUES(?,?,?,?,?,1,?,?)
                """,from.original(),from.originalRevision(),from.ref().toString(),from.version(),newId,actor,requestHash)!=1) throw conflict();
    }
    private Scope load(Request q,long actor,boolean lock) {
        if (q==null) throw denied();
        var a=AuthzRequestScope.requireCurrent(); var c=a.context();
        if (actor!=AuthzRequestScope.actorId() || c.companyId()==null || c.orgStoreId()==null || c.businessIdentities().get("BROKER")==null
                || !com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(a)) throw denied();
        if(successor!=null){
            var base=successor.tradeBase(q.originalDraft());
            if(base!=null){
                var head=successor.current(base);
                if(!head.ref().equals(q.caseRef())||head.version()!=q.caseVersion()||head.holder()!=actor||head.company()!=c.companyId()
                   ||head.store()!=c.orgStoreId()||head.broker()!=c.businessIdentities().get("BROKER"))throw denied();
                if(head.generation()>1){
                    var receipt=new com.bkanent.marketing.handoff.MarketingHrMixedReceipt(jdbc).tradeAggregate(head.ref(),head.version(),head.target(),head.id(),head.local());
                    var joined=jdbc.query("""
                         SELECT r.source_system,r.source_id,r.marketing_use,r.content_digest,r.listing_version,r.basis_ref
                          FROM marketing_hr_trade_draft_store_origin o JOIN marketing_trade_draft d ON d.draft_id=o.draft_id AND d.actor_user_id=o.author_user_id
                               AND d.current_revision=o.revision_no
                          JOIN marketing_trade_draft_revision r ON r.draft_id=o.draft_id AND r.revision=o.revision_no
                               AND r.actor_user_id=o.author_user_id AND r.content_digest=o.content_digest
                          JOIN marketing_hr_case_version k ON k.case_ref=? AND k.version_no=? AND k.manifest_digest=? AND k.original_store_id=o.store_id AND k.phase='COMPLETE'
                          WHERE o.draft_id=? AND o.revision_no=? AND o.company_id=? AND o.store_id=? AND o.author_user_id=?
                            AND NOT EXISTS(SELECT 1 FROM marketing_trade_draft_review w WHERE w.draft_id=r.draft_id AND w.revision=r.revision)
                            AND NOT EXISTS(SELECT 1 FROM marketing_trade_image_review_packet w WHERE w.draft_id=r.draft_id AND w.revision=r.revision)
                            AND NOT EXISTS(SELECT 1 FROM marketing_trade_image_candidate w WHERE w.draft_id=r.draft_id AND w.revision=r.revision)
                          """+(lock?" FOR UPDATE":""),(r,n)->new Scope(q.caseRef(),q.caseVersion(),q.manifestDigest(),head.target(),head.company(),head.store(),
                            head.broker(),receipt,head.author(),r.getString(1),r.getString(2),r.getString(3),q.originalDraft(),q.originalRevision(),
                            HexFormat.of().formatHex(r.getBytes(4)),r.getString(5),r.getString(6)),q.caseRef().toString(),q.caseVersion(),q.manifestDigest(),
                            q.originalDraft(),q.originalRevision(),head.company(),head.store(),head.author());
                    if(joined.size()!=1||!joined.get(0).digest().equals(q.originalContentDigest())||!head.evidence().equals(q.originalContentDigest()))throw denied();
                    if(lock&&!head.equals(successor.current(base)))throw conflict();
                    return joined.get(0);
                }
            }
        }
        var rows=jdbc.query("""
                SELECT h.manifest_digest,h.target_digest,h.company_id,h.original_store,h.receiver_broker_id,h.domain_receipt,h.outgoing_user_id,
                    r.source_system,r.source_id,r.marketing_use,r.content_digest,r.listing_version,r.basis_ref
                FROM marketing_hr_trade_draft_handler h
                JOIN marketing_hr_trade_draft_store_origin o ON o.draft_id=h.old_draft_id AND o.revision_no=h.old_revision
                  AND o.author_user_id=h.outgoing_user_id AND o.company_id=h.company_id AND o.store_id=h.original_store
                JOIN marketing_trade_draft d ON d.draft_id=o.draft_id AND d.actor_user_id=o.author_user_id AND d.current_revision=o.revision_no
                JOIN marketing_trade_draft_revision r ON r.draft_id=o.draft_id AND r.revision=o.revision_no
                  AND r.actor_user_id=o.author_user_id AND r.content_digest=o.content_digest
                JOIN marketing_hr_case_version k ON k.case_ref=h.case_ref AND k.version_no=h.case_version
                  AND k.manifest_digest=h.manifest_digest AND k.original_store_id=h.original_store AND k.phase='COMPLETE'
                WHERE h.old_draft_id=? AND h.old_revision=? AND h.case_ref=? AND h.case_version=? AND h.manifest_digest=?
                 AND h.receiver_user_id=? AND h.receiver_broker_id=? AND h.company_id=? AND h.original_store=?
                 AND NOT EXISTS (SELECT 1 FROM marketing_trade_draft_review w WHERE w.draft_id=r.draft_id AND w.revision=r.revision)
                 AND NOT EXISTS (SELECT 1 FROM marketing_trade_image_review_packet w WHERE w.draft_id=r.draft_id AND w.revision=r.revision)
                 AND NOT EXISTS (SELECT 1 FROM marketing_trade_image_candidate w WHERE w.draft_id=r.draft_id AND w.revision=r.revision)
                """+(lock?" FOR UPDATE":""),(r,n)->{
            var bytes=r.getBytes(11); if (bytes==null || bytes.length!=32) throw denied();
            return new Scope(q.caseRef(),q.caseVersion(),r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getString(6),r.getLong(7),
                    r.getString(8),r.getString(9),r.getString(10),q.originalDraft(),q.originalRevision(),HexFormat.of().formatHex(bytes),r.getString(12),r.getString(13));
        },q.originalDraft(),q.originalRevision(),q.caseRef().toString(),q.caseVersion(),q.manifestDigest(),actor,c.businessIdentities().get("BROKER"),c.companyId(),c.orgStoreId());
        if (rows.size()!=1 || !rows.get(0).digest().equals(q.originalContentDigest())) throw denied();
        return rows.get(0);
    }
    private static void requireOriginalRoute() {
        var p=AuthzRequestScope.requireOriginalIngress().binding();
        if (!"gateway".equals(p.callerService()) || !"marketing-content-service".equals(p.audience()) || !"POST".equals(p.method())
                || !MarketingHrTradeDraftOrigin.SAVE_PATH.equals(p.originalPath()) || !MarketingHrTradeDraftOrigin.SAVE_PATH.equals(p.targetPath()) || !p.query().isEmpty()) throw denied();
    }
    private static boolean hex(String s) { return s!=null && s.matches("[0-9a-f]{64}"); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
