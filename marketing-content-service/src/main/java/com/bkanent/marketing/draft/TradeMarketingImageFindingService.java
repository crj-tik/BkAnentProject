package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.RagException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class TradeMarketingImageFindingService {
    private static final String UUID_PATTERN = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final String SELECT = """
            SELECT f.finding_id,f.packet_id,p.draft_id,p.revision,p.preview_hash,f.reason_code,f.recorded_ms,f.request_hash
            FROM marketing_trade_image_finding f JOIN marketing_trade_image_review_packet p
              ON p.packet_id=f.packet_id AND p.actor_user_id=f.actor_user_id
            WHERE f.actor_user_id=?
            """;
    private final JdbcTemplate jdbc;
    private final TradeMarketingImageCandidateService images;
    private final TransactionTemplate tx;

    public TradeMarketingImageFindingService(JdbcTemplate jdbc, TradeMarketingImageCandidateService images,
                                             PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.images = images;
        this.tx = new TransactionTemplate(manager);
    }

    public UseStatus useStatus(String draftId, String packetId) {
        long actor = TradeMarketingDraftService.actor();
        var packet = images.readPacket(draftId, packetId);
        var found = jdbc.query(SELECT + " AND f.packet_id=? AND p.draft_id=?", TradeMarketingImageFindingService::row,
                actor, packetId, draftId).stream().findFirst().map(Stored::receipt).orElse(null);
        var corrected = jdbc.query("""
                SELECT c.draft_id,c.revision FROM marketing_trade_draft_correction c
                WHERE c.actor_user_id=? AND c.draft_id=? AND c.source_packet_id=? AND c.source_finding_id=?
                """, (r, n) -> new CorrectionRef(r.getLong(2), "/marketing/drafts/v2/trade/" + r.getString(1)
                        + "/revisions/" + r.getLong(2)), actor, draftId, packetId, found == null ? "" : found.findingId())
                .stream().findFirst().orElse(null);
        TradeMarketingDraftService.ensureActor(actor);
        // Legacy sales rights and derivative authoring grants bind different operations/assets, never this private packet.
        return new UseStatus(packet.packetId(), packet.revision(), packet.previewSha256(), packet.imageUuid(),
                packet.imageVersion(), packet.imageHash(), packet.marketingUse(), "NO_APPLICABLE_PUBLICATION_RIGHT",
                found == null ? "PENDING_DEIDENTIFICATION_REVIEW" : "CHANGES_REQUESTED", found, corrected, false);
    }

    public Receipt requestChanges(String draftId, String packetId, FindingRequest input) {
        long actor = reviewer();
        if (!matches(draftId, "mtd-" + UUID_PATTERN) || !matches(packetId, "mtp-" + UUID_PATTERN)
                || input == null || !matches(input.requestId(), "[A-Za-z0-9._:-]{1,96}")
                || !matches(input.previewSha256(), "[a-f0-9]{64}") || input.reason() == null) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n",
                "trade-image-finding:v1", draftId, packetId, input.previewSha256(), input.reason().name())
                .getBytes(StandardCharsets.UTF_8)));
        var prior = byRequest(actor, input.requestId());
        if (prior != null) return replay(prior, hash, actor);
        try {
            var checked = images.checkPacketForFinding(draftId, packetId, input.previewSha256(), actor);
            return Objects.requireNonNull(tx.execute(status -> {
                if (reviewer() != actor) throw denied();
                images.lockCheckedPacket(checked, actor);
                var repeated = byRequest(actor, input.requestId());
                if (repeated != null) return replay(repeated, hash, actor);
                String id = "mtf-" + UUID.randomUUID();
                long now = System.currentTimeMillis();
                jdbc.update("""
                        INSERT INTO marketing_trade_image_finding
                          (finding_id,packet_id,actor_user_id,request_id,request_hash,reason_code,recorded_ms)
                        VALUES (?,?,?,?,?,?,?)
                        """, id, packetId, actor, input.requestId(), hash, input.reason().name(), now);
                if (reviewer() != actor) throw denied();
                return receipt(id, packetId, draftId, checked.packet().revision(), input.previewSha256(), input.reason(), now);
            }));
        } catch (RagException | AuthzException | DuplicateKeyException failure) {
            var committed = byRequest(actor, input.requestId());
            if (committed != null) return replay(committed, hash, actor);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    private Stored byRequest(long actor, String id) {
        List<Stored> rows = jdbc.query(SELECT + " AND f.request_id=?", TradeMarketingImageFindingService::row, actor, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Stored row(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Stored(receipt(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                HexFormat.of().formatHex(rs.getBytes(5)), FindingReason.valueOf(rs.getString(6)), rs.getLong(7)), rs.getBytes(8));
    }

    private static Receipt receipt(String id, String packet, String draft, long revision, String digest,
                                   FindingReason reason, long now) {
        return new Receipt(id, packet, draft, revision, digest, reason, reason.instruction, Instant.ofEpochMilli(now),
                "CHANGES_REQUESTED", false);
    }

    private static Receipt replay(Stored prior, byte[] hash, long actor) {
        if (reviewer() != actor) throw denied();
        if (!MessageDigest.isEqual(prior.requestHash(), hash)) throw conflict();
        return prior.receipt();
    }

    private static long reviewer() {
        AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.REVIEW);
        return TradeMarketingDraftService.actor();
    }
    private static boolean matches(String value, String pattern) { return value != null && value.matches(pattern); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public enum FindingReason {
        ADDRESS_OR_LOCATION("删除可定位小区内具体房屋的门牌、地址或线索，换用不可识别的图文后再复核。"),
        FACE_OR_CONTACT("移除可辨认人脸、姓名或联系方式，再提交替换素材。"),
        DOCUMENT_OR_TRANSACTION_DETAIL("移除证件、委托或交易材料，换用获准且不含原件的素材。"),
        COMBINED_IDENTIFICATION_RISK("单图与文案组合仍能识别房屋或人员，调整组合并重新复核。"),
        USAGE_EVIDENCE_MISSING("该图缺少覆盖本次用途的明确公开许可，不得沿用原图。"),
        SALE_OR_APPOINTMENT_CLAIM("移除可售、预约或将示意图当作真实房况的表述，再提交复核。");

        private final String instruction;
        FindingReason(String instruction) { this.instruction = instruction; }
    }

    public record FindingRequest(String requestId, String previewSha256, FindingReason reason) { }
    public record Receipt(String findingId, String packetId, String draftId, long revision, String previewSha256,
                          FindingReason reason, String remediation, Instant recordedAt, String reviewStatus,
                          boolean publishable) { }
    public record UseStatus(String packetId, long revision, String previewSha256, String imageUuid, long imageVersion,
                            String imageHash, String marketingUse, String publicationStatus, String reviewStatus,
                            Receipt finding, CorrectionRef correction, boolean publishable) { }
    public record CorrectionRef(long revision, String draftPath) { }
    private record Stored(Receipt receipt, byte[] requestHash) { }
}
