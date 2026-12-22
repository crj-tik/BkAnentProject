package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.bkanent.marketing.draft.DraftImageCandidateLedger.DraftRef;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.WRITE;

/** Private image publication and explicit selection do not approve a draft or grant external use. */
@Service
public class DraftImageSelectionService {
    private final JdbcTemplate jdbc;
    private final MarketingDraftJdbcStore drafts;
    private final DraftImageLibraryService library;
    private DerivativeMarketingAssets derivative;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useDerivativeAssets(DerivativeMarketingAssets assets) { derivative=assets; }

    DraftImageSelectionService(JdbcTemplate jdbc, MarketingDraftJdbcStore drafts) {
        this(jdbc, drafts, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    DraftImageSelectionService(JdbcTemplate jdbc, MarketingDraftJdbcStore drafts, DraftImageLibraryService library) {
        this.jdbc = jdbc;
        this.drafts = drafts;
        this.library = library;
    }

    @Transactional
    public ImageRef publishPrivate(ImageRef image) {
        if (library != null) return library.publish(image);
        long actor = actor();
        validate(image);
        var origin = jdbc.query("""
                SELECT s.image_revision,s.image_hash FROM marketing_draft_image_success s
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE s.image_uuid=? AND b.owner_user_id=? FOR UPDATE
                """, (rs, n) -> new ImageRef(image.imageUuid(), rs.getLong(1), rs.getString(2)), image.imageUuid().toString(), actor)
                .stream().findFirst().orElseThrow(DraftImageSelectionService::denied);
        if (!origin.equals(image)) throw stale();
        jdbc.update("""
                INSERT INTO marketing_draft_image_publication (image_uuid,image_revision,image_hash,owner_user_id)
                VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE image_uuid=image_uuid
                """, image.imageUuid().toString(), image.version(), image.contentHash(), actor);
        requirePublished(image, actor);
        actor();
        return image;
    }

    @Transactional
    public ImageRef select(DraftRef reference, ImageRef image) {
        long actor = actor();
        validate(image);
        var draft = editable(reference, actor);
        if (!image.equals(readable(image.imageUuid(), actor))) throw denied();
        String table=selectionTable(image);
        jdbc.update("""
                INSERT INTO %s
                    (draft_content_id,draft_revision_no,image_uuid,selected_image_revision,selected_image_hash,selected_by)
                VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE
                    selected_image_revision=VALUES(selected_image_revision), selected_image_hash=VALUES(selected_image_hash)
                """.formatted(table), draft.id(), draft.version(), image.imageUuid().toString(), image.version(), image.contentHash(), actor);
        var saved = jdbc.query("""
                SELECT selected_image_revision,selected_image_hash FROM %s
                WHERE draft_content_id=? AND draft_revision_no=? AND image_uuid=? AND selected_by=? FOR UPDATE
                """.formatted(table), (rs, row) -> new ImageRef(image.imageUuid(), rs.getLong(1), rs.getString(2)),
                draft.id(), draft.version(), image.imageUuid().toString(), actor).stream().findFirst().orElseThrow(DraftImageSelectionService::denied);
        if (!saved.equals(image)) throw stale();
        actor();
        return saved;
    }

    @Transactional(readOnly = true)
    public List<ImageRef> independentPublications() {
        long actor = actor();
        var images = jdbc.query("""
                SELECT p.image_uuid,p.image_revision,p.image_hash FROM marketing_draft_image_publication p
                JOIN marketing_draft_image_success s ON s.image_uuid=p.image_uuid
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE p.owner_user_id=? AND b.owner_user_id=? AND b.draft_content_id IS NULL
                ORDER BY p.published_at DESC,p.image_uuid LIMIT 100
                """, (rs, n) -> new ImageRef(UUID.fromString(rs.getString(1)), rs.getLong(2), rs.getString(3)), actor, actor);
        actor();
        return List.copyOf(images);
    }

    @Transactional
    public List<ImageRef> selected(DraftRef reference) {
        long actor = actor();
        var draft = editable(reference, actor);
        var images = lockStoredSelections(draft.id(), draft.version(), actor);
        var current = images.stream().filter(image -> image.equals(readable(image.imageUuid(), actor))).toList();
        actor();
        return current;
    }

    /** Called inside the authorized workflow transaction with the owning draft head already locked. */
    Optional<List<ImageRef>> lockExactSelection(String draftId, long revision, long owner, List<ImageRef> expected) {
        if (expected.isEmpty() || expected.stream().map(ImageRef::imageUuid).distinct().count() != expected.size()) {
            return Optional.empty();
        }
        var selected = lockStoredSelections(draftId, revision, owner).stream()
                .collect(Collectors.toMap(ImageRef::imageUuid, Function.identity()));
        if (selected.size() != expected.size() || !expected.stream().allMatch(image -> image.equals(selected.get(image.imageUuid())))) {
            return Optional.empty();
        }
        // Read and lock current publication rows, not just the selections or a frozen draft's refs.
        // Drafts can share private assets for the same owner; lock publications in one stable order.
        var ordered = expected.stream().map(image -> selected.get(image.imageUuid())).toList();
        return lockCurrentPublications(ordered, owner) ? Optional.of(ordered) : Optional.empty();
    }

    List<ImageRef> lockStoredSelections(String draftId, long revision, long owner) {
        var original=lockSelectionsFrom("marketing_draft_image_selection",draftId,revision,owner);
        if(derivative==null)return original;
        var all=new java.util.ArrayList<>(original);
        var current=lockSelectionsFrom("marketing_draft_derivative_selection",draftId,revision,owner);
        var UUIDs=original.stream().map(ImageRef::imageUuid).collect(Collectors.toSet());
        if(current.stream().anyMatch(ref->!UUIDs.add(ref.imageUuid())))throw stale();
        all.addAll(current);
        all.sort(Comparator.comparing(ref -> ref.imageUuid().toString()));
        return all;
    }

    private List<ImageRef> lockSelectionsFrom(String table,String draftId,long revision,long owner){
        return jdbc.query("""
                SELECT image_uuid,selected_image_revision,selected_image_hash
                FROM %s
                WHERE draft_content_id=? AND draft_revision_no=? AND selected_by=? ORDER BY image_uuid FOR UPDATE
                """.formatted(table),(rs,n)->new ImageRef(UUID.fromString(rs.getString(1)),rs.getLong(2),rs.getString(3)),
                draftId,revision,owner);
    }

    private String selectionTable(ImageRef image) {
        // 原图继续使用原 FK；历史复制只留原引用，不恢复已撤回的用权。
        if(derivative==null||!derivative.known(image.imageUuid()))return "marketing_draft_image_selection";
        if(!derivative.exactFrozen(image))throw stale();
        return "marketing_draft_derivative_selection";
    }

    /**
     * Retained hidden images require prior selection and a separate channel right. Explicit replacement
     * images must be available through the current library, including when a retained image is licensed.
     */
    Optional<List<ImageRef>> lockContinuationSelection(DraftRef working, long owner, List<ImageRef> requested,
                                                       Set<UUID> previouslyLicensed) {
        if (requested.isEmpty() || requested.size() > 9
                || requested.stream().map(ImageRef::imageUuid).distinct().count() != requested.size()) {
            return Optional.empty();
        }
        var rows = lockStoredSelections(working.contentId(), working.revision(), owner);
        if (rows.isEmpty()) {
            Long previous = drafts.approvedSelectionSource(working, owner);
            if (previous != null) rows = lockStoredSelections(working.contentId(), previous, owner);
        }
        var original = rows.stream()
                .collect(Collectors.toMap(ImageRef::imageUuid, Function.identity()));
        if (library == null || original.isEmpty()) return Optional.empty();
        var needsRight = new java.util.ArrayList<ImageRef>();
        for (var ref : requested.stream().sorted(Comparator.comparing(image -> image.imageUuid().toString())).toList()) {
            validate(ref);
            var stored = original.get(ref.imageUuid());
            if (ref.equals(readable(ref.imageUuid(), owner)) && !previouslyLicensed.contains(ref.imageUuid())) continue;
            if (stored == null || ref.version() < stored.version()
                    || ref.version() == stored.version() && !ref.equals(stored)) return Optional.empty();
            if (!ref.equals(library.lockCurrentPublication(ref.imageUuid()))) return Optional.empty();
            needsRight.add(ref);
        }
        return Optional.of(List.copyOf(needsRight));
    }

    void copyContinuationSelections(DraftRef working, long successor, long owner, List<ImageRef> selected) {
        long source = working.revision();
        if (lockStoredSelections(working.contentId(), source, owner).isEmpty()) {
            Long previous = drafts.approvedSelectionSource(working, owner);
            if (previous == null) throw stale();
            source = previous;
        }
        for (var image : selected) {
            String table=selectionTable(image);
            int copied = jdbc.update("""
                    INSERT INTO %s
                        (draft_content_id,draft_revision_no,image_uuid,selected_image_revision,selected_image_hash,selected_by,selected_at)
                    SELECT draft_content_id,?,image_uuid,?,?,selected_by,selected_at FROM %s
                    WHERE draft_content_id=? AND draft_revision_no=? AND image_uuid=? AND selected_by=?
                    """.formatted(table,table), successor, image.version(), image.contentHash(), working.contentId(), source, image.imageUuid().toString(), owner);
            if (copied == 0) {
                // New contributors already passed current library access. They have no historical selection time.
                jdbc.update("""
                        INSERT INTO %s
                            (draft_content_id,draft_revision_no,image_uuid,selected_image_revision,selected_image_hash,selected_by)
                        VALUES (?,?,?,?,?,?)
                        """.formatted(table), working.contentId(), successor, image.imageUuid().toString(), image.version(), image.contentHash(), owner);
            }
        }
    }

    void saveRefreshSelections(DraftRef successor, long owner, List<ImageRef> images) {
        // Only selection refs are copied. Library access and external-use rights are not transferred.
        for (var image : images) {
            jdbc.update("""
                    INSERT INTO %s
                        (draft_content_id,draft_revision_no,image_uuid,selected_image_revision,selected_image_hash,selected_by)
                    VALUES (?,?,?,?,?,?)
                    """.formatted(selectionTable(image)), successor.contentId(), successor.revision(), image.imageUuid().toString(), image.version(),
                    image.contentHash(), owner);
        }
    }

    List<ImageRef> lockLatestVisible(List<ImageRef> previous, long owner) {
        return lockLatestVisible(previous,owner,false);
    }

    List<ImageRef> lockLatestReviewVisible(List<ImageRef> previous,long owner) {
        return lockLatestVisible(previous,owner,true);
    }

    private List<ImageRef> lockLatestVisible(List<ImageRef> previous,long owner,boolean review) {
        if (previous.isEmpty() || previous.size() > 9
                || previous.stream().map(ImageRef::imageUuid).distinct().count() != previous.size()) throw stale();
        var current = new HashMap<UUID, ImageRef>();
        for (var image : previous.stream().sorted(Comparator.comparing(ref -> ref.imageUuid().toString())).toList()) {
            validate(image);
            var visible = readable(image.imageUuid(),owner,review);
            if (visible == null) throw denied();
            if (visible.version() < image.version() || visible.version() == image.version() && !visible.equals(image)) throw stale();
            current.put(image.imageUuid(), visible);
        }
        return previous.stream().map(image -> current.get(image.imageUuid())).toList();
    }

    boolean lockCurrentPublications(List<ImageRef> images, long owner) {
        return lockCurrentPublications(images,owner,false);
    }

    boolean lockCurrentReviewPublications(List<ImageRef> images,long owner) {
        return lockCurrentPublications(images,owner,true);
    }

    private boolean lockCurrentPublications(List<ImageRef> images,long owner,boolean review) {
        return !images.isEmpty() && images.stream().sorted(Comparator.comparing(ref -> ref.imageUuid().toString()))
                .allMatch(image -> image.equals(readable(image.imageUuid(),owner,review)));
    }

    private MarketingDraftJdbcStore.Draft editable(DraftRef ref, long owner) {
        if (ref == null || ref.contentId() == null || !ref.contentId().matches("mwd-[a-f0-9-]{36}")
                || ref.revision() <= 0 || !hash(ref.contentHash())) throw invalid();
        var draft = drafts.lockDraft(ref.contentId(), owner);
        if (draft == null) throw denied();
        if (draft.version() != ref.revision() || !draft.hash().equals(ref.contentHash()) || drafts.approved(draft)
                || draft.reviewExpiresAt() != null && draft.reviewExpiresAt().isAfter(Instant.now())) throw stale();
        return draft;
    }

    private ImageRef readable(UUID imageUuid, long actor) {
        return readable(imageUuid,actor,false);
    }

    private ImageRef readable(UUID imageUuid,long actor,boolean review) {
        // Owner-only path remains available for existing signed requests without new organization claims.
        if (library == null) return published(imageUuid, actor);
        var context = VerifiedDomainAuthorization.requireVerifiedContext().context();
        if (!Long.toString(actor).equals(context.actorId())) throw denied();
        var ordinary=library.lockReadable(imageUuid, actor, context.businessIdentities().get("COMPANY"),
                context.businessIdentities().get("ORG_STORE"));
        if(ordinary!=null||derivative==null)return ordinary;
        var use=review?derivative.eligibleForReview(imageUuid,actor,context.companyId())
                :derivative.eligible(imageUuid,actor,context.companyId());
        return use==null?null:new ImageRef(imageUuid,1,use.hash());
    }

    private void requirePublished(ImageRef image, long actor) {
        var current = published(image.imageUuid(), actor);
        if (current == null) throw denied();
        if (!image.equals(current)) throw stale();
    }

    private ImageRef published(UUID imageUuid, long actor) {
        return jdbc.query("""
                SELECT image_revision,image_hash FROM marketing_draft_image_publication
                WHERE image_uuid=? AND owner_user_id=? FOR UPDATE
                """, (rs, row) -> new ImageRef(imageUuid, rs.getLong(1), rs.getString(2)),
                imageUuid.toString(), actor).stream().findFirst().orElse(null);
    }

    private static long actor() {
        AuthzRequestScope.requireOperation(WRITE);
        return VerifiedDomainAuthorization.requireActorId();
    }

    private static void validate(ImageRef image) {
        if (image == null || image.imageUuid() == null || image.version() <= 0 || !hash(image.contentHash())) throw invalid();
    }

    private static boolean hash(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException stale() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }

    public record ImageRef(UUID imageUuid, long version, String contentHash) { }
}
