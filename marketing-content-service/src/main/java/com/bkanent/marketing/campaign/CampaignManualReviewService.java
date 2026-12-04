package com.bkanent.marketing.campaign;

import com.bkanent.common.marketing.campaign.CampaignDataMode;
import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@Profile("!production")
@ConditionalOnProperty(prefix = "marketing.campaign", name = "manual-simulation-enabled", havingValue = "true")
public class CampaignManualReviewService {
    private static final Set<String> REVIEWABLE = Set.of("SUCCESS", "FAILED", "OUTCOME_UNKNOWN");

    private final JdbcTemplate jdbc;
    private final CampaignJdbcRepository campaigns;
    private final CampaignActorResolver actors;
    private final CampaignAuthorizationService authorization;
    private final CampaignRuntimeProperties properties;
    private final ObjectMapper mapper;

    public CampaignManualReviewService(JdbcTemplate jdbc, CampaignJdbcRepository campaigns,
                                       CampaignActorResolver actors, CampaignAuthorizationService authorization,
                                       CampaignRuntimeProperties properties, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.campaigns = campaigns;
        this.actors = actors;
        this.authorization = authorization;
        this.properties = properties;
        this.mapper = mapper;
    }

    @Transactional
    public Correction markNotPublished(String attemptId, ReviewRequest request) {
        if (attemptId == null || !attemptId.matches("[A-Za-z0-9._:-]{1,36}") || request == null
                || request.requestId() == null || !request.requestId().matches("[A-Za-z0-9._:-]{1,128}")
                || request.expectedAttemptVersion() < 1 || request.reason() == null
                || request.reason().isBlank() || request.reason().length() > 1000) {
            throw CampaignDomainException.invalid("attempt, expected version, request ID and review reason are required");
        }
        long actor = actors.currentActorId();
        var original = campaigns.findAttempt(attemptId);
        if (original == null) throw notFound();
        assertOriginalConfirmer(actor, original);
        if (original.dataMode() != CampaignDataMode.SIMULATED || properties.getMode() != CampaignRuntimeProperties.Mode.SIMULATED) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.PROVIDER_NOT_CONFIGURED,
                    "manual review requires a configured verified channel account");
        }

        var outbox = jdbc.query("SELECT state FROM marketing_campaign_outbox WHERE attempt_id=? FOR UPDATE",
                (rs, row) -> rs.getString(1), attemptId).stream().findFirst().orElseThrow(CampaignManualReviewService::notFound);
        var current = jdbc.query("SELECT attempt_version,status FROM marketing_campaign_publish_attempt WHERE attempt_id=? FOR UPDATE",
                (rs, row) -> new AttemptState(rs.getLong(1), rs.getString(2)), attemptId).stream()
                .findFirst().orElseThrow(CampaignManualReviewService::notFound);
        assertOriginalConfirmer(actor, original);

        String hash = CampaignHash.sha256(CampaignHash.canonicalJson(Map.of("attemptId", attemptId,
                "version", request.expectedAttemptVersion(), "reason", request.reason()), mapper));
        var existing = jdbc.query("""
                SELECT correction_id,attempt_id,attempt_version,operator_user_id,request_id,request_hash,previous_status,reason,recorded_at
                FROM marketing_campaign_manual_review WHERE attempt_id=? FOR UPDATE
                """, (rs, row) -> new Recorded(new Correction(rs.getString(1), rs.getString(2), rs.getLong(3),
                rs.getLong(4), rs.getString(7), "NOT_PUBLISHED", rs.getString(8), rs.getObject(9, LocalDateTime.class)),
                rs.getString(5), rs.getString(6)), attemptId).stream().findFirst().orElse(null);
        if (existing != null) {
            if (existing.correction().operatorUserId() == actor && existing.requestId().equals(request.requestId())
                    && existing.hash().equals(hash)) return existing.correction();
            throw CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT, "attempt already has a manual conclusion");
        }
        if (!("RECONCILE".equals(outbox) || "COMPLETED".equals(outbox))
                || !REVIEWABLE.contains(current.status()) || current.version() != request.expectedAttemptVersion()) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PLAN_VERSION_CONFLICT, "attempt is not in the reviewed version or is still executing");
        }
        String correction = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO marketing_campaign_manual_review
                    (correction_id,attempt_id,attempt_version,operator_user_id,request_id,request_hash,previous_status,reason)
                    VALUES(?,?,?,?,?,?,?,?)
                    """, correction, attemptId, current.version(), actor, request.requestId(), hash, current.status(), request.reason());
        } catch (org.springframework.dao.DuplicateKeyException conflict) {
            throw CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT, "review request ID was already used");
        }
        if ("RECONCILE".equals(outbox) && jdbc.update("""
                UPDATE marketing_campaign_outbox SET state='COMPLETED',lease_token=NULL,lease_until=NULL,
                    completed_at=CURRENT_TIMESTAMP(6),updated_at=CURRENT_TIMESTAMP(6)
                WHERE attempt_id=? AND state='RECONCILE'
                """, attemptId) != 1) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PLAN_VERSION_CONFLICT, "attempt reconciliation changed");
        }
        assertOriginalConfirmer(actor, original);
        LocalDateTime recordedAt = jdbc.queryForObject("SELECT recorded_at FROM marketing_campaign_manual_review WHERE correction_id=?",
                LocalDateTime.class, correction);
        return new Correction(correction, attemptId, current.version(), actor, current.status(), "NOT_PUBLISHED", request.reason(), recordedAt);
    }

    @Transactional
    public ResendReceipt confirmSimulatedResend(String correctionId, ResendRequest request) {
        if (correctionId == null || !correctionId.matches("[A-Za-z0-9._:-]{1,36}") || request == null
                || request.requestId() == null || !request.requestId().matches("[A-Za-z0-9._:-]{1,128}")
                || request.expectedPlanVersion() < 1 || request.expectedSnapshotHash() == null
                || !request.expectedSnapshotHash().matches("[a-f0-9]{64}")) {
            throw CampaignDomainException.invalid("correction, request ID and exact plan version and hash are required");
        }
        long actor = actors.currentActorId();
        String previousId = jdbc.query("SELECT attempt_id FROM marketing_campaign_manual_review WHERE correction_id=? AND operator_user_id=? FOR UPDATE",
                (rs, row) -> rs.getString(1), correctionId, actor).stream().findFirst().orElseThrow(CampaignManualReviewService::notFound);
        var previous = campaigns.findAttempt(previousId);
        if (previous == null) throw notFound();
        var target = assertOriginalConfirmer(actor, previous);
        var plan = campaigns.findPlan(previous.planId());
        if (properties.getMode() != CampaignRuntimeProperties.Mode.SIMULATED || previous.dataMode() != CampaignDataMode.SIMULATED
                || plan == null || plan.dataMode() != CampaignDataMode.SIMULATED || !"[]".equals(plan.assetsSnapshotJson())) {
            throw CampaignDomainException.unavailable(CampaignErrorCode.PROVIDER_NOT_CONFIGURED,
                    "resend is limited to image-free simulated plans until verified rights and channel readiness are available");
        }
        if (!"CONFIRMED".equals(plan.status()) || plan.ownerUserId() != actor
                || plan.planVersion() != request.expectedPlanVersion() || !plan.snapshotHash().equals(request.expectedSnapshotHash())) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PLAN_VERSION_CONFLICT, "confirmation does not match the reviewed plan");
        }
        String hash = CampaignHash.sha256(CampaignHash.canonicalJson(Map.of("correctionId", correctionId,
                "planVersion", request.expectedPlanVersion(), "snapshotHash", request.expectedSnapshotHash()), mapper));
        var existing = jdbc.query("""
                SELECT attempt_id,receipt_id,request_id,request_hash FROM marketing_campaign_manual_resend WHERE correction_id=?
                """, (rs, row) -> new ResendRecord(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), correctionId)
                .stream().findFirst().orElse(null);
        if (existing != null) {
            if (existing.requestId().equals(request.requestId()) && existing.hash().equals(hash)) {
                return new ResendReceipt(correctionId, previousId, existing.attemptId(), existing.receiptId(), CampaignDataMode.SIMULATED);
            }
            throw CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT, "the manual review was already used");
        }
        if (campaigns.isPlanExpired(plan.planId(), Math.max(0, properties.getPlanTtlSeconds()))) {
            throw CampaignDomainException.conflict(CampaignErrorCode.CONFIRMATION_EXPIRED, "the reviewed plan has expired");
        }
        String attempt = UUID.randomUUID().toString();
        String receipt = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO marketing_campaign_manual_resend(correction_id,previous_attempt_id,attempt_id,receipt_id,operator_user_id,request_id,request_hash)
                    VALUES(?,?,?,?,?,?,?)
                    """, correctionId, previousId, attempt, receipt, actor, request.requestId(), hash);
            jdbc.update("""
                    INSERT INTO marketing_campaign_publish_receipt(receipt_id,plan_id,request_id,status,data_mode)
                    VALUES(?,?,?,'ACCEPTED','SIMULATED')
                    """, receipt, previous.planId(), request.requestId());
            jdbc.update("""
                    INSERT INTO marketing_campaign_publish_attempt(attempt_id,receipt_id,plan_id,target_index,platform,account_id,status,data_mode,message)
                    VALUES(?,?,?,?,?,?,'ACCEPTED','SIMULATED','Simulated manual resend accepted')
                    """, attempt, receipt, previous.planId(), target.targetIndex(), target.platform(), target.accountId());
            jdbc.update("INSERT INTO marketing_campaign_outbox(event_id,attempt_id,state) VALUES(?,?,'PENDING')",
                    UUID.randomUUID().toString(), attempt);
            jdbc.update("""
                    INSERT INTO marketing_campaign_event(event_id,attempt_id,event_type,data_mode,payload_json)
                    VALUES(?,?,'ACCEPTED','SIMULATED',?)
                    """, UUID.randomUUID().toString(), attempt, CampaignHash.canonicalJson(Map.of("previousAttemptId", previousId), mapper));
        } catch (org.springframework.dao.DuplicateKeyException conflict) {
            throw CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT, "resend request conflicts with an existing confirmation");
        }
        assertOriginalConfirmer(actor, previous);
        return new ResendReceipt(correctionId, previousId, attempt, receipt, CampaignDataMode.SIMULATED);
    }

    private CampaignTargetData assertOriginalConfirmer(long actor, CampaignAttemptData attempt) {
        authorization.require(actor, CampaignAuthorizationService.PLAN_CONFIRM);
        var confirmedBy = jdbc.query("SELECT owner_user_id FROM marketing_campaign_publish_request WHERE receipt_id=? AND plan_id=?",
                (rs, row) -> rs.getLong(1), attempt.receiptId(), attempt.planId()).stream().findFirst().orElseThrow(CampaignManualReviewService::notFound);
        if (confirmedBy != actor) throw notFound();
        var target = campaigns.findTargets(attempt.planId()).stream()
                .filter(item -> item.targetIndex() == attempt.targetIndex() && item.accountId() == attempt.accountId())
                .findFirst().orElseThrow(CampaignManualReviewService::notFound);
        var account = campaigns.findAccount(target.accountId());
        if (account == null || !account.active() || !account.externalAccountRef().equals(target.externalAccountRef())
                || !account.permissionCode().equals(target.permissionCode()) || account.revision() != target.accountRevision()) {
            throw CampaignDomainException.forbidden("target account authorization changed");
        }
        authorization.require(actor, target.permissionCode());
        return target;
    }

    private static CampaignDomainException notFound() {
        return CampaignDomainException.missing(CampaignErrorCode.ATTEMPT_NOT_FOUND, "campaign attempt was not found");
    }

    public record ReviewRequest(String requestId, long expectedAttemptVersion, String reason) { }

    public record Correction(String correctionId, String attemptId, long attemptVersion, long operatorUserId,
                             String previousStatus, String decision, String reason, LocalDateTime recordedAt) { }

    public record ResendRequest(String requestId, int expectedPlanVersion, String expectedSnapshotHash) { }

    public record ResendReceipt(String correctionId, String previousAttemptId, String attemptId, String receiptId,
                                CampaignDataMode dataMode) { }

    private record ResendRecord(String attemptId, String receiptId, String requestId, String hash) { }
    private record AttemptState(long version, String status) { }
    private record Recorded(Correction correction, String requestId, String hash) { }
}
