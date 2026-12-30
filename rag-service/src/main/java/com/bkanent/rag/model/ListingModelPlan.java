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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/** 自部署房源与千问全空间的双模型清单。密钥不参与绑定、打印或计算版本。 */
public record ListingModelPlan(String mode, String ledgerMode, Service embedding, Service rerank, int dimension,
        String normalization, String metric, String scoreScale) {
    private static final String SPACE = "listing.knowledge";
    private static final String QWEN_ORIGIN = "https://cn-beijing.maas.qianwenaiapi.com";
    private static final Service QWEN_EMBED = new Service(QWEN_ORIGIN + "/compatible-mode/v1/embeddings",
            "qwen3.7-text-embedding", null, null, null, null);
    private static final Service QWEN_RANK = new Service(QWEN_ORIGIN + "/compatible-api/v1/reranks",
            "qwen3.7-text-rerank", null, null, null, null);
    public static final String QWEN_VECTOR = "qwen3.7-text-embedding-1024-v1";
    public static final String QWEN_PREFIX = "rag_qwen37_v1_";
    public static final String QWEN_BINARY_VECTOR = "qwen3.7-text-embedding-2560-base64-v1";
    public static final String QWEN_BINARY_PREFIX = "rag_qwen37_b64_2560_v1_";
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
        String provider = environment.getProperty("RAG_MODEL_PROVIDER", "");
        String profile = environment.getProperty("RAG_QWEN_EMBEDDING_PROFILE", "");
        boolean listingSecrets = environment.containsProperty("RAG_LISTING_VERIFIED_PAIR")
                || environment.containsProperty("RAG_LISTING_EMBEDDING_API_KEY")
                || environment.containsProperty("RAG_LISTING_RERANK_API_KEY");
        if ("qwen".equals(provider)) {
            // 固定北京区的两条兼容接口。托管模型不虚构制品摘要或精度，以双轮实测值另行绑定。
            if (plan.isBound() || listingSecrets || environment.containsProperty(RagModelBudget.CONFIG)) throw invalid();
            // 两种编码分别绑定维数、向量版本和物理目标，错误配置不能静默回退。
            int dimension = switch (profile) {
                case "", "float-1024" -> 1024;
                case "base64-2560" -> 2560;
                default -> throw invalid();
            };
            return Optional.of(new ListingModelPlan("qwen", environment.getProperty("RAG_QWEN_LEDGER_MODE", "fresh"),
                    QWEN_EMBED, QWEN_RANK, dimension, "UNIT_L2", "COSINE", "BOUNDED_0_1"));
        }
        if (!profile.isEmpty() || (!provider.isEmpty() && !"siliconflow".equals(provider))
                || !environment.getProperty("RAG_QWEN_VERIFIED_PAIR", "").isBlank()
                || !environment.getProperty("RAG_QWEN_API_KEY", "").isBlank()) throw invalid();
        if (!plan.isBound()) {
            if (listingSecrets) throw invalid();
            return Optional.empty();
        }
        if (!provider.isEmpty() || !"self-hosted".equals(plan.get().mode())
                || environment.containsProperty(RagModelBudget.CONFIG)) throw invalid();
        return Optional.of(plan.get());
    }

    public boolean qwen() { return "qwen".equals(mode); }

    public boolean binaryEmbedding() { return qwen() && dimension == 2560; }

    public String qwenPrefix() { return binaryEmbedding() ? QWEN_BINARY_PREFIX : QWEN_PREFIX; }

    public String proofKey() { return qwen() ? "RAG_QWEN_VERIFIED_PAIR" : "RAG_LISTING_VERIFIED_PAIR"; }

    public void validate(RagEndpointPolicy policy) {
        if (embedding == null || rerank == null
                || (ledgerMode != null && !java.util.Set.of("fresh", "resume", "recover").contains(ledgerMode)
                    && !("t05-snapshot".equals(ledgerMode) && binaryEmbedding()))
                || dimension < 1 || dimension > 65536 || !"UNIT_L2".equals(normalization)
                || !"COSINE".equals(metric) || !"BOUNDED_0_1".equals(scoreScale)) throw invalid();
        if (qwen()) {
            if ((dimension != 1024 && !binaryEmbedding()) || !QWEN_EMBED.equals(embedding)
                    || !QWEN_RANK.equals(rerank)) throw invalid();
            policy.validateUrl(embedding.endpoint());
            policy.validateUrl(rerank.endpoint());
            return;
        }
        if (!"self-hosted".equals(mode)) throw invalid();
        embedding.validate(policy, "/v1/embeddings");
        rerank.validate(policy, "/v1/rerank");
    }

    public String vectorVersion() {
        if (qwen()) return binaryEmbedding() ? QWEN_BINARY_VECTOR : QWEN_VECTOR;
        return "sh-emb-v1-" + hash(embedding.identity() + "\n" + dimension + "\n" + normalization + "\n" + metric);
    }

    public RerankProfile profile() {
        if (qwen()) return new RerankProfile("qwen", rerank.model(), "qwen3.7-text-rerank-relevance-v1",
                RerankProfile.Scale.BOUNDED_0_1);
        String id = hash(rerank.identity() + "\n" + scoreScale);
        return new RerankProfile("self-hosted", rerank.model(), "sh-rank-v1-" + id, RerankProfile.Scale.BOUNDED_0_1);
    }

    public String pair() {
        return hash(String.join("\n", vectorVersion(), embedding.endpoint(), profile().scoringVersion(), rerank.endpoint()));
    }

    public String target() { return target(SPACE); }

    public String target(String spaceId) {
        if (qwen()) return qwenPrefix() + hash(spaceId);
        if (!SPACE.equals(spaceId)) throw invalid();
        return "rag_listing_sh_" + vectorVersion().substring("sh-emb-v1-".length());
    }

    public RagProperties isolated(RagProperties source) {
        var s = source.spaces().get(SPACE);
        if (s == null || !SPACE.equals(s.spaceId()) || !"listing-master-service".equals(s.ownerDomain())
                || s.candidateAuthorizationRequired() || !metric.equals(s.vectorSchema().metricType())) throw invalid();
        var used = new HashSet<String>();
        for (var old : source.spaces().values()) {
            used.add(old.vectorSchema().collection().toLowerCase(java.util.Locale.ROOT));
            used.add(old.elasticsearchIndex().toLowerCase(java.util.Locale.ROOT));
        }
        var spaces = new HashMap<String, RagSpaceDefinition>();
        var selected = qwen() ? source.spaces() : Map.of(SPACE, s);
        selected.forEach((id, definition) -> {
            String target = target(id);
            if (!id.equals(definition.spaceId()) || !metric.equals(definition.vectorSchema().metricType())
                    || !used.add(target)) throw invalid();
            spaces.put(id, remap(definition, target));
        });
        return new RagProperties(spaces);
    }

    private RagSpaceDefinition remap(RagSpaceDefinition s, String target) {
        // 模型切换只改变物理目标和评分协议，私有记忆的领域、智能体及逐候选授权要求必须原样保留。
        var v = s.vectorSchema();
        var vector = new RagSpaceDefinition.VectorSchema(v.database(), target, vectorVersion(), dimension,
                v.idField(), v.contentField(), v.metadataField(), v.vectorField(), v.sourceTypeField(), v.sourceIdField(),
                metric, v.indexType(), v.indexParameters());
        return new RagSpaceDefinition(s.spaceId(), s.ownerDomain(), s.policyVersion(),
                s.schemaVersion(), target, vector, s.fields(), s.returnFields(), s.searchRoles(), s.adminRoles(),
                s.allowedClients(), s.limits(), profile(), s.memoryRecordType(), s.memoryDomainId(),
                s.memoryAgentId(), s.candidateAuthorizationRequired());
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
