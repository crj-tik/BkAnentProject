package com.bkanent.marketing.draft;

import com.bkanent.marketing.imagelabel.AiImageLabelService;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;

/** Frozen review artifacts: never use a URL or an editable image as the byte source. */
@Component
public class ReviewedImageArtifacts {
    private final JdbcTemplate jdbc;
    private final Source source;
    private final AiImageLabelService labeler;
    private final org.springframework.beans.factory.ObjectProvider<DraftImageLibraryService> library;
    private DerivativeMarketingAssets derivative;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void useDerivativeAssets(DerivativeMarketingAssets assets) { derivative=assets; }

    @org.springframework.beans.factory.annotation.Autowired
    public ReviewedImageArtifacts(JdbcTemplate jdbc, org.springframework.beans.factory.ObjectProvider<DraftImageLibraryService> library,
            @Value("${marketing.reviewed-images.endpoint:}") String endpoint,
            @Value("${marketing.reviewed-images.bucket:}") String bucket,
            @Value("${marketing.reviewed-images.access-key:}") String accessKey,
            @Value("${marketing.reviewed-images.secret-key:}") String secretKey,
            @Value("${marketing.reviewed-images.font-file:}") String fontFile) throws IOException {
        this.jdbc = jdbc;
        this.library = library;
        if (endpoint.isBlank() && fontFile.isBlank() && bucket.isBlank() && accessKey.isBlank() && secretKey.isBlank()) {
            source = null;
            labeler = null;
            return;
        }
        if (endpoint.isBlank() || !bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")
                || accessKey.isBlank() || secretKey.isBlank() || fontFile.isBlank()) {
            throw new IllegalStateException("Reviewed image source is incomplete");
        }
        var origin = java.net.URI.create(endpoint);
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !(origin.getRawPath().isEmpty() || "/".equals(origin.getRawPath()))) {
            throw new IllegalStateException("Reviewed images require a fixed HTTPS storage origin");
        }
        var http = new okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .proxy(java.net.Proxy.NO_PROXY).connectTimeout(java.time.Duration.ofSeconds(2))
                .readTimeout(java.time.Duration.ofSeconds(3)).callTimeout(java.time.Duration.ofSeconds(4)).build();
        var client = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).httpClient(http).build();
        source = key -> {
            try (var input = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                return input.readNBytes(AiImageLabelService.MAX_PNG_BYTES + 1);
            } catch (Exception failure) {
                throw new IOException("Reviewed image source unavailable");
            }
        };
        labeler = new AiImageLabelService(Path.of(fontFile));
    }

    ReviewedImageArtifacts(JdbcTemplate jdbc, Source source, AiImageLabelService labeler) {
        this(jdbc, source, labeler, null);
    }

    ReviewedImageArtifacts(JdbcTemplate jdbc, Source source, AiImageLabelService labeler,
                           org.springframework.beans.factory.ObjectProvider<DraftImageLibraryService> library) {
        this.jdbc = jdbc;
        this.source = source;
        this.labeler = labeler;
        this.library = library;
    }

    List<Artifact> render(List<ImageRef> images) throws IOException {
        if (labeler == null || images.isEmpty()) throw new IOException("Reviewed image source unavailable");
        long total = 0;
        var rendered = new ArrayList<Artifact>();
        for (var image : images) {
            var png = labeler.label(readSource(image), image.contentHash());
            var bytes = png.bytes();
            total += bytes.length;
            if (total > 24L * 1024 * 1024) throw new IOException("Reviewed images exceed the batch limit");
            rendered.add(new Artifact(image, png.sha256(), bytes));
        }
        return rendered;
    }

    /** Callers must first lock and verify current publication and reader scope. */
    byte[] readSource(ImageRef image) throws IOException {
        // 审核只取已经授权选用的已发布正本，不读取衍生私稿或猜测同 UUID 的其他来源。
        if(derivative!=null&&derivative.known(image.imageUuid()))return derivative.frozenPng(image);
        if (image.version() > 1) {
            var libraryService = library == null ? null : library.getIfAvailable();
            var edited = libraryService == null ? null : libraryService.readEdited(image);
            if (edited == null) throw new IOException("Exact edited image is unavailable");
            return edited;
        }
        if (source == null) throw new IOException("Reviewed image source unavailable");
        String key = jdbc.query("""
                SELECT b.listing_id,b.batch_id FROM marketing_draft_image_success s
                JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE s.image_uuid=? AND s.image_revision=? AND s.image_hash=?
                """, (rs, number) -> {
            Long listing = rs.getObject(1, Long.class);
            return listing == null || listing < 1 ? null : listing + "/" + UUID.fromString(rs.getString(2))
                    + "/" + image.imageUuid() + "/v" + image.version() + ".png";
        }, image.imageUuid().toString(), image.version(), image.contentHash()).stream().findFirst().orElse(null);
        if (key == null) throw new IOException("Exact image source unavailable");
        return source.read(key);
    }

    void save(String draftId, long revision, List<Artifact> artifacts) {
        for (var artifact : artifacts) {
            var image = artifact.source();
            jdbc.update("""
                    INSERT INTO marketing_reviewed_image_artifact
                    (content_id,draft_revision,image_uuid,image_version,source_hash,rendered_hash,png_bytes)
                    VALUES(?,?,?,?,?,?,?)
                    """, draftId, revision, image.imageUuid().toString(), image.version(), image.contentHash(),
                    artifact.renderedHash(), artifact.bytes());
        }
    }

    public boolean matchesManifest(String draftId, long revision, com.fasterxml.jackson.databind.JsonNode draft) {
        var assets = draft.path("assetRefs");
        if (!assets.isArray() || assets.isEmpty() || assets.size() > 9) return false;
        var hashes = new ArrayList<String>();
        for (var ref : assets) {
            String image = ref.path("assetId").textValue();
            String source = ref.path("contentHash").textValue();
            long version = ref.path("version").longValue();
            String digest = jdbc.query("""
                    SELECT rendered_hash FROM marketing_reviewed_image_artifact
                    WHERE content_id=? AND draft_revision=? AND image_uuid=? AND image_version=? AND source_hash=?
                    """, rs -> rs.next() ? rs.getString(1) : null, draftId, revision, image, version, source);
            if (digest == null || !digest.matches("[a-f0-9]{64}")) return false;
            hashes.add(digest);
        }
        return manifestHash(assets, hashes).equals(draft.path("assetHash").textValue());
    }

    public List<String> verifiedRenderedHashes(String draftId, long revision, com.fasterxml.jackson.databind.JsonNode draft) {
        var assets = draft.path("assetRefs");
        if (!assets.isArray() || assets.isEmpty() || assets.size() > 9) return List.of();
        var hashes = new ArrayList<String>();
        long total = 0;
        for (var ref : assets) {
            String image = ref.path("assetId").textValue();
            String source = ref.path("contentHash").textValue();
            long version = ref.path("version").longValue();
            if (image == null || source == null || version < 1) return List.of();
            ImageRef exact;
            try {
                exact = new ImageRef(UUID.fromString(image), version, source);
            } catch (IllegalArgumentException invalid) {
                return List.of();
            }
            // 摘要列与清单一致仍不够：必须按审核顺序读取并核对冻结 PNG，不能退回未带标原图。
            var bytes = read(draftId, revision, exact);
            if (bytes == null || (total += bytes.length) > 24L * 1024 * 1024) return List.of();
            var rendered = com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(bytes);
            if (rendered.equals(source)) return List.of();
            hashes.add(rendered);
        }
        return manifestHash(assets, hashes).equals(draft.path("assetHash").textValue()) ? List.copyOf(hashes) : List.of();
    }

    static String manifestHash(com.fasterxml.jackson.databind.JsonNode assets, List<String> hashes) {
        var manifest = new java.util.TreeMap<String, Object>();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        manifest.put("assets", mapper.convertValue(assets, Object.class));
        manifest.put("renderedHashes", hashes);
        return com.bkanent.marketing.campaign.CampaignHash.sha256(
                com.bkanent.marketing.campaign.CampaignHash.canonicalJson(manifest, mapper));
    }

    public boolean isCurrent(ImageRef image) {
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT 1 FROM marketing_draft_image_publication WHERE image_uuid=? AND image_revision=? AND image_hash=? FOR UPDATE
                """, (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next(),
                image.imageUuid().toString(), image.version(), image.contentHash()))
                ||derivative!=null&&derivative.known(image.imageUuid())&&derivative.exactFrozen(image);
    }

    public byte[] read(String draftId, long revision, ImageRef image) {
        if (labeler == null) return null;
        return jdbc.query("""
                SELECT rendered_hash,png_bytes FROM marketing_reviewed_image_artifact
                WHERE content_id=? AND draft_revision=? AND image_uuid=? AND image_version=? AND source_hash=?
                """, rs -> {
            if (!rs.next()) return null;
            try {
                return labeler.verifyPersisted(rs.getBytes(2), rs.getString(1));
            } catch (IOException unavailable) {
                return null;
            }
        }, draftId, revision, image.imageUuid().toString(), image.version(), image.contentHash());
    }

    record Artifact(ImageRef source, String renderedHash, byte[] bytes) { }
    interface Source { byte[] read(String key) throws IOException; }
}
