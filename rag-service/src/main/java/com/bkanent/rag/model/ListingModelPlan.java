package com.bkanent.rag.model;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.rerank.RerankProfile;
import com.bkanent.rag.security.http.RagEndpointPolicy;
import com.bkanent.rag.security.http.RagModelBudget;
import com.bkanent.rag.storage.RagSpaceDefinition;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/** 自部署房源实例的不可变部署清单。密钥不参与绑定、打印或计算版本。 */
public record ListingModelPlan(String mode, String ledgerMode, Service embedding, Service rerank, int dimension,
        String normalization, String metric, String scoreScale) {
    private static final String SPACE = "listing.knowledge";
    public record Service(String endpoint, String model, String revision, String artifactSha256,
            String precision, String inferenceSha256) {
        private void validate(RagEndpointPolicy policy, String path) {
            URI uri = policy.validateUrl(endpoint);
            if (!"https".equals(uri.getScheme()) || uri.getRawQuery() != null || !path.equals(uri.getRawPath())
                    || "api.siliconflow.cn".equals(policy.validateHost(uri.getHost()))
                    || !valid(model, "[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}")
                    || !valid(revision, "[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")
                    || !valid(artifactSha256, "[a-f0-9]{64}") || !valid(inferenceSha256, "[a-f0-9]{64}")
                    || !valid(precision, "fp32|fp16|bf16|int8|int4")) throw invalid();
        }

        private String identity() {
            return String.join("\n", model, revision, artifactSha256, precision, inferenceSha256);
        }

        @Override public String toString() { return "Service[redacted]"; }
    }

    public static Optional<ListingModelPlan> read(Environment environment) {
        var plan = Binder.get(environment).bind("rag.listing-models", ListingModelPlan.class);
        if (!plan.isBound()) {
            // 遗留的自部署凭据或切换确认不能被误当作默认云端启动。
            if (environment.containsProperty("RAG_LISTING_VERIFIED_PAIR")
                    || environment.containsProperty("RAG_LISTING_EMBEDDING_API_KEY")
                    || environment.containsProperty("RAG_LISTING_RERANK_API_KEY")) throw invalid();
            return Optional.empty();
        }
        if (environment.containsProperty(RagModelBudget.CONFIG)) throw invalid();
        return Optional.of(plan.get());
    }

    public void validate(RagEndpointPolicy policy) {
        if (!"self-hosted".equals(mode) || embedding == null || rerank == null
                || (ledgerMode != null && !java.util.Set.of("fresh", "resume", "recover").contains(ledgerMode))
                || dimension < 1 || dimension > 65536 || !"UNIT_L2".equals(normalization)
                || !"COSINE".equals(metric) || !"BOUNDED_0_1".equals(scoreScale)) throw invalid();
        embedding.validate(policy, "/v1/embeddings");
        rerank.validate(policy, "/v1/rerank");
    }

    public String vectorVersion() {
        return "sh-emb-v1-" + hash(embedding.identity() + "\n" + dimension + "\n" + normalization + "\n" + metric);
    }

    public RerankProfile profile() {
        String id = hash(rerank.identity() + "\n" + scoreScale);
        return new RerankProfile("self-hosted", rerank.model(), "sh-rank-v1-" + id, RerankProfile.Scale.BOUNDED_0_1);
    }

    public String pair() {
        return hash(String.join("\n", vectorVersion(), embedding.endpoint(), profile().scoringVersion(), rerank.endpoint()));
    }

    public String target() {
        return "rag_listing_sh_" + vectorVersion().substring("sh-emb-v1-".length());
    }

    public RagProperties isolated(RagProperties source) {
        var s = source.spaces().get(SPACE);
        if (s == null || !SPACE.equals(s.spaceId()) || !"listing-master-service".equals(s.ownerDomain())
                || s.candidateAuthorizationRequired() || !metric.equals(s.vectorSchema().metricType())) throw invalid();
        var v = s.vectorSchema();
        // 只复制房源的权限、版本、字段和预算。禁止沿用任一既有物理目标。
        for (var old : source.spaces().values()) {
            if (target().equalsIgnoreCase(old.vectorSchema().collection())
                    || target().equalsIgnoreCase(old.elasticsearchIndex())) throw invalid();
        }
        var vector = new RagSpaceDefinition.VectorSchema(v.database(), target(), vectorVersion(), dimension,
                v.idField(), v.contentField(), v.metadataField(), v.vectorField(), v.sourceTypeField(), v.sourceIdField(),
                metric, v.indexType(), v.indexParameters());
        return new RagProperties(Map.of(SPACE, new RagSpaceDefinition(SPACE, s.ownerDomain(), s.policyVersion(),
                s.schemaVersion(), target(), vector, s.fields(), s.returnFields(), s.searchRoles(), s.adminRoles(),
                s.allowedClients(), s.limits(), profile())));
    }

    static String hash(String value) {
        return hash(value.getBytes(StandardCharsets.UTF_8));
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean valid(String value, String pattern) {
        return value != null && value.matches(pattern);
    }

    static RagException invalid() {
        return new RagException(RagErrorCode.INVALID_ARGUMENT, "listingModels");
    }
}
