package com.bkanent.marketing.draft;

import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.authz.AuthzCanonicalHash;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/** 只为站内分项用权提供确切标的，不返回原件或正文。 */
public final class TradeCaseGroupRightSubject {
    private final JdbcTemplate jdbc;
    private final TradeMarketingImageGroupLedger groups;
    private final TradeMarketingImageGroupSubmissionLedger reviews;

    public TradeCaseGroupRightSubject(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.groups = new TradeMarketingImageGroupLedger(jdbc);
        this.reviews = new TradeMarketingImageGroupSubmissionLedger(jdbc);
    }

    public Subject lock(long owner, Target target) {
        var checked = check(owner, target,false);
        return checked == null ? null : checked.subject();
    }
    public Subject lockInternal(long owner,Target target){
        var checked=check(owner,target,true);return checked==null?null:checked.subject();
    }
    Subject lockOwnerSource(long owner,Target target){
        var checked=check(owner,target,null);return checked==null?null:checked.subject();
    }

    /** 调用方先验证渠道和本次阅览交接；只投影脱敏后的冻结文本或有序带标预览。 */
    public ReviewCopy lockReviewCopy(long owner, Target target) {return lockReviewCopy(owner,target,false);}
    public ReviewCopy lockReviewCopy(long owner,Target target,boolean internal){
        var checked = check(owner, target,internal);
        if (checked == null) return null;
        return new ReviewCopy(checked.copy().title(), checked.copy().body(), checked.subject().bodyHash(),
                checked.subject().images().stream().map(TradeMarketingImageCandidateService.GroupImage::previewSha256).toList());
    }

    public ReviewImage lockReviewImage(long owner,Target target,int position){return lockReviewImage(owner,target,position,false);}
    public ReviewImage lockReviewImage(long owner,Target target,int position,boolean internal) {
        if (position < 1 || position > 2) return null;
        var checked = check(owner, target,internal);
        if (checked == null) return null;
        var entry = checked.evidence().entries().get(position - 1);
        return new ReviewImage(entry.png(), entry.selection().previewSha256());
    }

    private CheckedGroup check(long owner,Target target,Boolean internal) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Group rights require a transaction");
        }
        // 渠道先由调用方加锁；这里按审核流程先锁稿头，再验证不可变的整组，最后按 UUID 锁现行图版。
        Long revision = jdbc.query("""
                SELECT current_revision FROM marketing_trade_draft
                WHERE draft_id=? AND actor_user_id=? AND marketing_use='COMPLETED_CASE' FOR UPDATE
                """, rs -> rs.next() ? rs.getLong(1) : null, target.draftId(), owner);
        if (revision == null || revision != target.revision()) return null;

        var evidence = groups.byId(owner, target.draftId(), target.groupId());
        if (evidence == null) return null;
        var group = evidence.receipt();
        var submitted = reviews.byGroup(owner, target.draftId(), target.groupId());
        if (group.revision() != revision || !group.groupHash().equals(target.groupHash())
                || submitted == null || !target.submissionId().equals(submitted.submissionId())
                || submitted.revision() != revision || !group.contentDigest().equals(submitted.contentDigest())
                || !group.groupHash().equals(submitted.groupHash()) || !group.listingVersion().equals(submitted.listingVersion())
                || !group.basisRef().equals(submitted.basisRef())) return null;

        var decision = reviews.decisionBySubmission(owner, target.submissionId());
        var confirmed = reviews.confirmationBySubmission(owner, target.submissionId());
        if (decision == null || !"CONFIRM".equals(decision.kind()) || !target.confirmationId().equals(decision.id())
                || confirmed == null || !confirmed.confirmationId().equals(decision.id())
                || !target.draftId().equals(confirmed.draftId()) || !target.groupId().equals(confirmed.groupId())
                || confirmed.revision() != revision || !group.contentDigest().equals(confirmed.contentDigest())
                || !group.groupHash().equals(confirmed.groupHash()) || !group.images().stream()
                    .map(TradeMarketingImageCandidateService.GroupImage::previewSha256).toList().equals(confirmed.previewSha256())) {
            return null;
        }

        if(internal!=null){
            var keys=jdbc.queryForList("""
                SELECT request_id FROM marketing_trade_image_group_confirmation WHERE confirmation_id=? AND actor_user_id=?
                """,String.class,target.confirmationId(),owner);
            if(keys.size()!=1||internal.booleanValue()!=keys.get(0).matches("hr-mq-internal:[a-f0-9]{64}"))return null;
        }
        var copy = currentCopy(owner, group);
        if (copy == null || previouslyReturnedUnchanged(owner, group)) return null;
        for (var image : group.images().stream().sorted(Comparator.comparing(
                TradeMarketingImageCandidateService.GroupImage::imageUuid)).toList()) {
            if (image.imageVersion() != 1 || image.imageHash().equals(image.previewSha256()) || !currentImage(owner, copy.listingId(), image)) {
                return null;
            }
        }
        var subject = new Subject(group.contentDigest(), group.images(), copy.listingId(), group.listingVersion(), group.basisRef());
        return new CheckedGroup(subject, copy, evidence);
    }

    private CaseCopy currentCopy(long owner, TradeMarketingImageCandidateService.GroupReceipt group) {
        return jdbc.query("""
                SELECT source_id,title,body FROM marketing_trade_draft_revision
                WHERE draft_id=? AND actor_user_id=? AND revision=? AND marketing_use='COMPLETED_CASE'
                  AND source_system='legacy-local' AND content_digest=? AND listing_version=? AND basis_ref=?
                """, rs -> {
            if (!rs.next() || !group.basisRef().matches("transfer-completion:[a-f0-9]{64}")) return null;
            try {
                String sourceId = rs.getString(1);
                var ref = new ListingRef("legacy-local", sourceId);
                String title = rs.getString(2);
                String body = rs.getString(3);
                return TradeMarketingDraftService.matchesFixedCaseDraft(ref, group.listingVersion(), group.basisRef(),
                        title, body, group.contentDigest()) ? new CaseCopy(Long.parseLong(sourceId), title, body) : null;
            } catch (IllegalArgumentException invalidStoredSource) {
                return null;
            }
        }, group.draftId(), owner, group.revision(), HexFormat.of().parseHex(group.contentDigest()),
                group.listingVersion(), group.basisRef());
    }

    private boolean currentImage(long owner, long listing, TradeMarketingImageCandidateService.GroupImage image) {
        return jdbc.query("""
                SELECT p.image_uuid
                FROM marketing_draft_image_success s JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                JOIN marketing_draft_image_publication p ON p.image_uuid=s.image_uuid
                   AND p.owner_user_id=b.owner_user_id AND p.image_revision=s.image_revision AND p.image_hash=s.image_hash
                WHERE s.image_uuid=? AND s.image_revision=? AND s.image_hash=? AND b.owner_user_id=? AND b.listing_id=?
                  AND b.draft_content_id IS NULL AND b.draft_revision_no IS NULL AND b.draft_content_hash IS NULL FOR UPDATE
                """, (rs, n) -> rs.getString(1), image.imageUuid(), image.imageVersion(), image.imageHash(), owner, listing).size() == 1;
    }

    private boolean previouslyReturnedUnchanged(long owner, TradeMarketingImageCandidateService.GroupReceipt group) {
        var a = group.images().get(0);
        var b = group.images().get(1);
        // 换稿版、换候选号或调换两张图的位置，不等于整改；仅缺用权凭据允许回到逐项登记。
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT 1
                FROM marketing_trade_image_group_decision f
                JOIN marketing_trade_image_group_submission s ON s.submission_id=f.submission_id AND s.actor_user_id=f.actor_user_id
                JOIN marketing_trade_image_group_evidence g ON g.group_id=s.group_id
                JOIN marketing_trade_image_candidate a ON a.candidate_id=g.candidate_a_id
                JOIN marketing_trade_image_candidate b ON b.candidate_id=g.candidate_b_id
                JOIN marketing_trade_draft_revision old_v ON old_v.draft_id=s.draft_id AND old_v.revision=s.revision
                JOIN marketing_trade_draft_revision cur ON cur.draft_id=s.draft_id AND cur.revision=?
                WHERE s.draft_id=? AND s.actor_user_id=? AND s.revision<cur.revision
                  AND f.decision_kind='RETURN' AND f.reason_code<>'USAGE_EVIDENCE_MISSING'
                  AND old_v.title=cur.title AND old_v.body=cur.body
                  AND (((a.image_hash=? OR g.preview_a_hash=?) AND (b.image_hash=? OR g.preview_b_hash=?))
                    OR ((a.image_hash=? OR g.preview_a_hash=?) AND (b.image_hash=? OR g.preview_b_hash=?)))
                LIMIT 1
                """, rs -> { return rs.next(); }, group.revision(), group.draftId(), owner,
                a.imageHash(), preview(a), b.imageHash(), preview(b), b.imageHash(), preview(b), a.imageHash(), preview(a)));
    }

    private static byte[] preview(TradeMarketingImageCandidateService.GroupImage image) {
        return HexFormat.of().parseHex(image.previewSha256());
    }

    private record CaseCopy(long listingId, String title, String body) { }
    private record CheckedGroup(Subject subject, CaseCopy copy, TradeMarketingImageGroupLedger.Evidence evidence) { }
    public record ReviewCopy(String title, String body, String contentDigest, List<String> orderedPreviewSha256) {
        public ReviewCopy { orderedPreviewSha256 = List.copyOf(orderedPreviewSha256); }
    }
    public record ReviewImage(byte[] png, String sha256) {
        public ReviewImage { png = png.clone(); }
        @Override public byte[] png() { return png.clone(); }
    }

    public static byte[] sourceHash(long actor, Target target, Subject subject) {
        return HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n", "trade-case:group-source:v1",
                Long.toString(actor), target.draftId(), Long.toString(target.revision()), target.groupId(),
                target.groupHash(), target.submissionId(), target.confirmationId(), subject.bodyHash(),
                Long.toString(subject.listingId()), subject.listingVersion(), subject.basisRef()).getBytes(StandardCharsets.UTF_8)));
    }

    public record Target(String draftId, long revision, String groupId, String groupHash,
                         String submissionId, String confirmationId) { }
    public record Subject(String bodyHash, List<TradeMarketingImageCandidateService.GroupImage> images,
                          long listingId, String listingVersion, String basisRef) {
        public Subject { images = List.copyOf(images); }
    }
}
