package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;

/** Drafts are private. They are never inserted into the searchable or publishable image library. */
@Service
public class RootDerivativeDraftService {
    private static final String WRITE = MarketingDraftWorkflowHandler.WRITE;
    private static final String COLUMNS = "image_uuid,creator_id,source_uuid,source_revision,source_hash,direct_grant_id,requested_use,content_hash";
    private static final RowMapper<Draft> DRAFT = (rs, row) -> new Draft(
            new ImageRef(UUID.fromString(rs.getString(1)), 1, rs.getString(8)),
            new ImageRef(UUID.fromString(rs.getString(3)), rs.getLong(4), rs.getString(5)), Long.toString(rs.getLong(2)),
            new RootDerivativeGrantService.GrantRef(rs.getString(6), 1), rs.getString(7));
    private final JdbcTemplate jdbc;
    private final RootDerivativeGrantService grants;

    public RootDerivativeDraftService(JdbcTemplate jdbc, RootDerivativeGrantService grants) {
        this.jdbc = jdbc;
        this.grants = grants;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Draft create(String requestId, ImageRef source, UUID grant, String use, byte[] submitted) {
        long actor = actor();
        if (requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,80}") || source.imageUuid() == null
                || source.version() < 1 || source.contentHash() == null || !source.contentHash().matches("[a-f0-9]{64}")
                || grant == null || use == null || use.isBlank() || use.length() > 500
                || submitted == null || submitted.length > AuthzContract.MAX_BODY_BYTES) throw invalid();
        use = use.strip();
        byte[] bytes = submitted.clone();
        DraftImageLibraryService.validatePng(bytes);
        String hash = DraftImageLibraryService.sha256(bytes);
        // Replays on this write still require live permission and exact source. The private GET is available after revocation.
        grants.requireSourceUse(actor, source, grant, use);
        var stored = byRequest(actor, requestId);
        if (stored != null) return exact(stored, source, grant, use, hash);
        UUID own = UUID.randomUUID();
        AuthzRequestScope.requireOperation(WRITE);
        try {
            jdbc.update("""
                    INSERT INTO marketing_root_derivative_draft
                      (image_uuid,creator_id,request_id,source_uuid,source_revision,source_hash,direct_grant_id,
                       requested_use,content_hash,png_bytes,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, own.toString(), actor, requestId, source.imageUuid().toString(), source.version(), source.contentHash(),
                    grant.toString(), use, hash, bytes, Timestamp.from(Instant.now()));
        } catch (DuplicateKeyException collision) {
            stored = byRequest(actor, requestId);
            if (stored == null) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return exact(stored, source, grant, use, hash);
        }
        return owned(own, actor);
    }

    @Transactional(readOnly = true)
    public Draft get(UUID id) {
        return owned(id, actor());
    }

    @Transactional(readOnly = true)
    public byte[] png(UUID id) {
        long actor = actor();
        var result = jdbc.query("SELECT png_bytes,content_hash FROM marketing_root_derivative_draft WHERE image_uuid=? AND creator_id=?",
                (rs, row) -> {
                    var png = rs.getBytes(1);
                    if (png == null || png.length > AuthzContract.MAX_BODY_BYTES
                            || !DraftImageLibraryService.sha256(png).equals(rs.getString(2))) return null;
                    return png;
                }, id.toString(), actor);
        AuthzRequestScope.requireOperation(WRITE);
        return result.isEmpty() ? null : result.get(0);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ImageRef saveEdit(UUID id, String requestId, long version, String basedOn, byte[] submitted) {
        long actor = actor();
        if (requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,80}") || version < 1 || version == Long.MAX_VALUE
                || basedOn == null || !basedOn.matches("[a-f0-9]{64}")
                || submitted == null || submitted.length > AuthzContract.MAX_BODY_BYTES) throw invalid();
        var original = owned(id, actor);
        if (original == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        byte[] content = submitted.clone();
        DraftImageLibraryService.validatePng(content);
        String hash = DraftImageLibraryService.sha256(content);
        // Check the original verified material/permit under the same lock as publication and revocation.
        grants.requireSourceUseForPublication(actor, original.sourceImage(),
                UUID.fromString(original.directGrant().grantId()), original.requestedUse());
        if (!Boolean.TRUE.equals(jdbc.query("SELECT 1 FROM marketing_root_derivative_publication WHERE image_uuid=?",
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(), id.toString()))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        var previous = jdbc.query("""
                SELECT image_revision,based_on_revision,based_on_hash,content_hash FROM marketing_root_derivative_edit
                WHERE image_uuid=? AND request_id=?
                """, (rs, row) -> new SavedEdit(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4)),
                id.toString(), requestId).stream().findFirst().orElse(null);
        if (previous != null) {
            if (version != previous.basedOnRevision() || !basedOn.equals(previous.basedOnHash())
                    || !hash.equals(previous.hash())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            AuthzRequestScope.requireOperation(WRITE);
            return new ImageRef(id, previous.revision(), hash);
        }
        var head = headOf(original.image());
        if (head.version() != version || !basedOn.equals(head.contentHash())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        AuthzRequestScope.requireOperation(WRITE);
        jdbc.update("""
                INSERT INTO marketing_root_derivative_edit
                 (image_uuid,image_revision,request_id,based_on_revision,based_on_hash,content_hash,png_bytes,saved_at)
                VALUES (?,?,?,?,?,?,?,?)
                """, id.toString(), version + 1, requestId, version, basedOn, hash, content, Timestamp.from(Instant.now()));
        return new ImageRef(id, version + 1, hash);
    }

    @Transactional(readOnly = true)
    public ImageRef editHead(UUID id) {
        var draft = owned(id, actor());
        if (draft == null) return null;
        var head = headOf(draft.image());
        AuthzRequestScope.requireOperation(WRITE);
        return head;
    }

    @Transactional(readOnly = true)
    public byte[] editPng(UUID id, long version, String hash) {
        long creator = actor();
        var draft = owned(id, creator);
        if (draft == null || version < 1 || hash == null) return null;
        if (version == 1) return draft.image().contentHash().equals(hash) ? png(id) : null;
        var png = jdbc.query("""
                SELECT e.png_bytes FROM marketing_root_derivative_edit e
                JOIN marketing_root_derivative_draft d ON d.image_uuid=e.image_uuid AND d.creator_id=?
                WHERE e.image_uuid=? AND e.image_revision=? AND e.content_hash=?
                """, (org.springframework.jdbc.core.ResultSetExtractor<byte[]>) rs -> rs.next() ? rs.getBytes(1) : null,
                creator, id.toString(), version, hash);
        AuthzRequestScope.requireOperation(WRITE);
        return png != null && png.length <= AuthzContract.MAX_BODY_BYTES && DraftImageLibraryService.sha256(png).equals(hash) ? png : null;
    }

    private ImageRef headOf(ImageRef original) {
        return jdbc.query("""
                SELECT image_revision,content_hash FROM marketing_root_derivative_edit
                WHERE image_uuid=? ORDER BY image_revision DESC LIMIT 1
                """, (rs, row) -> new ImageRef(original.imageUuid(), rs.getLong(1), rs.getString(2)), original.imageUuid().toString())
                .stream().findFirst().orElse(original);
    }

    private record SavedEdit(long revision, long basedOnRevision, String basedOnHash, String hash) { }

    private Draft owned(UUID id, long actor) {
        var result = jdbc.query("SELECT " + COLUMNS + " FROM marketing_root_derivative_draft WHERE image_uuid=? AND creator_id=?",
                DRAFT, id.toString(), actor);
        AuthzRequestScope.requireOperation(WRITE);
        return result.isEmpty() ? null : result.get(0);
    }

    private Draft byRequest(long actor, String key) {
        return jdbc.query("SELECT " + COLUMNS + " FROM marketing_root_derivative_draft WHERE creator_id=? AND request_id=?",
                DRAFT, actor, key).stream().findFirst().orElse(null);
    }

    private static Draft exact(Draft draft, ImageRef source, UUID grant, String use, String hash) {
        if (!draft.sourceImage().equals(source) || !draft.directGrant().grantId().equals(grant.toString())
                || !draft.requestedUse().equals(use) || !draft.image().contentHash().equals(hash)) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        AuthzRequestScope.requireOperation(WRITE);
        return draft;
    }

    private static long actor() {
        AuthzRequestScope.requireOperation(WRITE);
        return AuthzRequestScope.actorId();
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }

    public record Draft(ImageRef image, ImageRef sourceImage, String creatorUserId, RootDerivativeGrantService.GrantRef directGrant,
                        String requestedUse) { }
}
