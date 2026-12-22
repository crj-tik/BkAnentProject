package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.rag.rerank.BgeRerankService;
import io.milvus.client.MilvusServiceClient;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.*;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;

/** 只计入本次独占窗口。探针、索引和检索共用上限，任何未获准的外发先于网络被拒绝。 */
final class RagDevModels implements BeanPostProcessor, ClientHttpRequestInterceptor {
    static final int LIMIT = 1300;
    private static final String PROBE = "RAG capability diagnostic";
    private final Set<String> queries = new HashSet<>(), documents = new HashSet<>(), visible = new HashSet<>();
    private final Path journal;
    private final RagDevCallLog calls;
    private String rpc;
    private final Clock clock;
    private final Instant end;
    private final int limit;
    private boolean stopped;
    private int embeddings, reranks;
    private String activeQuery;
    private List<String> expectedDocuments = List.of();
    private final List<String> embeddingRequests = new ArrayList<>();
    private final List<String> queryVectors = new ArrayList<>();
    private final List<String> rerankRequests = new ArrayList<>();

    record Totals(int embeddings, int reranks) { }
    record Evidence(List<String> embeddingRequests, List<String> queryVectors, List<String> rerankRequests) { }

    RagDevModels(Path data, Path journal, int limit, Clock clock, Instant end) throws IOException {
        this.journal = Files.createFile(journal);
        this.calls = new RagDevCallLog(journal, clock);
        this.limit = limit;
        this.clock = clock;
        this.end = end;
        if (limit < 0 || limit > LIMIT || end.isAfter(clock.instant().plusSeconds(7200))) deny();
        RagBaselineFlow.audit(data);
        for (Query query : JSON.readValue(data.resolve("dev/queries.json").toFile(), Query[].class)) {
            queries.add(query.request().query());
        }
        for (Listing home : JSON.readValue(data.resolve("dev/listings.json").toFile(), Listing[].class)) {
            String text = home.history().get(0).document().content();
            documents.add(text);
            if ("VISIBLE".equals(home.state())) visible.add(text);
        }
    }

    @Override public Object postProcessAfterInitialization(Object bean, String name) {
        if ("ragProtectedRestClientBuilder".equals(name)) ((RestClient.Builder) bean).requestInterceptor(this);
        if (limit == 0) return bean;
        if ("ragEmbeddingModel".equals(name)) return observe((EmbeddingModel) bean);
        if ("ragActualMilvusClient".equals(name)) return RagDevMilvus.observe((MilvusServiceClient) bean, calls);
        if (bean instanceof BgeRerankService reranker) return calls.reranker(reranker);
        return bean;
    }

    // 只观察原客户端已解析的返回值，不重读响应体，不改变原版调用次数或向量。
    private EmbeddingModel observe(EmbeddingModel delegate) {
        return new EmbeddingModel() {
            @Override public EmbeddingResponse call(EmbeddingRequest request) {
                try {
                    var response = delegate.call(request);
                    recordVector(request, response);
                    return response;
                } catch (RuntimeException failure) {
                    calls.failed();
                    throw failure;
                }
            }

            @Override public float[] embed(Document document) {
                try {
                    var vector = delegate.embed(document);
                    calls.vector(vector);
                    return vector;
                } catch (RuntimeException failure) {
                    calls.failed();
                    throw failure;
                }
            }
            @Override public int dimensions() { return delegate.dimensions(); }
        };
    }

    // 同一时间只放行一题。请求和返回在检索工作线程采集，主线程在 RPC 完成后取快照。
    synchronized void bindRpc(String wire) {
        if (limit == 0) return;
        if (rpc != null || !UUID.fromString(wire).toString().equals(wire)) deny();
        rpc = wire;
    }

    synchronized void closeRpc() {
        if (limit > 0 && (rpc == null || activeQuery != null)) deny();
        verifyCalls();
        rpc = null;
    }

    synchronized void verifyCalls() {
        if (!calls.complete(embeddings + reranks)) deny();
    }

    synchronized void beginQuery(String query) {
        if (limit == 0) return;
        if (activeQuery != null || !queries.contains(query)) deny();
        activeQuery = query;
        embeddingRequests.clear();
        queryVectors.clear();
        rerankRequests.clear();
    }

    synchronized void expectRerank(String query, List<RagCandidate> input) {
        if (activeQuery == null) return;
        if (!activeQuery.equals(query)) deny();
        expectedDocuments = input.stream().map(RagCandidate::content).toList();
    }

    private synchronized void recordVector(EmbeddingRequest request, EmbeddingResponse response) {
        if (response.getResults().size() != 1) deny();
        String hash = calls.vector(response.getResult().getOutput());
        if (activeQuery == null || request.getInstructions().equals(List.of(PROBE))) return;
        if (!request.getInstructions().equals(List.of(activeQuery))
                || embeddingRequests.size() != queryVectors.size() + 1) deny();
        queryVectors.add(hash);
    }

    static String vectorDigest(float[] vector) {
        if (vector.length != 1024) throw new IllegalArgumentException("开发组向量维度异常");
        var buffer = ByteBuffer.allocate(vector.length * Float.BYTES);
        for (float value : vector) {
            if (!Float.isFinite(value)) throw new IllegalArgumentException("开发组向量数值异常");
            buffer.putFloat(value);
        }
        return digest(buffer.array());
    }

    private void recordRequest(String purpose, JsonNode body, byte[] bytes) {
        if (activeQuery == null || purpose.endsWith("_PROBE")) return;
        if ("EMBED_QUERY".equals(purpose)) {
            if (!activeQuery.equals(body.get("input").get(0).textValue().strip())) deny();
            embeddingRequests.add(digest(bytes));
        } else {
            if (!"RERANK_QUERY".equals(purpose) || !activeQuery.equals(body.get("query").textValue())
                    || !JSON.valueToTree(expectedDocuments).equals(body.get("documents"))) deny();
            rerankRequests.add(digest(bytes));
        }
    }

    synchronized Evidence finishQuery(String query, boolean ranked) {
        if (limit == 0) return null;
        boolean gotRerank = !rerankRequests.isEmpty();
        if (!query.equals(activeQuery) || queryVectors.isEmpty() || embeddingRequests.size() != queryVectors.size()
                || gotRerank != ranked) deny();
        activeQuery = null;
        expectedDocuments = List.of();
        return new Evidence(List.copyOf(embeddingRequests), List.copyOf(queryVectors), List.copyOf(rerankRequests));
    }

    synchronized Totals totals() { return new Totals(embeddings, reranks); }

    private void deny() {
        stopped = true;
        throw new RagException(RagErrorCode.ENDPOINT_POLICY_DENIED);
    }

    synchronized void checkWindow() {
        if (stopped || calls.broken() || !clock.instant().isBefore(end)) deny();
    }

    private String validate(String uri, JsonNode body) {
        if ("https://api.siliconflow.cn/v1/embeddings".equals(uri)) {
            var input = body.path("input");
            if (body.size() != 3 || !"BAAI/bge-m3".equals(body.path("model").textValue())
                    || !"float".equals(body.path("encoding_format").textValue()) || !input.isArray()
                    || input.size() != 1 || !input.get(0).isTextual()) deny();
            String text = input.get(0).textValue().strip();
            if (PROBE.equals(text)) return "EMBED_PROBE";
            if (queries.contains(text)) return "EMBED_QUERY";
            if (documents.contains(text)) return "EMBED_DOCUMENT";
            deny();
        }
        var docs = body.path("documents");
        String query = body.path("query").textValue();
        if (!"https://api.siliconflow.cn/v1/rerank".equals(uri) || body.size() != 5
                || !"BAAI/bge-reranker-v2-m3".equals(body.path("model").textValue())
                || !docs.isArray() || docs.isEmpty() || docs.size() > 200
                || !body.path("top_n").isInt() || body.get("top_n").intValue() != docs.size()
                || !body.path("return_documents").isBoolean() || body.get("return_documents").booleanValue()) deny();
        if (PROBE.equals(query) && docs.size() == 1 && PROBE.equals(docs.get(0).textValue())) return "RERANK_PROBE";
        if (!queries.contains(query)) deny();
        for (var doc : docs) if (!visible.contains(doc.textValue())) deny();
        return "RERANK_QUERY";
    }

    @Override public synchronized ClientHttpResponse intercept(HttpRequest request, byte[] bytes,
            ClientHttpRequestExecution execution) throws IOException {
        try {
            checkWindow();
            if (embeddings + reranks >= limit || request.getMethod() != HttpMethod.POST) deny();
            var json = JSON.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            String purpose = validate(request.getURI().toString(), json);
            recordRequest(purpose, json, bytes);
            if (purpose.startsWith("EMBED")) embeddings++;
            else reranks++;
            // 先持久登记再发送，异常不退还。凭据和正文不进入计数文件。
            Files.writeString(journal, clock.instant() + " " + purpose + " " + bytes.length + "\n",
                    StandardOpenOption.APPEND, StandardOpenOption.SYNC);
            var response = calls.exchange(embeddings + reranks, purpose, json.get("model").textValue(),
                    rpc, request, bytes, execution);
            if (!response.getStatusCode().is2xxSuccessful()) stopped = true;
            return response;
        } catch (IOException | RuntimeException failure) {
            stopped = true;
            throw failure;
        }
    }
}
