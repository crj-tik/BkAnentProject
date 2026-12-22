package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.RagException;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DataAccessException;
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
    private static final String INTERNAL_CONFIRMED = "INTERNAL_DEIDENTIFICATION_CONFIRMED";
    private static final String CONFIRMATION_SELECT = """
            SELECT c.confirmation_id,c.packet_id,p.draft_id,p.revision,c.preview_hash,c.recorded_ms,c.request_hash
            FROM marketing_trade_image_internal_confirmation c JOIN marketing_trade_image_review_packet p
              ON p.packet_id=c.packet_id AND p.actor_user_id=c.actor_user_id AND p.preview_hash=c.preview_hash
            WHERE c.actor_user_id=?
            """;
    static final String CURRENT_IMAGE = """
            FROM marketing_trade_image_review_packet p
            JOIN marketing_trade_draft d
              ON d.draft_id=p.draft_id AND d.actor_user_id=p.actor_user_id AND d.current_revision=p.revision
            JOIN marketing_trade_draft_revision v
              ON v.draft_id=p.draft_id AND v.actor_user_id=p.actor_user_id AND v.revision=p.revision
            JOIN marketing_trade_image_candidate c
              ON c.candidate_id=p.candidate_id AND c.actor_user_id=p.actor_user_id
                AND c.draft_id=p.draft_id AND c.revision=p.revision AND c.content_digest=v.content_digest
                AND c.marketing_use=v.marketing_use AND c.listing_version=v.listing_version AND c.basis_ref=v.basis_ref
            JOIN marketing_draft_image_publication pub
              ON pub.image_uuid=c.image_uuid AND pub.owner_user_id=p.actor_user_id
                AND pub.image_revision=c.image_revision AND pub.image_hash=c.image_hash
            WHERE p.actor_user_id=? AND v.source_system='legacy-local' AND c.image_revision=1
              AND EXISTS (
                SELECT 1 FROM marketing_draft_image_success s
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE s.image_uuid=c.image_uuid AND s.image_revision=c.image_revision AND s.image_hash=c.image_hash
                  AND b.owner_user_id=p.actor_user_id AND CONCAT('',b.listing_id)=v.source_id
                  AND b.draft_content_id IS NULL AND b.draft_revision_no IS NULL AND b.draft_content_hash IS NULL)
            """;
    static final String PENDING_IMAGE = CURRENT_IMAGE + """
              AND NOT EXISTS (SELECT 1 FROM marketing_trade_image_finding f WHERE f.packet_id=p.packet_id)
              AND NOT EXISTS (SELECT 1 FROM marketing_trade_image_internal_confirmation cf WHERE cf.packet_id=p.packet_id)
            """;
    private static final String EXACT_PENDING_IMAGE = PENDING_IMAGE + """
            AND p.draft_id=? AND p.packet_id=? AND p.revision=? AND v.content_digest=?
            """;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.marketing.campaign.MarketingHrInternalCaseMq internalCaseMq;
    private final JdbcTemplate jdbc;
    private final TradeMarketingImageCandidateService images;
    private final TransactionTemplate tx;

    public TradeMarketingImageFindingService(JdbcTemplate jdbc, TradeMarketingImageCandidateService images,
                                             PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.images = images;
        this.tx = new TransactionTemplate(manager);
    }

    public PendingImagePage pending(int page, int pageSize) {
        long actor = reviewer();
        if (page < 1 || page > 500 || pageSize < 1 || pageSize > 50) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        List<PendingImage> rows;
        try {
            // 本人、当前修订、当前图库版本和未办结先于分页；列表不读取图片字节或跨域逐条取证。
            rows = jdbc.query("""
                    SELECT p.packet_id,p.draft_id,p.revision,c.marketing_use,p.saved_ms
                    """ + PENDING_IMAGE + """
                    ORDER BY p.saved_ms DESC,p.packet_id DESC
                    LIMIT ? OFFSET ?
                    """, (rs, n) -> pendingRow(rs.getString(1), rs.getString(2), rs.getLong(3),
                    rs.getString(4), rs.getLong(5)), actor, pageSize + 1, (page - 1) * pageSize);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        if (reviewer() != actor) throw denied();
        return new PendingImagePage(List.copyOf(rows.subList(0, Math.min(pageSize, rows.size()))), page, pageSize,
                rows.size() > pageSize);
    }

    boolean readWorkflowPendingImage(String draftId, long revision, String contentDigest, String packetId,
                                     String previewDigest, long actor, Runnable reauthorize) {
        reauthorize.run();
        byte[] expected = HexFormat.of().parseHex(previewDigest);
        byte[] draftHash = HexFormat.of().parseHex(contentDigest);
        var row = jdbc.query("SELECT p.preview_hash,p.preview_png " + EXACT_PENDING_IMAGE,
                (rs, n) -> new PendingBytes(rs.getBytes(1), rs.getBytes(2)), actor, draftId, packetId, revision, draftHash)
                .stream().findFirst().orElse(null);
        reauthorize.run();
        if (row == null) return false;
        // 只读点查绑定已冻结的真实预览；不调用 Listing，不把这个结果当可批准凭据。
        if (!MessageDigest.isEqual(expected, row.hash())) throw conflict();
        if (row.png() == null || row.png().length < 45
                || row.png().length > com.bkanent.marketing.imagelabel.AiImageLabelService.MAX_PNG_BYTES
                || !previewDigest.equals(AuthzCanonicalHash.bodyHash(row.png()))) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        var latest = jdbc.query("SELECT p.preview_hash " + EXACT_PENDING_IMAGE,
                (rs, n) -> rs.getBytes(1), actor, draftId, packetId, revision, draftHash).stream().findFirst().orElse(null);
        reauthorize.run();
        return latest != null && MessageDigest.isEqual(expected, latest);
    }

    private record PendingBytes(byte[] hash, byte[] png) { }

    private static PendingImage pendingRow(String packet, String draft, long revision, String use, long submitted) {
        String path = "/marketing/drafts/v2/trade/" + draft + "/image-review-packets/" + packet;
        return new PendingImage("TRADE_IMAGE_PACKET", packet, draft, revision, use, Instant.ofEpochMilli(submitted),
                "PENDING_DEIDENTIFICATION_REVIEW", path, path + "/preview", path + "/use-status",
                path + "/readiness", false);
    }

    public Readiness readiness(String draftId, String packetId) {
        long actor = reviewer();
        var packet = images.readPacket(draftId, packetId);
        ensurePending(actor, draftId, packetId);
        // 打开待审时点查当前权威来源；不能把列表或历史预览当成现在可审的凭证。
        images.checkPacketForInternalReview(draftId, packetId, packet.previewSha256(), actor);
        images.checkStillCurrentForInternalReview(packet, actor);
        ensurePending(actor, draftId, packetId);
        if (reviewer() != actor) throw denied();
        return new Readiness(packetId, draftId, packet.revision(), "READY_FOR_INTERNAL_REVIEW", false);
    }

    private void ensurePending(long actor, String draft, String packet) {
        if (findingFor(actor, draft, packet) != null || confirmationFor(actor, draft, packet) != null) throw conflict();
    }

    public UseStatus useStatus(String draftId, String packetId) {
        long actor = TradeMarketingDraftService.actor();
        var packet = images.readPacket(draftId, packetId);
        var found = findingFor(actor, draftId, packetId);
        // 历史退回永远优先；旧服务滚回写入的退回也不能被内部确认掩盖。
        var confirmed = found == null ? confirmationFor(actor, draftId, packetId) : null;
        var corrected = jdbc.query("""
                SELECT c.draft_id,c.revision FROM marketing_trade_draft_correction c
                WHERE c.actor_user_id=? AND c.draft_id=? AND c.source_packet_id=? AND c.source_finding_id=?
                """, (r, n) -> new CorrectionRef(r.getLong(2), "/marketing/drafts/v2/trade/" + r.getString(1)
                        + "/revisions/" + r.getLong(2)), actor, draftId, packetId, found == null ? "" : found.findingId())
                .stream().findFirst().orElse(null);
        TradeMarketingDraftService.ensureActor(actor);
        // 旧在售许可、衍生授权和内部去识别回执均无法授权该私有包对外发布。
        return new UseStatus(packet.packetId(), packet.revision(), packet.previewSha256(), packet.imageUuid(),
                packet.imageVersion(), packet.imageHash(), packet.marketingUse(), "NO_APPLICABLE_PUBLICATION_RIGHT",
                found != null ? "CHANGES_REQUESTED" : confirmed != null ? INTERNAL_CONFIRMED : "PENDING_DEIDENTIFICATION_REVIEW",
                found, corrected, false, confirmed);
    }

    public Receipt requestChanges(String draftId, String packetId, FindingRequest input) {
        long actor = reviewer();
        return requestChanges(draftId, packetId, input, actor, () -> {
            if (reviewer() != actor) throw denied();
        }, () -> images.checkPacketForInternalReview(draftId, packetId, input.previewSha256(), actor), null, null);
    }

    Receipt requestWorkflowChanges(String draftId, String packetId, long revision, String digest, FindingRequest input,
            String originalRun, TradeMarketingDraftService.SaleOrigin origin, A2aCredentialContext.Lease lease) {
        if (input == null || !TradeMarketingDraftService.validSaleOrigin(origin) || revision < 1
                || !matches(digest, "[a-f0-9]{64}") || !matches(input.previewSha256(), "[a-f0-9]{64}") || input.reason() == null
                || !matches(input.requestId(), "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !matches(originalRun, "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        long actor = Long.parseLong(lease.authorizationContext().actorId());
        Runnable authorize = () -> TradeMarketingDraftService.authorizeWorkflowDecision(lease);
        String key = "supervised-image-return:" + AuthzCanonicalHash.bodyHash(input.requestId().getBytes(StandardCharsets.UTF_8));
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n", "supervised-trade-image-return:v1",
                originalRun, origin.contentId(), origin.revision().toString(), origin.contentHash(), draftId, Long.toString(revision),
                digest, packetId, input.previewSha256(), input.reason().name()).getBytes(StandardCharsets.UTF_8)));
        return requestChanges(draftId, packetId, new FindingRequest(key, input.previewSha256(), input.reason()), actor, authorize,
                () -> images.checkWorkflowPacket(draftId, packetId, input.previewSha256(), revision, digest, actor, authorize, lease),
                origin, hash);
    }

    private Receipt requestChanges(String draftId, String packetId, FindingRequest input, long actor, Runnable authorize,
            java.util.function.Supplier<TradeMarketingImageCandidateService.PacketCheck> check,
            TradeMarketingDraftService.SaleOrigin origin, byte[] scopedHash) {
        authorize.run();
        if (!matches(draftId, "mtd-" + UUID_PATTERN) || !matches(packetId, "mtp-" + UUID_PATTERN)
                || input == null || !matches(input.requestId(), "[A-Za-z0-9._:-]{1,96}")
                || !matches(input.previewSha256(), "[a-f0-9]{64}") || input.reason() == null) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        if (origin != null) images.requireWorkflowReviewOrigin(draftId, actor, origin);
        byte[] hash = scopedHash != null ? scopedHash : HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n",
                "trade-image-finding:v1", draftId, packetId, input.previewSha256(), input.reason().name())
                .getBytes(StandardCharsets.UTF_8)));
        var prior = byRequest(actor, input.requestId());
        if (prior != null) return replay(prior, hash, authorize);
        try {
            var checked = check.get();
            return Objects.requireNonNull(tx.execute(status -> {
                authorize.run();
                // 和内部确认共用稿头锁；仅当前图片和确切冻结包可首次退回。
                images.lockCheckedPacket(checked, actor, authorize);
                if (origin != null) images.requireWorkflowReviewOrigin(draftId, actor, origin);
                var repeated = byRequest(actor, input.requestId());
                if (repeated != null) return replay(repeated, hash, authorize);
                ensurePending(actor, draftId, packetId);
                String id = "mtf-" + UUID.randomUUID();
                long now = System.currentTimeMillis();
                jdbc.update("""
                        INSERT INTO marketing_trade_image_finding
                          (finding_id,packet_id,actor_user_id,request_id,request_hash,reason_code,recorded_ms)
                        VALUES (?,?,?,?,?,?,?)
                        """, id, packetId, actor, input.requestId(), hash, input.reason().name(), now);
                authorize.run();
                return receipt(id, packetId, draftId, checked.packet().revision(), input.previewSha256(), input.reason(), now);
            }));
        } catch (RagException | AuthzException | DuplicateKeyException failure) {
            var committed = byRequest(actor, input.requestId());
            if (committed != null) return replay(committed, hash, authorize);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    public InternalConfirmation confirmInternal(String draftId, String packetId, InternalRequest input) {
        long actor = reviewer();
        return confirmInternal(draftId, packetId, input, actor, () -> {
            if (reviewer() != actor) throw denied();
        }, () -> images.checkPacketForInternalReview(draftId, packetId, input.previewSha256(), actor), null, null);
    }

    InternalConfirmation confirmWorkflowInternal(String draftId, String packetId, long revision, String digest,
            InternalRequest input, String originalRun, TradeMarketingDraftService.SaleOrigin origin,
            A2aCredentialContext.Lease lease) {
        if (input == null || !TradeMarketingDraftService.validSaleOrigin(origin) || revision < 1
                || !matches(digest, "[a-f0-9]{64}") || !matches(input.previewSha256(), "[a-f0-9]{64}")
                || !Boolean.TRUE.equals(input.humanReviewedDeidentification())
                || !matches(input.requestId(), "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !matches(originalRun, "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        long actor = Long.parseLong(lease.authorizationContext().actorId());
        Runnable authorize = () -> TradeMarketingDraftService.authorizeWorkflowDecision(lease);
        String key = "supervised-image-confirm:" + AuthzCanonicalHash.bodyHash(input.requestId().getBytes(StandardCharsets.UTF_8));
        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n", "supervised-trade-image-confirm:v1",
                originalRun, origin.contentId(), origin.revision().toString(), origin.contentHash(), draftId, Long.toString(revision),
                digest, packetId, input.previewSha256()).getBytes(StandardCharsets.UTF_8)));
        return confirmInternal(draftId, packetId, new InternalRequest(key, input.previewSha256(), true), actor, authorize,
                () -> images.checkWorkflowPacket(draftId, packetId, input.previewSha256(), revision, digest, actor, authorize, lease),
                origin, hash);
    }

    private InternalConfirmation confirmInternal(String draftId, String packetId, InternalRequest input,
            long actor, Runnable authorize, java.util.function.Supplier<TradeMarketingImageCandidateService.PacketCheck> check,
            TradeMarketingDraftService.SaleOrigin origin, byte[] scopedHash) {
        authorize.run();
        if (!matches(draftId, "mtd-" + UUID_PATTERN) || !matches(packetId, "mtp-" + UUID_PATTERN)
                || input == null || !matches(input.requestId(), "[A-Za-z0-9._:-]{1,96}")
                || !matches(input.previewSha256(), "[a-f0-9]{64}") || !Boolean.TRUE.equals(input.humanReviewedDeidentification())) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        if (origin != null) images.requireWorkflowReviewOrigin(draftId, actor, origin);
        var route=input.internalMq();
        if(route!=null&&(scopedHash!=null||origin!=null||internalCaseMq==null))throw denied();
        if(input.requestId().startsWith("hr-mq-internal:"))throw denied();
        // 全部旧外渠路径在原确认处排除此显式类型；开关关闭也不能把这次内部确认转作别的目的。
        String storageKey=route==null?input.requestId():"hr-mq-internal:"+AuthzCanonicalHash.bodyHash(
                input.requestId().getBytes(StandardCharsets.UTF_8));
        var hash = scopedHash != null ? scopedHash : HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash((String.join("\n",
                route==null?"trade-image-internal-deidentification:v1":"trade-image-internal-mq-consent:v1", draftId, packetId, input.previewSha256())
                +(route==null?"":"\n"+route.departmentId()+"\n"+route.operatorUserId()))
                .getBytes(StandardCharsets.UTF_8)));
        var prior = confirmationByRequest(actor, storageKey);
        if (prior != null) return replayConfirmation(prior, hash, authorize);
        try {
            var checked = check.get();
            return Objects.requireNonNull(tx.execute(status -> {
                authorize.run();
                // 内部确认和退回共享草稿头锁；旧修订、被替换的素材或历史退回不能被覆盖。
                images.lockCheckedPacket(checked, actor, authorize);
                if (origin != null) images.requireWorkflowReviewOrigin(draftId, actor, origin);
                var repeated = confirmationByRequest(actor, storageKey);
                if (repeated != null) return replayConfirmation(repeated, hash, authorize);
                ensurePending(actor, draftId, packetId);
                images.readPacketPng(draftId, packetId, actor, authorize);
                String id = "mtv-" + UUID.randomUUID();
                long now = System.currentTimeMillis();
                jdbc.update("""
                        INSERT INTO marketing_trade_image_internal_confirmation
                          (confirmation_id,packet_id,actor_user_id,request_id,request_hash,preview_hash,recorded_ms)
                        VALUES (?,?,?,?,?,?,?)
                        """, id, packetId, actor, storageKey, hash, HexFormat.of().parseHex(input.previewSha256()), now);
                if(route!=null)internalCaseMq.recordAuthor(draftId,packetId,checked.packet().revision(),id,input.previewSha256(),route);
                authorize.run();
                return internalReceipt(id, packetId, draftId, checked.packet().revision(), input.previewSha256(), now);
            }));
        } catch (RagException | AuthzException | DuplicateKeyException failure) {
            var committed = confirmationByRequest(actor, storageKey);
            if (committed != null) return replayConfirmation(committed, hash, authorize);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    private Receipt findingFor(long actor, String draftId, String packetId) {
        return jdbc.query(SELECT + " AND f.packet_id=? AND p.draft_id=?", TradeMarketingImageFindingService::row,
                actor, packetId, draftId).stream().findFirst().map(Stored::receipt).orElse(null);
    }

    private InternalConfirmation confirmationFor(long actor, String draftId, String packetId) {
        return jdbc.query(CONFIRMATION_SELECT + " AND c.packet_id=? AND p.draft_id=?",
                TradeMarketingImageFindingService::confirmationRow, actor, packetId, draftId)
                .stream().findFirst().map(StoredConfirmation::receipt).orElse(null);
    }

    private StoredConfirmation confirmationByRequest(long actor, String requestId) {
        return jdbc.query(CONFIRMATION_SELECT + " AND c.request_id=?", TradeMarketingImageFindingService::confirmationRow,
                actor, requestId).stream().findFirst().orElse(null);
    }

    private static StoredConfirmation confirmationRow(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new StoredConfirmation(internalReceipt(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                HexFormat.of().formatHex(rs.getBytes(5)), rs.getLong(6)), rs.getBytes(7));
    }

    private static InternalConfirmation internalReceipt(String id, String packet, String draft, long revision,
                                                         String digest, long now) {
        return new InternalConfirmation(id, packet, draft, revision, digest, Instant.ofEpochMilli(now), INTERNAL_CONFIRMED, false);
    }

    private static InternalConfirmation replayConfirmation(StoredConfirmation stored, byte[] hash, Runnable authorize) {
        authorize.run();
        if (!MessageDigest.isEqual(stored.requestHash(), hash)) throw conflict();
        return stored.receipt();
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

    private static Receipt replay(Stored prior, byte[] hash, Runnable authorize) {
        authorize.run();
        if (!MessageDigest.isEqual(prior.requestHash(), hash)) throw conflict();
        return prior.receipt();
    }

    static long reviewer() {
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
        String instruction() { return instruction; }
    }

    public record PendingImagePage(List<PendingImage> items, int page, int pageSize, boolean hasMore) { }
    public record PendingImage(String kind, String packetId, String draftId, long revision, String marketingUse,
                               Instant submittedAt, String reviewStatus, String packetPath, String previewPath,
                               String useStatusPath, String readinessPath, boolean publishable) { }
    public record Readiness(String packetId, String draftId, long revision, String status, boolean publishable) { }

    public record FindingRequest(String requestId, String previewSha256, FindingReason reason) { }
    public record Receipt(String findingId, String packetId, String draftId, long revision, String previewSha256,
                          FindingReason reason, String remediation, Instant recordedAt, String reviewStatus,
                          boolean publishable) { }
    public record InternalRequest(String requestId, String previewSha256, Boolean humanReviewedDeidentification,
                                  com.bkanent.marketing.campaign.MarketingHrInternalCaseMq.Route internalMq) {
        public InternalRequest(String id,String preview,Boolean accepted){this(id,preview,accepted,null);}
    }
    public record InternalConfirmation(String confirmationId, String packetId, String draftId, long revision,
                                       String previewSha256, Instant recordedAt, String reviewStatus, boolean publishable) { }
    public record UseStatus(String packetId, long revision, String previewSha256, String imageUuid, long imageVersion,
                            String imageHash, String marketingUse, String publicationStatus, String reviewStatus,
                            Receipt finding, CorrectionRef correction, boolean publishable,
                            @JsonInclude(JsonInclude.Include.NON_NULL) InternalConfirmation internalConfirmation) { }
    public record CorrectionRef(long revision, String draftPath) { }
    private record Stored(Receipt receipt, byte[] requestHash) { }
    private record StoredConfirmation(InternalConfirmation receipt, byte[] requestHash) { }
}
