package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class TradeMarketingImageCandidateService {
    private static final String UUID_PATTERN = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final String SELECT = """
            SELECT candidate_id,draft_id,revision,content_digest,image_uuid,image_revision,image_hash,marketing_use,
                   listing_version,basis_ref,saved_ms,request_hash
            FROM marketing_trade_image_candidate WHERE actor_user_id=?
            """;
    private final JdbcTemplate jdbc;
    private final TradeMarketingDraftService drafts;
    private final ReviewedImageArtifacts artifacts;
    private final TransactionTemplate tx;

    public TradeMarketingImageCandidateService(JdbcTemplate jdbc, TradeMarketingDraftService drafts,
                                               PlatformTransactionManager transactionManager, ReviewedImageArtifacts artifacts) {
        this.jdbc = jdbc;
        this.drafts = drafts;
        this.artifacts = artifacts;
        this.tx = new TransactionTemplate(transactionManager);
    }

    public Receipt nominate(String id, Nomination input) {
        long actor = TradeMarketingDraftService.actor();
        if (!matches(id, "mtd-" + UUID_PATTERN) || input == null || !matches(input.requestId(), "[A-Za-z0-9._:-]{1,96}")
                || input.revision() == null || input.revision() < 1 || !matches(input.contentDigest(), "[a-f0-9]{64}")
                || !matches(input.imageUuid(), UUID_PATTERN) || input.imageVersion() == null || input.imageVersion() < 1
                || !matches(input.imageHash(), "[a-f0-9]{64}")
                || !("SHOWCASE".equals(input.marketingUse()) || "COMPLETED_CASE".equals(input.marketingUse()))) throw invalid();

        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n",
                "trade-private-image-candidate:v1", id, input.revision().toString(), input.contentDigest(),
                input.marketingUse(), input.imageUuid(), input.imageVersion().toString(), input.imageHash())
                .getBytes(StandardCharsets.UTF_8)));
        var prior = byRequest(actor, input.requestId());
        if (prior != null) return replay(prior, hash, actor);

        var revision = new TradeMarketingDraftService.SubmitRequest(input.requestId(), input.revision(), input.contentDigest());
        try {
            var exact = TradeMarketingDraftService.reviewCandidate(drafts.read(id, null), revision);
            if (!exact.marketingUse().equals(input.marketingUse())) throw conflict();
            ensureOpen(id, input.revision(), actor);
            long listingId = exactListingId(exact.listingRef());
            verifyImage(input, actor, listingId, false);
            // Source proof is obtained without holding either the draft or image locks.
            drafts.checkCandidate(exact);
            return Objects.requireNonNull(tx.execute(status -> {
                TradeMarketingDraftService.ensureActor(actor);
                var head = jdbc.query("""
                        SELECT current_revision FROM marketing_trade_draft WHERE draft_id=? AND actor_user_id=? FOR UPDATE
                        """, (rs, n) -> rs.getLong(1), id, actor);
                if (head.size() != 1) throw denied();
                var repeated = byRequest(actor, input.requestId());
                if (repeated != null) return replay(repeated, hash, actor);
                if (!head.get(0).equals(input.revision())
                        || !exact.equals(TradeMarketingDraftService.reviewCandidate(drafts.read(id, null), revision))) throw conflict();
                ensureOpen(id, input.revision(), actor);
                // Resolve origin before locking its publication, as the library editor does.
                verifyImage(input, actor, listingId, true);
                String candidate = "mti-" + UUID.randomUUID();
                long now = System.currentTimeMillis();
                jdbc.update("""
                        INSERT INTO marketing_trade_image_candidate(candidate_id,draft_id,revision,actor_user_id,
                            request_id,request_hash,content_digest,image_uuid,image_revision,image_hash,
                            marketing_use,listing_version,basis_ref,saved_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, candidate, id, input.revision(), actor, input.requestId(), hash,
                        HexFormat.of().parseHex(input.contentDigest()), input.imageUuid(), input.imageVersion(), input.imageHash(),
                        input.marketingUse(), exact.expectedListingVersion(), exact.expectedBasisRef(), now);
                TradeMarketingDraftService.ensureActor(actor);
                return receipt(candidate, id, input.revision(), input.contentDigest(), input.imageUuid(), input.imageVersion(),
                        input.imageHash(), input.marketingUse(), exact.expectedListingVersion(), exact.expectedBasisRef(), now);
            }));
        } catch (AuthzException | RagException | DuplicateKeyException failure) {
            var committed = byRequest(actor, input.requestId());
            if (committed != null) return replay(committed, hash, actor);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    public Receipt read(String id, String candidate) {
        long actor = TradeMarketingDraftService.actor();
        if (!matches(id, "mtd-" + UUID_PATTERN) || !matches(candidate, "mti-" + UUID_PATTERN)) throw invalid();
        var row = jdbc.query(SELECT + " AND draft_id=? AND candidate_id=?", TradeMarketingImageCandidateService::row,
                actor, id, candidate).stream().findFirst().orElseThrow(TradeMarketingImageCandidateService::denied);
        TradeMarketingDraftService.ensureActor(actor);
        return row.receipt();
    }

    public byte[] preview(String id, String candidateId) {
        long actor = TradeMarketingDraftService.actor();
        var observed = read(id, candidateId);
        var exact = previewCandidate(observed);
        long listingId = exactListingId(exact.listingRef());
        ensureOpen(id, observed.revision(), actor);
        verifyImage(observed.imageUuid(), observed.imageVersion(), observed.imageHash(), actor, listingId, false);
        drafts.checkCandidate(exact);

        // The original is resolved by the renderer from the immutable generated reference, never a caller URL.
        byte[] labelled;
        var source = new DraftImageSelectionService.ImageRef(UUID.fromString(observed.imageUuid()),
                observed.imageVersion(), observed.imageHash());
        try {
            var png = artifacts.render(List.of(source)).get(0);
            labelled = png.bytes();
        } catch (IOException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        drafts.checkCandidate(exact);

        return Objects.requireNonNull(tx.execute(status -> {
            TradeMarketingDraftService.ensureActor(actor);
            var head = jdbc.query("""
                    SELECT current_revision FROM marketing_trade_draft WHERE draft_id=? AND actor_user_id=? FOR UPDATE
                    """, (rs, n) -> rs.getLong(1), id, actor);
            if (head.size() != 1) throw denied();
            if (head.get(0) != observed.revision() || !observed.equals(read(id, candidateId))
                    || !exact.equals(previewCandidate(observed))) throw conflict();
            ensureOpen(id, observed.revision(), actor);
            verifyImage(observed.imageUuid(), observed.imageVersion(), observed.imageHash(), actor, listingId, true);
            TradeMarketingDraftService.ensureActor(actor);
            return labelled;
        }));
    }

    private ListingMarketingCandidateCheckInput previewCandidate(Receipt receipt) {
        var exact = TradeMarketingDraftService.reviewCandidate(drafts.read(receipt.draftId(), null),
                new TradeMarketingDraftService.SubmitRequest(null, receipt.revision(), receipt.contentDigest()));
        if (!exact.marketingUse().equals(receipt.marketingUse()) || !exact.expectedListingVersion().equals(receipt.listingVersion())
                || !exact.expectedBasisRef().equals(receipt.basisRef())) throw conflict();
        return exact;
    }

    private void ensureOpen(String draft, long revision, long actor) {
        var found = jdbc.query("""
                SELECT review_id FROM marketing_trade_draft_review WHERE draft_id=? AND revision=? AND actor_user_id=?
                """, (rs, n) -> rs.getString(1), draft, revision, actor);
        if (!found.isEmpty()) throw conflict();
    }

    private static long exactListingId(com.bkanent.common.listing.ListingRef ref) {
        if (!"legacy-local".equals(ref.sourceSystem()) || !matches(ref.sourceId(), "[1-9][0-9]{0,18}")) throw conflict();
        try {
            return Long.parseLong(ref.sourceId());
        } catch (NumberFormatException invalidListing) {
            throw conflict();
        }
    }

    private void verifyImage(Nomination input, long actor, long listingId, boolean lock) {
        verifyImage(input.imageUuid(), input.imageVersion(), input.imageHash(), actor, listingId, lock);
    }

    private void verifyImage(String uuid, long version, String hash, long actor, long listingId, boolean lock) {
        String suffix = lock ? " FOR UPDATE" : "";
        var generation = jdbc.query("""
                SELECT s.image_revision,s.image_hash
                FROM marketing_draft_image_success s JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE s.image_uuid=? AND b.owner_user_id=? AND b.listing_id=?
                    AND b.draft_content_id IS NULL AND b.draft_revision_no IS NULL AND b.draft_content_hash IS NULL
                """ + suffix, (rs, n) -> new Edition(rs.getLong(1), rs.getString(2)), uuid, actor, listingId);
        if (generation.size() != 1) throw denied();
        var original = generation.get(0);
        if (original.version() != 1) throw denied();
        var publication = jdbc.query("""
                SELECT image_revision,image_hash FROM marketing_draft_image_publication
                WHERE image_uuid=? AND owner_user_id=?
                """ + suffix, (rs, n) -> new Edition(rs.getLong(1), rs.getString(2)), uuid, actor);
        if (publication.size() != 1) throw denied();
        if (!original.equals(publication.get(0)) || original.version() != version
                || !original.hash().equals(hash)) throw conflict();
    }

    private Stored byRequest(long actor, String requestId) {
        return jdbc.query(SELECT + " AND request_id=?", TradeMarketingImageCandidateService::row, actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private static Stored row(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Stored(receipt(rs.getString(1), rs.getString(2), rs.getLong(3), HexFormat.of().formatHex(rs.getBytes(4)),
                rs.getString(5), rs.getLong(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10),
                rs.getLong(11)), rs.getBytes(12));
    }

    private static Receipt receipt(String candidateId, String id, long revision, String digest, String uuid, long version,
                                   String hash, String use, String listingVersion, String basis, long now) {
        return new Receipt(candidateId, id, revision, digest, uuid, version, hash, use, listingVersion, basis,
                Instant.ofEpochMilli(now), "AI 示意图", "PRIVATE_CANDIDATE", true, false);
    }

    private static Receipt replay(Stored previous, byte[] hash, long actor) {
        TradeMarketingDraftService.ensureActor(actor);
        if (!MessageDigest.isEqual(previous.requestHash(), hash)) throw conflict();
        return previous.receipt();
    }

    private static boolean matches(String input, String pattern) { return input != null && input.matches(pattern); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record Nomination(String requestId, Long revision, String contentDigest, String marketingUse,
                             String imageUuid, Long imageVersion, String imageHash) { }

    public record Receipt(String candidateId, String draftId, long revision, String contentDigest, String imageUuid,
                          long imageVersion, String imageHash, String marketingUse, String listingVersion, String basisRef,
                          Instant savedAt, String label, String status, boolean needsDeidentificationReview,
                          boolean publishable) { }

    private record Edition(long version, String hash) { }
    private record Stored(Receipt receipt, byte[] requestHash) { }
}
