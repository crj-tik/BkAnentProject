package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.config.ListingTransferReviewScopeProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class ListingTransferReviewQueueService {
    // 只认正式签约冻结的公司和仍匹配的原经办人、业主；不按当前组织关系猜补历史。
    private static final String BOUND_REGISTRATION = """
            FROM listing_signing_registration r
            JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
            JOIN listing_info l ON l.id=d.listing_id AND l.owner_user_id=r.actor_user_id
                AND l.owner_customer_id=d.seller_profile_id AND l.deleted=0
            """;
    private static final String APPROVED_SCOPE = BOUND_REGISTRATION + """
            JOIN listing_signing_primary_hold h ON h.listing_id=l.id AND h.signing_id=r.signing_id
                AND h.hold_id=r.initial_hold_id
            JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id
                AND a.hold_id=h.hold_id AND a.revision_after=r.registration_revision
            """;
    private static final String SAME_COMPANY_APPROVED = """
            WHERE r.registered_company_id=? AND r.actor_user_id<>? AND r.status='APPROVED' AND l.status='ON_SALE'
                AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination t
                    WHERE t.listing_id=l.id AND t.signing_id=r.signing_id)
            """ + ListingSigningCurrentVersionService.COLLABORATION_BUYER_EXCLUSION;
    private static final String PENDING = APPROVED_SCOPE + """
            JOIN listing_transfer_submission s ON s.listing_id=l.id AND s.signing_id=r.signing_id
                AND s.approval_id=a.approval_id AND s.hold_id=h.hold_id
                AND s.signing_revision=r.registration_revision AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
            """ + SAME_COMPANY_APPROVED + """
                AND NOT EXISTS (SELECT 1 FROM listing_transfer_submission newer
                    WHERE newer.signing_id=r.signing_id AND newer.evidence_revision>s.evidence_revision)
                AND NOT EXISTS (SELECT 1 FROM listing_transfer_return b WHERE b.submission_id=s.submission_id)
                AND NOT EXISTS (SELECT 1 FROM listing_transfer_completion c
                    WHERE c.listing_id=l.id AND c.signing_id=r.signing_id)
            """;

    private static final String PRIOR_REPORTER=" AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id";
    private static final String CONTINUATION_REPORTER="""
                  AND ((s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id) OR EXISTS (
                      SELECT 1 FROM listing_hr_transfer_continuation x JOIN listing_hr_transfer_handler y
                        ON y.signing_id=x.signing_id AND y.case_ref=x.case_ref AND y.version_no=x.version_no AND y.effect_id=x.effect_id
                       AND y.original_actor=r.actor_user_id AND y.original_broker=d.broker_id AND y.company_id=r.registered_company_id
                       AND y.next_actor=x.actual_actor AND y.next_broker=x.actual_broker
                      WHERE x.submission_id=s.submission_id AND x.signing_id=r.signing_id AND x.actual_actor=s.actor_user_id AND x.actual_broker=s.broker_id))
            """;
    private static final String CONTINUATION_PENDING=PENDING.replace(PRIOR_REPORTER,CONTINUATION_REPORTER) + """
              AND NOT EXISTS (SELECT 1 FROM listing_hr_transfer_handler m WHERE m.signing_id=r.signing_id AND m.listing_id=l.id AND m.next_actor=?)
            """;
    private static final String CURRENT_TRANSFER_CASES="""
            (SELECT signing_id,listing_id,case_ref,version_no,target_digest,effect_id,original_actor,original_broker,company_id,next_actor,next_broker
               FROM listing_hr_transfer_handler
             UNION ALL
             SELECT h.stable_id,h.listing_id,h.case_ref,h.version_no,h.target_digest,h.effect_id,h.original_actor,h.original_broker,b.company_id,h.next_actor,h.next_broker
               FROM listing_hr_successor_handler h JOIN listing_hr_transfer_handler b ON b.signing_id=h.stable_id AND b.listing_id=h.listing_id
              WHERE h.member_kind='RETURNED_TRANSFER')
            """;
    private static final String SUCCESSOR_PENDING=CONTINUATION_PENDING
            .replace("listing_hr_transfer_handler y",CURRENT_TRANSFER_CASES+" y")
            .replace("listing_hr_transfer_handler m",CURRENT_TRANSFER_CASES+" m");
    private static final String TERMINATED_SCOPE = BOUND_REGISTRATION + """
            JOIN listing_transfer_termination t ON t.listing_id=l.id AND t.signing_id=r.signing_id
                AND t.released_hold_id=r.initial_hold_id AND t.revision_after=r.registration_revision
                AND t.revision_after=t.revision_before+1
            JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id
                AND a.approval_id=t.approval_id AND a.hold_id=t.released_hold_id AND a.revision_after=t.revision_before
            WHERE r.registered_company_id=? AND r.actor_user_id<>? AND r.status='CANCELLED'
                AND NOT EXISTS (SELECT 1 FROM listing_transfer_completion c
                    WHERE c.listing_id=l.id AND c.signing_id=r.signing_id)
                AND NOT EXISTS (SELECT 1 FROM listing_signing_primary_hold h
                    WHERE h.listing_id=l.id AND h.signing_id=r.signing_id)
            """ + ListingSigningCurrentVersionService.COLLABORATION_BUYER_EXCLUSION;

    private final JdbcTemplate jdbc;
    private ListingHrUnsignedSigning hrUnsigned;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrUnsignedSigning(ListingHrUnsignedSigning actual){hrUnsigned=actual;}
    private ListingHrCollaborationBuyer hrBuyer;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCollaborationBuyer(ListingHrCollaborationBuyer candidate){hrBuyer=candidate;}
    private String firstHandoffScope(String sql){
        var first=hrUnsigned==null?sql:ListingHrUnsignedSigning.transferMaterialScope(sql);
        return hrBuyer==null?first:ListingHrCollaborationBuyer.reviewerScope(first);
    }
    private ListingHrReturnedTransfer hrReturned;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrReturnedTransfer(ListingHrReturnedTransfer actual) { hrReturned=actual; }
    private final ListingTransferReviewScopeProperties scope;

    public ListingTransferReviewQueueService(JdbcTemplate jdbc, ListingTransferReviewScopeProperties scope) {
        this.jdbc = jdbc;
        this.scope = scope;
    }

    Long queueCompany() {
        if (!AuthzRequestScope.hasOperation(ListingTransferCompletionService.READ)) return null;
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        return company != null && scope.getQueueCompanyIds().contains(company) ? company : null;
    }

    // 办结后仍核对原批准范围，不能用已经出队的待审条件拒绝原回执。
    boolean canReviewApproved(long listing, UUID signing) {
        if (hrReturned!=null) hrReturned.excludeActualReviewer(listing,signing.toString(),AuthzRequestScope.actorId());
        return inCompanyScope(APPROVED_SCOPE + SAME_COMPANY_APPROVED, listing, signing);
    }

    // 终止回放核原批准、原主位和原操作人，不依赖也不触碰后来签约的主位。
    boolean canReplayTermination(long listing, UUID signing) {
        Long company = queueCompany();
        long actor = AuthzRequestScope.actorId();
        return company != null && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + firstHandoffScope(TERMINATED_SCOPE)
                + " AND l.id=? AND r.signing_id=? AND t.actor_user_id=?)",
                Boolean.class, company, actor, actor, listing, signing.toString(), actor));
    }

    // 原交易历史脱离活动主位，但必须绑定原公司、原批准及独立专项审核范围。
    String completedMaterialSource(String sql){
        if(hrReturned!=null){
            sql=sql.replace(PRIOR_REPORTER,CONTINUATION_REPORTER);
            if(hrReturned.successorEnabled())sql=sql.replace("listing_hr_transfer_handler y",CURRENT_TRANSFER_CASES+" y");
        }
        return firstHandoffScope(sql);
    }
    void excludeActualReviewer(long listing,UUID signing){
        if(hrReturned!=null)hrReturned.excludeActualReviewer(listing,signing.toString(),AuthzRequestScope.actorId());
    }
    boolean canReadHistory(long listing,UUID signing){
        if(hrReturned!=null)hrReturned.excludeActualReviewer(listing,signing.toString(),AuthzRequestScope.actorId());
        return inCompanyScope(BOUND_REGISTRATION+"""
                WHERE r.registered_company_id=? AND r.actor_user_id<>?
                  AND EXISTS (SELECT 1 FROM listing_signing_approval a WHERE a.listing_id=l.id AND a.signing_id=r.signing_id AND a.hold_id=r.initial_hold_id)
                """+ListingSigningCurrentVersionService.COLLABORATION_BUYER_EXCLUSION,listing,signing);
    }

    boolean canReadPending(long listing, UUID signing) {
        if (hrReturned==null) return inCompanyScope(PENDING, listing, signing);
        var company=queueCompany(); long actor=AuthzRequestScope.actorId();
        hrReturned.excludeActualReviewer(listing,signing.toString(),actor);
        return company!=null && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 "+firstHandoffScope(hrReturned.successorEnabled()?SUCCESSOR_PENDING:CONTINUATION_PENDING)
                +" AND l.id=? AND r.signing_id=?)",Boolean.class,company,actor,actor,actor,listing,signing.toString()));
    }

    private boolean inCompanyScope(String fromAndWhere, long listing, UUID signing) {
        Long company = queueCompany();
        return company != null && Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + firstHandoffScope(fromAndWhere)
                + " AND l.id=? AND r.signing_id=?)", Boolean.class, company, AuthzRequestScope.actorId(), AuthzRequestScope.actorId(), listing, signing.toString()));
    }

    public Page list(UUID after, int limit) {
        Long company = queueCompany();
        if (company == null) throw denied();
        if (limit < 1 || limit > 50) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        long actor = AuthzRequestScope.actorId();
        boolean hr=hrReturned!=null;
        String filtered=firstHandoffScope(hr?(hrReturned.successorEnabled()?SUCCESSOR_PENDING:CONTINUATION_PENDING):PENDING);
        var args = new ArrayList<Object>(List.of(company, actor, actor));
        if (hr) args.add(actor);
        String seek = "";
        if (after != null) {
            // 游标也要在本公司当前待审范围内；材料出队后请从首页刷新。
            var anchorArgs=new ArrayList<Object>(args); anchorArgs.add(after.toString());
            var anchor = jdbc.query("SELECT s.submitted_ms " + filtered + " AND s.submission_id=?",
                    (r, n) -> r.getLong(1), anchorArgs.toArray());
            if (anchor.size() != 1) throw denied();
            seek = " AND (s.submitted_ms>? OR (s.submitted_ms=? AND s.submission_id>?))";
            args.addAll(List.of(anchor.get(0), anchor.get(0), after.toString()));
        }
        args.add(limit + 1);
        // 列表只返回定位与版本；退回件、旧版和已办结件不在待审队列。
        var rows = jdbc.query("SELECT l.id,r.signing_id,s.submission_id,s.evidence_revision,s.submitted_ms "
                + filtered + seek + " ORDER BY s.submitted_ms,s.submission_id LIMIT ?", (r, n) -> new Item(
                r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), Instant.ofEpochMilli(r.getLong(5))), args.toArray());
        if (!company.equals(queueCompany())) throw denied();
        var items = List.copyOf(rows.subList(0, Math.min(rows.size(), limit)));
        return new Page(items, rows.size() > limit ? items.get(items.size() - 1).submissionId() : null);
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    public record Item(long listingId, String signingId, String submissionId, long evidenceRevision, Instant submittedAt) { }
    public record Page(List<Item> items, String nextAfter) { }
}
