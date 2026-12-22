package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.imagelabel.AiImageLabelService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.zip.CRC32;

import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.WRITE;

/** Asset authoring and in-library publication only. No channel or marketing-use rights are granted here. */
@Service
public class DraftImageLibraryService {
    private static final int MAX_EDITION_BYTES = AuthzContract.MAX_BODY_BYTES;
    private static final int MAX_PRIVATE_IMPORTS = 32;
    private static final long MAX_IMPORT_PIXELS = 4_000_000;
    private static final String IMPORT_SOURCE = "EXTERNAL_UPLOAD";
    private static final int PLTE = 0x504c5445;
    private static final int TRNS = 0x74524e53;
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
    private static final int IHDR = 0x49484452;
    private static final int IDAT = 0x49444154;
    private static final int IEND = 0x49454e44;
    private static final int ACTL = 0x6163544c;
    private static final int FCTL = 0x6663544c;
    private static final int FDAT = 0x66644154;

    private static final String OWNED_ORIGINALS = """
            FROM marketing_draft_image_success s
            JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
            LEFT JOIN marketing_draft_image_edit e ON e.image_uuid=s.image_uuid AND e.image_revision=(
                SELECT MAX(x.image_revision) FROM marketing_draft_image_edit x WHERE x.image_uuid=s.image_uuid
            )
            LEFT JOIN marketing_draft_image_publication p ON p.image_uuid=s.image_uuid
            WHERE b.owner_user_id=? AND s.image_revision=1
              AND (p.owner_user_id IS NULL OR p.owner_user_id=b.owner_user_id)
            """;

    private final JdbcTemplate jdbc;
    private final ObjectProvider<ReviewedImageArtifacts> generatedSource;
    private MarketingHrPrivateImportManager caseImportManager;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindCaseImportManager(MarketingHrPrivateImportManager manager) { this.caseImportManager=manager; }
    private MarketingHrDirectSourceManagement nativePrivate;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindNativePrivate(MarketingHrDirectSourceManagement manager){nativePrivate=manager;}
    private MarketingHrPrivateImportOrigin hrPrivateImportOrigin;

    @Autowired(required=false)
    void bindHrPrivateImportOrigin(MarketingHrPrivateImportOrigin origin) { this.hrPrivateImportOrigin=origin; }

    public DraftImageLibraryService(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @Autowired
    public DraftImageLibraryService(JdbcTemplate jdbc, ObjectProvider<ReviewedImageArtifacts> generatedSource) {
        this.jdbc = jdbc;
        this.generatedSource = generatedSource;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PrivateImport importPrivate(String requestId, byte[] submitted) {
        long owner = reader().actor();
        if (owner < 1 || requestId == null || !requestId.matches("[a-zA-Z0-9_-]{1,96}")
                || submitted == null || submitted.length < 45 || submitted.length > MAX_EDITION_BYTES) throw invalid();
        byte[] input = submitted.clone();
        String requestHash = sha256(input);
        try {
            var prior = importReceipt(owner, requestId, requestHash);
            if (prior != null) return prior;
            byte[] png = sanitizeImport(input);
            String digest = sha256(png);
            var id = UUID.randomUUID();
            for (int retry = 0; retry < MAX_PRIVATE_IMPORTS; retry++) {
                // 容量槽与请求键都由数据库唯一约束保护；并发不能突破单人配额或生成重复素材。
                var used = new java.util.HashSet<>(jdbc.queryForList("""
                        SELECT owner_slot FROM marketing_private_image_import WHERE owner_user_id=?
                        """, Integer.class, owner));
                int slot = 1;
                while (slot <= MAX_PRIVATE_IMPORTS && used.contains(slot)) slot++;
                if (slot > MAX_PRIVATE_IMPORTS) {
                    prior = importReceipt(owner, requestId, requestHash);
                    if (prior != null) return prior;
                    throw conflict();
                }
                requireSameActor(owner);
                try {
                    // 不查相似度或已有图摘要；只记私有上传，不写生成、发布和衍生事实。
                    jdbc.update("""
                            INSERT INTO marketing_private_image_import
                              (image_uuid,owner_user_id,owner_slot,request_id,request_hash,content_hash,png_bytes)
                            VALUES (?,?,?,?,?,?,?)
                            """, id.toString(), owner, slot, requestId, requestHash, digest, png);
                } catch (DuplicateKeyException collision) {
                    prior = importReceipt(owner, requestId, requestHash);
                    if (prior != null) return prior;
                    continue;
                }
                if (hrPrivateImportOrigin!=null) hrPrivateImportOrigin.record(id,owner,requestId,requestHash,digest);
                requireSameActor(owner);
                return privateImport(id,digest);
            }
            throw conflict();
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private PrivateImport importReceipt(long owner, String requestId, String requestHash) {
        var result = jdbc.query("""
                SELECT image_uuid,content_hash,request_hash FROM marketing_private_image_import
                WHERE owner_user_id=? AND request_id=?
                """, rs -> {
            if (!rs.next()) return null;
            if (!requestHash.equals(rs.getString(3))) throw conflict();
            return privateImport(UUID.fromString(rs.getString(1)), rs.getString(2));
        }, owner, requestId);
        requireSameActor(owner);
        return result;
    }

    @Transactional(readOnly = true)
    public PrivateImport importedHead(UUID id) {
        if (id == null) throw invalid();
        long owner = reader().actor();
        try {
            var value = jdbc.query("""
                    SELECT content_hash FROM marketing_private_image_import WHERE image_uuid=? AND owner_user_id=?
                    """, rs -> rs.next() ? privateImport(id, rs.getString(1)) : null, id.toString(), owner);
            requireSameActor(owner);
            if (value!=null && caseImportManager!=null)caseImportManager.requireOriginalPrivateUse(id,owner);
            if (value==null && caseImportManager!=null) {
                var managed=caseImportManager.access(id,null);
                if (managed!=null) return privateImport(id,managed.hash());
            }
            return value;
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Transactional(readOnly = true)
    public byte[] importedPng(ImageRef exact) {
        validate(exact);
        if (exact.version() != 1) return null;
        long owner = reader().actor();
        try {
            // 单独以上传者和精确摘要查，不走图库共享或历史衍生入口。
            byte[] png = jdbc.query("""
                    SELECT png_bytes FROM marketing_private_image_import
                    WHERE image_uuid=? AND owner_user_id=? AND content_hash=?
                    """, rs -> rs.next() ? rs.getBytes(1) : null,
                    exact.imageUuid().toString(), owner, exact.contentHash());
            requireSameActor(owner);
            if (png!=null && caseImportManager!=null)caseImportManager.requireOriginalPrivateUse(exact.imageUuid(),owner);
            MarketingHrPrivateImportManager.Access delegated=null;
            if (png==null && caseImportManager!=null) {
                delegated=caseImportManager.access(exact.imageUuid(),exact.contentHash());
                if (delegated!=null) png=jdbc.query("SELECT png_bytes FROM marketing_private_image_import WHERE image_uuid=? AND owner_user_id=? AND content_hash=?",
                        rs->rs.next()?rs.getBytes(1):null,exact.imageUuid().toString(),delegated.author(),delegated.hash());
            }
            if (png != null && (png.length > MAX_EDITION_BYTES || !exact.contentHash().equals(sha256(png)))) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            if (delegated!=null && !delegated.equals(caseImportManager.access(exact.imageUuid(),exact.contentHash()))) throw denied();
            return png;
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static void requireSameActor(long actor) {
        if (reader().actor() != actor) throw denied();
    }

    private static PrivateImport privateImport(UUID id, String hash) {
        return new PrivateImport(new ImageRef(id, 1, hash), IMPORT_SOURCE, "PRIVATE", false);
    }

    public record PrivateImport(ImageRef image, String sourceKind, String visibility, boolean publishable) { }

    @Transactional
    public ImageRef saveEdited(ImageRef expectedHead, byte[] png) {
        var reader = reader();
        validate(expectedHead);
        var origin = requireOrigin(expectedHead.imageUuid(), reader.actor());
        requireHead(expectedHead, origin);
        if(nativePrivate!=null)nativePrivate.preventNativePrivateMutation(origin.imageUuid());
        if (expectedHead.version() == Long.MAX_VALUE) throw conflict();
        // Authenticate and acquire the per-work origin lock before performing the bounded decode.
        if (png == null || png.length > MAX_EDITION_BYTES) throw invalid();
        byte[] bytes = png.clone();
        validatePng(bytes);
        String hash = sha256(bytes);
        long version = expectedHead.version() + 1;
        reader();
        jdbc.update("""
                INSERT INTO marketing_draft_image_edit (image_uuid,image_revision,image_hash)
                VALUES (?,?,?)
                """, origin.imageUuid().toString(), version, hash);
        jdbc.update("""
                INSERT INTO marketing_draft_image_edit_content (image_uuid,image_revision,png_bytes)
                VALUES (?,?,?)
                """, origin.imageUuid().toString(), version, bytes);
        return new ImageRef(origin.imageUuid(), version, hash);
    }

    @Transactional
    public ImageRef publish(ImageRef expectedHead) {
        var reader = reader();
        validate(expectedHead);
        var origin = requireOrigin(expectedHead.imageUuid(), reader.actor());
        requireHead(expectedHead, origin);
        if(nativePrivate!=null)nativePrivate.preventNativePrivateMutation(origin.imageUuid());
        var publication = publication(origin.imageUuid());
        reader();
        if (publication != null && publication.owner() != reader.actor()) throw denied();
        if (publication != null && publication.ref().equals(expectedHead)) return expectedHead;
        if (publication != null && publication.ref().version() >= expectedHead.version()) throw conflict();
        if (expectedHead.version() > 1 && readEdited(expectedHead) == null) throw conflict();
        reader();
        if (publication == null) {
            jdbc.update("""
                    INSERT INTO marketing_draft_image_publication (image_uuid,image_revision,image_hash,owner_user_id)
                    VALUES (?,?,?,?)
                    """, origin.imageUuid().toString(), expectedHead.version(), expectedHead.contentHash(), reader.actor());
        } else {
            // Retain the replaced record even if it was created by the original v1 private publication route.
            jdbc.update("""
                    INSERT INTO marketing_draft_image_publication_history
                        (image_uuid,image_revision,image_hash,owner_user_id,published_at)
                    SELECT image_uuid,image_revision,image_hash,owner_user_id,published_at
                    FROM marketing_draft_image_publication WHERE image_uuid=?
                    """, origin.imageUuid().toString());
            jdbc.update("""
                    UPDATE marketing_draft_image_publication
                    SET image_revision=?,image_hash=?,published_at=CURRENT_TIMESTAMP(6) WHERE image_uuid=?
                    """, expectedHead.version(), expectedHead.contentHash(), origin.imageUuid().toString());
            jdbc.update("""
                    INSERT INTO marketing_publication_image_upgrade (image_uuid,image_revision,image_hash)
                    VALUES (?,?,?)
                    """, origin.imageUuid().toString(), expectedHead.version(), expectedHead.contentHash());
        }
        return expectedHead;
    }

    @Transactional
    public ShareScope setScope(UUID imageUuid, ShareScope scope) {
        var reader = reader();
        if (imageUuid == null || scope == null) throw invalid();
        var publication = publication(imageUuid);
        if (publication == null || publication.owner() != reader.actor()) throw denied();
        reader = reader();
        Long scopeId = switch (scope) {
            case OWNER -> null;
            case STORE -> reader.orgStore();
            case COMPANY -> reader.company();
        };
        if (scope != ShareScope.OWNER && scopeId == null) throw denied();
        if (scope == ShareScope.OWNER) {
            // The publication lock serializes selection and share changes for this work.
            int recorded = jdbc.update("""
                    INSERT INTO marketing_publication_library_share_withdrawal
                        (withdrawal_id,image_uuid,withdrawn_by,previous_scope,previous_scope_id)
                    SELECT ?,image_uuid,?,share_scope,scope_id
                    FROM marketing_draft_image_share WHERE image_uuid=?
                    """, UUID.randomUUID().toString(), reader.actor(), imageUuid.toString());
            if (recorded != 0 && jdbc.update("DELETE FROM marketing_draft_image_share WHERE image_uuid=?",
                    imageUuid.toString()) != recorded) throw conflict();
        } else {
            jdbc.update("""
                    INSERT INTO marketing_draft_image_share (image_uuid,share_scope,scope_id) VALUES (?,?,?)
                    ON DUPLICATE KEY UPDATE share_scope=?,scope_id=?
                    """, imageUuid.toString(), scope.name(), scopeId, scope.name(), scopeId);
        }
        reader();
        return scope;
    }

    @Transactional
    public ImageRef current(UUID imageUuid) {
        var reader = reader();
        var ref = lockReadable(imageUuid, reader.actor(), reader.company(), reader.orgStore());
        reader();
        return ref;
    }

    @Transactional(readOnly = true)
    public List<ImageRef> list(UUID after, int limit) {
        var reader = reader();
        if (limit < 1 || limit > 100) throw invalid();
        var results = jdbc.query("""
                SELECT p.image_uuid,p.image_revision,p.image_hash FROM marketing_draft_image_publication p
                LEFT JOIN marketing_draft_image_share s ON s.image_uuid=p.image_uuid
                WHERE (p.owner_user_id=? OR (s.share_scope='STORE' AND s.scope_id=?)
                    OR (s.share_scope='COMPANY' AND s.scope_id=?)) AND p.image_uuid>?
                ORDER BY p.image_uuid LIMIT ?
                """, (rs, n) -> imageRef(rs), reader.actor(), reader.orgStore(), reader.company(),
                after == null ? "" : after.toString(), limit);
        reader();
        return List.copyOf(results);
    }

    /** Owner inventory, deliberately separate from the published/share-aware library catalog. */
    @Transactional(readOnly = true)
    public OwnedOriginalPage ownedOriginals(UUID after, int limit) {
        long owner = reader().actor();
        if (limit < 1 || limit > 50) throw invalid();
        var entries = jdbc.query("""
                SELECT s.image_uuid,b.owner_user_id,
                       CASE WHEN b.draft_content_id IS NULL THEN 'INDEPENDENT' ELSE 'DRAFT_BOUND' END AS source_kind,
                       COALESCE(e.image_revision,s.image_revision) AS authoring_revision,
                       COALESCE(e.image_hash,s.image_hash) AS authoring_hash,
                       p.image_revision AS published_revision,p.image_hash AS published_hash
                """ + OWNED_ORIGINALS + """
                  AND s.image_uuid>?
                ORDER BY s.image_uuid LIMIT ?
                """, (rs, row) -> {
            var image = UUID.fromString(rs.getString("image_uuid"));
            var head = new ImageRef(image, rs.getLong("authoring_revision"), rs.getString("authoring_hash"));
            var publishedRevision = rs.getObject("published_revision", Long.class);
            var published = publishedRevision == null ? null
                    : new ImageRef(image, publishedRevision, rs.getString("published_hash"));
            return new OwnedOriginal(Long.toString(rs.getLong("owner_user_id")), rs.getString("source_kind"), head, published);
        }, owner, after == null ? "" : after.toString(), limit + 1);
        reader();
        var page = List.copyOf(entries.subList(0, Math.min(limit, entries.size())));
        return new OwnedOriginalPage(page, entries.size() > limit ? page.get(page.size() - 1).authoringHead().imageUuid() : null);
    }

    @Transactional(readOnly = true)
    public OwnedImageInventory ownedImageInventory(String after, int limit) {
        long owner = reader().actor();
        if (limit < 1 || limit > 50 || after != null && !MarketingOwnedMaterialInventory.validRef(after)) throw invalid();
        try {
            // 本人实时页与交接快照读取同一素材账源；此入口仍只返回当前页，不证明全库完整。
            var rows = MarketingOwnedMaterialInventory.read(jdbc, owner, after, limit + 1).stream()
                    .map(item -> new OwnedImageInventoryItem(item.ref(), item.id(), item.kind(),
                            new InventoryVersion(item.head().version(), item.head().hash()),
                            item.published() == null ? null :
                                    new InventoryVersion(item.published().version(), item.published().hash())))
                    .toList();
            if (reader().actor() != owner) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            // 作品是唯一盘点项；编辑和发布只更新其版本引用，不改变游标所属类别。
            var page = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
            return new OwnedImageInventory("OWNED_IMAGE_REGISTRIES_CURRENT_VIEW", page,
                    rows.size() > limit ? page.get(page.size() - 1).inventoryRef() : null, rows.size() > limit);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    public record InventoryVersion(long version, String contentHash) { }
    public record OwnedImageInventoryItem(String inventoryRef, UUID imageUuid, String kind, InventoryVersion authoringHead,
            @JsonInclude(JsonInclude.Include.NON_NULL) InventoryVersion published) { }
    public record OwnedImageInventory(String scope, List<OwnedImageInventoryItem> items,
            @JsonInclude(JsonInclude.Include.NON_NULL) String nextAfter, boolean hasMore) { }

    @Transactional
    public byte[] currentPng(ImageRef exact) {
        var reader = reader();
        validate(exact);
        var current = lockReadable(exact.imageUuid(), reader.actor(), reader.company(), reader.orgStore());
        var png = exact.equals(current) ? readPng(exact) : null;
        reader();
        return png;
    }

    @Transactional
    public ImageRef authoringHead(UUID imageUuid) {
        var reader = reader();
        var delegated=nativePrivate==null?null:nativePrivate.exactNativePrivate(imageUuid,reader.actor(),"ORIGINAL_DRAFT",
                "/marketing/draft-images/library/"+imageUuid+"/draft");
        var head = head(requireOrigin(imageUuid, delegated==null?reader.actor():delegated.author()));
        if(delegated!=null&&(head.version()!=delegated.version()||!head.contentHash().equals(delegated.hash())))throw denied();
        reader();
        return head;
    }

    @Transactional
    public byte[] authoringPng(ImageRef exact) {
        var reader = reader();
        validate(exact);
        var delegated=nativePrivate==null?null:nativePrivate.exactNativePrivate(exact.imageUuid(),reader.actor(),"ORIGINAL_DRAFT",
                "/marketing/draft-images/library/"+exact.imageUuid()+"/draft/versions/"+exact.version()+"/"+exact.contentHash());
        var head = head(requireOrigin(exact.imageUuid(), delegated==null?reader.actor():delegated.author()));
        if(delegated!=null&&(head.version()!=delegated.version()||!head.contentHash().equals(delegated.hash())))throw denied();
        var png = exact.equals(head) ? readPng(exact) : null;
        reader();
        return png;
    }

    private byte[] readPng(ImageRef exact) {
        if (exact.version() > 1) return readEdited(exact);
        var source = generatedSource == null ? null : generatedSource.getIfAvailable();
        if (source == null) return null;
        try {
            byte[] bytes = source.readSource(exact);
            if (bytes == null || bytes.length > AiImageLabelService.MAX_PNG_BYTES
                    || !exact.contentHash().equals(sha256(bytes))) return null;
            validatePng(bytes);
            return bytes;
        } catch (IOException | AuthzException unavailable) {
            return null;
        }
    }

    /** Caller must verify a live domain authorization and hold a transaction. For batches, call in UUID order. */
    ImageRef lockReadable(UUID imageUuid, long reader, Long company, Long orgStore) {
        var publication = publication(imageUuid);
        if (publication == null) return null;
        if (publication.owner() == reader) return publication.ref();
        // Serialize with pointer moves and scope updates: always lock the publication before the share row.
        boolean shared = Boolean.TRUE.equals(jdbc.query("""
                SELECT share_scope,scope_id FROM marketing_draft_image_share WHERE image_uuid=? FOR UPDATE
                """, rs -> {
                    if (!rs.next()) return false;
                    var id = rs.getObject(2, Long.class);
                    return ("STORE".equals(rs.getString(1)) && id.equals(orgStore))
                            || ("COMPANY".equals(rs.getString(1)) && id.equals(company));
                }, imageUuid.toString()));
        return shared ? publication.ref() : null;
    }

    /** Internal projection only, with the caller responsible for its exact continuation proof. */
    ImageRef lockCurrentPublication(UUID imageUuid) {
        var current = publication(imageUuid);
        return current == null ? null : current.ref();
    }

    /** Exact immutable bytes for already authorized internal callers. Never fetches the generated source or falls back. */
    byte[] readEdited(ImageRef ref) {
        if (ref == null || ref.version() < 2) return null;
        byte[] bytes = jdbc.query("""
                SELECT b.png_bytes FROM marketing_draft_image_edit v
                JOIN marketing_draft_image_edit_content b ON b.image_uuid=v.image_uuid AND b.image_revision=v.image_revision
                WHERE v.image_uuid=? AND v.image_revision=? AND v.image_hash=?
                """, rs -> rs.next() ? rs.getBytes(1) : null, ref.imageUuid().toString(), ref.version(), ref.contentHash());
        return bytes != null && bytes.length <= MAX_EDITION_BYTES && ref.contentHash().equals(sha256(bytes)) ? bytes : null;
    }

    private Publication publication(UUID imageUuid) {
        if (imageUuid == null) throw invalid();
        return jdbc.query("""
                SELECT image_uuid,image_revision,image_hash,owner_user_id FROM marketing_draft_image_publication
                WHERE image_uuid=? FOR UPDATE
                """, rs -> rs.next() ? new Publication(imageRef(rs), rs.getLong(4)) : null, imageUuid.toString());
    }

    private ImageRef requireOrigin(UUID imageUuid, long actor) {
        if (imageUuid == null) throw invalid();
        var origin = jdbc.query("""
                SELECT s.image_uuid,s.image_revision,s.image_hash FROM marketing_draft_image_success s
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE s.image_uuid=? AND s.image_revision=1 AND b.owner_user_id=? FOR UPDATE
                """, rs -> rs.next() ? imageRef(rs) : null, imageUuid.toString(), actor);
        if (origin == null) throw denied();
        return origin;
    }

    private ImageRef head(ImageRef origin) {
        // A locking read avoids using a snapshot older than the origin lock under MySQL REPEATABLE READ.
        return jdbc.query("""
                SELECT image_uuid,image_revision,image_hash FROM marketing_draft_image_edit
                WHERE image_uuid=? ORDER BY image_revision DESC LIMIT 1 FOR UPDATE
                """, rs -> rs.next() ? imageRef(rs) : origin, origin.imageUuid().toString());
    }

    private void requireHead(ImageRef expected, ImageRef origin) {
        if (!expected.equals(head(origin))) throw conflict();
    }

    private static ImageRef imageRef(ResultSet rs) throws SQLException {
        return new ImageRef(UUID.fromString(rs.getString(1)), rs.getLong(2), rs.getString(3));
    }

    private static Reader reader() {
        AuthzRequestScope.requireOperation(WRITE);
        var context = AuthzRequestScope.requireCurrent().context();
        return new Reader(Long.parseLong(context.actorId()), context.companyId(), context.orgStoreId());
    }

    private static void validate(ImageRef ref) {
        if (ref == null || ref.imageUuid() == null || ref.version() < 1 || ref.contentHash() == null
                || !ref.contentHash().matches("[0-9a-f]{64}")) throw invalid();
    }

    static void validatePng(byte[] bytes) {
        checkPng(bytes, null, AiImageLabelService.MAX_PIXELS);
        decodePng(bytes);
    }

    private static byte[] sanitizeImport(byte[] input) {
        var clean = new ByteArrayOutputStream(input.length);
        clean.writeBytes(PNG_SIGNATURE);
        // 导入只保留像素所需的区块，丢弃 EXIF、文本等站外附带数据，再验证净图可以解码。
        checkPng(input, clean, MAX_IMPORT_PIXELS);
        byte[] bytes = clean.toByteArray();
        decodePng(bytes);
        return bytes;
    }

    private static void checkPng(byte[] bytes, ByteArrayOutputStream clean, long maxPixels) {
        if (bytes.length < 45 || Arrays.mismatch(PNG_SIGNATURE, 0, PNG_SIGNATURE.length, bytes, 0, PNG_SIGNATURE.length) >= 0) {
            throw invalid();
        }
        var header = ByteBuffer.wrap(bytes);
        int width = header.getInt(16);
        int height = header.getInt(20);
        if (header.getInt(8) != 13 || header.getInt(12) != IHDR || width < 1 || height < 1
                || width > AiImageLabelService.MAX_DIMENSION || height > AiImageLabelService.MAX_DIMENSION
                || (long) width * height > maxPixels) throw invalid();
        // The JDK reader may accept a corrupt/padded or animated PNG as a single image. Validate its container too.
        var crc = new CRC32();
        boolean data = false;
        for (int offset = PNG_SIGNATURE.length; bytes.length - offset >= 12; ) {
            int length = header.getInt(offset);
            int type = header.getInt(offset + 4);
            if (length < 0 || length > bytes.length - offset - 12 || type == ACTL || type == FCTL || type == FDAT
                    || (type == IHDR && offset != PNG_SIGNATURE.length)) throw invalid();
            int checksumOffset = offset + 8 + length;
            crc.reset();
            crc.update(bytes, offset + 4, 4 + length);
            if ((int) crc.getValue() != header.getInt(checksumOffset)) throw invalid();
            if (clean != null) {
                boolean pixelChunk = type == IHDR || type == PLTE || type == IDAT || type == IEND || type == TRNS;
                if (!pixelChunk && (bytes[offset + 4] & 0x20) == 0) throw invalid();
                if (pixelChunk) clean.write(bytes, offset, length + 12);
            }
            offset = checksumOffset + 4;
            if (type == IDAT) data = true;
            if (type == IEND) {
                if (length != 0 || !data || offset != bytes.length) throw invalid();
                return;
            }
        }
        throw invalid();
    }

    private static void decodePng(byte[] bytes) {
        var readers = ImageIO.getImageReadersByFormatName("PNG");
        if (!readers.hasNext()) throw invalid();
        var reader = readers.next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(input, true, true);
            if (reader.read(0) == null) throw invalid();
        } catch (IOException | RuntimeException malformed) {
            throw invalid();
        } finally {
            reader.dispose();
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK SHA-256 unavailable", impossible);
        }
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }

    public record OwnedOriginal(String creatorUserId, String sourceKind, ImageRef authoringHead, ImageRef publication) { }
    public record OwnedOriginalPage(List<OwnedOriginal> items, UUID nextAfter) { }

    public enum ShareScope { OWNER, STORE, COMPANY }
    private record Publication(ImageRef ref, long owner) { }
    private record Reader(long actor, Long company, Long orgStore) { }
}
