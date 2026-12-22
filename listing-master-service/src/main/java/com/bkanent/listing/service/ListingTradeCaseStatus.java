package com.bkanent.listing.service;

import com.bkanent.common.listing.ListingCompletedTransferBasis;
import com.bkanent.common.rag.ListingTradeCaseStatusCheck;
import com.bkanent.common.rag.ListingTradeCaseStatusCheck.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
// 只读来源与作废写开关、营销展示开关相互独立；缺少受管原表时不能通过核验。
public class ListingTradeCaseStatus {
    private final JdbcTemplate jdbc;
    private final ListingSigningCurrentVersionService listings;
    private final TransactionTemplate tx;
    public ListingTradeCaseStatus(JdbcTemplate jdbc,ListingSigningCurrentVersionService listings,PlatformTransactionManager manager){
        this.jdbc=jdbc;this.listings=listings;this.tx=new TransactionTemplate(manager);
    }
    private record Original(String id,long transferred,long version,String listingStatus,boolean active,String voidId,long voidMs){}

    public Status exact(ListingTradeCaseStatusCheck q) {
        return tx.execute(s->{
            // 和真实独审互斥。仅此处对“能否开始使用”作出即时判断；已提交原件仍可读。
            listings.lockListing(q.listing());
            var rows=jdbc.query("""
                SELECT c.completion_id,c.transferred_ms,l.version,l.status,
                  l.deleted=0 AND r.status='APPROVED'
                    AND (l.owner_user_id=r.actor_user_id OR (l.owner_user_id IS NULL AND l.broker_id=d.broker_id))
                    AND d.seller_profile_id=l.owner_customer_id AND d.actor_user_id=r.actor_user_id
                    AND r.registration_revision=c.signing_revision
                    AND EXISTS(SELECT 1 FROM listing_signing_primary_hold h WHERE h.hold_id=c.hold_id AND h.listing_id=l.id AND h.signing_id=c.signing_id)
                    AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission n WHERE n.signing_id=c.signing_id AND n.evidence_revision>c.evidence_revision),
                  z.confirmation_id,z.confirmed_ms
                  FROM listing_transfer_completion c JOIN listing_info l ON l.id=c.listing_id
                  JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.hold_id
                  JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=c.listing_id AND d.actor_user_id=r.actor_user_id
                  JOIN listing_signing_approval a ON a.approval_id=c.approval_id AND a.listing_id=c.listing_id
                    AND a.signing_id=c.signing_id AND a.hold_id=c.hold_id AND a.revision_after=c.signing_revision
                  JOIN listing_transfer_submission t ON t.submission_id=c.submission_id AND t.listing_id=c.listing_id
                    AND t.approval_id=c.approval_id AND t.signing_id=c.signing_id AND t.hold_id=c.hold_id
                    AND t.signing_revision=c.signing_revision AND t.evidence_revision=c.evidence_revision
                    AND t.content_digest=c.content_digest AND t.actor_user_id=r.actor_user_id AND t.broker_id=d.broker_id
                    AND t.reported_transfer_ms=c.transferred_ms
                  LEFT JOIN listing_transfer_void_confirmation z ON z.completion_id=c.completion_id
                  WHERE c.listing_id=? AND r.registered_company_id=? AND r.actor_user_id=?
                    AND c.transferred_ms>0 AND c.confirmed_ms>=c.transferred_ms AND c.confirmed_ms>=t.submitted_ms
                    AND NOT EXISTS(SELECT 1 FROM listing_transfer_return n WHERE n.submission_id=c.submission_id)
                    AND NOT EXISTS(SELECT 1 FROM listing_transfer_termination n WHERE n.signing_id=c.signing_id AND n.released_hold_id=c.hold_id)
                    AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation n WHERE n.signing_id=c.signing_id AND n.released_hold_id=c.hold_id)
                """,(r,n)->new Original(r.getString(1),r.getLong(2),r.getLong(3),r.getString(4),
                        r.getBoolean(5),r.getString(6),r.getLong(7)),q.listing(),q.company(),q.author()).stream()
                    .filter(o->q.basisRef().equals(ListingCompletedTransferBasis.of(q.listing(),q.listingVersion(),o.id(),o.transferred())))
                    .toList();
            if(rows.size()!=1)return new Status("UNKNOWN",null,0);
            var o=rows.get(0);
            if(o.voidId()!=null)return new Status("VOID",o.voidId(),o.voidMs());
            return o.active()&&o.version()==q.listingVersion()&&("SOLD".equals(o.listingStatus())||"ON_SALE".equals(o.listingStatus()))
                    ?new Status("ACTIVE",null,System.currentTimeMillis()):new Status("UNKNOWN",null,0);
        });
    }
}
