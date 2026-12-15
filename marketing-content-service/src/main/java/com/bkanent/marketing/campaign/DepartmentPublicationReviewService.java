package com.bkanent.marketing.campaign;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.marketing.campaign.CampaignErrorCode;
import com.bkanent.common.mcp.authz.McpAuthorizationScope;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Attempt;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Facts;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Key;
import com.bkanent.marketing.campaign.DepartmentPublicationDeliveryLedger.Status;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.EnumSet;
import java.util.UUID;

import static com.bkanent.marketing.campaign.CampaignAuthorizationService.PLAN_CONFIRM;
import static com.bkanent.marketing.campaign.DepartmentPublicationAuthority.MANAGE;

/** Records human evidence and admits a separately verified attempt without invoking delivery. */
@Service
public class DepartmentPublicationReviewService {
    private static final String NOT_PUBLISHED = "NOT_PUBLISHED";
    private static final EnumSet<Status> TERMINAL = EnumSet.of(Status.SUCCEEDED, Status.FAILED, Status.OUTCOME_UNKNOWN);
    private static final String READ_REVIEW = """
            SELECT correction_id,attempt_id,attempt_version,previous_status,decision,operator_user_id,task_id,message_id,reason,recorded_at
            FROM marketing_publication_delivery_correction
            """;

    private final JdbcTemplate jdbc;
    private final DepartmentPublicationAuthority authority;
    private final DepartmentPublicationDeliveryLedger delivery;

    public DepartmentPublicationReviewService(JdbcTemplate jdbc, DepartmentPublicationAuthority authority,
                                              DepartmentPublicationDeliveryLedger delivery) {
        this.jdbc = jdbc;
        this.authority = authority;
        this.delivery = delivery;
    }

    @Transactional
    public Correction markNotPublished(Key command, String attemptId, long expectedAttemptVersion, String reason) {
        requireId(attemptId);
        if (command == null || expectedAttemptVersion <= 0 || reason == null || reason.isBlank()
                || reason.length() > 1000 || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw CampaignDomainException.invalid("exact attempt version and a bounded review reason are required");
        }
        var actor = actor();
        if (!actor.publish() && !actor.manage()) throw forbidden();
        var original = lockOriginal(attemptId);
        var channel = authorizeReview(actor, original);
        if (original.status() == Status.OUTCOME_UNKNOWN) requireExactReviewBinding(original, channel);
        if (original.key().equals(command)) throw requestConflict();
        if (!terminal(original) || expectedAttemptVersion != original.attemptVersion()) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PLAN_VERSION_CONFLICT,
                    "publication review requires the exact terminal attempt version");
        }
        if (original.status() == Status.OUTCOME_UNKNOWN && readVerification(original) != null) throw requestConflict();
        var existing = readReview("WHERE attempt_id=? AND attempt_version=? FOR UPDATE", attemptId, expectedAttemptVersion);
        if (existing != null) {
            if (existing.actor() == actor.id() && existing.command().equals(command) && existing.reason().equals(reason)) {
                return checkedCorrection(existing, original);
            }
            throw requestConflict();
        }

        String id = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO marketing_publication_delivery_correction
                        (correction_id,attempt_id,attempt_version,previous_status,decision,operator_user_id,task_id,message_id,reason)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, id, original.attemptId(), original.attemptVersion(), original.status().name(), NOT_PUBLISHED,
                    actor.id(), command.taskId(), command.messageId(), reason);
        } catch (DuplicateKeyException collision) {
            throw requestConflict();
        }
        return checkedCorrection(readReview("WHERE correction_id=? FOR UPDATE", id), original);
    }

    @Transactional
    public Verification markPublished(Key command, String attemptId, long expectedAttemptVersion, String reason,
                                      String externalPublishId) {
        requireId(attemptId);
        if (command == null || expectedAttemptVersion <= 0 || reason == null || reason.isBlank() || reason.length() > 1000
                || reason.codePoints().anyMatch(Character::isISOControl) || externalPublishId == null
                || !externalPublishId.matches("[A-Za-z0-9._-]{1,128}")) {
            throw CampaignDomainException.invalid("exact attempt version and publication evidence are required");
        }
        var actor = actor();
        if (!actor.publish() && !actor.manage()) throw forbidden();
        var original = lockOriginal(attemptId);
        requireExactReviewBinding(original, authorizeReview(actor, original));
        if (original.key().equals(command)) throw requestConflict();
        if (original.status() != Status.OUTCOME_UNKNOWN || original.recordedAt() == null
                || expectedAttemptVersion != original.attemptVersion()) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PLAN_VERSION_CONFLICT,
                    "publication verification requires the exact unknown attempt version");
        }
        // Both review paths lock this same attempt before inspecting either evidence table.
        if (readReview("WHERE attempt_id=? AND attempt_version=? FOR UPDATE", attemptId, expectedAttemptVersion) != null) {
            throw requestConflict();
        }
        var current = readVerification(original);
        if (!actor.equals(actor())) throw forbidden();
        if (current != null) {
            if (current.operatorUserId() == actor.id() && current.command().equals(command)
                    && current.reason().equals(reason) && current.externalPublishId().equals(externalPublishId)) return current;
            throw requestConflict();
        }
        try {
            jdbc.update("""
                    INSERT INTO marketing_publication_delivery_verification
                        (verification_id,attempt_id,attempt_version,previous_status,operator_user_id,task_id,message_id,reason,external_publish_id)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, UUID.randomUUID().toString(), attemptId, expectedAttemptVersion, original.status().name(),
                    actor.id(), command.taskId(), command.messageId(), reason, externalPublishId);
        } catch (DuplicateKeyException collision) {
            throw requestConflict();
        }
        var verification = readVerification(original);
        if (!actor.equals(actor())) throw forbidden();
        return verification;
    }

    /** 仅验证签收该确切待核项的接手人原本就能核实，不登记结论、不触发外部渠道。 */
    public void requireHandoffVerification(String attemptId,long expectedVersion) {
        requireId(attemptId);
        var verifier=actor();
        if (!verifier.manage()) throw forbidden();
        var original=lockOriginal(attemptId);
        requireExactReviewBinding(original,authorizeReview(verifier,original));
        if (original.facts().actorUserId()==verifier.id() || original.status()!=Status.OUTCOME_UNKNOWN
                || original.recordedAt()==null || original.attemptVersion()!=expectedVersion
                || readReview("WHERE attempt_id=? AND attempt_version=? FOR UPDATE",attemptId,expectedVersion)!=null
                || readVerification(original)!=null || !verifier.equals(actor())) throw forbidden();
    }

    private Verification readVerification(Attempt original) {
        return jdbc.query("""
                SELECT verification_id,operator_user_id,task_id,message_id,reason,external_publish_id,recorded_at
                FROM marketing_publication_delivery_verification
                WHERE attempt_id=? AND attempt_version=? AND previous_status=? FOR UPDATE
                """, (rs, row) -> new Verification(rs.getString(1), original, rs.getLong(2), new Key(rs.getString(3), rs.getString(4)),
                rs.getString(5), rs.getString(6), rs.getTimestamp(7).toInstant()), original.attemptId(), original.attemptVersion(),
                original.status().name()).stream().findFirst().orElse(null);
    }

    private void requireExactReviewBinding(Attempt original, DepartmentPublicationAuthority.Channel managed) {
        var facts = original.facts();
        var current = managed == null ? authority.requireForDispatch(facts.accountId()) : managed;
        if (current.version() != facts.bindingVersion()) throw forbidden();
    }

    private DepartmentPublicationAuthority.Channel authorizeReview(Actor actor, Attempt original) {
        requireDepartment(actor, original);
        if (actor.publish() && original.facts().actorUserId() == actor.id()) {
            requireOperation(PLAN_CONFIRM);
            return null;
        }
        if (actor.manage()) return authority.requireForManualReview(original.facts().accountId());
        throw forbidden();
    }

    /** Authorized read for republish preview; this does not accept or consume a confirmation. */
    @Transactional
    public Correction requireCorrection(String correctionId) {
        var actor = requireResendActor();
        var review = lockCorrection(correctionId);
        authorizeResend(actor, review.correction().original());
        return review.correction();
    }

    /** Preview only; do not take account locks before the eventual attempt -> account claim order. */
    void checkCorrectionForLogin(String correctionId, DepartmentPublicationAuthority.Channel expected) {
        var actor = requireResendActor();
        requireId(correctionId);
        var row = readReview("WHERE correction_id=?", correctionId);
        if (row == null) throw missing();
        var original = delivery.findById(row.attemptId()).orElseThrow(DepartmentPublicationReviewService::missing);
        checkedCorrection(row, original);
        requireDepartment(actor, original);
        var facts = original.facts();
        if (facts.accountId() != expected.accountId() || facts.departmentId() != expected.departmentId()
                || facts.bindingVersion() != expected.version()) throw forbidden();
        // Read-only recheck still requires current scoped account management when acting for someone else.
        authority.requireResendPreview(expected, actor.id() != facts.actorUserId());
    }

    /** Verifier must validate a new human decision, the exact current plan and login readiness; it must never publish. */
    @Transactional
    public Attempt acceptResend(Key confirmation, String correctionId, String confirmationHash, VerifiedResend verifier) {
        return acceptResend(confirmation, correctionId, confirmationHash, false, verifier);
    }

    /** A replacement was explicitly requested and resolved by the workflow from a fresh approval. */
    @Transactional
    Attempt acceptResend(Key confirmation, String correctionId, String confirmationHash, boolean replacement,
                         VerifiedResend verifier) {
        if (confirmation == null || confirmationHash == null || !confirmationHash.matches("[0-9a-f]{64}") || verifier == null) {
            throw CampaignDomainException.invalid("a separately verified resend confirmation is required");
        }
        var actor = requireResendActor();
        var review = lockCorrection(correctionId);
        var original = review.correction().original();
        requireDepartment(actor, original);
        var link = jdbc.query("""
                SELECT attempt_id,confirmation_hash FROM marketing_publication_delivery_resend
                WHERE correction_id=? FOR UPDATE
                """, (rs, row) -> new Link(rs.getString(1), rs.getString(2)), correctionId).stream().findFirst().orElse(null);
        // Use the same order as dispatch: existing delivery attempt, then channel authority.
        var existing = link == null ? null : delivery.lockById(link.attemptId())
                .orElseThrow(DepartmentPublicationReviewService::missing);
        authorizeResend(actor, original);
        if (original.key().equals(confirmation) || review.command().equals(confirmation)) throw requestConflict();
        if (existing != null) {
            if (existing.facts().actorUserId() == actor.id() && existing.key().equals(confirmation)
                    && link.hash().equals(confirmationHash)) return existing;
            throw requestConflict();
        }
        // Normal collisions fail before verification, and createNew is the final insert fence.
        if (delivery.find(confirmation).isPresent()) throw requestConflict();
        Facts facts = verifier.verify(original);
        if (replacement ? !replacementPlanForTarget(original.facts(), facts, actor.id())
                : !samePlanAndTarget(original.facts(), facts, actor.id())) {
            throw CampaignDomainException.conflict(CampaignErrorCode.PLAN_VERSION_CONFLICT,
                    "resend verification did not match the reviewed scheme and exact target");
        }
        authority.requireForResend(facts);
        var attempt = delivery.createNew(confirmation, facts);
        jdbc.update("""
                INSERT INTO marketing_publication_delivery_resend(correction_id,attempt_id,confirmation_hash)
                VALUES (?,?,?)
                """, correctionId, attempt.attemptId(), confirmationHash);
        return attempt;
    }

    /** Dispatch fence: caller separately validates the current lease token and plan/login, then invokes its sender. */
    public DepartmentPublicationAuthority.Channel requireForResend(Attempt attempt) {
        if (attempt == null) throw forbidden();
        var actor = requireResendActor();
        var current = delivery.lockById(attempt.attemptId()).orElseThrow(DepartmentPublicationReviewService::missing);
        if (current.status() != Status.CLAIMED || !current.key().equals(attempt.key())
                || !current.facts().equals(attempt.facts()) || current.facts().actorUserId() != actor.id()) throw forbidden();
        // The origin is terminal and immutable. Do not take locks in the reverse order of admission (origin -> resend).
        var originalFacts = jdbc.query("""
                SELECT a.actor_user_id,a.department_id,a.account_id FROM marketing_publication_delivery_resend r
                JOIN marketing_publication_delivery_correction c ON c.correction_id=r.correction_id
                JOIN marketing_publication_delivery_attempt a ON a.attempt_id=c.attempt_id
                    AND a.attempt_version=c.attempt_version AND a.status=c.previous_status
                WHERE r.attempt_id=? AND c.decision='NOT_PUBLISHED' AND a.recorded_at IS NOT NULL
                    AND a.content_id=? AND a.platform=? AND a.binding_version=?
                """, (rs, row) -> new Scope(rs.getLong(1), rs.getLong(2), rs.getLong(3)), current.attemptId(),
                current.facts().contentId(), current.facts().platform(), current.facts().bindingVersion())
                .stream().findFirst().orElseThrow(DepartmentPublicationReviewService::missing);
        if (originalFacts.department() != actor.department() || originalFacts.account() != current.facts().accountId()) {
            throw forbidden();
        }
        if (originalFacts.actor() != actor.id()) authority.requireReviewManagerForResend(originalFacts.account());
        return authority.requireForResend(current.facts());
    }

    private void authorizeResend(Actor actor, Attempt original) {
        requireDepartment(actor, original);
        if (original.facts().actorUserId() == actor.id()) {
            authority.requireForDispatch(original.facts().accountId());
        } else {
            authority.requireReviewManagerForResend(original.facts().accountId());
        }
    }

    private PersistedReview lockCorrection(String correctionId) {
        requireId(correctionId);
        // Read the immutable pointer first, then lock the origin before the correction, as markNotPublished does.
        var pointer = readReview("WHERE correction_id=?", correctionId);
        if (pointer == null) throw missing();
        var original = lockOriginal(pointer.attemptId());
        var row = readReview("WHERE correction_id=? FOR UPDATE", correctionId);
        return new PersistedReview(checkedCorrection(row, original), row.command());
    }

    private Review readReview(String where, Object... args) {
        return jdbc.query(READ_REVIEW + where, (rs, row) -> new Review(rs.getString(1), rs.getString(2), rs.getLong(3),
                Status.valueOf(rs.getString(4)), rs.getString(5), rs.getLong(6),
                new Key(rs.getString(7), rs.getString(8)), rs.getString(9), rs.getTimestamp(10).toInstant()), args)
                .stream().findFirst().orElse(null);
    }

    private Attempt lockOriginal(String id) {
        return delivery.lockById(id).orElseThrow(DepartmentPublicationReviewService::missing);
    }

    private static Correction checkedCorrection(Review row, Attempt original) {
        if (row == null || !NOT_PUBLISHED.equals(row.decision()) || !terminal(original)
                || !row.attemptId().equals(original.attemptId()) || row.version() != original.attemptVersion()
                || row.previousStatus() != original.status()) throw missing();
        return new Correction(row.id(), original, row.actor(), row.reason(), row.recordedAt());
    }

    private static boolean terminal(Attempt attempt) {
        return TERMINAL.contains(attempt.status()) && attempt.recordedAt() != null;
    }

    private static boolean samePlanAndTarget(Facts original, Facts candidate, long actor) {
        return candidate != null && new Facts(actor, original.departmentId(), original.accountId(), original.bindingVersion(),
                original.platform(), original.planId(), original.planVersion(), original.snapshotHash(), original.contentId(),
                original.contentRevision(), original.contentHash(), original.uses()).equals(candidate);
    }

    private static boolean replacementPlanForTarget(Facts original, Facts candidate, long actor) {
        return candidate != null && candidate.actorUserId() == actor && sameTarget(original, candidate)
                && original.contentId().equals(candidate.contentId()) && candidate.contentRevision() > original.contentRevision()
                && !original.planId().equals(candidate.planId())
                && !original.snapshotHash().equals(candidate.snapshotHash());
    }

    private static boolean sameTarget(Facts original, Facts candidate) {
        return candidate.departmentId() == original.departmentId() && candidate.accountId() == original.accountId()
                && candidate.bindingVersion() == original.bindingVersion() && candidate.platform().equals(original.platform());
    }

    private static Actor requireResendActor() {
        var actor = actor();
        if (!actor.publish()) throw forbidden();
        requireOperation(PLAN_CONFIRM);
        return actor;
    }

    private static Actor actor() {
        var context = VerifiedDomainAuthorization.requireVerifiedContext().context();
        Long department = context.departmentId();
        long actor = VerifiedDomainAuthorization.requireActorId();
        if (department == null || department <= 0 || actor <= 0) throw forbidden();
        String delegated = null;
        if (!AuthzRequestScope.present()) {
            if (McpAuthorizationScope.current() != null) delegated = McpAuthorizationScope.requireCurrent().operation();
            else delegated = A2aCredentialContext.required().requireDelegatedOperation();
        }
        return new Actor(actor, department, exactAllowed(PLAN_CONFIRM, delegated), exactAllowed(MANAGE, delegated));
    }

    private static boolean exactAllowed(String operation, String delegated) {
        return (AuthzRequestScope.present() || operation.equals(delegated)) && VerifiedDomainAuthorization.hasOperation(operation);
    }

    private static void requireOperation(String operation) {
        VerifiedDomainAuthorization.requireOperation(operation);
    }

    private static void requireDepartment(Actor actor, Attempt original) {
        if (actor.department() != original.facts().departmentId() || !"XIAOHONGSHU".equals(original.facts().platform())) {
            throw forbidden();
        }
    }

    private static void requireId(String id) {
        if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw CampaignDomainException.invalid("invalid publication review identifier");
        }
    }

    private static CampaignDomainException missing() {
        return CampaignDomainException.missing(CampaignErrorCode.ATTEMPT_NOT_FOUND, "publication attempt or correction unavailable");
    }

    private static CampaignDomainException forbidden() {
        return CampaignDomainException.forbidden("publication review or resend not authorized");
    }

    private static CampaignDomainException requestConflict() {
        return CampaignDomainException.conflict(CampaignErrorCode.REQUEST_ID_CONFLICT, "publication review or resend identity is already used");
    }

    @FunctionalInterface
    public interface VerifiedResend {
        Facts verify(Attempt original);
    }

    public record Correction(String correctionId, Attempt original, long operatorUserId, String reason, Instant recordedAt) {
        public String attemptId() { return original.attemptId(); }
        public long attemptVersion() { return original.attemptVersion(); }
        public Status previousStatus() { return original.status(); }
        public String decision() { return NOT_PUBLISHED; }
    }

    public record Verification(String id, Attempt original, long operatorUserId, Key command, String reason,
                               String externalPublishId, Instant recordedAt) { }

    private record Actor(long id, long department, boolean publish, boolean manage) { }
    private record Scope(long actor, long department, long account) { }
    private record PersistedReview(Correction correction, Key command) { }
    private record Review(String id, String attemptId, long version, Status previousStatus, String decision, long actor,
                          Key command, String reason, Instant recordedAt) { }
    private record Link(String attemptId, String hash) { }
}
