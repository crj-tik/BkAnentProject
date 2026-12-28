package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.listing.config.ListingTransferReviewScopeProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class ListingTransferCompletionService {
    public static final String READ = "listing.transfer.evidence.review.read";
    public static final String CONFIRM = "listing.transfer.complete";
    public static final String RETURN = "listing.transfer.evidence.return";
    public static final String TERMINATE = "listing.transfer.terminate";
    private static final String COMPLETED = "TRANSFER_COMPLETED";
    private final JdbcTemplate jdbc;
    private ListingCommissionService commission;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindListingCommissionService(ListingCommissionService value){commission=value;}
    private ListingHrReturnedTransfer hrReturned;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrReturnedTransfer(ListingHrReturnedTransfer actual) { hrReturned=actual; }
    private final TransactionTemplate transaction;
    private final ListingSigningCurrentVersionService versions;
    private final ListingTransferEvidenceService evidence;
    private final ListingTransferReviewScopeProperties scope;
    private final ListingTransferReviewQueueService queue;

    public ListingTransferCompletionService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                            ListingSigningCurrentVersionService versions, ListingTransferEvidenceService evidence,
                                            ListingTransferReviewScopeProperties scope, ListingTransferReviewQueueService queue) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.versions = versions;
        this.evidence = evidence;
        this.scope = scope;
        this.queue = queue;
    }

    public ListingTransferEvidenceService.Current review(long listing, UUID signing) {
        AuthzRequestScope.requireOperation(READ);
        if (listing <= 0 || signing == null) throw invalid();
        if (!AuthzRequestScope.businessAdmin() && queue.queueCompany() == null) throw denied();
        return Objects.requireNonNull(transaction.execute(tx -> {
            // 新路径只读确切待审材料；锁内重新核对范围，不给确认、退回或终止权限。
            var owner = versions.lockListing(listing);
            boolean companyPending=queue.canReadPending(listing,signing);
            boolean companyTerminate=AuthzRequestScope.hasOperation(TERMINATE)&&scope.isTerminationEnabled()&&queue.canReviewApproved(listing,signing);
            boolean companyRead=companyPending||companyTerminate;
            if (!companyRead) authorizeLegacy(listing, signing, owner);
            var current = evidence.currentUnderListingLock(listing, signing.toString());
            if(companyRead && !companyPending && "CONFIRMED".equals(current.status()))throw denied();
            // 同一房源锁下的已审批主位与当前材料；显示提示并不授权后续命令。
            boolean canReturn = scope.isReturnEnabled() && AuthzRequestScope.hasOperation(RETURN)
                    && "SUBMITTED".equals(current.status()) && current.registrationRevision() > 0
                    && current.evidenceRevision() > 0 && uuid(current.approvalId()) && uuid(current.holdId())
                    && uuid(current.submissionId()) && current.contentDigest() != null
                    && current.contentDigest().matches("[a-f0-9]{64}")
                    // 旧逐笔管理员在读权限检查时已按原退回规则核过经办关系。
                    && (!companyRead || queue.canReviewApproved(listing, signing));
            boolean canConfirm=scope.isCompletionEnabled()&&AuthzRequestScope.hasOperation(CONFIRM)&&"SUBMITTED".equals(current.status())
                    &&(!companyRead||companyPending);
            boolean canTerminate=scope.isTerminationEnabled()&&AuthzRequestScope.hasOperation(TERMINATE)&&!"CONFIRMED".equals(current.status())
                    &&(!companyRead||companyTerminate);
            if(companyRead&&!companyPending&&!canTerminate)throw denied();
            return current.withReviewCapabilities(canReturn,canConfirm,canTerminate);
        }));
    }

    private void requireHistoricalReview(long listing,UUID signing){
        requireReviewAccess();
        if(listing<=0||signing==null)throw invalid();
        var owner=versions.lockListing(listing);
        if(!queue.canReadHistory(listing,signing))authorizeLegacy(listing,signing,owner);
    }
    public ListingTransferHistory.History history(long listing,UUID signing){
        return Objects.requireNonNull(transaction.execute(tx->{
            requireHistoricalReview(listing,signing);
            return new ListingTransferHistory(jdbc,new ListingTransferAttachments(jdbc)).read(listing,signing);
        }));
    }
    public ListingTransferAttachments.Original original(long listing,UUID signing,UUID submission,UUID attachment){
        return Objects.requireNonNull(transaction.execute(tx->{
            requireHistoricalReview(listing,signing);
            return new ListingTransferAttachments(jdbc).original(listing,signing.toString(),submission,attachment);
        }));
    }

    public Optional<Receipt> completion(long listing, UUID signing) {
        requireReviewAccess();
        if (listing <= 0 || signing == null) throw invalid();
        return Objects.requireNonNull(transaction.execute(tx -> {
            var owner = versions.lockListing(listing);
            boolean companyReview = queue.canReadHistory(listing,signing);
            if(!companyReview)authorizeLegacy(listing,signing,owner);
            var receipts = jdbc.query("""
                    SELECT completion_id,listing_id,signing_id,submission_id,evidence_revision,transferred_ms,confirmed_ms
                    FROM listing_transfer_completion WHERE listing_id=? AND signing_id=?
                    """, (r, n) -> new Receipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5),
                    Instant.ofEpochMilli(r.getLong(6)), Instant.ofEpochMilli(r.getLong(7)), COMPLETED),
                    listing, signing.toString());
            if (companyReview && !queue.canReadHistory(listing, signing)) throw denied();
            return receipts.stream().findFirst();
        }));
    }

    public Receipt confirm(long listing, UUID signing, Decision in) {
        authorizeCompletion();
        validate(listing, signing, in);
        String id = signing.toString();
        String reason = in.reason().strip();
        String approval = in.approvalId().toString();
        String hold = in.holdId().toString();
        String submission = in.submissionId().toString();
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n", "listing-transfer-complete:v1",
                Long.toString(listing), id, approval, hold, submission, in.registrationRevision().toString(),
                in.evidenceRevision().toString(), in.contentDigest(), reason).getBytes(StandardCharsets.UTF_8)));
        return Objects.requireNonNull(transaction.execute(tx -> {
            var owner = versions.lockListing(listing);
            authorizeCompletion();
            boolean companyReview=queue.canReviewApproved(listing,signing);
            boolean companyHistory=!companyReview&&queue.canReadHistory(listing,signing);
            if(!companyReview&&!companyHistory)authorizeLegacy(listing,signing,owner);
            long actor = AuthzRequestScope.actorId();
            // 先核当前范围再查旧回执；材料出队不影响有权的原请求重试。
            var previous = jdbc.query("""
                    SELECT completion_id,listing_id,signing_id,submission_id,evidence_revision,transferred_ms,confirmed_ms,request_hash
                    FROM listing_transfer_completion WHERE actor_user_id=? AND request_id=?
                    """, (r, n) -> {
                        if (!MessageDigest.isEqual(hash, r.getBytes(8))) throw conflict();
                        return new Receipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5),
                                Instant.ofEpochMilli(r.getLong(6)), Instant.ofEpochMilli(r.getLong(7)), COMPLETED);
                    }, actor, in.requestId());
            if (!previous.isEmpty()) {
                if ((companyReview||companyHistory) && !queue.canReadHistory(listing, signing)) throw denied();
                return previous.get(0);
            }
            if(companyHistory)throw conflict(); // 历史入口只能重放已写入的原决定，不可再次确认或退回。
            if(hrReturned!=null)hrReturned.requireIndependentMutationOpen(listing,id);
            // 新确认必须是同笔待审材料，批准、主位、版本和摘要逐项匹配。
            if (companyReview && !queue.canReadPending(listing, signing)) throw conflict();
            var current = evidence.currentUnderListingLock(listing, id);
            long now = System.currentTimeMillis();
            requirePending(current, in);
            if (current.reportedTransferredAt() == null || current.reportedTransferredAt().toEpochMilli() > now) throw conflict();
            var receipt = new Receipt(UUID.randomUUID().toString(), listing, id, submission, current.evidenceRevision(),
                    current.reportedTransferredAt(), Instant.ofEpochMilli(now), COMPLETED);
            try {
                jdbc.update("""
                        INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,
                          signing_revision,submission_id,evidence_revision,content_digest,actor_user_id,request_id,request_hash,
                          reason,transferred_ms,confirmed_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, receipt.completionId(), listing, id, approval, hold, current.registrationRevision(), submission,
                        current.evidenceRevision(), HexFormat.of().parseHex(current.contentDigest()), actor, in.requestId(), hash,
                        reason, current.reportedTransferredAt().toEpochMilli(), now);
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            if(waitlist==null)ListingSigningWaitlist.failIfDisabledWithActiveOrders(jdbc,listing);
            if(waitlist!=null)waitlist.sealCompleted(listing,UUID.fromString(receipt.completionId()));
            // 办结回执是成交事实，不改变签约批准、主位或挂牌状态。
            authorizeCompletion();
            authorizeApproved(listing, signing, owner);
            ListingTransferAuthorityHistory.record(jdbc,ListingTransferAuthorityHistory.Action.COMPLETE,receipt.completionId(),listing,id,now);
            // 实际办结事件同事务生成两侧账；重复旧回执不再生成，后续确认才进入业绩。
            if(commission!=null)commission.recordCompletion(listing,id,receipt.completionId());
            emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.TRANSFER_COMPLETED,id,receipt.completionId(),now);
            return receipt;
        }));
    }

    public ReturnReceipt returnEvidence(long listing, UUID signing, Decision in) {
        authorizeReturn();
        validate(listing, signing, in);
        String id = signing.toString();
        String reason = in.reason().strip();
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n", "listing-transfer-return:v1",
                Long.toString(listing), id, in.approvalId().toString(), in.holdId().toString(), in.submissionId().toString(),
                in.registrationRevision().toString(), in.evidenceRevision().toString(), in.contentDigest(), reason)
                .getBytes(StandardCharsets.UTF_8)));
        return Objects.requireNonNull(transaction.execute(tx -> {
            var owner = versions.lockListing(listing);
            authorizeReturn();
            boolean companyReview=queue.canReviewApproved(listing,signing);
            boolean companyHistory=!companyReview&&queue.canReadHistory(listing,signing);
            if(!companyReview&&!companyHistory)authorizeLegacy(listing,signing,owner);
            long actor = AuthzRequestScope.actorId();
            // 重试先核当前范围，仍有权时只返回原退回回执，不作用于后来补件。
            var previous = jdbc.query("""
                    SELECT return_id,listing_id,signing_id,submission_id,evidence_revision,actor_user_id,reason,returned_ms,request_hash
                    FROM listing_transfer_return WHERE actor_user_id=? AND request_id=?
                    """, (r, n) -> {
                        if (!MessageDigest.isEqual(hash, r.getBytes(9))) throw conflict();
                        return new ReturnReceipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5),
                                r.getLong(6), r.getString(7), Instant.ofEpochMilli(r.getLong(8)), "RETURNED");
                    }, actor, in.requestId());
            if (!previous.isEmpty()) {
                if ((companyReview||companyHistory) && !queue.canReadHistory(listing, signing)) throw denied();
                return previous.get(0);
            }
            if(companyHistory)throw conflict(); // 历史入口只能重放已写入的原决定，不可再次确认或退回。
            if(hrReturned!=null)hrReturned.requireIndependentMutationOpen(listing,id);
            // 退回只作用于当前待审材料，必须匹配该笔签约、主位、材料版本和摘要。
            if (companyReview && !queue.canReadPending(listing, signing)) throw conflict();
            var current = evidence.currentUnderListingLock(listing, id);
            requirePending(current, in);
            long now = System.currentTimeMillis();
            var receipt = new ReturnReceipt(UUID.randomUUID().toString(), listing, id, current.submissionId(),
                    current.evidenceRevision(), actor, reason, Instant.ofEpochMilli(now), "RETURNED");
            try {
                jdbc.update("""
                        INSERT INTO listing_transfer_return(return_id,listing_id,signing_id,submission_id,evidence_revision,
                            actor_user_id,request_id,request_hash,reason,returned_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?)
                        """, receipt.returnId(), listing, id, current.submissionId(), current.evidenceRevision(),
                        actor, in.requestId(), hash, reason, now);
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            // 只追加退回历史，保留签约主位；补件由原经办人提交并重新入队。
            authorizeReturn();
            authorizeApproved(listing, signing, owner);
            ListingTransferAuthorityHistory.record(jdbc,ListingTransferAuthorityHistory.Action.RETURN,receipt.returnId(),listing,id,now);
            return receipt;
        }));
    }

    public TerminationReceipt terminate(long listing, UUID signing, Termination in) {
        authorizeTermination();
        if (listing <= 0 || signing == null || in == null || in.approvalId() == null || in.holdId() == null
                || in.registrationRevision() == null || in.registrationRevision() <= 0
                || in.registrationRevision() == Long.MAX_VALUE || in.requestId() == null
                || !in.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                || in.reason() == null || in.reason().isBlank() || in.reason().length() > 600) throw invalid();
        String id = signing.toString();
        String approval = in.approvalId().toString();
        String hold = in.holdId().toString();
        String reason = in.reason().strip();
        long revision = in.registrationRevision();
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n", "listing-transfer-terminate:v1",
                Long.toString(listing), id, approval, hold, Long.toString(revision), reason).getBytes(StandardCharsets.UTF_8)));
        return Objects.requireNonNull(transaction.execute(tx -> {
            var owner = versions.lockListing(listing);
            authorizeTermination();
            boolean companyActive = queue.canReviewApproved(listing, signing);
            boolean companyReplay = !companyActive && queue.canReplayTermination(listing, signing);
            if (!companyActive && !companyReplay) authorizeLegacy(listing, signing, owner);
            long actor = AuthzRequestScope.actorId();
            // 当前归属和原决定范围通过后才查旧回执；历史入口只允许回读，不允许再次终止。
            var receipts = jdbc.query("""
                    SELECT termination_id,listing_id,signing_id,approval_id,released_hold_id,revision_after,
                           actor_user_id,reason,terminated_ms,request_hash
                    FROM listing_transfer_termination WHERE actor_user_id=? AND request_id=?
                    """, (r, n) -> {
                        if (!MessageDigest.isEqual(hash, r.getBytes(10))) throw conflict();
                        return new TerminationReceipt(r.getString(1), r.getLong(2), r.getString(3), r.getString(4),
                                r.getString(5), r.getLong(6), r.getLong(7), r.getString(8), Instant.ofEpochMilli(r.getLong(9)),
                                "TERMINATED_BEFORE_COMPLETION");
                    }, actor, in.requestId());
            if (!receipts.isEmpty()) {
                if ((companyActive || companyReplay) && !queue.canReplayTermination(listing, signing)) throw denied();
                return receipts.get(0);
            }
            if (companyReplay) throw conflict();
            // 已存在的合法同键回执先返回；首次终止与正式交接对同一主位的准备围栏互斥。
            if(hrReturned!=null)hrReturned.requireIndependentMutationOpen(listing,id);

            // 首次只终止尚未办结且仍占用原主位的签约，批准和修订必须完全匹配。
            var active = evidence.currentUnderListingLock(listing, id);
            if ("CONFIRMED".equals(active.status()) || !approval.equals(active.approvalId())
                    || !hold.equals(active.holdId()) || revision != active.registrationRevision()) throw conflict();

            int changed = jdbc.update("""
                    UPDATE listing_signing_registration SET status='CANCELLED', registration_revision=?
                    WHERE signing_id=? AND initial_hold_id=? AND registration_revision=? AND status='APPROVED'
                    """, revision + 1, id, hold, revision);
            if (changed != 1) throw conflict();
            int released = jdbc.update("""
                    DELETE FROM listing_signing_primary_hold WHERE listing_id=? AND signing_id=? AND hold_id=?
                    """, listing, id, hold);
            if (released != 1) throw conflict();
            String key = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            try {
                jdbc.update("""
                        INSERT INTO listing_transfer_termination(termination_id,listing_id,signing_id,approval_id,
                            released_hold_id,revision_before,revision_after,actor_user_id,request_id,request_hash,reason,terminated_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                        """, key, listing, id, approval, hold, revision, revision + 1, actor, in.requestId(), hash, reason, now);
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            if(waitlist==null)ListingSigningWaitlist.failIfDisabledWithActiveOrders(jdbc,listing);
            if(waitlist!=null)waitlist.afterOriginalReleased(listing,UUID.fromString(key));
            authorizeTermination();
            if (companyActive) {
                if (!queue.canReplayTermination(listing, signing)) throw denied();
            } else {
                authorizeLegacy(listing, signing, owner);
            }
            ListingTransferAuthorityHistory.record(jdbc,ListingTransferAuthorityHistory.Action.TERMINATE,key,listing,id,now);
            emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind.TERMINATED,id,key,now);
            return new TerminationReceipt(key, listing, id, approval, hold, revision + 1, actor, reason,
                    Instant.ofEpochMilli(now), "TERMINATED_BEFORE_COMPLETION");
        }));
    }

    private ListingSigningWaitlist waitlist;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindWaitlist(ListingSigningWaitlist actual){waitlist=actual;}

    private static void validate(long listing, UUID signing, Decision in) {
        if (listing <= 0 || signing == null || in == null || in.approvalId() == null || in.holdId() == null
                || in.submissionId() == null || in.evidenceRevision() == null || in.evidenceRevision() < 1
                || in.registrationRevision() == null || in.registrationRevision() < 1
                || in.contentDigest() == null || !in.contentDigest().matches("[a-f0-9]{64}")
                || in.requestId() == null || !in.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                || in.reason() == null || in.reason().isBlank() || in.reason().length() > 600) throw invalid();
    }

    private static void requirePending(ListingTransferEvidenceService.Current current, Decision in) {
        if (!"SUBMITTED".equals(current.status()) || !in.approvalId().toString().equals(current.approvalId())
                || !in.holdId().toString().equals(current.holdId()) || !in.submissionId().toString().equals(current.submissionId())
                || in.evidenceRevision() != current.evidenceRevision() || in.registrationRevision() != current.registrationRevision()
                || !in.contentDigest().equals(current.contentDigest())) throw conflict();
    }

    private long authorizeLegacy(long listing, UUID signing, ListingSigningCurrentVersionService.LockedListing owner) {
        long actor=reviewer();
        if(versions.designatedFollowUp(listing,signing))throw denied();
        if (hrReturned!=null) hrReturned.excludeActualReviewer(listing,signing.toString(),actor);
        boolean allowed = scope.getGrants().stream().anyMatch(g -> g.reviewerUserId() == actor && g.listingId() == listing
                && g.signingId().equals(signing)
                && (owner.user() != null ? owner.user().equals(g.expectedOwnerUserId())
                    : owner.broker() != null && owner.broker().equals(g.expectedLegacyBrokerId())));
        // 旧逐笔许可也不能把过户专项交给本笔的买卖经纪。
        if (!allowed || versions.isCollaborationParticipant(listing, signing)) throw denied();
        return actor;
    }

    private boolean authorizeApproved(long listing, UUID signing, ListingSigningCurrentVersionService.LockedListing owner) {
        requireReviewAccess();
        if (queue.canReviewApproved(listing, signing)) return true;
        authorizeLegacy(listing, signing, owner);
        return false;
    }

    private void requireReviewAccess() {
        AuthzRequestScope.requireOperation(READ);
        if (!AuthzRequestScope.businessAdmin() && queue.queueCompany() == null) throw denied();
    }

    private void authorizeCompletion() {
        requireReviewAccess();
        AuthzRequestScope.requireOperation(CONFIRM);
        if (!scope.isCompletionEnabled()) throw denied();
    }

    private void authorizeReturn() {
        requireReviewAccess();
        AuthzRequestScope.requireOperation(RETURN);
        if (!scope.isReturnEnabled()) throw denied();
    }

    private void authorizeTermination() {
        requireReviewAccess();
        AuthzRequestScope.requireOperation(TERMINATE);
        if (!scope.isTerminationEnabled()) throw denied();
    }

    private static long reviewer() {
        AuthzRequestScope.requireOperation(READ);
        if (!AuthzRequestScope.businessAdmin()) throw denied();
        return AuthzRequestScope.actorId();
    }
    private static boolean uuid(String value) {
        return value != null && value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    public record Decision(String requestId, UUID approvalId, UUID holdId, Long registrationRevision, UUID submissionId,
                           Long evidenceRevision, String contentDigest, String reason) { }
    public record Termination(String requestId, UUID approvalId, UUID holdId, Long registrationRevision, String reason) { }
    public record TerminationReceipt(String terminationId, long listingId, String signingId, String approvalId,
                                     String releasedHoldId, long registrationRevision, long terminatedByUserId,
                                     String reason, Instant terminatedAt, String originalStatus) { }
    public record ReturnReceipt(String returnId, long listingId, String signingId, String submissionId, long evidenceRevision,
                                long returnedByUserId, String reason, Instant returnedAt, String originalStatus) { }
    public record Receipt(String completionId, long listingId, String signingId, String submissionId, long evidenceRevision,
                          Instant transferredAt, Instant confirmedAt, String originalStatus) { }
    private ListingSalesEventOutbox salesEvents;
    @org.springframework.beans.factory.annotation.Autowired
    void bindSalesEvents(ListingSalesEventOutbox value){salesEvents=value;}
    private void emitSales(com.bkanent.common.sales.SalesBusinessEvent.Kind kind,String signing,String fact,long recorded){
        if(salesEvents!=null)salesEvents.append(kind,signing,fact,recorded);
    }
}
