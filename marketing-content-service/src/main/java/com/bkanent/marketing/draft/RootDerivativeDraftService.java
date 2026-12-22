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
import java.util.List;
import java.util.UUID;

import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;

/** Drafts are private. They are never inserted into the searchable or publishable image library. */
@Service
public class RootDerivativeDraftService {
    private static final String WRITE = MarketingDraftWorkflowHandler.WRITE;
    static final String OWNED_DERIVATIVES = """
            FROM marketing_root_derivative_draft d
            LEFT JOIN marketing_root_derivative_publication p ON p.image_uuid=d.image_uuid
            LEFT JOIN marketing_root_derivative_edit e ON e.image_uuid=d.image_uuid AND e.image_revision=(
                SELECT MAX(x.image_revision) FROM marketing_root_derivative_edit x WHERE x.image_uuid=d.image_uuid
            )
            WHERE d.creator_id=?
            """;
    private static final String COLUMNS = "image_uuid,creator_id,source_uuid,source_revision,source_hash,direct_grant_id,requested_use,content_hash";
    private static final RowMapper<Draft> DRAFT = (rs, row) -> new Draft(
            new ImageRef(UUID.fromString(rs.getString(1)), 1, rs.getString(8)),
            new ImageRef(UUID.fromString(rs.getString(3)), rs.getLong(4), rs.getString(5)), Long.toString(rs.getLong(2)),
            new RootDerivativeGrantService.GrantRef(rs.getString(6), 1), rs.getString(7));
    private final JdbcTemplate jdbc;
    private final RootDerivativeGrantService grants;
    private MarketingHrDirectSourceManagement nativePrivate;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindNativePrivate(MarketingHrDirectSourceManagement manager){nativePrivate=manager;}
    private MarketingHrMediaOrigin hrMedia;
    @org.springframework.beans.factory.annotation.Autowired(required=false) void bindHrMediaOrigin(MarketingHrMediaOrigin source){hrMedia=source;}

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
        Draft created;
        try {
            created=insert(actor, requestId, source, grant, use, hash, bytes);
        } catch (DuplicateKeyException collision) {
            stored = byRequest(actor, requestId);
            if (stored == null) throw conflict();
            return exact(stored, source, grant, use, hash);
        }
        if(hrMedia!=null)hrMedia.derivative(actor,requestId,created,null);
        return created;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Restoration restore(UUID originalId, String requestId, UUID replacementGrant) {
        long creator = actor();
        if (originalId == null || requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,80}")
                || replacementGrant == null) throw invalid();
        var original = owned(originalId, creator);
        if (original == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var event = grants.requireAfterDirectWithdrawal(creator, original.sourceImage(),
                UUID.fromString(original.directGrant().grantId()), replacementGrant, original.requestedUse());
        var replay = byRequest(creator, requestId);
        if (replay != null) return exactRestoration(replay, original, replacementGrant, event.revocationRef());

        if(nativePrivate!=null)nativePrivate.preventNativePrivateMutation(originalId);
        // This entry restores only a never-published private draft's stored v1, never a published work or private edit head.
        if (Boolean.TRUE.equals(jdbc.query("SELECT 1 FROM marketing_root_derivative_publication WHERE image_uuid=?",
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(), originalId.toString()))) throw conflict();
        byte[] bytes = basePng(originalId,creator);
        if (bytes == null || !DraftImageLibraryService.sha256(bytes).equals(original.image().contentHash())) throw conflict();
        Draft restored;
        try {
            restored = insert(creator, requestId, original.sourceImage(), replacementGrant, original.requestedUse(),
                    original.image().contentHash(), bytes);
        } catch (DuplicateKeyException collision) {
            replay = byRequest(creator, requestId);
            if (replay == null) throw conflict();
            return exactRestoration(replay, original, replacementGrant, event.revocationRef());
        }
        jdbc.update("""
                INSERT INTO marketing_derivative_draft_restoration(restored_uuid,original_uuid,prior_revocation_id)
                VALUES (?,?,?)
                """, restored.image().imageUuid().toString(), originalId.toString(), event.revocationRef());
        if(hrMedia!=null)hrMedia.derivative(creator,requestId,restored,originalId);
        return new Restoration(restored, originalId, original.directGrant().grantId(), event.revocationRef());
    }

    @Transactional(readOnly = true)
    public Restoration restoration(UUID id) {
        long creator = actor();
        var draft = owned(id, creator);
        return draft == null ? null : restorationOf(draft, creator);
    }

    private Restoration restorationOf(Draft draft, long actor) {
        return jdbc.query("""
                SELECT x.original_uuid,o.direct_grant_id,x.prior_revocation_id
                FROM marketing_derivative_draft_restoration x
                JOIN marketing_root_derivative_draft o ON o.image_uuid=x.original_uuid
                WHERE x.restored_uuid=? AND o.creator_id=?
                """, (rs, row) -> new Restoration(draft, UUID.fromString(rs.getString(1)), rs.getString(2), rs.getString(3)),
                draft.image().imageUuid().toString(), actor).stream().findFirst().orElse(null);
    }

    private Restoration exactRestoration(Draft replay, Draft original, UUID replacement, String event) {
        var result = restorationOf(replay, Long.parseLong(original.creatorUserId()));
        if (result == null || !result.originalDraftUuid().equals(original.image().imageUuid())
                || !result.priorRevocationRef().equals(event) || !replay.directGrant().grantId().equals(replacement.toString())
                || !replay.sourceImage().equals(original.sourceImage()) || !replay.requestedUse().equals(original.requestedUse())
                || !replay.image().contentHash().equals(original.image().contentHash())) throw conflict();
        AuthzRequestScope.requireOperation(WRITE);
        return result;
    }

    private Draft insert(long actor, String requestId, ImageRef source, UUID grant, String use, String hash, byte[] bytes) {
        UUID own = UUID.randomUUID();
        AuthzRequestScope.requireOperation(WRITE);
        jdbc.update("""
                INSERT INTO marketing_root_derivative_draft
                  (image_uuid,creator_id,request_id,source_uuid,source_revision,source_hash,direct_grant_id,
                   requested_use,content_hash,png_bytes,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, own.toString(), actor, requestId, source.imageUuid().toString(), source.version(), source.contentHash(),
                grant.toString(), use, hash, bytes, Timestamp.from(Instant.now()));
        return owned(own, actor);
    }

    /** Owner-only inventory of never-published derivatives, not a handover or a grant check. */
    @Transactional(readOnly = true)
    public PrivateDraftPage unpublishedInventory(UUID after, int limit) {
        long creator = actor();
        if (limit < 1 || limit > 50) throw invalid();
        var items = jdbc.query("""
                SELECT d.image_uuid,d.creator_id,COALESCE(e.image_revision,1) AS current_revision,
                       COALESCE(e.content_hash,d.content_hash) AS current_hash
                """ + OWNED_DERIVATIVES + """
                  AND d.image_uuid>? AND p.image_uuid IS NULL
                ORDER BY d.image_uuid LIMIT ?
                """, (rs, row) -> new PrivateDraftEntry(new ImageRef(UUID.fromString(rs.getString(1)),
                        rs.getLong(3), rs.getString(4)), Long.toString(rs.getLong(2))),
                creator, after == null ? "" : after.toString(), limit + 1);
        AuthzRequestScope.requireOperation(WRITE);
        var page = List.copyOf(items.subList(0, Math.min(limit, items.size())));
        return new PrivateDraftPage(page, items.size() > limit ? page.get(page.size() - 1).image().imageUuid() : null);
    }

    /** Own frozen first publications and their private working heads are two independent references. */
    @Transactional(readOnly = true)
    public PublishedDraftPage publishedInventory(UUID after, int limit) {
        long creator = actor();
        if (limit < 1 || limit > 50) throw invalid();
        var items = jdbc.query("""
                SELECT d.image_uuid,d.creator_id,p.publication_id,p.content_hash AS published_hash,
                       COALESCE(e.image_revision,1) AS current_revision,
                       COALESCE(e.content_hash,d.content_hash) AS current_hash
                """ + OWNED_DERIVATIVES + """
                  AND d.image_uuid>? AND p.content_hash=d.content_hash
                ORDER BY d.image_uuid LIMIT ?
                """, (rs, row) -> {
            UUID id = UUID.fromString(rs.getString("image_uuid"));
            return new PublishedDraftEntry(Long.toString(rs.getLong("creator_id")), UUID.fromString(rs.getString("publication_id")),
                    new ImageRef(id, 1, rs.getString("published_hash")),
                    new ImageRef(id, rs.getLong("current_revision"), rs.getString("current_hash")));
        }, creator, after == null ? "" : after.toString(), limit + 1);
        AuthzRequestScope.requireOperation(WRITE);
        var page = List.copyOf(items.subList(0, Math.min(limit, items.size())));
        return new PublishedDraftPage(page, items.size() > limit ? page.get(page.size() - 1).publication().imageUuid() : null);
    }

    @Transactional(readOnly = true)
    public Draft get(UUID id) {
        long actor=actor();
        var delegated=privateEdition(id,actor,"");
        return owned(id,delegated==null?actor:delegated.author());
    }

    @Transactional(readOnly = true)
    public byte[] png(UUID id) {
        long actor = actor();
        var delegated=privateEdition(id,actor,"/image");
        if(delegated!=null&&delegated.version()!=1)return null;
        return basePng(id,delegated==null?actor:delegated.author());
    }

    byte[] basePng(UUID id,long actor) {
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
        if (restorationOf(original, actor) == null && !Boolean.TRUE.equals(jdbc.query(
                "SELECT 1 FROM marketing_root_derivative_publication WHERE image_uuid=?",
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(), id.toString()))) throw conflict();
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
        if(nativePrivate!=null)nativePrivate.preventNativePrivateMutation(id);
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
        long actor=actor();
        var delegated=privateEdition(id,actor,"/edit-head");
        var draft=owned(id,delegated==null?actor:delegated.author());
        if (draft == null) return null;
        var head = headOf(draft.image());
        AuthzRequestScope.requireOperation(WRITE);
        return head;
    }

    @Transactional(readOnly = true)
    public byte[] editPng(UUID id, long version, String hash) {
        long creator = actor();
        var delegated=privateEdition(id,creator,"/editions/"+version+"/"+hash);
        if(delegated!=null){
            if(version!=delegated.version()||!delegated.hash().equals(hash))return null;
            creator=delegated.author();
        }
        var draft = owned(id, creator);
        if (draft == null || version < 1 || hash == null) return null;
        if (version == 1) return draft.image().contentHash().equals(hash) ? basePng(id,creator) : null;
        var png = jdbc.query("""
                SELECT e.png_bytes FROM marketing_root_derivative_edit e
                JOIN marketing_root_derivative_draft d ON d.image_uuid=e.image_uuid AND d.creator_id=?
                WHERE e.image_uuid=? AND e.image_revision=? AND e.content_hash=?
                """, (org.springframework.jdbc.core.ResultSetExtractor<byte[]>) rs -> rs.next() ? rs.getBytes(1) : null,
                creator, id.toString(), version, hash);
        AuthzRequestScope.requireOperation(WRITE);
        return png != null && png.length <= AuthzContract.MAX_BODY_BYTES && DraftImageLibraryService.sha256(png).equals(hash) ? png : null;
    }

    Draft ownForPublication(UUID id,long actor){return owned(id,actor);}
    void fenceNativePrivateMutation(UUID id){if(nativePrivate!=null)nativePrivate.preventNativePrivateMutation(id);}

    private MarketingHrDirectSourceManagement.PrivateEdition privateEdition(UUID id,long actor,String suffix){
        return nativePrivate==null?null:nativePrivate.exactNativePrivate(id,actor,"DERIVATIVE_DRAFT",
                "/marketing/draft-images/derivative-drafts/"+id+suffix);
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

    private Draft exact(Draft draft, ImageRef source, UUID grant, String use, String hash) {
        if (restorationOf(draft, Long.parseLong(draft.creatorUserId())) != null || !draft.sourceImage().equals(source) || !draft.directGrant().grantId().equals(grant.toString())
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
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record PrivateDraftEntry(ImageRef image, String creatorUserId) { }
    public record PrivateDraftPage(List<PrivateDraftEntry> items, UUID nextAfter) { }

    public record PublishedDraftEntry(String creatorUserId, UUID publicationId, ImageRef publication, ImageRef authoringHead) { }
    public record PublishedDraftPage(List<PublishedDraftEntry> items, UUID nextAfter) { }

    public record Restoration(Draft draft, UUID originalDraftUuid, String originalGrantId, String priorRevocationRef) { }

    public record Draft(ImageRef image, ImageRef sourceImage, String creatorUserId, RootDerivativeGrantService.GrantRef directGrant,
                        String requestedUse) { }
}
