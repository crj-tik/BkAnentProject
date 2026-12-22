package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.mcp.authz.McpAuthorizationScope;
import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.marketing.draft.DraftSelectionLineage;
import com.bkanent.marketing.draft.TradeCaseImageRightSubject;
import com.bkanent.marketing.draft.TradeCaseGroupRightSubject;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Account delegation and content rights are independent of ownership of the original draft. */
@Service
public class DepartmentPublicationAuthority {
    private static final String BIND = "marketing.campaign.channel.bind";
    private static final String REVIEW = "marketing.campaign.rights.review";
    private static final String DRAFT_WRITE = "marketing.draft.write.own";
    private static final String DRAFT_REVIEW = "marketing.draft.review.own";
    static final String MANAGE = "marketing.campaign.publish.manage";
    private static final String SALES = "SALES_PROMOTION";
    private static final String TRADE_CASE = "TRADE_COMPLETED_CASE";

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private MarketingHrInternalCaseMq internalCaseMq;
    private MarketingHrInternalCaseMq requireInternalCaseMq(){
        if(internalCaseMq==null)throw forbidden();
        return internalCaseMq;
    }
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TradeCaseImageRightSubject caseSubjects;
    private final TradeCaseGroupRightSubject groupSubjects;

    public DepartmentPublicationAuthority(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.caseSubjects = new TradeCaseImageRightSubject(jdbc);
        this.groupSubjects = new TradeCaseGroupRightSubject(jdbc);
    }

    private boolean containsApprovedImage(String draft, Use use) {
        try {
            JsonNode root = json.readTree(draft);
            if (root == null) return false;
            JsonNode assets = root.path("assetRefs");
            return assets.isArray() && assets.valueStream().anyMatch(asset -> {
                JsonNode version = asset.path("version");
                return use.imageUuid().equals(asset.path("assetId").textValue())
                        && version.isIntegralNumber() && version.canConvertToLong() && use.imageVersion() == version.longValue()
                        && use.imageHash().equals(asset.path("contentHash").textValue());
            });
        } catch (JsonProcessingException failure) {
            return false;
        }
    }

    @Transactional
    public Channel bind(long accountId, BindRequest request) {
        long actor = requireChannelAdministrator();
        positive(accountId);
        if (request == null) throw invalid();
        positive(request.departmentId());
        id(request.externalUserId(), 128);
        id(request.endpointKey(), 64);
        if (!request.externalUserId().equals(lockRealAccount(accountId))) throw forbidden();
        Channel previous = lockChannel(accountId);
        if (previous != null && (previous.version() != request.expectedVersion() || !previous.active())) throw stale();
        if (previous == null && request.expectedVersion() != 0) throw stale();
        try {
            if (previous == null) {
                jdbc.update("""
                        INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
                        VALUES(?,?,?,?,?)
                        """, accountId, request.departmentId(), request.externalUserId(), request.endpointKey(), actor);
            } else {
                one(jdbc.update("""
                        UPDATE marketing_department_channel SET department_id=?,external_user_id=?,endpoint_key=?,bound_by=?,
                            binding_version=binding_version+1,updated_at=CURRENT_TIMESTAMP(6)
                        WHERE account_id=? AND binding_version=? AND active=1
                        """, request.departmentId(), request.externalUserId(), request.endpointKey(), actor, accountId, previous.version()));
            }
        } catch (DuplicateKeyException conflict) {
            throw stale();
        }
        requireChannelAdministrator();
        return lockChannel(accountId);
    }

    @Transactional
    public void assign(long accountId, long userId, GrantRequest request) {
        long actor = requireChannelAdministrator();
        positive(accountId);
        positive(userId);
        if (request == null || request.operation() == null || request.active() == null) throw invalid();
        String externalUserId = lockRealAccount(accountId);
        Channel channel = lockChannel(accountId);
        if (channel == null || !channel.active() || channel.version() != request.expectedBindingVersion()) throw stale();
        if (request.active() && !channel.externalUserId().equals(externalUserId)) throw forbidden();
        if (lockGrant(accountId, userId, request.operation()) == null) {
            jdbc.update("""
                    INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
                    VALUES(?,?,?,?,?,?)
                    """, accountId, userId, request.operation().name(), channel.version(), request.active() ? 1 : 0, actor);
        } else {
            jdbc.update("""
                    UPDATE marketing_department_channel_grant SET binding_version=?,active=?,assigned_by=?,updated_at=CURRENT_TIMESTAMP(6)
                    WHERE account_id=? AND actor_user_id=? AND operation=?
                    """, channel.version(), request.active() ? 1 : 0, actor, accountId, userId, request.operation().name());
        }
        requireChannelAdministrator();
    }

    @Transactional
    public String approve(long accountId, RightRequest request) {
        if (request == null || request.use() == null || !SALES.equals(request.use().purpose())) throw invalid();
        Use use = request.use();
        validate(use);
        id(request.evidenceRef(), 128);
        Channel channel = requireLockedGrant(accountId, Operation.RIGHTS_REVIEW);
        if (channel.version() != request.expectedBindingVersion()) throw stale();
        requireApprovedImage(use);
        if (!jdbc.queryForList("""
                SELECT r.right_id FROM marketing_publication_right r
                JOIN marketing_publication_pre_review_right p ON p.right_id=r.right_id
                WHERE r.content_id=? AND r.content_revision=? AND r.content_hash=?
                  AND (r.account_id<>? OR r.binding_version<>?)
                LIMIT 1
                """, String.class, use.contentId(), use.contentRevision(), use.contentHash(),
                channel.accountId(), channel.version()).isEmpty()) throw forbidden();
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,content_hash,
                    image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, accountId, channel.version(), use.contentId(), use.contentRevision(), use.contentHash(),
                use.imageUuid(), use.imageVersion(), use.imageHash(), use.purpose(), actor(), request.evidenceRef());
        requirePermission(Operation.RIGHTS_REVIEW);
        return id;
    }

    @Transactional
    public CaseRightReceipt registerCaseGroupPart(long accountId, GroupPartRequest request) {
        if(request!=null&&internalCaseMq!=null&&internalCaseMq.isInternalGroup(request.target()))return internalCaseMq.approveGroupPart(accountId,request);
        if (request == null || request.position() < 0 || request.position() > 2 || !TRADE_CASE.equals(request.purpose())
                || !Boolean.TRUE.equals(request.evidenceVerified())) throw invalid();
        id(request.requestId(), 96);
        id(request.evidenceRef(), 128);
        validateCaseExpiry(request.expiresAtEpochSecond());
        var proof = lockGroupForRights(accountId, request.expectedBindingVersion(), request.target());
        var specific = proof.part(request.position());
        if (!specific.equals(request.partHash())) throw forbidden();

        // 同一管理员、账号与请求键只恢复同一项；废止或到期后重放不得重新生效。
        String rightId = caseRequestId("group-part", accountId, proof.reviewer(), request.requestId());
        var old = jdbc.query("""
                SELECT confirmation_id,part_position,part_hash,purpose,binding_version,evidence_ref,expires_epoch,revoked_epoch
                FROM marketing_trade_image_group_right WHERE right_id=? AND account_id=? AND reviewer_user_id=? FOR UPDATE
                """, (rs, n) -> new GroupRightFact(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4),
                rs.getLong(5), rs.getString(6), rs.getLong(7), rs.getObject(8) != null), rightId, accountId, proof.reviewer());
        long now = Instant.now().getEpochSecond();
        if (!old.isEmpty()) {
            var entry = old.get(0);
            if (!entry.matches(proof, request)) throw stale();
            requirePermission(Operation.RIGHTS_REVIEW);
            return new CaseRightReceipt(rightId, entry.revoked() ? "RIGHT_REVOKED"
                    : entry.expires() <= now ? "RIGHT_EXPIRED" : "RIGHT_RECORDED", false);
        }
        if (request.expiresAtEpochSecond() <= now) throw invalid();
        one(jdbc.update("""
                INSERT INTO marketing_trade_image_group_right(right_id,account_id,binding_version,confirmation_id,
                    part_position,purpose,part_hash,reviewer_user_id,evidence_ref,expires_epoch)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, rightId, accountId, proof.channel().version(), request.target().confirmationId(), request.position(),
                TRADE_CASE, specific, proof.reviewer(), request.evidenceRef(), request.expiresAtEpochSecond()));
        requirePermission(Operation.RIGHTS_REVIEW);
        return new CaseRightReceipt(rightId, "RIGHT_RECORDED", false);
    }

    @Transactional
    public void revokeCaseGroupPart(long accountId, long expectedBindingVersion, String rightId) {
        if (!AuthzRequestScope.present()) throw forbidden();
        uuid(rightId);
        if(internalCaseMq!=null&&internalCaseMq.revokeGroupPart(accountId,expectedBindingVersion,rightId))return;
        var channel = requireLockedGrant(accountId, Operation.RIGHTS_REVIEW);
        if (channel.version() != expectedBindingVersion) throw stale();
        if (!Boolean.TRUE.equals(jdbc.query("""
                SELECT 1 FROM marketing_trade_image_group_right
                WHERE right_id=? AND account_id=? AND binding_version=? FOR UPDATE
                """, rs -> { return rs.next(); }, rightId, accountId, expectedBindingVersion))) throw forbidden();
        jdbc.update("""
                UPDATE marketing_trade_image_group_right SET revoked_epoch=?,revoked_by=?
                WHERE right_id=? AND revoked_epoch IS NULL
                """, Instant.now().getEpochSecond(), actor(), rightId);
        requirePermission(Operation.RIGHTS_REVIEW);
    }

    @Transactional
    public GroupPreviewHandoffReceipt createGroupPreviewHandoff(long accountId, GroupPreviewHandoffRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmShareReviewedCombination())) throw invalid();
        requireGroupPreviewOwner();
        validateGroupTarget(request.expectedBindingVersion(), request.target());
        id(request.requestId(), 96);
        positive(request.reviewerUserId());
        long owner = actor();
        if (owner == request.reviewerUserId()) throw forbidden();
        var channel = requireLockedGrant(accountId, Operation.PUBLISH);
        if (channel.version() != request.expectedBindingVersion()) throw stale();
        requireGrant(channel, request.reviewerUserId(), Operation.RIGHTS_REVIEW);
        var target = request.target();
        if (groupSubjects.lock(owner, target) == null) throw forbidden();

        var prior = findGroupPreview("h.account_id=? AND h.owner_user_id=? AND h.request_id=?",
                accountId, owner, request.requestId());
        long now = System.currentTimeMillis();
        if (prior != null) {
            if (!prior.target().equals(target) || prior.binding() != channel.version()
                    || prior.reviewer() != request.reviewerUserId() || !prior.active(now)) throw stale();
            requireGroupPreviewOwner();
            return prior.receipt();
        }
        // 同一账号绑定和确认号同时只有一份可用交接；换人需先撤回或等旧交接失效。
        if (Boolean.TRUE.equals(jdbc.query("""
                SELECT 1 FROM marketing_trade_image_group_preview_handoff WHERE account_id=? AND binding_version=?
                  AND confirmation_id=? AND revoked_ms IS NULL AND expires_ms>? LIMIT 1 FOR UPDATE
                """, rs -> { return rs.next(); }, accountId, channel.version(), target.confirmationId(), now))) throw stale();
        String handoff = "mgr-" + UUID.randomUUID();
        long expires = now + 30 * 60_000L;
        one(jdbc.update("""
                INSERT INTO marketing_trade_image_group_preview_handoff(handoff_id,account_id,binding_version,
                    owner_user_id,reviewer_user_id,request_id,confirmation_id,group_hash,created_ms,expires_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, handoff, accountId, channel.version(), owner, request.reviewerUserId(), request.requestId(),
                target.confirmationId(), java.util.HexFormat.of().parseHex(target.groupHash()), now, expires));
        requireGroupPreviewOwner();
        return new GroupPreviewHandoffReceipt(handoff, Instant.ofEpochMilli(expires), "REVIEW_PREVIEW_SHARED", false);
    }

    @Transactional
    public void revokeGroupPreviewHandoff(long accountId, String handoff, long bindingVersion) {
        requireGroupPreviewOwner();
        if(handoff!=null&&handoff.startsWith("mgi-")){requireInternalCaseMq().revokeGroupReview(accountId,handoff,bindingVersion);return;}
        groupId(handoff, "mgr-");
        positive(bindingVersion);
        var channel = requireLockedGrant(accountId, Operation.PUBLISH);
        var row = findGroupPreview("h.account_id=? AND h.handoff_id=?", accountId, handoff);
        if (row == null || row.owner() != actor() || channel.version() != bindingVersion || row.binding() != bindingVersion) {
            throw forbidden();
        }
        jdbc.update("""
                UPDATE marketing_trade_image_group_preview_handoff SET revoked_ms=? WHERE handoff_id=? AND revoked_ms IS NULL
                """, System.currentTimeMillis(), handoff);
        requireGroupPreviewOwner();
    }

    @Transactional
    public GroupPreviewView readGroupReviewPreview(long accountId, String handoff) {
        if(handoff!=null&&handoff.startsWith("mgi-"))return requireInternalCaseMq().reviewGroup(accountId,handoff);
        var row = requireGroupPreviewReviewer(accountId, handoff);
        var copy = groupSubjects.lockReviewCopy(row.owner(), row.target());
        if (copy == null) throw forbidden();
        requirePermission(Operation.RIGHTS_REVIEW);
        if (!row.active(System.currentTimeMillis())) throw forbidden();
        return new GroupPreviewView(handoff, row.target().groupHash(), copy.title(), copy.body(), copy.contentDigest(),
                copy.orderedPreviewSha256(), false);
    }

    @Transactional
    public TradeCaseGroupRightSubject.ReviewImage readGroupReviewImage(long accountId, String handoff, int position) {
        if (position != 1 && position != 2) throw invalid();
        if(handoff!=null&&handoff.startsWith("mgi-"))return requireInternalCaseMq().reviewGroupImage(accountId,handoff,position);
        var row = requireGroupPreviewReviewer(accountId, handoff);
        var image = groupSubjects.lockReviewImage(row.owner(), row.target(), position);
        if (image == null) throw forbidden();
        requirePermission(Operation.RIGHTS_REVIEW);
        if (!row.active(System.currentTimeMillis())) throw forbidden();
        return image;
    }

    @Transactional
    public GroupFinalApprovalReceipt approveGroupReview(long accountId, String handoffId, GroupFinalApprovalRequest request) {
        if(request!=null&&handoffId!=null&&handoffId.startsWith("mgi-"))return requireInternalCaseMq().approveGroupFinal(accountId,handoffId,request);
        if (request == null || !Boolean.TRUE.equals(request.confirmDeidentifiedCombination())
                || !isSha(request.groupHash()) || !isSha(request.contentDigest()) || request.orderedPreviewSha256() == null
                || request.orderedPreviewSha256().size() != 2
                || request.orderedPreviewSha256().stream().anyMatch(h -> !isSha(h))) throw invalid();
        id(request.requestId(), 96);
        groupId(request.sourceProofId(), "mgl-");
        var ids = requireGroupRightIds(request.bodyRightId(), request.firstImageRightId(), request.secondImageRightId());
        var handoff = requireGroupPreviewReviewer(accountId, handoffId);
        if (handoff.binding() != request.expectedBindingVersion() || !handoff.target().groupHash().equals(request.groupHash())) {
            throw stale();
        }
        var proof = lockGroupForRights(accountId, handoff.binding(), handoff.target());
        var subject = proof.group();
        if (!subject.bodyHash().equals(request.contentDigest())
                || !groupPreviewHashes(subject).equals(request.orderedPreviewSha256())) throw stale();

        // 阅览、明确人工确认、三条当前用权和源回执是不同证据；缺一项都没有终审写入。
        var rights = verifyLockedGroupFinalEvidence(accountId, proof, ids);
        var source = lockGroupSourceWitness(handoff.owner(), handoff.target(), subject, request.sourceProofId());
        long sourceExpires = source.expires();
        requireFreshGroupApproval(handoff, sourceExpires, rights);
        byte[] digest = groupApprovalDigest(rights.evidenceDigest(), handoffId, request.sourceProofId(), subject);
        var prior = jdbc.query("""
                SELECT decision_id,evidence_hash,approved_ms FROM marketing_trade_image_group_final_approval
                WHERE account_id=? AND reviewer_user_id=? AND request_id=? FOR UPDATE
                """, rs -> {
            if (!rs.next()) return null;
            if (!java.security.MessageDigest.isEqual(digest, rs.getBytes(2))) throw stale();
            return groupApprovalReceipt(rs.getString(1), rs.getLong(3));
        }, accountId, handoff.reviewer(), request.requestId());
        if (prior != null) {
            requireFreshGroupApproval(handoff, sourceExpires, rights);
            return prior;
        }

        long now = System.currentTimeMillis();
        String decisionId = "mgd-" + UUID.randomUUID();
        try {
            one(jdbc.update("""
                    INSERT INTO marketing_trade_image_group_final_approval(decision_id,account_id,binding_version,
                        owner_user_id,reviewer_user_id,confirmation_id,handoff_id,source_proof_id,request_id,
                        evidence_hash,body_right_id,first_image_right_id,second_image_right_id,approved_ms)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, decisionId, accountId, handoff.binding(), handoff.owner(), handoff.reviewer(),
                    handoff.target().confirmationId(), handoffId, request.sourceProofId(), request.requestId(),
                    digest, ids.get(0), ids.get(1), ids.get(2), now));
        } catch (DuplicateKeyException repeatedCombination) {
            // 换请求号不等于重新审了另一套合法用权，不能给同一确切组合重复终审。
            throw stale();
        }
        requireFreshGroupApproval(handoff, sourceExpires, rights);
        return groupApprovalReceipt(decisionId, now);
    }

    @Transactional
    public GroupPreparationReceipt prepareGroupPublication(long accountId, GroupPreparationRequest request) {
        var target = lockApprovedGroupQueueTarget(accountId, request);
        // 准备回执只提供摘要，不签发可以缓存的投递凭据。
        return new GroupPreparationReceipt(target.decisionId(), target.ref().groupHash(), target.bodyHash(),
                target.images().stream().map(GroupQueueImage::previewSha256).toList(), "PREPARATION_VERIFIED", false);
    }

    GroupQueueTarget lockApprovedGroupQueueTarget(long accountId, GroupPreparationRequest request) {
        if (request == null) throw invalid();
        requireGroupPreviewOwner();
        validateGroupTarget(request.expectedBindingVersion(), request.target());
        groupId(request.decisionId(), "mgd-");
        var channel = requireLockedGrant(accountId, Operation.PUBLISH);
        if (channel.version() != request.expectedBindingVersion()) throw stale();
        long owner = actor();
        var historical = readStoredGroupApproval(accountId, channel.version(), owner, request.decisionId());
        if (historical == null || !historical.confirmation().equals(request.target().confirmationId())
                || historical.reviewer() == owner) throw forbidden();
        var handoff = findGroupPreview("h.account_id=? AND h.handoff_id=?", accountId, historical.handoff());
        if (handoff == null || handoff.revoked() || handoff.binding() != channel.version() || handoff.owner() != owner
                || handoff.reviewer() != historical.reviewer() || !handoff.target().equals(request.target())
                || historical.approved() < handoff.created() || historical.approved() >= handoff.expires()) {
            throw forbidden();
        }

        // 准备只使用同账号当前作者与原终审的确切三条许可；不从“又有新许可”推定旧决定仍可用。
        requireGrant(channel, historical.reviewer(), Operation.RIGHTS_REVIEW);
        var subject = groupSubjects.lock(owner, request.target());
        if (subject == null) throw forbidden();
        var proof = new GroupRightProof(channel, historical.reviewer(), request.target(), subject);
        var exactIds = requireGroupRightIds(historical.bodyRight(), historical.firstImageRight(), historical.secondImageRight());
        long earliestExpiry = lockExactGroupRights(proof, exactIds);
        var source = lockGroupSourceWitness(owner, request.target(), subject, historical.sourceProof());
        // 来源窗口只证明终审当时确实查过 Listing；准备不因调价或普通下架再查一次房源。
        if (historical.approved() < source.checked() || historical.approved() >= source.expires()) throw forbidden();
        var exactDigest = groupApprovalDigest(groupLocalEvidenceDigest(accountId, proof, exactIds),
                historical.handoff(), historical.sourceProof(), subject);
        if (!java.security.MessageDigest.isEqual(historical.digest(), exactDigest)) throw forbidden();

        requireGroupPreviewOwner();
        requirePermission(Operation.PUBLISH);
        if (earliestExpiry <= Instant.now().getEpochSecond()) throw forbidden();
        var images = new java.util.ArrayList<GroupQueueImage>(2);
        for (int index = 0; index < subject.images().size(); index++) {
            var image = subject.images().get(index);
            images.add(new GroupQueueImage(index + 1, image.imageUuid(), image.imageVersion(), image.imageHash(),
                    image.previewSha256(), exactIds.get(index + 1)));
        }
        return new GroupQueueTarget(owner, channel.departmentId(), accountId, channel.version(), request.decisionId(),
                request.target(), subject.bodyHash(), exactIds.get(0), java.util.HexFormat.of().formatHex(exactDigest),
                List.copyOf(images), earliestExpiry);
    }

    private StoredGroupApproval readStoredGroupApproval(long accountId, long version, long owner, String decisionId) {
        return jdbc.query("""
                SELECT reviewer_user_id,confirmation_id,handoff_id,source_proof_id,
                       evidence_hash,body_right_id,first_image_right_id,second_image_right_id,approved_ms
                FROM marketing_trade_image_group_final_approval
                WHERE decision_id=? AND account_id=? AND binding_version=? AND owner_user_id=?
                """, rs -> rs.next() ? new StoredGroupApproval(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getBytes(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getLong(9)) : null,
                decisionId, accountId, version, owner);
    }

    private GroupSourceWindow lockGroupSourceWitness(long owner, TradeCaseGroupRightSubject.Target target,
            TradeCaseGroupRightSubject.Subject subject, String sourceProof) {
        var row = jdbc.query("""
                SELECT checked_ms,expires_ms FROM marketing_trade_image_group_source_proof
                WHERE proof_id=? AND actor_user_id=? AND confirmation_id=? AND evidence_hash=? FOR UPDATE
                """, rs -> rs.next() ? new GroupSourceWindow(rs.getLong(1), rs.getLong(2)) : null,
                sourceProof, owner, target.confirmationId(), TradeCaseGroupRightSubject.sourceHash(owner, target, subject));
        if (row == null) throw forbidden();
        return row;
    }

    private static List<String> groupPreviewHashes(TradeCaseGroupRightSubject.Subject subject) {
        return subject.images().stream().map(com.bkanent.marketing.draft.TradeMarketingImageCandidateService.GroupImage::previewSha256)
                .toList();
    }

    private static byte[] groupApprovalDigest(String localRightsDigest, String handoffId, String sourceProofId,
                                               TradeCaseGroupRightSubject.Subject subject) {
        var previews = groupPreviewHashes(subject);
        return java.util.HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n",
                "trade-case:group-final-approval:v1", localRightsDigest, handoffId, sourceProofId,
                subject.bodyHash(), previews.get(0), previews.get(1)).getBytes(StandardCharsets.UTF_8)));
    }

    private record GroupSourceWindow(long checked, long expires) { }
    private record StoredGroupApproval(long reviewer, String confirmation, String handoff, String sourceProof,
            byte[] digest, String bodyRight, String firstImageRight, String secondImageRight, long approved) { }
    public record GroupPreparationRequest(long expectedBindingVersion, String decisionId, TradeCaseGroupRightSubject.Target target) { }
    record GroupQueueTarget(long owner, long department, long account, long binding, String decisionId,
                            TradeCaseGroupRightSubject.Target ref, String bodyHash, String bodyRightId,
                            String approvalDigest, List<GroupQueueImage> images, long rightsExpire) { }
    record GroupQueueImage(int position, String imageUuid, long imageVersion, String imageHash,
                           String previewSha256, String rightId) {
        DepartmentPublicationDeliveryLedger.RightUse rightUse() {
            return new DepartmentPublicationDeliveryLedger.RightUse(rightId, imageUuid, imageVersion, imageHash, TRADE_CASE);
        }
    }
    public record GroupPreparationReceipt(String decisionId, String groupHash, String contentDigest,
            List<String> orderedPreviewSha256, String status, boolean publishable) { }

    private static void requireFreshGroupApproval(GroupPreviewHandoff handoff, long sourceExpires,
                                                  LocalGroupFinalEvidence rights) {
        requirePermission(Operation.RIGHTS_REVIEW);
        long now = System.currentTimeMillis();
        if (!handoff.active(now) || sourceExpires <= now || rights.earliestExpiry() <= now / 1000) throw forbidden();
    }

    private static boolean isSha(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    private static GroupFinalApprovalReceipt groupApprovalReceipt(String decisionId, long approved) {
        return new GroupFinalApprovalReceipt(decisionId, Instant.ofEpochMilli(approved), "APPROVED_INTERNAL", false);
    }

    public record GroupFinalApprovalRequest(long expectedBindingVersion, String requestId, String groupHash, String contentDigest,
            List<String> orderedPreviewSha256, String sourceProofId, String bodyRightId, String firstImageRightId,
            String secondImageRightId, Boolean confirmDeidentifiedCombination) { }
    public record GroupFinalApprovalReceipt(String decisionId, Instant approvedAt, String status, boolean publishable) { }

    private GroupPreviewHandoff requireGroupPreviewReviewer(long accountId, String handoff) {
        if (!AuthzRequestScope.present()) throw forbidden();
        groupId(handoff, "mgr-");
        var channel = requireLockedGrant(accountId, Operation.RIGHTS_REVIEW);
        var row = findGroupPreview("h.account_id=? AND h.handoff_id=?", accountId, handoff);
        // 每次读图都重验明确受托人及同部门当前绑定，拿到链接或具备用权角色不代表能读。
        if (row == null || row.reviewer() != actor() || row.owner() == row.reviewer()
                || row.binding() != channel.version() || !row.active(System.currentTimeMillis())) throw forbidden();
        requireGrant(channel, row.owner(), Operation.PUBLISH);
        return row;
    }

    private GroupPreviewHandoff findGroupPreview(String criteria, Object... params) {
        return jdbc.query("""
                SELECT h.handoff_id,h.binding_version,h.owner_user_id,h.reviewer_user_id,h.expires_ms,
                       h.revoked_ms,h.group_hash,c.draft_id,c.revision,c.group_id,c.submission_id,c.confirmation_id,h.created_ms
                FROM marketing_trade_image_group_preview_handoff h
                JOIN marketing_trade_image_group_confirmation c ON c.confirmation_id=h.confirmation_id
                   AND c.actor_user_id=h.owner_user_id AND c.group_hash=h.group_hash
                WHERE
                """ + criteria, rs -> rs.next() ? new GroupPreviewHandoff(rs.getString(1), rs.getLong(2),
                rs.getLong(3), rs.getLong(4), rs.getLong(13), rs.getLong(5), rs.getObject(6) != null,
                new TradeCaseGroupRightSubject.Target(rs.getString(8), rs.getLong(9), rs.getString(10),
                        java.util.HexFormat.of().formatHex(rs.getBytes(7)), rs.getString(11), rs.getString(12))) : null, params);
    }

    private static void requireGroupPreviewOwner() {
        if (!AuthzRequestScope.present()) throw forbidden();
        requirePublicationPermission(DRAFT_WRITE);
    }

    private record GroupPreviewHandoff(String id, long binding, long owner, long reviewer, long created, long expires, boolean revoked,
                                       TradeCaseGroupRightSubject.Target target) {
        boolean active(long now) { return !revoked && expires > now; }
        GroupPreviewHandoffReceipt receipt() {
            return new GroupPreviewHandoffReceipt(id, Instant.ofEpochMilli(expires), "REVIEW_PREVIEW_SHARED", false);
        }
    }

    public record GroupPreviewHandoffRequest(long expectedBindingVersion, TradeCaseGroupRightSubject.Target target,
            String requestId, long reviewerUserId, Boolean confirmShareReviewedCombination) { }
    public record GroupPreviewHandoffReceipt(String handoffId, Instant expiresAt, String status, boolean publishable) { }
    public record GroupPreviewView(String handoffId, String groupHash, String title, String body, String contentDigest,
                                   List<String> orderedPreviewSha256, boolean publishable) { }

    @Transactional
    public GroupRightsCoverage inspectCaseGroupParts(long accountId, long expectedBindingVersion,
            TradeCaseGroupRightSubject.Target target) {
        return groupRightsCoverage(lockGroupForRights(accountId, expectedBindingVersion, target));
    }

    @Transactional
    public GroupRightsReviewView inspectCaseGroupForRegistration(long accountId, GroupRightsInspection input) {
        if (input == null) throw invalid();
        if(internalCaseMq!=null&&internalCaseMq.isInternalGroup(input.target()))return internalCaseMq.inspectGroup(accountId,input);
        var proof = lockGroupForRights(accountId, input.expectedBindingVersion(), input.target());
        // 精确人工确认引用仅能换取三项摘要和当前有效状态，不开放原稿、原图、审核员身份或许可原件。
        return new GroupRightsReviewView(TRADE_CASE, List.of(proof.part(0), proof.part(1), proof.part(2)),
                groupRightsCoverage(proof));
    }

    LocalGroupFinalEvidence verifyLocalGroupFinalEvidence(long accountId, LocalGroupFinalCheck request) {
        // 未来终审调用方应在自己的写事务内持锁校验；内部方法不能依赖自调用的事务代理。
        requireDispatchTransaction();
        if (request == null || !Boolean.TRUE.equals(request.confirmDeidentifiedCombination())) throw invalid();
        var exactIds = requireGroupRightIds(request.bodyRightId(), request.firstImageRightId(), request.secondImageRightId());
        var proof = lockGroupForRights(accountId, request.expectedBindingVersion(), request.target());
        return verifyLockedGroupFinalEvidence(accountId, proof, exactIds);
    }

    private static List<String> requireGroupRightIds(String bodyRight, String firstRight, String secondRight) {
        uuid(bodyRight);
        uuid(firstRight);
        uuid(secondRight);
        var exactIds = List.of(bodyRight, firstRight, secondRight);
        if (new java.util.HashSet<>(exactIds).size() != 3) throw invalid();
        return exactIds;
    }

    private LocalGroupFinalEvidence verifyLockedGroupFinalEvidence(long accountId, GroupRightProof proof, List<String> exactIds) {
        long expiry = lockExactGroupRights(proof, exactIds);
        requirePermission(Operation.RIGHTS_REVIEW);
        // 当前仅校验本地冻结证据与逐项许可，不代替 Listing 的权威事实。
        return new LocalGroupFinalEvidence(groupLocalEvidenceDigest(accountId, proof, exactIds), expiry,
                "LOCAL_EVIDENCE_VERIFIED", false);
    }

    private long lockExactGroupRights(GroupRightProof proof, List<String> exactIds) {
        long earliestExpiry = Long.MAX_VALUE;
        // 终审候选必须明确绑定三条确切权利。按正文、首图、次图逐项锁定，不从“覆盖齐备”自动补证。
        for (int position = 0; position < exactIds.size(); position++) {
            var expiration = lockExactGroupPart(proof, position, exactIds.get(position));
            if (expiration == null) throw forbidden();
            earliestExpiry = Math.min(earliestExpiry, expiration);
        }
        if (earliestExpiry <= Instant.now().getEpochSecond()) throw forbidden();
        return earliestExpiry;
    }

    private static String groupLocalEvidenceDigest(long accountId, GroupRightProof proof, List<String> exactIds) {
        var group = proof.group();
        var target = proof.target();
        return AuthzCanonicalHash.bodyHash(String.join("\n", "trade-case:group-final-local:v1",
                Long.toString(accountId), Long.toString(proof.channel().departmentId()),
                Long.toString(proof.channel().version()), Long.toString(proof.reviewer()), TRADE_CASE,
                target.draftId(), Long.toString(target.revision()), target.groupId(), target.groupHash(),
                target.submissionId(), target.confirmationId(), Long.toString(group.listingId()),
                group.listingVersion(), group.basisRef(), proof.part(0), exactIds.get(0),
                proof.part(1), exactIds.get(1), proof.part(2), exactIds.get(2)).getBytes(StandardCharsets.UTF_8));
    }

    private Long lockExactGroupPart(GroupRightProof proof, int position, String rightId) {
        return jdbc.query("""
                SELECT part_hash,expires_epoch FROM marketing_trade_image_group_right
                WHERE right_id=? AND account_id=? AND binding_version=? AND confirmation_id=?
                  AND part_position=? AND purpose=? AND revoked_epoch IS NULL FOR UPDATE
                """, rs -> rs.next() && proof.part(position).equals(rs.getString(1)) ? rs.getLong(2) : null,
                rightId, proof.channel().accountId(), proof.channel().version(), proof.target().confirmationId(),
                position, TRADE_CASE);
    }

    record LocalGroupFinalCheck(long expectedBindingVersion, TradeCaseGroupRightSubject.Target target, String bodyRightId,
                                String firstImageRightId, String secondImageRightId, Boolean confirmDeidentifiedCombination) { }
    record LocalGroupFinalEvidence(String evidenceDigest, long earliestExpiry, String status, boolean publishable) { }

    private GroupRightsCoverage groupRightsCoverage(GroupRightProof proof) {
        long now = Instant.now().getEpochSecond();
        boolean[] active = new boolean[3];
        // 用权必须逐项覆盖同账号当前绑定、同决定和同版本；缺一项不报齐，齐全也不是终审。
        jdbc.query("""
                SELECT part_position,part_hash FROM marketing_trade_image_group_right
                WHERE account_id=? AND binding_version=? AND confirmation_id=? AND purpose=?
                  AND expires_epoch>? AND revoked_epoch IS NULL FOR UPDATE
                """, rs -> {
            int position = rs.getInt(1);
            if (position >= 0 && position <= 2 && proof.part(position).equals(rs.getString(2))) active[position] = true;
        }, proof.channel().accountId(), proof.channel().version(), proof.target().confirmationId(), TRADE_CASE, now);
        requirePermission(Operation.RIGHTS_REVIEW);
        return new GroupRightsCoverage(active[0], active[1], active[2], active[0] && active[1] && active[2], false);
    }

    private GroupRightProof lockGroupForRights(long accountId, long bindingVersion, TradeCaseGroupRightSubject.Target target) {
        if (!AuthzRequestScope.present()) throw forbidden();
        validateGroupTarget(bindingVersion, target);
        var channel = requireLockedGrant(accountId, Operation.RIGHTS_REVIEW);
        if (channel.version() != bindingVersion) throw stale();
        long reviewer = actor();
        Long owner = jdbc.query("SELECT actor_user_id FROM marketing_trade_draft WHERE draft_id=? FOR UPDATE",
                rs -> rs.next() ? rs.getLong(1) : null, target.draftId());
        if (owner == null || owner == reviewer) throw forbidden();
        requireGrant(channel, owner, Operation.PUBLISH);
        var group = groupSubjects.lock(owner, target);
        if (group == null) throw forbidden();
        return new GroupRightProof(channel, reviewer, target, group);
    }

    private static void validateGroupTarget(long bindingVersion, TradeCaseGroupRightSubject.Target target) {
        positive(bindingVersion);
        if (target == null || target.groupHash() == null || !target.groupHash().matches("[a-f0-9]{64}")) throw invalid();
        groupId(target.draftId(), "mtd-");
        groupId(target.groupId(), "mtg-");
        groupId(target.submissionId(), "mgs-");
        groupId(target.confirmationId(), "mgc-");
        positive(target.revision());
    }

    private static void groupId(String value, String prefix) {
        if (value == null || !value.startsWith(prefix)) throw invalid();
        uuid(value.substring(prefix.length()));
    }

    static String frozenGroupImagePart(String groupHash, int position, String candidate, String uuid, long version,
            String imageHash, String previewHash) {
        return AuthzCanonicalHash.bodyHash(String.join("\n", "trade-case:group-image-right:v1", groupHash,
                Integer.toString(position), candidate, uuid, Long.toString(version), imageHash, previewHash)
                .getBytes(StandardCharsets.UTF_8));
    }

    private record GroupRightProof(Channel channel, long reviewer, TradeCaseGroupRightSubject.Target target,
                                   TradeCaseGroupRightSubject.Subject group) {
        String part(int position) {
            if (position == 0) return group.bodyHash();
            var image = group.images().get(position - 1);
            return frozenGroupImagePart(target.groupHash(), position, image.candidateId(), image.imageUuid(),
                    image.imageVersion(), image.imageHash(), image.previewSha256());
        }
    }

    private record GroupRightFact(String confirmation, int position, String partHash, String purpose, long binding,
                                  String evidence, long expires, boolean revoked) {
        boolean matches(GroupRightProof proof, GroupPartRequest request) {
            return confirmation.equals(proof.target().confirmationId()) && position == request.position()
                    && partHash.equals(request.partHash()) && purpose.equals(request.purpose())
                    && binding == proof.channel().version() && evidence.equals(request.evidenceRef())
                    && expires == request.expiresAtEpochSecond();
        }
    }

    public record GroupPartRequest(long expectedBindingVersion, TradeCaseGroupRightSubject.Target target, String requestId,
                                   int position, String partHash, String purpose, String evidenceRef, long expiresAtEpochSecond,
                                   Boolean evidenceVerified) { }
    public record GroupRightsCoverage(boolean body, boolean firstImage, boolean secondImage, boolean allRecorded,
                                      boolean publishable) { }
    public record GroupRightsInspection(long expectedBindingVersion, TradeCaseGroupRightSubject.Target target) { }
    public record GroupRightsReviewView(String purpose, List<String> partHashes, GroupRightsCoverage coverage) { }

    @Transactional
    public CaseRightReceipt approveCaseImage(long accountId, CaseRightRequest request) {
        if (request == null || request.target() == null) throw invalid();
        if(Boolean.TRUE.equals(request.internalDepartmentMq()))return requireInternalCaseMq().approve(accountId,
                request.expectedBindingVersion(),request.requestId(),request.target(),request.evidenceRef(),request.expiresAtEpochSecond(),"IMAGE");
        id(request.evidenceRef(), 128);
        Long expires = request.expiresAtEpochSecond();
        if (expires != null) validateCaseExpiry(expires);
        var proof = lockCaseForReviewer(accountId, request.expectedBindingVersion(), request.requestId(), request.target());
        var channel = proof.channel();
        long reviewer = proof.reviewer();
        var subject = proof.subject();
        Use use = caseUse(subject);
        // 渠道行锁串行化，同号只回原权利；撤回后按同号重放不能重新生效。
        String id = UUID.nameUUIDFromBytes(String.join("\n", "trade-case-right:v1", Long.toString(accountId),
                Long.toString(reviewer), request.requestId()).getBytes(StandardCharsets.UTF_8)).toString();
        var prior = jdbc.query("""
                SELECT account_id,binding_version,content_id,content_revision,content_hash,image_uuid,image_version,image_hash,
                       purpose,approved_by,evidence_ref,revoked_at
                FROM marketing_publication_right WHERE right_id=? FOR UPDATE
                """, (rs, n) -> new ExistingCaseRight(rs.getLong(1), rs.getLong(2), new Use(rs.getString(3),
                rs.getLong(4), rs.getString(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9)),
                rs.getLong(10), rs.getString(11), rs.getTimestamp(12) == null), id);
        if (!prior.isEmpty()) {
            var existing = prior.get(0);
            if (existing.account() != accountId || existing.bindingVersion() != channel.version()
                    || existing.reviewer() != reviewer || !use.equals(existing.use())
                    || !request.evidenceRef().equals(existing.evidence())) throw stale();
            if (!java.util.Objects.equals(expires, lockCaseImageExpiry(id))) throw stale();
            requirePermission(Operation.RIGHTS_REVIEW);
            return new CaseRightReceipt(id, !existing.active() ? "RIGHT_REVOKED"
                    : expires != null && expires <= Instant.now().getEpochSecond() ? "RIGHT_EXPIRED" : "RIGHT_RECORDED", false);
        }
        jdbc.update("""
                INSERT INTO marketing_publication_right(right_id,account_id,binding_version,content_id,content_revision,content_hash,
                    image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, accountId, channel.version(), use.contentId(), use.contentRevision(), use.contentHash(),
                use.imageUuid(), use.imageVersion(), use.imageHash(), use.purpose(), reviewer, request.evidenceRef());
        if (expires != null) {
            if (expires <= Instant.now().getEpochSecond()) throw invalid();
            jdbc.update("INSERT INTO marketing_case_image_expiry(right_id,expires_epoch) VALUES(?,?)", id, expires);
        }
        requirePermission(Operation.RIGHTS_REVIEW);
        return new CaseRightReceipt(id, "RIGHT_RECORDED", false);
    }

    void requireCaseImageRight(long accountId, long bindingVersion, CaseImageTarget target, String rightId) {
        requireDispatchTransaction();
        validateCaseTarget(target);
        uuid(rightId);
        Channel channel = requireLockedGrant(accountId, Operation.PUBLISH);
        if (channel.version() != bindingVersion) throw stale();
        var subject = caseSubjects.lock(target.draftId(), target.packetId(), target.revision(), target.previewSha256());
        if (subject == null || subject.owner() != actor()) throw forbidden();
        // 这里只核精确素材用权；不作发布批准，不因价格或普通下架重查房源。
        findScopedRight(channel, caseUse(subject), rightId);
        Long expires = lockCaseImageExpiry(rightId);
        if (expires != null && expires <= Instant.now().getEpochSecond()) throw forbidden();
        requirePermission(Operation.PUBLISH);
    }

    @Transactional
    public CaseRightReceipt approveCaseBody(long accountId, CaseBodyRightRequest request) {
        if (request == null) throw invalid();
        if(Boolean.TRUE.equals(request.internalDepartmentMq()))return requireInternalCaseMq().approve(accountId,
                request.expectedBindingVersion(),request.requestId(),request.target(),request.evidenceRef(),request.expiresAtEpochSecond(),"BODY");
        id(request.evidenceRef(), 128);
        // 记录核验过的外部引用及到期时间，不接收许可原文，也不将引用视为系统鉴真结果。
        validateCaseExpiry(request.expiresAtEpochSecond());
        var proof = lockCaseForReviewer(accountId, request.expectedBindingVersion(), request.requestId(), request.target());
        var subject = proof.subject();
        String rightId = caseRequestId("body", accountId, proof.reviewer(), request.requestId());
        var previous = jdbc.query("""
                SELECT account_id,binding_version,owner_user_id,draft_id,revision,body_hash,reviewer_user_id,
                       evidence_ref,expires_epoch,revoked_at
                FROM marketing_case_body_right WHERE right_id=? FOR UPDATE
                """, (rs, n) -> new BodyRight(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getLong(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getLong(9), rs.getTimestamp(10) != null), rightId);
        if (!previous.isEmpty()) {
            var old = previous.get(0);
            if (!old.matches(proof.channel(), subject) || old.reviewer() != proof.reviewer()
                    || !old.evidence().equals(request.evidenceRef()) || old.expires() != request.expiresAtEpochSecond()) throw stale();
            requirePermission(Operation.RIGHTS_REVIEW);
            return new CaseRightReceipt(rightId, old.revoked() ? "RIGHT_REVOKED"
                    : old.expires() <= Instant.now().getEpochSecond() ? "RIGHT_EXPIRED" : "RIGHT_RECORDED", false);
        }
        if (request.expiresAtEpochSecond() <= Instant.now().getEpochSecond()) throw invalid();
        jdbc.update("""
                INSERT INTO marketing_case_body_right(right_id,account_id,binding_version,owner_user_id,draft_id,revision,
                    body_hash,reviewer_user_id,evidence_ref,expires_epoch)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, rightId, accountId, proof.channel().version(), subject.owner(), subject.draftId(),
                subject.revision(), subject.bodyHash(), proof.reviewer(), request.evidenceRef(), request.expiresAtEpochSecond());
        requirePermission(Operation.RIGHTS_REVIEW);
        return new CaseRightReceipt(rightId, "RIGHT_RECORDED", false);
    }

    @Transactional
    public void revokeCaseBody(long accountId, String rightId) {
        uuid(rightId);
        if(internalCaseMq!=null&&internalCaseMq.revokeIfOwned(accountId,rightId,"BODY"))return;
        Channel channel = requireLockedGrant(accountId, Operation.RIGHTS_REVIEW);
        // 同部门授权员可撤，但不能跨账号或沿用已失效的绑定回执；同号重复撤回不改历史。
        Integer found = jdbc.query("""
                SELECT 1 FROM marketing_case_body_right WHERE right_id=? AND account_id=? AND binding_version=? FOR UPDATE
                """, rs -> rs.next() ? 1 : null, rightId, accountId, channel.version());
        if (found == null) throw forbidden();
        jdbc.update("""
                UPDATE marketing_case_body_right SET revoked_at=CURRENT_TIMESTAMP(6), revoked_by=?
                WHERE right_id=? AND revoked_at IS NULL
                """, actor(), rightId);
        requirePermission(Operation.RIGHTS_REVIEW);
    }

    @Transactional
    public CaseFinalReceipt approveCaseFinal(long accountId, CaseFinalRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirmDeidentifiedCombination())) throw invalid();
        if(Boolean.TRUE.equals(request.internalDepartmentMq()))return requireInternalCaseMq().approveFinal(accountId,request);
        uuid(request.bodyRightId());
        uuid(request.imageRightId());
        var proof = lockCaseForReviewer(accountId, request.expectedBindingVersion(), request.requestId(), request.target());
        var subject = proof.subject();
        // 审的必须是本次完整图文；既不借用纯文案旧审，也不因重试跳过当前用权。
        requireCurrentCaseRights(proof.channel(), subject, request.bodyRightId(), request.imageRightId());
        String decisionId = caseRequestId("final", accountId, proof.reviewer(), request.requestId());
        var previous = jdbc.query("""
                SELECT account_id,binding_version,reviewer_user_id,frozen_hash,body_right_id,image_right_id
                FROM marketing_case_final_approval WHERE decision_id=? FOR UPDATE
                """, (rs, n) -> new FinalCaseDecision(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getString(5), rs.getString(6)), decisionId);
        var expected = new FinalCaseDecision(accountId, proof.channel().version(), proof.reviewer(), subject.frozenHash(),
                request.bodyRightId(), request.imageRightId());
        if (previous.isEmpty()) {
            try {
                jdbc.update("""
                        INSERT INTO marketing_case_final_approval(decision_id,account_id,binding_version,owner_user_id,
                            reviewer_user_id,draft_id,packet_id,revision,preview_hash,body_hash,frozen_hash,basis_ref,
                            body_right_id,image_right_id)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, decisionId, accountId, proof.channel().version(), subject.owner(), proof.reviewer(),
                        subject.draftId(), request.target().packetId(), subject.revision(), request.target().previewSha256(),
                        subject.bodyHash(), subject.frozenHash(), subject.basisRef(), request.bodyRightId(), request.imageRightId());
            } catch (DuplicateKeyException duplicateCombination) {
                // 相同渠道、冻结图文及用权只能落一笔；新请求不能重复审批。
                throw stale();
            }
        } else if (!expected.equals(previous.get(0))) throw stale();
        requirePermission(Operation.RIGHTS_REVIEW);
        return new CaseFinalReceipt(decisionId, "APPROVED_INTERNAL", false);
    }

    @Transactional
    public CasePreparationReceipt prepareCasePublication(long accountId, CasePreparationRequest request) {
        lockApprovedCase(accountId, request);
        return new CasePreparationReceipt(request.decisionId(), "PREPARATION_VERIFIED", false);
    }

    @Transactional
    public CaseFirstSendWorkflow.Verification verifyRegisteredCaseRights(CaseDispatchIdentity candidate) {
        if (candidate == null) throw forbidden();
        uuid(candidate.decisionId());
        var frozen = readCasePreparationProof(candidate.decisionId(), false);
        if (frozen == null) throw forbidden();
        // 站内独立审核员登记的两份现行许可才是核验依据；引用本身不授予发布权。
        var target = new CaseImageTarget(frozen.draft(), frozen.packet(), frozen.revision(), frozen.previewHash());
        var current = lockApprovedCaseQueueTarget(candidate.accountId(),
                new CasePreparationRequest(candidate.bindingVersion(), candidate.decisionId(), target));
        if (!candidate.equals(current.identity())) throw forbidden();
        long now = Instant.now().getEpochSecond();
        long expires = Math.min(now + 15, current.rightsExpire());
        if (expires <= now) throw forbidden();
        return new CaseFirstSendWorkflow.Verification(candidate, true, true, now, expires);
    }

    CaseDispatchIdentity lockApprovedCase(long accountId, CasePreparationRequest request) {
        return lockApprovedCaseQueueTarget(accountId, request).identity();
    }

    CaseQueueTarget lockApprovedCaseQueueTarget(long accountId, CasePreparationRequest request) {
        requireDispatchTransaction();
        if (request == null) throw invalid();
        validateCaseTarget(request.target());
        positive(request.expectedBindingVersion());
        uuid(request.decisionId());
        Channel channel = requireLockedGrant(accountId, Operation.PUBLISH);
        if (channel.version() != request.expectedBindingVersion()) throw stale();
        var target = request.target();
        var subject = caseSubjects.lock(target.draftId(), target.packetId(), target.revision(), target.previewSha256());
        if (subject == null || subject.owner() != actor()) throw forbidden();

        // 用权编号只从旧终审读取；客户端不能借别稿回执或换入其他权利。
        var stored = readCasePreparationProof(request.decisionId(), false);
        if (stored == null || !stored.matches(channel, subject, target)) throw forbidden();
        long rightsExpire = requireCurrentCaseRights(channel, subject, stored.bodyRightId(), stored.imageRightId());
        // 先锁用权再锁终审行，与批准时锁顺序一致；准备结果不是可复用的发送许可。
        if (!stored.equals(readCasePreparationProof(request.decisionId(), true))) throw forbidden();
        requirePermission(Operation.PUBLISH);
        var identity = new CaseDispatchIdentity(channel.accountId(), channel.version(), subject.owner(),
                subject.draftId(), request.decisionId(), subject.frozenHash(), stored.bodyRightId(), stored.imageRightId());
        return new CaseQueueTarget(identity, channel.departmentId(), subject.revision(), target.packetId(),
                target.previewSha256(), subject.imageUuid(), subject.imageVersion(), subject.imageHash(), rightsExpire);
    }

    record CaseQueueTarget(CaseDispatchIdentity identity, long department, long revision, String packetId,
                           String previewSha256, String imageUuid, long imageVersion, String imageHash, long rightsExpire) { }

    public record CaseDispatchIdentity(long accountId, long bindingVersion, long owner, String draftId, String decisionId,
                                       String frozenHash, String bodyRightId, String imageRightId) { }

    private CasePreparationProof readCasePreparationProof(String decisionId, boolean lock) {
        return jdbc.query("""
                SELECT account_id,binding_version,owner_user_id,reviewer_user_id,draft_id,packet_id,revision,
                       preview_hash,body_hash,frozen_hash,basis_ref,body_right_id,image_right_id
                FROM marketing_case_final_approval WHERE decision_id=?
                """ + (lock ? " FOR UPDATE" : ""), rs -> rs.next()
                ? new CasePreparationProof(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                        rs.getString(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9),
                        rs.getString(10), rs.getString(11), rs.getString(12), rs.getString(13))
                : null, decisionId);
    }

    private long requireCurrentCaseRights(Channel channel, TradeCaseImageRightSubject.Subject subject,
                                          String bodyRightId, String imageRightId) {
        findScopedRight(channel, caseUse(subject), imageRightId);
        // 老的逐图回执没有独立有效期，不能用于终审，也不能用原申请号补写有效期。
        Long imageExpires = lockCaseImageExpiry(imageRightId);
        var right = jdbc.query("""
                SELECT account_id,binding_version,owner_user_id,draft_id,revision,body_hash,reviewer_user_id,evidence_ref,
                       expires_epoch,revoked_at FROM marketing_case_body_right WHERE right_id=? FOR UPDATE
                """, (rs, n) -> new BodyRight(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getLong(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getLong(9), rs.getTimestamp(10) != null),
                bodyRightId);
        long now = Instant.now().getEpochSecond();
        if (imageExpires == null || imageExpires <= now || right.isEmpty() || !right.get(0).matches(channel, subject)
                || right.get(0).revoked() || right.get(0).expires() <= now) throw forbidden();
        return Math.min(imageExpires, right.get(0).expires());
    }

    private record CasePreparationProof(long accountId, long binding, long owner, long reviewer, String draft,
                                        String packet, long revision, String previewHash, String bodyHash,
                                        String frozenHash, String basis, String bodyRightId, String imageRightId) {
        boolean matches(Channel channel, TradeCaseImageRightSubject.Subject subject, CaseImageTarget target) {
            return accountId == channel.accountId() && binding == channel.version() && owner == subject.owner()
                    && reviewer > 0 && reviewer != owner && draft.equals(subject.draftId()) && packet.equals(target.packetId())
                    && revision == subject.revision() && previewHash.equals(target.previewSha256())
                    && bodyHash.equals(subject.bodyHash()) && frozenHash.equals(subject.frozenHash())
                    && basis.equals(subject.basisRef());
        }
    }

    private CaseReviewProof lockCaseForReviewer(long accountId, long bindingVersion, String requestId, CaseImageTarget target) {
        validateCaseTarget(target);
        positive(bindingVersion);
        id(requestId, 96);
        Channel channel = requireLockedGrant(accountId, Operation.RIGHTS_REVIEW);
        if (channel.version() != bindingVersion) throw stale();
        long reviewer = actor();
        Long owner = jdbc.query("SELECT actor_user_id FROM marketing_trade_draft WHERE draft_id=?",
                rs -> rs.next() ? rs.getLong(1) : null, target.draftId());
        if (owner == null || owner == reviewer) throw forbidden();
        // 顺序与逐图授权一致：渠道、经办人授权、稿头、冻结包、权利；避免换稿或撤回与审批交错。
        requireGrant(channel, owner, Operation.PUBLISH);
        var subject = caseSubjects.lock(target.draftId(), target.packetId(), target.revision(), target.previewSha256());
        if (subject == null || subject.owner() != owner) throw forbidden();
        return new CaseReviewProof(channel, reviewer, subject);
    }

    private Long lockCaseImageExpiry(String rightId) {
        return jdbc.query("SELECT expires_epoch FROM marketing_case_image_expiry WHERE right_id=? FOR UPDATE",
                rs -> rs.next() ? rs.getLong(1) : null, rightId);
    }

    private static void validateCaseExpiry(long expires) {
        if (expires <= 0 || expires > Instant.now().getEpochSecond() + 366L * 24 * 3600) throw invalid();
    }

    private static String caseRequestId(String type, long account, long reviewer, String requestId) {
        return UUID.nameUUIDFromBytes(String.join("\n", "trade-case:" + type + ":v1", Long.toString(account),
                Long.toString(reviewer), requestId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private record CaseReviewProof(Channel channel, long reviewer, TradeCaseImageRightSubject.Subject subject) { }

    private record BodyRight(long account, long binding, long owner, String draft, long revision, String bodyHash,
                             long reviewer, String evidence, long expires, boolean revoked) {
        boolean matches(Channel channel, TradeCaseImageRightSubject.Subject subject) {
            return account == channel.accountId() && binding == channel.version()
                    && owner == subject.owner() && draft.equals(subject.draftId()) && revision == subject.revision()
                    && bodyHash.equals(subject.bodyHash());
        }
    }

    private record FinalCaseDecision(long account, long binding, long reviewer, String frozenHash,
                                     String bodyRightId, String imageRightId) { }

    private static Use caseUse(TradeCaseImageRightSubject.Subject subject) {
        return new Use(subject.draftId(), subject.revision(), subject.frozenHash(), subject.imageUuid(),
                subject.imageVersion(), subject.imageHash(), TRADE_CASE);
    }

    private static void validateCaseTarget(CaseImageTarget target) {
        if (target == null || target.draftId() == null || !target.draftId().startsWith("mtd-")
                || target.packetId() == null || !target.packetId().startsWith("mtp-") || target.previewSha256() == null
                || !target.previewSha256().matches("[a-f0-9]{64}")) throw invalid();
        uuid(target.draftId().substring(4));
        uuid(target.packetId().substring(4));
        positive(target.revision());
    }

    private record ExistingCaseRight(long account, long bindingVersion, Use use, long reviewer,
                                     String evidence, boolean active) { }

    @Transactional
    public String approvePreReview(long accountId, PreReviewRightRequest request) {
        if (request == null) throw invalid();
        var use = request.use();
        validatePreReviewUse(use);
        id(request.evidenceRef(), 128);
        Channel channel = requireLockedGrant(accountId, Operation.RIGHTS_REVIEW);
        if (channel.version() != request.expectedBindingVersion()) throw stale();
        requireGrant(channel, use.ownerUserId(), Operation.PUBLISH);
        long reviewer = actor();
        var prior = jdbc.queryForList("""
                SELECT right_id FROM marketing_publication_pre_review_right
                WHERE account_id=? AND binding_version=? AND content_id=? AND working_revision=? AND working_hash=?
                  AND owner_user_id=? AND image_uuid=? AND image_version=? AND image_hash=? AND purpose=?
                  AND approved_by=? AND evidence_ref=?
                ORDER BY approved_at,right_id LIMIT 1 FOR UPDATE
                """, String.class, accountId, channel.version(), use.contentId(), use.workingRevision(), use.workingHash(),
                use.ownerUserId(), use.imageUuid(), use.imageVersion(), use.imageHash(), SALES, reviewer, request.evidenceRef());
        if (!prior.isEmpty()) {
            requirePermission(Operation.RIGHTS_REVIEW);
            return prior.get(0);
        }
        requireWorkingSelection(use);
        String rightId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO marketing_publication_pre_review_right
                    (right_id,account_id,binding_version,content_id,working_revision,working_hash,owner_user_id,
                     image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, rightId, accountId, channel.version(), use.contentId(), use.workingRevision(),
                use.workingHash(), use.ownerUserId(), use.imageUuid(), use.imageVersion(), use.imageHash(),
                SALES, reviewer, request.evidenceRef());
        requirePermission(Operation.RIGHTS_REVIEW);
        return rightId;
    }

    private void requireWorkingSelection(PreReviewUse use) {
        // Metadata only. The rights officer never reads draft text or image bytes at this boundary.
        var workingHash = jdbc.query("""
                SELECT r.content_hash FROM marketing_workflow_draft h
                JOIN marketing_workflow_draft_revision r ON r.content_id=h.content_id AND r.revision_no=h.current_revision
                WHERE h.content_id=? AND h.owner_user_id=? AND h.current_revision=? FOR UPDATE
                """, (rs, n) -> rs.getString(1), use.contentId(), use.ownerUserId(), use.workingRevision());
        if (!workingHash.equals(List.of(use.workingHash()))) throw forbidden();
        boolean approved = !jdbc.queryForList("""
                SELECT approval_id FROM marketing_workflow_draft_approval WHERE content_id=? AND revision_no=? FOR UPDATE
                """, String.class, use.contentId(), use.workingRevision()).isEmpty();
        Long reviewedSource = approved ? DraftSelectionLineage.approvedSourceRevision(jdbc, json,
                use.contentId(), use.workingRevision(), use.workingHash(), use.ownerUserId()) : null;
        if (approved && reviewedSource == null) throw forbidden();
        var selections = storedSelection(use, use.workingRevision());
        if (selections.isEmpty() && reviewedSource != null) selections = storedSelection(use, reviewedSource);
        if (selections.size() != 1) throw forbidden();
        var selection = selections.get(0);
        if (selection.version() > use.imageVersion()
                || selection.version() == use.imageVersion() && !use.imageHash().equals(selection.hash())) throw forbidden();
        requireCurrentPreReviewImage(use);
        if (jdbc.queryForList("""
                SELECT withdrawal_id FROM marketing_publication_library_share_withdrawal
                WHERE image_uuid=? AND withdrawn_at>? LIMIT 1 FOR UPDATE
                """, String.class, use.imageUuid(), selection.selectedAt()).isEmpty()) throw forbidden();
    }

    private List<HistoricalSelection> storedSelection(PreReviewUse use, long sourceRevision) {
        return jdbc.query("""
                SELECT selected_image_revision,selected_image_hash,selected_at FROM marketing_draft_image_selection
                WHERE draft_content_id=? AND draft_revision_no=? AND image_uuid=? AND selected_by=? FOR UPDATE
                """, (rs, n) -> new HistoricalSelection(rs.getLong(1), rs.getString(2), rs.getTimestamp(3)),
                use.contentId(), sourceRevision, use.imageUuid(), use.ownerUserId());
    }

    private void requireCurrentPreReviewImage(PreReviewUse use) {
        var publication = jdbc.query("""
                SELECT image_revision,image_hash FROM marketing_draft_image_publication WHERE image_uuid=? FOR UPDATE
                """, (rs, n) -> new PublishedImage(rs.getLong(1), rs.getString(2)), use.imageUuid());
        if (!publication.equals(List.of(new PublishedImage(use.imageVersion(), use.imageHash())))) throw forbidden();
    }

    /** Draft WRITE or REVIEW can use a scoped account grant without gaining any publish operation. */
    public Channel lockPreReviewTarget(long accountId, long expectedBindingVersion, String draftOperation) {
        requireDispatchTransaction();
        if (!DRAFT_WRITE.equals(draftOperation) && !DRAFT_REVIEW.equals(draftOperation)) throw forbidden();
        requirePublicationPermission(draftOperation);
        Channel channel = lockDepartmentChannel(accountId);
        if (channel.version() != expectedBindingVersion) throw stale();
        requireGrant(channel, Operation.PUBLISH);
        requirePublicationPermission(draftOperation);
        return channel;
    }

    /** The caller has already locked the account, draft and current image rows in that order. */
    public String lockPreReviewRight(Channel channel, PreReviewUse use, String expectedRightId) {
        validatePreReviewUse(use);
        if (expectedRightId != null) uuid(expectedRightId);
        if (channel == null || actor() != use.ownerUserId()) throw forbidden();
        String draftOperation = currentDraftOperation();
        if (!channel.equals(lockPreReviewTarget(channel.accountId(), channel.version(), draftOperation))) throw stale();
        requireCurrentPreReviewImage(use);
        var arguments = new ArrayList<>(List.of(channel.accountId(), channel.version(), use.contentId(),
                use.workingRevision(), use.workingHash(), use.ownerUserId(), use.imageUuid(), use.imageVersion(),
                use.imageHash(), SALES));
        if (expectedRightId != null) arguments.add(expectedRightId);
        var proof = jdbc.queryForList("""
                SELECT right_id FROM marketing_publication_pre_review_right
                WHERE account_id=? AND binding_version=? AND content_id=? AND working_revision=? AND working_hash=?
                  AND owner_user_id=? AND image_uuid=? AND image_version=? AND image_hash=? AND purpose=? AND revoked_at IS NULL
                """ + (expectedRightId == null ? "" : " AND right_id=?")
                + " ORDER BY approved_at,right_id LIMIT 1 FOR UPDATE", String.class, arguments.toArray());
        requirePublicationPermission(draftOperation);
        if (proof.isEmpty()) throw forbidden();
        return proof.get(0);
    }

    /** Materialize publication rights only after the exact successor revision is approved in this transaction. */
    public void activatePreReviewRight(Channel channel, PreReviewUse use, String rightId,
                                      long approvedRevision, String approvedHash) {
        requirePublicationPermission(DRAFT_REVIEW);
        uuid(rightId);
        lockPreReviewRight(channel, use, rightId);
        if (approvedRevision <= use.workingRevision() || approvedRevision - use.workingRevision() != 1) throw invalid();
        var approved = new Use(use.contentId(), approvedRevision, approvedHash, use.imageUuid(),
                use.imageVersion(), use.imageHash(), SALES);
        validate(approved);
        requireApprovedImage(approved);
        one(jdbc.update("""
                INSERT INTO marketing_publication_right
                    (right_id,account_id,binding_version,content_id,content_revision,content_hash,
                     image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref)
                SELECT right_id,account_id,binding_version,content_id,?,?,
                       image_uuid,image_version,image_hash,purpose,approved_by,evidence_ref
                FROM marketing_publication_pre_review_right WHERE right_id=? AND revoked_at IS NULL
                """, approvedRevision, approvedHash, rightId));
        requirePublicationPermission(DRAFT_REVIEW);
    }

    private void requireApprovedImage(Use use) {
        var approved = jdbc.query("""
                SELECT r.draft_json FROM marketing_workflow_draft_revision r
                JOIN marketing_workflow_draft_approval a ON a.content_id=r.content_id AND a.revision_no=r.revision_no
                WHERE r.content_id=? AND r.revision_no=? AND r.content_hash=?
                """, (rs, n) -> rs.getString(1), use.contentId(), use.contentRevision(), use.contentHash());
        if (approved.size() != 1 || !containsApprovedImage(approved.get(0), use)) throw forbidden();
    }

    private static String currentDraftOperation() {
        if (AuthzRequestScope.present()) {
            return AuthzRequestScope.hasOperation(DRAFT_REVIEW) ? DRAFT_REVIEW : DRAFT_WRITE;
        }
        if (McpAuthorizationScope.current() != null) return McpAuthorizationScope.requireCurrent().operation();
        return A2aCredentialContext.required().requireDelegatedOperation();
    }

    @Transactional
    public void revoke(long accountId, String rightId) {
        uuid(rightId);
        if(internalCaseMq!=null&&internalCaseMq.revokeIfOwned(accountId,rightId,"IMAGE"))return;
        Channel channel = requireLockedGrant(accountId, Operation.RIGHTS_REVIEW);
        long reviewer = actor();
        var proof = jdbc.queryForList("""
                SELECT right_id FROM marketing_publication_pre_review_right
                WHERE right_id=? AND account_id=? AND binding_version=? FOR UPDATE
                """, String.class, rightId, accountId, channel.version());
        if (!proof.isEmpty()) {
            one(jdbc.update("""
                    UPDATE marketing_publication_pre_review_right SET revoked_by=?,revoked_at=CURRENT_TIMESTAMP(6)
                    WHERE right_id=? AND account_id=? AND binding_version=? AND revoked_at IS NULL
                    """, reviewer, rightId, accountId, channel.version()));
            if (!jdbc.queryForList("SELECT right_id FROM marketing_publication_right WHERE right_id=? FOR UPDATE",
                    String.class, rightId).isEmpty()) {
                one(jdbc.update("""
                        UPDATE marketing_publication_right SET revoked_by=?,revoked_at=(
                            SELECT revoked_at FROM marketing_publication_pre_review_right WHERE right_id=?)
                        WHERE right_id=? AND account_id=? AND binding_version=? AND revoked_at IS NULL
                        """, reviewer, rightId, rightId, accountId, channel.version()));
            }
        } else {
            one(jdbc.update("""
                UPDATE marketing_publication_right SET revoked_by=?,revoked_at=CURRENT_TIMESTAMP(6)
                WHERE right_id=? AND account_id=? AND binding_version=? AND revoked_at IS NULL
                """, reviewer, rightId, accountId, channel.version()));
        }
        requirePermission(Operation.RIGHTS_REVIEW);
    }

    public Channel selectForPublication() {
        return selectForPublication(null);
    }

    Channel selectForPublication(Long accountId) {
        requirePublicationPermission(CampaignAuthorizationService.PLAN_PREPARE);
        List<Channel> channels = eligibleChannels(accountId, department(), actor(), Operation.PUBLISH);
        if (channels.size() != 1) throw forbidden();
        return channels.get(0);
    }

    public Channel require(long accountId, Operation operation) {
        requirePermission(operation);
        List<Channel> channels = eligibleChannels(accountId, department(), actor(), operation);
        if (channels.size() != 1) throw forbidden();
        return channels.get(0);
    }

    /** Read authority for loss records only. ON_SITE is not an eligible publication channel here. */
    LossChannel requireLossChannel(long accountId, Operation operation) {
        if (operation != Operation.PUBLISH && operation != Operation.MANAGE) throw forbidden();
        requirePermission(operation);
        List<LossChannel> channels = jdbc.query("""
                SELECT c.account_id,c.department_id,c.external_user_id,c.endpoint_key,c.binding_version,c.active,
                       a.external_account_ref,a.platform,a.data_mode
                FROM marketing_department_channel c
                JOIN marketing_department_channel_grant g ON g.account_id=c.account_id AND g.binding_version=c.binding_version
                JOIN marketing_campaign_account a ON a.id=c.account_id
                WHERE c.account_id=? AND c.department_id=? AND c.active=1
                  AND g.actor_user_id=? AND g.operation=? AND g.active=1 AND a.active=1
                """, (rs, row) -> {
            String platform = rs.getString(8);
            if (!("ON_SITE".equals(platform) || "XIAOHONGSHU".equals(platform)) || !"REAL".equals(rs.getString(9))
                    || !rs.getString(3).equals(rs.getString(7))) return null;
            return new LossChannel(readChannel(rs), platform);
        }, accountId, department(), actor(), operation.name());
        if (channels.size() != 1 || channels.get(0) == null) throw forbidden();
        return channels.get(0);
    }

    private static void requirePermission(Operation operation) {
        requirePublicationPermission(switch (operation) {
            case PUBLISH -> CampaignAuthorizationService.PLAN_CONFIRM;
            case MANAGE -> MANAGE;
            case RIGHTS_REVIEW -> REVIEW;
        });
    }

    private static void requirePublicationPermission(String operation) {
        // A signed run permission is not authority for an unrelated A2A delegation.
        if (!AuthzRequestScope.present() && McpAuthorizationScope.current() == null
                && A2aCredentialContext.snapshot() != null
                && !operation.equals(A2aCredentialContext.required().requireDelegatedOperation())) throw forbidden();
        VerifiedDomainAuthorization.requireOperation(operation);
    }

    public void requireCurrent(Channel expected, Operation operation) {
        if (!expected.equals(require(expected.accountId(), operation))) throw stale();
    }

    public String requireRight(Channel expected, Use use) {
        if (expected == null) throw invalid();
        String prepare = CampaignAuthorizationService.PLAN_PREPARE;
        boolean canPrepare = AuthzRequestScope.present() ? AuthzRequestScope.hasOperation(prepare)
                : McpAuthorizationScope.current() != null ? prepare.equals(McpAuthorizationScope.requireCurrent().operation())
                : A2aCredentialContext.snapshot() != null
                        && prepare.equals(A2aCredentialContext.required().requireDelegatedOperation());
        requirePublicationPermission(canPrepare ? prepare : CampaignAuthorizationService.PLAN_CONFIRM);
        if (!eligibleChannels(expected.accountId(), department(), actor(), Operation.PUBLISH).equals(List.of(expected))) {
            throw forbidden();
        }
        return findRight(expected, use, null);
    }

    /** Recheck current PUBLISH scope and hold the authority rows in the caller's dispatch transaction. */
    public Channel requireForDispatch(long accountId) {
        requireDispatchTransaction();
        return requireLockedGrant(accountId, Operation.PUBLISH);
    }

    /** Lock the plan's exact right in that transaction; a different approval cannot replace it. */
    public void requireExactRightForDispatch(Channel expected, Use use, String rightId) {
        uuid(rightId);
        if (expected == null) throw invalid();
        if (!expected.equals(requireForDispatch(expected.accountId()))) throw stale();
        findRight(expected, use, rightId);
        requirePermission(Operation.PUBLISH);
    }

    private String findRight(Channel expected, Use use, String rightId) {
        validate(use);
        if (!SALES.equals(use.purpose())) throw forbidden();
        return findScopedRight(expected, use, rightId);
    }

    private String findScopedRight(Channel expected, Use use, String rightId) {
        var parameters = new ArrayList<>(List.of(expected.accountId(), expected.version(), use.contentId(),
                use.contentRevision(), use.contentHash(), use.imageUuid(), use.imageVersion(), use.imageHash(), use.purpose()));
        if (rightId != null) parameters.add(rightId);
        String found = jdbc.query("""
                SELECT right_id,content_id,content_hash,image_uuid,image_hash FROM marketing_publication_right
                WHERE account_id=? AND binding_version=? AND content_id=? AND content_revision=? AND content_hash=?
                  AND image_uuid=? AND image_version=? AND image_hash=? AND purpose=? AND revoked_at IS NULL
                """ + (rightId == null ? " ORDER BY approved_at, right_id" : " AND right_id=? FOR UPDATE"), rs -> {
                    // The publication-right table can inherit a case/accent-insensitive database collation.
                    while (rs.next()) {
                        if (use.contentId().equals(rs.getString(2)) && use.contentHash().equals(rs.getString(3))
                                && use.imageUuid().equals(rs.getString(4)) && use.imageHash().equals(rs.getString(5))
                                && (rightId == null || rightId.equals(rs.getString(1)))) return rs.getString(1);
                    }
                    return null;
                }, parameters.toArray());
        if (found == null) throw forbidden();
        return found;
    }

    private List<Channel> eligibleChannels(Long accountId, long department, long actor, Operation operation) {
        Object[] parameters = accountId == null ? new Object[]{department, actor, operation.name()}
                : new Object[]{department, actor, operation.name(), accountId};
        return jdbc.query("""
                SELECT c.account_id,c.department_id,c.external_user_id,c.endpoint_key,c.binding_version,c.active,
                    a.external_account_ref,a.platform,a.data_mode
                FROM marketing_department_channel c
                JOIN marketing_department_channel_grant g ON g.account_id=c.account_id AND g.binding_version=c.binding_version
                JOIN marketing_campaign_account a ON a.id=c.account_id
                WHERE c.department_id=? AND c.active=1 AND g.actor_user_id=? AND g.operation=? AND g.active=1
                  AND a.active=1 AND a.platform='XIAOHONGSHU' AND a.data_mode='REAL' AND a.external_account_ref=c.external_user_id
                """ + (accountId == null ? "" : " AND c.account_id=?"), rs -> {
                    var channels = new ArrayList<Channel>(2);
                    while (channels.size() < 2 && rs.next()) {
                        if (rs.getString(3).equals(rs.getString(7)) && "XIAOHONGSHU".equals(rs.getString(8))
                                && "REAL".equals(rs.getString(9))) channels.add(readChannel(rs));
                    }
                    return channels;
                }, parameters);
    }

    /** A MANAGE command can review only a currently managed department account. */
    Channel requireForManualReview(long accountId) {
        requireDispatchTransaction();
        return requireLockedGrant(accountId, Operation.MANAGE);
    }

    /** Non-locking eligibility check before login; the admission still locks and verifies both grants. */
    void requireResendPreview(Channel expected, boolean managed) {
        requireCurrent(expected, Operation.PUBLISH);
        if (managed && !eligibleChannels(expected.accountId(), department(), actor(), Operation.MANAGE).equals(List.of(expected))) {
            throw forbidden();
        }
    }

    /** With a PUBLISH command, MANAGE is an additional account grant, never another delegated operation. */
    void requireReviewManagerForResend(long accountId) {
        requireDispatchTransaction();
        var channel = requireLockedGrant(accountId, Operation.PUBLISH);
        requireGrant(channel, Operation.MANAGE);
    }

    public Channel requireForResend(DepartmentPublicationDeliveryLedger.Facts facts) {
        if (facts.actorUserId() != actor() || facts.departmentId() != department()
                || !"XIAOHONGSHU".equals(facts.platform())) throw forbidden();
        var channel = requireForDispatch(facts.accountId());
        if (channel.version() != facts.bindingVersion()) throw stale();
        for (var right : facts.uses()) {
            uuid(right.rightId());
            findRight(channel, new Use(facts.contentId(), facts.contentRevision(), facts.contentHash(),
                    right.imageUuid(), right.imageVersion(), right.imageHash(), right.purpose()), right.rightId());
        }
        requirePermission(Operation.PUBLISH);
        return channel;
    }

    private Channel requireLockedGrant(long accountId, Operation operation) {
        requirePermission(operation);
        Channel channel = lockDepartmentChannel(accountId);
        requireGrant(channel, operation);
        requirePermission(operation);
        return channel;
    }

    private Channel lockDepartmentChannel(long accountId) {
        long department = department();
        String externalUserId = lockRealAccount(accountId);
        Channel channel = lockChannel(accountId);
        if (channel == null || channel.departmentId() != department || !channel.active()
                || !channel.externalUserId().equals(externalUserId)) throw forbidden();
        return channel;
    }

    private void requireGrant(Channel channel, Operation operation) {
        requireGrant(channel, actor(), operation);
    }

    private void requireGrant(Channel channel, long userId, Operation operation) {
        Grant grant = lockGrant(channel.accountId(), userId, operation);
        if (grant == null || !grant.active() || grant.version() != channel.version()) throw forbidden();
    }

    // All authority writers and dispatch readers lock in order: account -> channel -> grant -> right.
    private String lockRealAccount(long accountId) {
        return jdbc.query("""
                SELECT external_account_ref,platform,data_mode,active FROM marketing_campaign_account WHERE id=? FOR UPDATE
                """, rs -> rs.next() && rs.getInt(4) == 1 && "XIAOHONGSHU".equals(rs.getString(2))
                && "REAL".equals(rs.getString(3)) ? rs.getString(1) : null, accountId);
    }

    private Channel lockChannel(long accountId) {
        return jdbc.query("""
                SELECT account_id,department_id,external_user_id,endpoint_key,binding_version,active
                FROM marketing_department_channel WHERE account_id=? FOR UPDATE
                """, (rs, n) -> readChannel(rs), accountId).stream().findFirst().orElse(null);
    }

    private Grant lockGrant(long accountId, long userId, Operation operation) {
        return jdbc.query("""
                SELECT binding_version,active FROM marketing_department_channel_grant
                WHERE account_id=? AND actor_user_id=? AND operation=? FOR UPDATE
                """, (rs, n) -> new Grant(rs.getLong(1), rs.getInt(2) == 1), accountId, userId, operation.name())
                .stream().findFirst().orElse(null);
    }

    private static Channel readChannel(ResultSet rs) throws SQLException {
        return new Channel(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getInt(6) == 1);
    }

    private void requireDispatchTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalTransactionStateException("publication dispatch requires an active authority database transaction");
        }
    }

    private record Grant(long version, boolean active) { }
    private record HistoricalSelection(long version, String hash, Timestamp selectedAt) { }
    private record PublishedImage(long version, String hash) { }

    private static long requireChannelAdministrator() {
        if (!AuthzRequestScope.businessAdmin()) throw forbidden();
        AuthzRequestScope.requireOperation(BIND);
        return AuthzRequestScope.actorId();
    }

    private static long actor() { return VerifiedDomainAuthorization.requireActorId(); }

    private static long department() {
        Long department = VerifiedDomainAuthorization.requireVerifiedContext().context().departmentId();
        if (department == null || department <= 0) throw forbidden();
        return department;
    }

    private static void validate(Use use) {
        if (use == null) throw invalid();
        id(use.contentId(), 40);
        positive(use.contentRevision());
        positive(use.imageVersion());
        uuid(use.imageUuid());
        if (use.contentHash() == null || !use.contentHash().matches("[a-f0-9]{64}")
                || use.imageHash() == null || !use.imageHash().matches("[a-f0-9]{64}")) throw invalid();
    }

    private static void validatePreReviewUse(PreReviewUse use) {
        if (use == null) throw invalid();
        positive(use.ownerUserId());
        validate(new Use(use.contentId(), use.workingRevision(), use.workingHash(), use.imageUuid(),
                use.imageVersion(), use.imageHash(), SALES));
    }

    private static void uuid(String value) {
        if (value == null || !value.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) throw invalid();
    }

    private static void id(String value, int limit) {
        if (value == null || value.length() > limit || !value.matches("[A-Za-z0-9_-]+")) throw invalid();
    }

    private static void positive(long value) { if (value <= 0) throw invalid(); }
    private static void one(int count) { if (count != 1) throw stale(); }
    private static CampaignDomainException invalid() { return CampaignDomainException.invalid("invalid department publication binding"); }
    private static CampaignDomainException forbidden() { return CampaignDomainException.forbidden("department channel or publication rights unavailable"); }
    private static CampaignDomainException stale() { return CampaignDomainException.conflict(CampaignErrorCode.PLAN_VERSION_CONFLICT, "department publication binding changed"); }

    public enum Operation { PUBLISH, MANAGE, RIGHTS_REVIEW }
    public record BindRequest(long departmentId, String externalUserId, String endpointKey, long expectedVersion) { }
    public record GrantRequest(Operation operation, long expectedBindingVersion, Boolean active) { }
    public record Use(String contentId, long contentRevision, String contentHash, String imageUuid,
                      long imageVersion, String imageHash, String purpose) { }
    public record RightRequest(long expectedBindingVersion, Use use, String evidenceRef) { }
    public record PreReviewUse(String contentId, long workingRevision, String workingHash, long ownerUserId,
                               String imageUuid, long imageVersion, String imageHash) { }
    public record PreReviewRightRequest(long expectedBindingVersion, PreReviewUse use, String evidenceRef) { }
    public record CaseImageTarget(String draftId, String packetId, long revision, String previewSha256) { }
    public record CaseRightRequest(long expectedBindingVersion, String requestId, CaseImageTarget target,
                                   String evidenceRef, Long expiresAtEpochSecond,Boolean internalDepartmentMq) {
        public CaseRightRequest(long v,String k,CaseImageTarget t,String e,Long x){this(v,k,t,e,x,null);}
    }
    public record CaseBodyRightRequest(long expectedBindingVersion, String requestId, CaseImageTarget target,
                                       String evidenceRef, long expiresAtEpochSecond,Boolean internalDepartmentMq) {
        public CaseBodyRightRequest(long v,String k,CaseImageTarget t,String e,long x){this(v,k,t,e,x,null);}
    }
    public record CaseFinalRequest(long expectedBindingVersion, String requestId, CaseImageTarget target,
                                   String bodyRightId, String imageRightId, Boolean confirmDeidentifiedCombination,
                                   Boolean internalDepartmentMq) {
        public CaseFinalRequest(long v,String k,CaseImageTarget t,String b,String i,Boolean ok){this(v,k,t,b,i,ok,null);}
    }
    public record CaseFinalReceipt(String decisionId, String status, boolean publishable) { }
    public record CasePreparationRequest(long expectedBindingVersion, String decisionId, CaseImageTarget target) { }
    public record CasePreparationReceipt(String decisionId, String status, boolean publishable) { }
    public record CaseRightReceipt(String rightId, String status, boolean publishable) { }

    record LossChannel(Channel channel, String platform) { }

    public record Channel(long accountId, long departmentId, String externalUserId, String endpointKey, long version, boolean active) { }
}
