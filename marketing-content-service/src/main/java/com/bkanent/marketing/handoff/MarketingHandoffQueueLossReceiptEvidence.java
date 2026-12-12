package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.campaign.PublicationHandoffListingQueueLossLedger;
import com.bkanent.marketing.campaign.PublicationHandoffSingleQueueLossLedger;
import com.bkanent.marketing.campaign.PublicationVerificationQuery;
import com.bkanent.marketing.handoff.MarketingHandoffJointArchive.Payload;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;

/** 逐图位核对原入队失权，只生成收讫证据，不代表外渠发布或处置。 */
final class MarketingHandoffQueueLossReceiptEvidence {
    private MarketingHandoffQueueLossReceiptEvidence() { }

    static List<Episode> project(Payload payload) {
        return Stream.of(payload.listingQueueLoss().stream().flatMap(MarketingHandoffQueueLossReceiptEvidence::listing),
                payload.singleQueueLoss().stream().map(MarketingHandoffQueueLossReceiptEvidence::single),
                payload.groupQueueLoss().stream().flatMap(MarketingHandoffQueueLossReceiptEvidence::group))
                .flatMap(stream -> stream).toList();
    }

    private static Stream<Episode> listing(PublicationHandoffListingQueueLossLedger.Item item) {
        return item.affectedImages().stream().map(image -> new Episode(Mode.LISTING, item.queueMessageKey(), item.receiptId(),
                item.originalPublisher(), item.target().accountId(), item.bindingVersion(), item.target().contentId(),
                item.draftRevision(), item.planId(), item.planVersion(), null, item.queueStatus(), item.externalStatus(),
                image.position(), image.imageUuid(), image.imageVersion(), image.originalRightId(), null, image.endedAt(),
                "REVOKED", image.coverageStatus()));
    }

    private static Episode single(PublicationHandoffSingleQueueLossLedger.Item item) {
        var image = item.image();
        return new Episode(Mode.SINGLE, item.queueMessageKey(), item.receiptId(), item.requesterUserId(),
                item.target().accountId(), item.bindingVersion(), item.target().contentId(), item.draftRevision(),
                item.decisionId(), 1, item.packetId(), item.queueStatus(), item.externalStatus(), image.position(),
                image.imageUuid(), image.imageVersion(), image.originalRightId(), image.originalExpiresAt(), image.endedAt(),
                image.lossReason(), image.coverageStatus());
    }

    private static Stream<Episode> group(PublicationVerificationQuery.GroupQueueLossView item) {
        return item.affectedImages().stream().map(image -> new Episode(Mode.GROUP, item.queueMessageKey(), item.receiptId(),
                item.requesterUserId(), item.accountId(), item.bindingVersion(), item.draftId(), item.revision(),
                item.decisionId(), 1, item.groupId(), item.queueStatus(), item.externalStatus(), image.position(),
                image.imageUuid(), image.imageVersion(), image.originalRightId(), image.originalRightExpiresAt(),
                image.originalRightEndedAt(), image.lossReason(), image.coverageStatus()));
    }

    static Episode verify(JdbcTemplate jdbc, long owner, long department, Episode frozen) {
        // 锁原尝试而不触碰外部渠道；使用真实入队事实和当前逐图片用权，不以旧归档代替真源。
        var id = jdbc.queryForList("""
                SELECT attempt_id FROM marketing_publication_delivery_attempt
                WHERE attempt_id=? AND actor_user_id=? AND department_id=? AND platform='PUBLICATION_MQ'
                  AND status='ENQUEUED' AND attempt_version=3 AND external_id IS NULL
                  AND receipt_id=? AND account_id=? AND content_id=? AND binding_version=?
                  AND content_revision=? AND plan_id=? AND plan_version=?
                FOR UPDATE
                """, String.class, frozen.messageKey(), owner, department, frozen.receipt(), frozen.account(), frozen.draft(),
                frozen.binding(), frozen.draftVersion(), frozen.plan(), frozen.planVersion());
        if (!id.equals(List.of(frozen.messageKey()))) throw conflict();
        var attempts = jdbc.queryForList("""
                SELECT attempt_id FROM marketing_publication_delivery_attempt
                WHERE platform='PUBLICATION_MQ' AND account_id=? AND content_id=? ORDER BY attempt_id LIMIT 2
                """, String.class, frozen.account(), frozen.draft());
        if (!attempts.equals(id)) throw conflict();
        var at = Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class)).toInstant();
        var fresh = switch (frozen.mode()) {
            case LISTING -> PublicationHandoffListingQueueLossLedger.readForReceipt(jdbc, owner, department, at, frozen.messageKey())
                    .stream().flatMap(MarketingHandoffQueueLossReceiptEvidence::listing);
            case SINGLE -> PublicationHandoffSingleQueueLossLedger.readForReceipt(jdbc, owner, department, at, frozen.messageKey())
                    .stream().map(MarketingHandoffQueueLossReceiptEvidence::single);
            case GROUP -> PublicationVerificationQuery.readGroupQueueLossForReceipt(jdbc, owner, department, at, frozen.messageKey())
                    .stream().flatMap(MarketingHandoffQueueLossReceiptEvidence::group);
        };
        // 只签实际仍失权的一个图位。补授待查或出现新的失效时刻都需要重新核对。
        var exact = fresh.filter(row -> row.subject().equals(frozen.subject()) && row.signable()).toList();
        if (!exact.equals(List.of(frozen))) throw conflict();
        return exact.get(0);
    }

    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    enum Mode { LISTING, SINGLE, GROUP }

    record Episode(Mode mode, String messageKey, String receipt, long owner, long account, long binding,
                   String draft, long draftVersion, String plan, long planVersion, String imagePackage,
                   String queueStatus, String externalStatus, int position, String image, long imageVersion,
                   String originalRight, Instant originalRightExpiry, Instant ended, String reason, String coverage) {
        String subject() { return messageKey + ":" + position; }
        String ref() { return "QUEUE_LOSS:" + subject(); }
        boolean signable() {
            return "ENQUEUED".equals(queueStatus) && "NOT_VERIFIED".equals(externalStatus)
                    && "NO_CURRENT_EXACT_RIGHT".equals(coverage) && ended != null
                    && position >= 1 && position <= (mode == Mode.LISTING ? 9 : mode == Mode.GROUP ? 2 : 1)
                    && uuid(messageKey) && uuid(receipt) && uuid(image) && uuid(originalRight);
        }
        private static boolean uuid(String id) {
            return id != null && id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
        }
    }
}
