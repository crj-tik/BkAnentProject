package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;

@Service
public class RootDerivativePublicationService {
    private static final String WRITE = MarketingDraftWorkflowHandler.WRITE;
    private static final String SUMMARY = """
            SELECT p.image_uuid,p.content_hash,d.source_uuid,d.source_revision,d.source_hash,d.creator_id,p.title,p.publication_id
            FROM marketing_root_derivative_publication p
            JOIN marketing_root_derivative_draft d ON d.image_uuid=p.image_uuid
            """;
    private static final RowMapper<Published> PUBLISHED = (rs, row) -> new Published(
            new ImageRef(UUID.fromString(rs.getString(1)), 1, rs.getString(2)),
            new ImageRef(UUID.fromString(rs.getString(3)), rs.getLong(4), rs.getString(5)),
            Long.toString(rs.getLong(6)), rs.getString(7), "PUBLISHED", rs.getString(8));

    private final JdbcTemplate jdbc;
    private final RootDerivativeGrantService grants;
    private final RootDerivativeDraftService drafts;

    public RootDerivativePublicationService(JdbcTemplate jdbc, RootDerivativeGrantService grants, RootDerivativeDraftService drafts) {
        this.jdbc = jdbc;
        this.grants = grants;
        this.drafts = drafts;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Published publish(UUID id, long version, String hash, String title) {
        long actor = actor();
        if (version != 1 || hash == null || !hash.matches("[a-f0-9]{64}") || title == null
                || title.isBlank() || title.length() > 120) throw invalid();
        title = title.strip();
        var draft = drafts.ownForPublication(id,actor);
        if (draft == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if (!draft.image().contentHash().equals(hash)) throw conflict();
        var recorded = fromDraft(id, actor);
        if (recorded != null) return same(recorded, hash, title);

        // Same lock as revocation. The stored draft identifies the actual parent edition and grant.
        grants.requireSourceUseForPublication(actor, draft.sourceImage(), UUID.fromString(draft.directGrant().grantId()), draft.requestedUse());
        recorded = fromDraft(id, actor);
        if (recorded != null) return same(recorded, hash, title);
        drafts.fenceNativePrivateMutation(id);
        var bytes = drafts.basePng(id,actor);
        if (bytes == null || !DraftImageLibraryService.sha256(bytes).equals(hash)) throw conflict();
        AuthzRequestScope.requireOperation(WRITE);
        jdbc.update("""
                INSERT INTO marketing_root_derivative_publication(publication_id,image_uuid,content_hash,title,png_bytes,published_at)
                VALUES (?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), id.toString(), hash, title, bytes, Timestamp.from(Instant.now()));
        return fromDraft(id, actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Published> list(UUID source, UUID after, int limit) {
        if (limit < 1 || limit > 50) throw invalid();
        grants.requireSourceManager(source);
        var found = after == null ? jdbc.query(SUMMARY + " WHERE d.source_uuid=? ORDER BY p.image_uuid LIMIT ?",
                PUBLISHED, source.toString(), limit)
                : jdbc.query(SUMMARY + " WHERE d.source_uuid=? AND p.image_uuid>? ORDER BY p.image_uuid LIMIT ?",
                PUBLISHED, source.toString(), after.toString(), limit);
        AuthzRequestScope.requireOperation(WRITE);
        return found;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public WithdrawalPage ownWithdrawalImpacts(UUID after, int limit) {
        long owner = actor();
        if (limit < 1 || limit > 50) throw invalid();
        // Page the actor's published snapshots before checking lineage. Private drafts never enter the cursor or result.
        var page = after == null ? jdbc.query(SUMMARY + " WHERE d.creator_id=? ORDER BY p.image_uuid LIMIT ?",
                PUBLISHED, owner, limit + 1) : jdbc.query(
                SUMMARY + " WHERE d.creator_id=? AND p.image_uuid>? ORDER BY p.image_uuid LIMIT ?",
                PUBLISHED, owner, after.toString(), limit + 1);
        var impacts = new ArrayList<WithdrawalImpact>();
        int size = Math.min(page.size(), limit);
        for (var item : page.subList(0, size)) {
            try {
                var event = grants.withdrawalImpact(item.image().imageUuid(), UUID.fromString(item.publishedPreviewRef()));
                if (event != null) impacts.add(new WithdrawalImpact(
                        item.image(), item.title(), item.publishedPreviewRef(), event.revocationRef(), event.effectiveAt()));
            } catch (AuthzException unverified) {
                // Missing or contradictory lineage is not evidence of a withdrawal, or of continued authorization.
                // This projection never grants use; write paths still fail closed independently.
            }
        }
        AuthzRequestScope.requireOperation(WRITE);
        return new WithdrawalPage(List.copyOf(impacts), page.size() > limit
                ? page.get(size - 1).image().imageUuid() : null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public byte[] preview(UUID source, UUID previewRef) {
        grants.requireSourceManager(source);
        byte[] bytes = jdbc.query("""
                SELECT p.png_bytes,p.content_hash FROM marketing_root_derivative_publication p
                JOIN marketing_root_derivative_draft d ON d.image_uuid=p.image_uuid
                WHERE d.source_uuid=? AND p.publication_id=?
                """, (org.springframework.jdbc.core.ResultSetExtractor<byte[]>) rs -> {
            if (!rs.next()) return null;
            var png = rs.getBytes(1);
            if (png == null || png.length > AuthzContract.MAX_BODY_BYTES
                    || !DraftImageLibraryService.sha256(png).equals(rs.getString(2))) return null;
            return png;
        }, source.toString(), previewRef.toString());
        AuthzRequestScope.requireOperation(WRITE);
        return bytes;
    }

    private Published fromDraft(UUID id, long actor) {
        return jdbc.query(SUMMARY + " WHERE p.image_uuid=? AND d.creator_id=?", PUBLISHED, id.toString(), actor)
                .stream().findFirst().orElse(null);
    }

    private static Published same(Published recorded, String digest, String title) {
        if (!recorded.image().contentHash().equals(digest) || !recorded.title().equals(title)) throw conflict();
        AuthzRequestScope.requireOperation(WRITE);
        return recorded;
    }

    private static long actor() {
        AuthzRequestScope.requireOperation(WRITE);
        return AuthzRequestScope.actorId();
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WithdrawalPage(List<WithdrawalImpact> items, UUID nextAfter) { }
    public record WithdrawalImpact(ImageRef image, String title, String publicationRef, String revocationRef,
                                   Instant affectedSince) { }

    public record Published(ImageRef image, ImageRef sourceImage, String creatorUserId,
                            String title, String status, String publishedPreviewRef) { }
}
