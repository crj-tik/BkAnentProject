package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.rerank.RerankProfile;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.security.http.RagEndpointPolicy;
import com.bkanent.rag.security.http.RagHttpDeadline;
import com.bkanent.rag.security.http.RagHttpTransportConfiguration;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.TreeMap;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.web.client.RestClient;

/** 独立命令只装配受管 HTTP，不加载业务应用、注册中心、数据库和向量库。 */
public final class ListingModelCheck {
    private static final String PLAN = "--listing-model-check=plan";
    private static final String PROBE = "--listing-model-check=probe";
    private static final String QUERY = "RAG synthetic listing diagnostic";
    private static final List<RagCandidate> CASES = List.of(fixture("a"), fixture("b"));

    private ListingModelCheck() { }

    public static int run(String[] args) {
        try (var context = new AnnotationConfigApplicationContext()) {
            boolean probe = args.length == 3 && (PROBE.equals(args[0]) || "--rag-model-check=probe".equals(args[0]));
            boolean inventory = args.length == 3 && "--rag-model-check=plan".equals(args[0]);
            if (!probe && !inventory && !(args.length == 2 && (PLAN.equals(args[0]) || "--rag-model-check=plan".equals(args[0])))) {
                throw ListingModelPlan.invalid();
            }
            var env = context.getEnvironment();
            var sources = new YamlPropertySourceLoader().load("listing-models", new FileSystemResource(args[1]));
            if (sources.size() != 1) throw ListingModelPlan.invalid();
            env.getPropertySources().addLast(sources.get(0));
            var plan = ListingModelPlan.read(env).orElseThrow(ListingModelPlan::invalid);
            if (plan.qwen() != args[0].startsWith("--rag-model-check=")) throw ListingModelPlan.invalid();
            context.register(RagHttpTransportConfiguration.class);
            context.refresh();
            plan.validate(context.getBean(RagEndpointPolicy.class));
            if (plan.qwen()) {
                System.out.printf("provider=qwen embedding=%s rerank=%s scope=all targetPrefix=%s%n",
                        plan.embedding().model(), plan.rerank().model(), ListingModelPlan.QWEN_PREFIX);
                if (inventory) printTargets(plan, args[2]);
            }
            System.out.printf("pair=%s vector=%s dimension=%d scoring=%s collection=%s index=%s ledgerMode=%s%n",
                    plan.pair(), plan.vectorVersion(), plan.dimension(), plan.profile().scoringVersion(), plan.target(),
                    plan.target(), plan.ledgerMode() == null ? "fresh" : plan.ledgerMode());
            if (!probe) return 0;
            // 调用前重新计算目标和版本，拒绝用旧清单的确认值访问新地址。
            if (!plan.pair().equals(args[2])) throw ListingModelPlan.invalid();
            var models = new PairedRagModels(plan, context.getBean("ragProtectedRestClientBuilder", RestClient.Builder.class), env);
            var proof = verify(models, plan);
            System.out.println("PROBE_ONLY_OK " + plan.proofKey() + "=" + proof.token());
            return 0;
        } catch (IOException | RuntimeException failure) {
            // 禁止把清单、连接错误、响应体和环境变量输出到终端。
            System.err.println("MODEL_CHECK_BLOCKED " + (failure instanceof RagException e ? e.getMessage() : "configuration"));
            return 2;
        }
    }

    // 独立绑定基础模板，仅输出受管空间及派生目标，不初始化业务服务或读取连接凭据。
    private static void printTargets(ListingModelPlan plan, String file) throws IOException {
        var sources = new YamlPropertySourceLoader().load("spaces", new FileSystemResource(file));
        if (sources.size() != 1) throw ListingModelPlan.invalid();
        var template = new org.springframework.core.env.StandardEnvironment();
        template.getPropertySources().addLast(sources.get(0));
        var source = Binder.get(template).bind("rag", RagProperties.class).orElseThrow(ListingModelPlan::invalid);
        var spaces = new TreeMap<>(plan.isolated(source).spaces());
        spaces.forEach((id, s) -> System.out.printf("space=%s collection=%s index=%s%n",
                id, s.vectorSchema().collection(), s.elasticsearchIndex()));
    }

    static Proof verify(PairedRagModels models, ListingModelPlan plan) {
        var first = sample(models, plan);
        var second = sample(models, plan);
        if (!first.vectors().equals(second.vectors())) throw new RagException(RagErrorCode.SPACE_NOT_READY, "embeddingRepeat");
        if (!first.ranking().equals(second.ranking())) throw new RagException(RagErrorCode.SPACE_NOT_READY, "rerankRepeat");
        return first;
    }

    private static Proof sample(PairedRagModels models, ListingModelPlan plan) {
        String vectors;
        try (var ignored = RagHttpDeadline.open(Duration.ofSeconds(5))) {
            vectors = vectorSample(models);
        }
        try (var ignored = RagHttpDeadline.open(Duration.ofSeconds(8))) {
            return new Proof(plan.pair(), vectors, rankSample(models::rerank, plan.profile()));
        }
    }

    private static String vectorSample(EmbeddingModel model) {
        return ListingModelPlan.hash(String.join(",", model.embed(List.of(QUERY, CASES.get(0).content(), CASES.get(1).content()))
                .stream().map(PairedRagModels::vectorDigest).toList()));
    }

    private static String rankSample(RagRetrievalService.Rerank rerank, RerankProfile profile) {
        return ListingModelPlan.hash(String.join(",", rerank.apply(QUERY, CASES, profile).stream()
                .map(c -> c.documentId() + "=" + Double.toHexString(c.rawRerankScore())).toList()));
    }

    private static RagCandidate fixture(String id) {
        return new RagCandidate(id, "diagnostic", id, "RAG synthetic document " + id,
                1, "1", List.of(RagRecallMode.KEYWORD), null, null, null, null, null,
                RagScoreKind.RANK_SINGLE, "diagnostic", java.util.Map.of());
    }

    /** 清单和两项数值摘要须同批确认。能力续检仍重新发送合成探针，不以旧记录替代。 */
    public record Proof(String pair, String vectors, String ranking) {
        String token() { return String.join(".", pair, vectors, ranking); }

        static Proof parse(String expected, String token) {
            if (token == null || !token.matches("[a-f0-9]{64}[.][a-f0-9]{64}[.][a-f0-9]{64}")
                    || !token.startsWith(expected + ".")) throw ListingModelPlan.invalid();
            var values = token.split("[.]");
            return new Proof(values[0], values[1], values[2]);
        }

        public void inspectEmbedding(EmbeddingModel model) {
            if (!vectors.equals(vectorSample(model))) throw new RagException(RagErrorCode.SPACE_NOT_READY, "embeddingDrift");
        }

        public void inspectRerank(RagRetrievalService.Rerank rerank, RerankProfile profile) {
            if (!ranking.equals(rankSample(rerank, profile))) throw new RagException(RagErrorCode.SPACE_NOT_READY, "rerankDrift");
        }
    }
}
