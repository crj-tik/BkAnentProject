package com.bkanent.rag.security.http;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagRecallMode;
import com.bkanent.common.rag.RagScoreKind;
import com.bkanent.rag.rerank.BgeRerankService;
import com.bkanent.rag.rerank.RerankEndpoint;
import com.bkanent.rag.rerank.RerankProfile;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

/** Live, read-only wire probe for the production RAG rerank client with synthetic passages only. */
public final class RagRerankClientProbe {
    private static final String HOST = "api.siliconflow.cn";

    private RagRerankClientProbe() { }

    public static void main(String[] args) {
        if (args.length != 0) {
            System.err.println("probe=rag-rerank-client result=FAIL code=INVALID_ARGUMENT");
            System.exit(2);
        }
        try {
            run();
        } catch (RagException failure) {
            System.err.println("probe=rag-rerank-client result=FAIL code=" + failure.code());
            System.exit(1);
        } catch (Throwable failure) {
            // Never print exception messages, URLs, headers, request bodies, or provider response bodies.
            System.err.println("probe=rag-rerank-client result=FAIL errorClass=" + failure.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        String apiKey = System.getenv("SILICONFLOW_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new RagException(com.bkanent.common.rag.RagErrorCode.AUTHENTICATION_FAILED);
        }
        // 只验证合成候选和公开 HTTPS 出口，不使用旧重排容器的私有地址段。
        RagHttpPolicyConfiguration policyConfig = new RagHttpPolicyConfiguration("PUBLIC_ONLY",
                List.of(HOST), Map.of());
        RagEndpointPolicy policy = RagEndpointPolicy.configured(() -> policyConfig);
        RagHttpTransportConfiguration transport = new RagHttpTransportConfiguration();
        ExecutorService dnsExecutor = transport.ragDnsExecutor();
        ScheduledExecutorService deadlineScheduler = transport.ragHttpDeadlineScheduler();
        PoolingHttpClientConnectionManager connectionManager = null;
        CloseableHttpClient httpClient = null;
        try {
            RagPublicDnsResolver resolver = transport.ragPublicDnsResolver(policy, dnsExecutor);
            connectionManager = transport.ragHttpConnectionManager(policy, resolver);
            httpClient = transport.ragProtectedHttpClient(policy, connectionManager);
            RestClient.Builder protectedBuilder = transport.ragProtectedRestClientBuilder(
                    httpClient, policy, deadlineScheduler);

            RerankProfile profile = BgeRerankService.SILICONFLOW_PROFILE;
            RerankEndpoint endpoint = new RerankEndpoint(BgeRerankService.SILICONFLOW_URI,
                    apiKey, profile.modelVersion(), RerankEndpoint.Protocol.SILICONFLOW);
            List<RagCandidate> candidates = List.of(
                    candidate("synthetic-paris", "Paris is the capital city of France."),
                    candidate("synthetic-tokyo", "Tokyo is the capital city of Japan."));

            long started = System.nanoTime();
            List<RagCandidate> ranked = new BgeRerankService(protectedBuilder, endpoint)
                    .rerank("Which city is the capital of France?", candidates, profile);
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            if (ranked.size() != 2 || !"synthetic-paris".equals(ranked.get(0).documentId())
                    || ranked.get(0).relevanceScore() == null || ranked.get(1).relevanceScore() == null
                    || ranked.get(0).relevanceScore() <= ranked.get(1).relevanceScore()
                    || ranked.stream().anyMatch(c -> c.scoreKind() != RagScoreKind.SEMANTIC_NORMALIZED
                    || !profile.scoringVersion().equals(c.scoringVersion())
                    || c.rawRerankScore() == null || !Double.isFinite(c.rawRerankScore())
                    || !c.rawRerankScore().equals(c.relevanceScore())
                    || c.relevanceScore() < 0 || c.relevanceScore() > 1)) {
                throw new RagException(com.bkanent.common.rag.RagErrorCode.RERANK_PROTOCOL_ERROR);
            }
            System.out.printf("probe=rag-rerank-client result=PASS protocol=SILICONFLOW candidateCount=%d "
                    + "ranking=PARIS_FIRST scoreSemantics=BOUNDED_0_1 normalizedScores=PASS "
                    + "scoringVersion=%s elapsedMs=%d%n", ranked.size(), profile.scoringVersion(), elapsedMillis);
        } finally {
            if (httpClient != null) httpClient.close();
            if (connectionManager != null) connectionManager.close();
            deadlineScheduler.shutdownNow();
            dnsExecutor.shutdownNow();
        }
    }

    private static RagCandidate candidate(String id, String content) {
        return new RagCandidate(id, "synthetic-rerank-probe", id, content, 1, "probe-v1",
                List.of(RagRecallMode.KEYWORD), 1.0, null, 0.5, null, null, null, null, Map.of());
    }
}
