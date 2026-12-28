package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;

/** 仅识别已被真实成交消费的旧操作；不产生历史成交、营销或原件的访问权。 */
final class ListingCommissionClosedOrigins {
    record Handled(long listing,String signing,String completion,String draft,String collaboration,List<String> submissions,String firstApplication,boolean voided){}
    record Source(long listing,String signing,String completion,String draft,String collaboration,String approval,String hold,
                  long signingRevision,long evidenceRevision,long sourceListingVersion,long owner,long ownerBroker,String lastSubmission,boolean voided){}
    static List<Handled> read(JdbcTemplate jdbc,Target target,ListingHrRegisteredProperty property){
        long actor=target.source().outgoing(),company=target.source().company();
        var rows=HrHandoffJdbcPages.query(jdbc,"""
             SELECT c.listing_id,c.signing_id,c.completion_id,d.draft_id,cr.collaboration_id,c.approval_id,c.hold_id,
                    c.signing_revision,c.evidence_revision,d.listing_version,l.owner_user_id,l.broker_id,c.submission_id,CASE WHEN vfx.confirmation_id IS NULL THEN 0 ELSE 1 END
             FROM listing_commission_generation g JOIN listing_transfer_completion c
                  ON c.completion_id=g.completion_id AND c.listing_id=g.listing_id AND c.signing_id=g.signing_id
             JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.hold_id
             JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=c.listing_id
             JOIN listing_info l ON l.id=c.listing_id AND l.deleted=0 AND l.version>=d.listing_version
             LEFT JOIN listing_signing_primary_hold h ON h.listing_id=c.listing_id AND h.signing_id=c.signing_id AND h.hold_id=c.hold_id
             LEFT JOIN listing_transfer_void_confirmation vf ON vf.completion_id=c.completion_id
             LEFT JOIN listing_transfer_void_effect vfx ON vfx.confirmation_id=vf.confirmation_id AND vfx.completion_id=c.completion_id
                AND vfx.listing_id=c.listing_id AND vfx.signing_id=c.signing_id AND vfx.approval_id=c.approval_id
                AND vfx.released_hold_id=c.hold_id AND vfx.revision_before=c.signing_revision AND vfx.revision_after=r.registration_revision
                AND vfx.revision_after=vfx.revision_before+1 AND vfx.listing_version_after=vfx.listing_version_before+1
                AND vfx.listing_version_before>=d.listing_version AND vfx.listing_version_after<=l.version AND vfx.effected_ms=vf.confirmed_ms
             JOIN listing_signing_approval a ON a.approval_id=c.approval_id AND a.hold_id=c.hold_id AND a.signing_id=c.signing_id
                AND a.listing_id=c.listing_id AND a.revision_after=c.signing_revision AND a.actor_user_id<>r.actor_user_id
             JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.signing_id=c.signing_id AND s.listing_id=c.listing_id
                AND s.evidence_revision=c.evidence_revision AND s.signing_revision=c.signing_revision AND s.approval_id=c.approval_id
                AND s.hold_id=c.hold_id AND s.content_digest=c.content_digest AND s.reported_transfer_ms=c.transferred_ms
             LEFT JOIN listing_signing_collaboration_registration cr ON cr.signing_id=c.signing_id
             WHERE g.outcome='GENERATED' AND r.registered_company_id=? AND c.actor_user_id<>s.actor_user_id
               AND ((r.status='APPROVED' AND r.registration_revision=c.signing_revision AND h.hold_id IS NOT NULL AND vf.confirmation_id IS NULL)
                 OR (r.status='CANCELLED' AND h.hold_id IS NULL AND vfx.confirmation_id IS NOT NULL))
               AND (vfx.confirmation_id IS NOT NULL OR cr.collaboration_id IS NOT NULL OR a.facts_revision>1 OR c.evidence_revision>1 OR EXISTS(SELECT 1 FROM listing_hr_commission_origin_handler oh JOIN listing_commission_side fh ON fh.commission_id=oh.commission_id WHERE fh.signing_id=c.signing_id))
               AND (l.owner_user_id=? OR EXISTS(SELECT 1 FROM listing_commission_side x WHERE x.signing_id=c.signing_id AND x.actor_user_id=?) OR EXISTS(SELECT 1 FROM listing_hr_commission_origin_handler ih JOIN listing_commission_side ix ON ix.commission_id=ih.commission_id WHERE ix.signing_id=c.signing_id AND ih.next_actor=?))
               AND NOT EXISTS(SELECT 1 FROM listing_transfer_termination z WHERE z.signing_id=c.signing_id)
               AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation z WHERE z.signing_id=c.signing_id)
               AND NOT EXISTS(SELECT 1 FROM listing_transfer_return z WHERE z.submission_id=c.submission_id)
             ORDER BY c.completion_id /* HR_PAGE */
             """,(r,n)->new Source(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),
                r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getLong(12),r.getString(13),r.getInt(14)==1),company,actor,actor,actor);
        var out=new ArrayList<Handled>();
        for(var src:rows){
            if(src.voided()&&!ListingCommissionService.completionVoided(jdbc,src.completion()))throw unknown();
            var terms=new ListingCommissionTerms(jdbc).forCompletion(src.listing(),src.signing(),src.approval(),src.hold(),src.signingRevision()).orElseThrow(ListingCommissionClosedOrigins::unknown);
            var sides=jdbc.query("""
                SELECT fee_side,actor_user_id,broker_id,store_org_id,data_hash,commission_id FROM listing_commission_side
                 WHERE signing_id=? AND listing_id=? AND completion_id=? AND company_id=? AND terms_version=? AND terms_hash=?
                """,(r,n)->{var buyer="BUYER".equals(r.getString(1));
                    if(!(buyer||"SELLER".equals(r.getString(1)))||r.getLong(2)!=(buyer?terms.buyerActor():terms.sellerActor())
                      ||r.getLong(3)!=(buyer?terms.buyerBroker():terms.sellerBroker())||r.getLong(4)!=(buyer?terms.buyerStoreOrg():terms.sellerStoreOrg())
                      ||!ListingHrEffectMembership.hash(r.getString(5)))throw unknown();
                    var t=ListingCommissionService.verifyHandoffTarget(jdbc,UUID.fromString(r.getString(6)));
                    if(!t.commissionDataHash().equals(r.getString(5)))throw unknown();
                    return r.getString(1);},src.signing(),src.listing(),src.completion(),company,terms.termsVersion(),terms.termsHash());
            if(sides.size()!=2 || !new HashSet<>(sides).equals(Set.of("BUYER","SELLER")))throw unknown();
            var materials=jdbc.query("""
                 SELECT s.submission_id,s.evidence_revision,CASE WHEN EXISTS(SELECT 1 FROM listing_transfer_return b WHERE
                    b.signing_id=s.signing_id AND b.submission_id=s.submission_id AND b.evidence_revision=s.evidence_revision
                    AND b.actor_user_id<>s.actor_user_id) THEN 1 ELSE 0 END
                 FROM listing_transfer_submission s WHERE s.signing_id=? AND s.listing_id=? AND s.hold_id=? AND s.approval_id=?
                    AND s.signing_revision=? ORDER BY s.evidence_revision
                 """,(r,n)->{
                    long revision=r.getLong(2);
                    if(revision!=n+1L||revision>src.evidenceRevision()||
                      (revision==src.evidenceRevision()?!src.lastSubmission().equals(r.getString(1))||r.getInt(3)!=0:r.getInt(3)!=1))
                        throw unknown();
                    return r.getString(1);},src.signing(),src.listing(),src.hold(),src.approval(),src.signingRevision());
            if(materials.size()!=src.evidenceRevision())throw unknown();
            String application=null;
            if(src.owner()==actor){
                if(property==null&&!src.voided())throw unknown();
                // 已作废只排除该笔签约等旧操作，不推断新的房源首审已完成。
                if(property!=null&&!src.voided())application=property.completedOriginalFirst(target,src.listing(),src.sourceListingVersion(),src.ownerBroker(),actor).get(0);
            }
            out.add(new Handled(src.listing(),src.signing(),src.completion(),src.draft(),src.collaboration(),List.copyOf(materials),application,src.voided()));
        }
        return List.copyOf(out);
    }
    private static AuthzException unknown(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
