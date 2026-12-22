package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.marketing.imagelabel.AiImageLabelService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/** 从本次成交案例的确切冻结包取得授权标的；不向经办人返回原图或过户材料。 */
public final class TradeCaseImageRightSubject {
    private final JdbcTemplate jdbc;

    public TradeCaseImageRightSubject(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Subject lock(String draft, String packet, long revision, String expectedPreview) {
        return lock(draft,packet,revision,expectedPreview,false);
    }

    public Subject lock(String draft,String packet,long revision,String expectedPreview,boolean internalOnly) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Case rights require a transaction");
        // 与内部去识别、换稿同序：先锁草稿头，再锁冻结包和现行素材。
        var head = jdbc.query("""
                SELECT current_revision FROM marketing_trade_draft WHERE draft_id=? FOR UPDATE
                """, rs -> rs.next() ? rs.getLong(1) : null, draft);
        if (head == null || head != revision) return null;
        // 同一成交稿换版仍使用原图、原文时，不得把已记录的内容风险当成已整改。
        var rows = jdbc.query("""
                SELECT d.actor_user_id,v.source_system,v.source_id,v.listing_version,v.basis_ref,v.title,v.body,
                  v.content_digest,p.preview_png,c.image_uuid,c.image_revision,c.image_hash,cf.confirmation_id,cf.request_id
                FROM marketing_trade_draft d
                JOIN marketing_trade_draft_revision v
                  ON v.draft_id=d.draft_id AND v.actor_user_id=d.actor_user_id AND v.revision=d.current_revision
                JOIN marketing_trade_image_review_packet p
                  ON p.draft_id=d.draft_id AND p.actor_user_id=d.actor_user_id AND p.revision=v.revision
                JOIN marketing_trade_image_candidate c
                  ON c.candidate_id=p.candidate_id AND c.actor_user_id=p.actor_user_id
                   AND c.draft_id=d.draft_id AND c.revision=v.revision AND c.content_digest=v.content_digest
                   AND c.marketing_use=v.marketing_use AND c.listing_version=v.listing_version AND c.basis_ref=v.basis_ref
                JOIN marketing_trade_image_internal_confirmation cf
                  ON cf.packet_id=p.packet_id AND cf.actor_user_id=p.actor_user_id AND cf.preview_hash=p.preview_hash
                JOIN marketing_draft_image_publication pub
                  ON pub.image_uuid=c.image_uuid AND pub.owner_user_id=p.actor_user_id
                   AND pub.image_revision=c.image_revision AND pub.image_hash=c.image_hash
                WHERE d.draft_id=? AND p.packet_id=? AND p.revision=? AND p.preview_hash=?
                  AND d.marketing_use='COMPLETED_CASE' AND v.marketing_use='COMPLETED_CASE'
                  AND v.source_system='legacy-local' AND c.image_revision=1
                  AND EXISTS (
                    SELECT 1 FROM marketing_draft_image_success s
                    JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                    WHERE s.image_uuid=c.image_uuid AND s.image_revision=c.image_revision AND s.image_hash=c.image_hash
                      AND b.owner_user_id=p.actor_user_id AND CONCAT('',b.listing_id)=v.source_id
                      AND b.draft_content_id IS NULL AND b.draft_revision_no IS NULL AND b.draft_content_hash IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM marketing_trade_image_finding f WHERE f.packet_id=p.packet_id)
                  AND NOT EXISTS (
                    SELECT 1 FROM marketing_trade_image_review_packet old_p
                    JOIN marketing_trade_image_finding old_f ON old_f.packet_id=old_p.packet_id
                    JOIN marketing_trade_image_candidate old_c ON old_c.candidate_id=old_p.candidate_id
                    JOIN marketing_trade_draft_revision old_v
                      ON old_v.draft_id=old_p.draft_id AND old_v.revision=old_p.revision
                    WHERE old_p.draft_id=p.draft_id AND old_p.actor_user_id=p.actor_user_id AND old_p.revision<p.revision
                      AND old_f.reason_code<>'USAGE_EVIDENCE_MISSING'
                      AND old_v.title=v.title AND old_v.body=v.body
                      AND (old_c.image_hash=c.image_hash OR old_p.preview_hash=p.preview_hash))
                FOR UPDATE
                """, (rs, n) -> {
            ListingRef listing;
            try {
                listing = new ListingRef(rs.getString(2), rs.getString(3));
            } catch (IllegalArgumentException invalidStoredRef) {
                return null;
            }
            String version = rs.getString(4);
            String basis = rs.getString(5);
            String digest = HexFormat.of().formatHex(rs.getBytes(8));
            byte[] preview = rs.getBytes(9);
            String image = rs.getString(10);
            long imageVersion = rs.getLong(11);
            String imageHash = rs.getString(12);
            String confirmation = rs.getString(13);
            String originalCommand=rs.getString(14);
            // 内部部门明确确认不进入旧渠道用权/首发流程；普通旧确认也不冒充具名内部任务。
            if(originalCommand==null||internalOnly!=originalCommand.matches("hr-mq-internal:[a-f0-9]{64}"))return null;
            // 当前只接受经独立生成、完整标记并确认的图文；旧稿原件和不符的固定案例文案均不接。
            if (!basis.matches("transfer-completion:[a-f0-9]{64}") || preview == null || preview.length < 45
                    || preview.length > AiImageLabelService.MAX_PNG_BYTES
                    || expectedPreview.equals(imageHash)
                    || !expectedPreview.equals(AuthzCanonicalHash.bodyHash(preview))
                    || !TradeMarketingDraftService.matchesFixedCaseDraft(listing, version, basis,
                            rs.getString(6), rs.getString(7), digest)) return null;
            // 绑定确切图文包与去识别确认；同稿另渲染或仅换封面摘要都不是这份权利。
            String frozen = frozenHash(draft, packet, revision, digest, expectedPreview, image, imageVersion,
                    imageHash, basis, confirmation);
            return new Subject(rs.getLong(1), draft, revision, frozen, image, imageVersion, imageHash, digest, basis);
        }, draft, packet, revision, HexFormat.of().parseHex(expectedPreview));
        return rows.size() == 1 ? rows.get(0) : null;
    }

    // 写端和交接读面使用同一原图文包摘要；读面不要求此稿还是现行版本。
    public static String frozenHash(String draft, String packet, long revision, String bodyHash, String previewHash,
                                    String imageUuid, long imageVersion, String imageHash, String basis, String confirmation) {
        return AuthzCanonicalHash.bodyHash(String.join("\n", "trade-case-use:v1", draft, packet,
                Long.toString(revision), bodyHash, previewHash, imageUuid, Long.toString(imageVersion),
                imageHash, basis, confirmation).getBytes(StandardCharsets.UTF_8));
    }

    public record Subject(long owner, String draftId, long revision, String frozenHash, String imageUuid,
                          long imageVersion, String imageHash, String bodyHash, String basisRef) { }
}
