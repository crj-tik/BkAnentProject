package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.interview.OwnerTradeInterview;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** 原交易曾成功事实：与本人原过户历史同一权限围栏，不把当前挂牌/签约/预约认成成交。 */
@Service
public class ListingOwnerTradeInterviewSource {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ListingTransferEvidenceService evidence;
    private final ListingTransferReviewQueueService queue;
    public ListingOwnerTradeInterviewSource(JdbcTemplate jdbc,PlatformTransactionManager manager,
                                           ListingTransferEvidenceService evidence,ListingTransferReviewQueueService queue){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.evidence=evidence;this.queue=queue;
    }
    public OwnerTradeInterview.Facts read(OwnerTradeInterview.TradeRequest request){
        AuthzRequestScope.requireOperation(request.purpose().operation());
        AuthzRequestScope.requireOperation(OwnerTradeInterview.MATERIAL);
        AuthzRequestScope.requireOperation(OwnerTradeInterview.CUSTOMER_READ);
        var company=AuthzRequestScope.requireCurrent().context().companyId();
        if(company==null||company<=0)throw denied();
        return Objects.requireNonNull(tx.execute(t->{
            evidence.requireOwnHistory(request.listingId(),request.signingId());
            String id=request.signingId().toString();
            var rows=jdbc.query(queue.completedMaterialSource("""
                SELECT d.seller_profile_id,
                   CASE WHEN a.facts_revision=1 THEN r.seller_attestation_id ELSE sr.seller_attestation_id END,
                   CASE WHEN a.facts_revision=1 THEN r.seller_identity_revision ELSE sr.seller_identity_revision END,
                   c.confirmed_ms,c.content_digest,f.confirmation_id,f.confirmed_ms
                FROM listing_transfer_completion c
                JOIN listing_signing_registration r ON r.signing_id=c.signing_id AND r.initial_hold_id=c.hold_id
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=c.listing_id AND d.actor_user_id=r.actor_user_id
                JOIN listing_info l ON l.id=c.listing_id AND l.deleted=0 AND l.owner_customer_id=d.seller_profile_id
                JOIN listing_signing_approval a ON a.approval_id=c.approval_id AND a.listing_id=c.listing_id
                    AND a.signing_id=c.signing_id AND a.hold_id=c.hold_id AND a.revision_after=c.signing_revision
                LEFT JOIN listing_signing_revision sr ON sr.signing_id=r.signing_id AND sr.listing_id=l.id AND sr.hold_id=c.hold_id
                    AND sr.revision_after=a.facts_revision AND sr.action='RESUBMIT'
                JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.listing_id=c.listing_id
                    AND s.signing_id=c.signing_id AND s.approval_id=c.approval_id AND s.hold_id=c.hold_id
                    AND s.signing_revision=c.signing_revision AND s.evidence_revision=c.evidence_revision
                    AND s.content_digest=c.content_digest AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
                    AND s.reported_transfer_ms=c.transferred_ms
                LEFT JOIN listing_transfer_void_confirmation f ON f.completion_id=c.completion_id
                    AND f.proposer_user_id<>f.reviewer_user_id AND f.confirmed_ms>=c.confirmed_ms
                WHERE c.listing_id=? AND c.signing_id=? AND c.completion_id=? AND r.registered_company_id=?
                  AND c.signing_revision>0 AND c.evidence_revision>0 AND c.transferred_ms>0
                  AND c.confirmed_ms>=s.submitted_ms AND c.confirmed_ms>=c.transferred_ms
                  AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission newer WHERE newer.signing_id=c.signing_id AND newer.evidence_revision>c.evidence_revision)
                  AND NOT EXISTS(SELECT 1 FROM listing_transfer_return v WHERE v.submission_id=c.submission_id)
                  AND NOT EXISTS(SELECT 1 FROM listing_transfer_termination v WHERE v.signing_id=c.signing_id AND v.approval_id=c.approval_id AND v.released_hold_id=c.hold_id)
                  AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation v WHERE v.signing_id=c.signing_id AND v.released_hold_id=c.hold_id)
                  AND (f.confirmation_id IS NOT NULL OR (r.status='APPROVED' AND r.registration_revision=c.signing_revision
                     AND l.status IN ('ON_SALE','SOLD') AND EXISTS(SELECT 1 FROM listing_signing_primary_hold h
                       WHERE h.listing_id=l.id AND h.signing_id=c.signing_id AND h.hold_id=c.hold_id)))
                """),(r,n)->{
                    long seller=r.getLong(1);String attestation=r.getString(2);var revision=r.getObject(3,Long.class);
                    if(attestation==null||revision==null||revision<0||r.getBytes(5)==null)throw denied();
                    long completed=r.getLong(4);var voidId=r.getString(6)==null?null:UUID.fromString(r.getString(6));
                    Long voided=r.getObject(7,Long.class);
                    return new OwnerTradeInterview.Facts(request.listingId(),request.signingId(),request.completionId(),seller,attestation,revision,
                            company,completed,voidId,voided,OwnerTradeInterview.sourceRef(request.listingId(),request.signingId(),request.completionId(),seller,
                            attestation,revision,company,completed,HexFormat.of().formatHex(r.getBytes(5)),voidId,voided),
                            voidId==null?OwnerTradeInterview.Outcome.SUCCESS:OwnerTradeInterview.Outcome.FAILURE);
                },request.listingId(),id,request.completionId().toString(),company);
            if(rows.size()!=1)throw denied();
            AuthzRequestScope.requireOperation(request.purpose().operation());
            return rows.get(0);
        }));
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
