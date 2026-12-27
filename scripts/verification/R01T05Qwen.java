package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.model.ListingModelPlan;
import com.bkanent.rag.model.PairedRagModels;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.rerank.RerankEndpoint;
import com.bkanent.rag.rerank.RerankProfile;
import com.bkanent.rag.security.http.RagEndpointPolicy;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;

/** 仅供原版 A 的独立测试进程使用。复用 A 的受管传输、计时和逐次外发检查。 */
public final class R01T05Qwen implements BeanPostProcessor {
    private static final ThreadLocal<Reply> REPLY = new ThreadLocal<>();

    record Reply(String client, String provider, String payload, byte[] embeddingBody) {}

    // 同步解码和观测使用同一线程。每次消费后清空，禁止后一次响应补齐前一次请求。
    public static void link(String client, String provider, String payload, byte[] embeddingBody) {
        if (REPLY.get() != null) throw new IllegalStateException("上次模型响应未登记");
        REPLY.set(new Reply(client, provider, payload, embeddingBody));
    }

    static Reply consume() {
        Reply reply = REPLY.get();
        REPLY.remove();
        if (reply == null) throw new IllegalStateException("模型响应缺少关联");
        return reply;
    }

    private final AnnotationConfigApplicationContext context;
    private final ListingModelPlan plan;
    private final MockEnvironment secrets = new MockEnvironment();

    R01T05Qwen(AnnotationConfigApplicationContext context, MockEnvironment env, String key, String proof) {
        this.context = context;
        env.setProperty("RAG_MODEL_PROVIDER", "qwen");
        env.setProperty("RAG_QWEN_LEDGER_MODE", "fresh");
        env.setProperty("rag.http.allowed-hosts", "elasticsearch,host.docker.internal,cn-beijing.maas.qianwenaiapi.com");
        plan = ListingModelPlan.read(env).orElseThrow();
        if (key != null && !proof.matches(plan.pair() + "(\\.[0-9a-f]{64}){2}")) {
            throw new IllegalArgumentException("模型确认值不符");
        }
        // 只读核验及建空结构没有模型密钥，拦截器的派发额度也为零。
        secrets.setProperty("RAG_QWEN_API_KEY", key == null ? UUID.randomUUID().toString() : key);
        env.setProperty("spring.ai.openai.embedding.options.model", plan.vectorVersion());
    }

    private RestClient.Builder builder() {
        return context.getBean("ragProtectedRestClientBuilder", RestClient.Builder.class);
    }

    private PairedRagModels client() {
        plan.validate(context.getBean(RagEndpointPolicy.class));
        return new PairedRagModels(plan, builder(), secrets);
    }

    @Override public Object postProcessAfterInitialization(Object bean, String name) {
        if (bean instanceof RagProperties properties) return plan.isolated(properties);
        if ("ragEmbeddingModel".equals(name)) return client();
        if (bean instanceof BgeRerankService) {
            var paired = client();
            return new BgeRerankService(builder(), context.getBean(RerankEndpoint.class)) {
                @Override public List<RagCandidate> rerank(String query, List<RagCandidate> input, RerankProfile profile) {
                    return input.isEmpty() ? List.of() : paired.rerank(query, input, profile);
                }
            };
        }
        return bean;
    }
}
