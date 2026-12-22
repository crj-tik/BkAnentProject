package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.mcp.authz.McpAuthorizationScope;
import com.bkanent.common.model.MediaImageEvidence;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.WRITE;

/** Generation provenance only: nothing in this ledger selects an asset or changes a draft or approval. */
@Service
public class DraftImageCandidateLedger {
    private static final Pattern DRAFT_ID = Pattern.compile("mwd-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");

    private final JdbcTemplate jdbc;
    private final MarketingDraftJdbcStore drafts;
    private final Clock clock;
    private final String mediaKeyId;
    private final java.security.PublicKey mediaPublicKey;
    private MarketingHrMediaOrigin hrMedia;
    @Autowired(required=false) void bindHrMediaOrigin(MarketingHrMediaOrigin source){hrMedia=source;}
    private com.bkanent.marketing.campaign.PublicationWorkGrantService workGrants;

    @Autowired(required = false)
    void usePublicationWorkGrants(com.bkanent.marketing.campaign.PublicationWorkGrantService workGrants) {
        this.workGrants = workGrants;
    }

    @Autowired
    DraftImageCandidateLedger(JdbcTemplate jdbc, MarketingDraftJdbcStore drafts,
                             @Value("${marketing.image-evidence.key-id:}") String keyId,
                             @Value("${marketing.image-evidence.public-key:}") String publicKey) {
        this(jdbc, drafts, Clock.systemUTC(), keyId, publicKey.isBlank() ? null : ServiceIdentityCrypto.decodePublicKey(publicKey));
    }

    DraftImageCandidateLedger(JdbcTemplate jdbc, MarketingDraftJdbcStore drafts, Clock clock) {
        this(jdbc, drafts, clock, "", null);
    }

    DraftImageCandidateLedger(JdbcTemplate jdbc, MarketingDraftJdbcStore drafts, Clock clock,
                             String mediaKeyId, java.security.PublicKey mediaPublicKey) {
        this.jdbc = jdbc;
        this.drafts = drafts;
        this.clock = clock;
        this.mediaKeyId = mediaKeyId;
        this.mediaPublicKey = mediaPublicKey;
    }

    /** The trusted dispatch supplies a stable batch id; the listing is derived from the exact draft. */
    @Transactional
    public Association startFromDraft(UUID batchId, DraftRef draft) {
        long owner = actor();
        requireBatchId(batchId);
        var stored = editableDraft(draft, owner);
        if (stored == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        Association association = reserve(owner, new Association(batchId, listingId(stored), draft));
        actor(); // Recheck proof freshness after waiting for DB locks, before committing.
        return association;
    }

    /** A non-null listing must already have been authorized by the trusted dispatch. */
    @Transactional
    public Association startIndependent(UUID batchId, Long verifiedListingId) {
        long owner = actor();
        requireBatchId(batchId);
        requirePositiveListing(verifiedListingId);
        Association association = reserve(owner, new Association(batchId, verifiedListingId, null));
        actor();
        return association;
    }

    /** Returns only successful outputs of this exact, current, owned, editable revision. */
    @Transactional
    public List<Candidate> candidates(DraftRef draft) {
        long owner = actor();
        if (editableDraft(draft, owner) == null) {
            actor();
            return List.of();
        }
        var candidates = jdbc.query("""
                SELECT s.batch_id,s.item_id,s.image_uuid,s.image_revision,s.image_hash
                FROM marketing_draft_image_batch b JOIN marketing_draft_image_success s ON s.batch_id=b.batch_id
                WHERE b.owner_user_id=? AND b.draft_content_id=? AND b.draft_revision_no=? AND b.draft_content_hash=?
                ORDER BY s.recorded_at DESC,s.batch_id,s.item_id LIMIT 100
                """, (rs, row) -> new Candidate(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)),
                UUID.fromString(rs.getString(3)), rs.getLong(4), rs.getString(5)),
                owner, draft.contentId(), draft.revision(), draft.contentHash());
        actor();
        return List.copyOf(candidates);
    }

    /** The browser may relay a worker proof, but cannot assert a result or change its original scope. */
    @Transactional
    public Candidate acceptEvidence(MediaImageEvidence evidence) {
        long owner = actor();
        if (mediaPublicKey == null || mediaKeyId.isBlank()) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if (evidence == null || !mediaKeyId.equals(evidence.keyId()) || !Long.toString(owner).equals(evidence.actorId())
                || !evidence.verify(mediaPublicKey)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        UUID batchId = UUID.fromString(evidence.batchId());
        var batch = lockBatch(batchId);
        if (batch == null || batch.owner() != owner || !Objects.equals(batch.association().listingId(), evidence.listingId())
                || evidence.admittedAtMillis() < batch.createdAtMillis() || evidence.admittedAtMillis() > clock.millis()) throw conflict();
        var fact = evidence.image();
        // 以现有批次锁下的成功记录为准；旧成功重放绝不补建来源。
        boolean newForHr=hrMedia!=null&&!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM marketing_draft_image_success WHERE batch_id=? AND item_id=?)",
                Boolean.class,evidence.batchId(),fact.itemId()));
        var result = recordSuccess(new WorkerSuccess(batchId, UUID.fromString(fact.itemId()), evidence.listingId(),
                UUID.fromString(fact.imageUuid()), fact.version(), fact.sha256()), true);
        if(newForHr)hrMedia.generated(owner,evidence);
        actor();
        return result;
    }

    /** Internal producer seam only. Pass accepted worker evidence, never user input or a legacy URL callback. */
    @Transactional
    Candidate recordSuccess(WorkerSuccess evidence) {
        return recordSuccess(evidence, false);
    }

    private Candidate recordSuccess(WorkerSuccess evidence, boolean verifiedAdmission) {
        if (evidence == null || evidence.itemId() == null || evidence.imageUuid() == null
                || evidence.imageRevision() <= 0 || !validHash(evidence.imageHash())) throw invalid();
        requireBatchId(evidence.batchId());
        requirePositiveListing(evidence.listingId());
        Batch batch = lockBatch(evidence.batchId());
        if (batch == null || !Objects.equals(batch.association().listingId(), evidence.listingId())) throw conflict();

        // Even a late success belongs to its original batch. Editability is required only at start and read.
        Candidate verified = new Candidate(evidence.batchId(), evidence.itemId(), evidence.imageUuid(),
                evidence.imageRevision(), evidence.imageHash());
        Candidate previous = jdbc.query("""
                SELECT image_uuid,image_revision,image_hash FROM marketing_draft_image_success
                WHERE batch_id=? AND item_id=? FOR UPDATE
                """, (rs, row) -> new Candidate(evidence.batchId(), evidence.itemId(), UUID.fromString(rs.getString(1)),
                rs.getLong(2), rs.getString(3)), evidence.batchId().toString(), evidence.itemId().toString())
                .stream().findFirst().orElse(null);
        if (previous != null) {
            if (!previous.equals(verified)) throw conflict();
            return previous;
        }
        try {
            jdbc.update("""
                    INSERT INTO marketing_draft_image_success (batch_id,item_id,image_uuid,image_revision,image_hash)
                    VALUES (?,?,?,?,?)
                    """, evidence.batchId().toString(), evidence.itemId().toString(), evidence.imageUuid().toString(),
                    evidence.imageRevision(), evidence.imageHash());
        } catch (DuplicateKeyException duplicateImage) {
            // A generated work belongs to one logical item, not to a second batch/item even at a different version.
            throw conflict();
        }
        if (verifiedAdmission && workGrants != null) {
            // 只在真实验签首次记账时登记作品，不为旧成功或回放补建权属。
            workGrants.rememberAcceptedOriginal(evidence.batchId(), evidence.itemId(), evidence.imageUuid(),
                    evidence.imageHash(), batch.owner());
        }
        return verified;
    }

    private Association reserve(long owner, Association association) {
        var draft = association.draft();
        boolean newForHr=hrMedia!=null&&lockBatch(association.batchId())==null;
        jdbc.update("""
                INSERT INTO marketing_draft_image_batch
                (batch_id,owner_user_id,listing_id,draft_content_id,draft_revision_no,draft_content_hash,created_at)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE batch_id=batch_id
                """, association.batchId().toString(), owner, association.listingId(),
                draft == null ? null : draft.contentId(), draft == null ? null : draft.revision(),
                draft == null ? null : draft.contentHash(), java.sql.Timestamp.from(clock.instant()));
        Batch stored = lockBatch(association.batchId());
        if (stored == null || stored.owner() != owner || !stored.association().equals(association)) throw conflict();
        if(newForHr)hrMedia.batch(owner,association);
        return stored.association();
    }

    private Batch lockBatch(UUID batchId) {
        return jdbc.query("""
                SELECT owner_user_id,listing_id,draft_content_id,draft_revision_no,draft_content_hash,created_at
                FROM marketing_draft_image_batch WHERE batch_id=? FOR UPDATE
                """, (rs, row) -> {
            String contentId = rs.getString("draft_content_id");
            DraftRef draft = contentId == null ? null : new DraftRef(contentId, rs.getLong("draft_revision_no"),
                    rs.getString("draft_content_hash"));
            return new Batch(rs.getLong("owner_user_id"), new Association(batchId,
                    rs.getObject("listing_id", Long.class), draft), rs.getTimestamp("created_at").toInstant().toEpochMilli());
        }, batchId.toString()).stream().findFirst().orElse(null);
    }

    private MarketingDraftJdbcStore.Draft editableDraft(DraftRef ref, long owner) {
        if (ref == null || ref.contentId() == null || !DRAFT_ID.matcher(ref.contentId()).matches()
                || ref.revision() <= 0 || !validHash(ref.contentHash())) throw invalid();
        // Follow the same head -> current revision -> approval lock order as the draft workflow.
        var draft = drafts.lockDraft(ref.contentId(), owner);
        if (draft == null || draft.version() != ref.revision() || !ref.contentHash().equals(draft.hash())
                || drafts.approved(draft)) return null;
        return draft.reviewExpiresAt() == null || !draft.reviewExpiresAt().isAfter(clock.instant()) ? draft : null;
    }

    private static long listingId(MarketingDraftJdbcStore.Draft draft) {
        var ref = draft.view().at("/listingSnapshot/listingRef");
        if (!"legacy-local".equals(ref.path("sourceSystem").textValue())) throw conflict();
        try {
            long id = Long.parseLong(ref.path("sourceId").textValue());
            if (id <= 0) throw conflict();
            return id;
        } catch (NumberFormatException invalidStoredListing) {
            throw conflict();
        }
    }

    private static long actor() {
        VerifiedDomainAuthorization.requireVerifiedContext();
        VerifiedDomainAuthorization.requireOperation(WRITE);
        if (!AuthzRequestScope.present() && McpAuthorizationScope.current() == null
                && !WRITE.equals(A2aCredentialContext.required().requireDelegatedOperation())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        long id = VerifiedDomainAuthorization.requireActorId();
        if (id <= 0) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        return id;
    }

    private static boolean validHash(String value) {
        return value != null && HASH.matcher(value).matches();
    }

    private static void requireBatchId(UUID id) {
        if (id == null) throw invalid();
    }

    private static void requirePositiveListing(Long id) {
        if (id != null && id <= 0) throw invalid();
    }

    private static AuthzException invalid() {
        return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
    }

    private static AuthzException conflict() {
        return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }

    public record DraftRef(String contentId, long revision, String contentHash) { }
    public record Association(UUID batchId, Long listingId, DraftRef draft) { }
    public record Candidate(UUID batchId, UUID itemId, UUID imageUuid, long imageRevision, String imageHash) { }

    record WorkerSuccess(UUID batchId, UUID itemId, Long listingId, UUID imageUuid, long imageRevision, String imageHash) { }
    private record Batch(long owner, Association association, long createdAtMillis) { }
}
