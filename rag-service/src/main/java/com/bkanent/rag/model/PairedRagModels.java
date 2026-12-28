package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.rerank.RerankProfile;
import com.bkanent.rag.rerank.RerankValidator;
import com.bkanent.rag.security.http.RagHttpDeadline;
import com.bkanent.rag.storage.RagSpaceDefinition;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.*;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import static com.bkanent.rag.model.ListingModelPlan.*;

/** 双模型共用受管 HTTP 传输。每个请求只向清单中的一个服务发送对应密钥。 */
public final class PairedRagModels implements EmbeddingModel {
    public static final String SEARCH_ID = "rag.listing.vectorSearchId";
    private static final Logger LOG = LoggerFactory.getLogger(PairedRagModels.class);
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final RestClient client;
    private final ListingModelPlan plan;
    private final String embeddingKey;
    private final String rerankKey;
    private final ThreadLocal<List<String>> writeDigests = new ThreadLocal<>();

    public PairedRagModels(ListingModelPlan plan, RestClient.Builder builder, Environment environment) {
        this.plan = plan;
        this.client = builder.build();
        embeddingKey = key(environment, plan.qwen() ? "RAG_QWEN_API_KEY" : "RAG_LISTING_EMBEDDING_API_KEY");
        rerankKey = plan.qwen() ? embeddingKey : key(environment, "RAG_LISTING_RERANK_API_KEY");
    }

    private static String key(Environment env, String name) {
        String key = env.getProperty(name);
        if (key == null || !key.matches("[!-~]{1,4096}") || key.equals(env.getProperty("SILICONFLOW_API_KEY"))
                || key.equals(env.getProperty("spring.ai.openai.api-key")) || key.equals(env.getProperty("rag.rerank.api-key"))) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED, "listingModelKey");
        }
        return key;
    }

    public String vectorVersion() { return plan.vectorVersion(); }

    /** Spring AI 同步单文档写入只允许一次向量返回。异常或取消后不得被后续写入复用。 */
    public String captureWrite(Runnable write) {
        if (writeDigests.get() != null) throw vectorError();
        var values = new ArrayList<String>(1);
        writeDigests.set(values);
        try {
            write.run();
            if (values.size() != 1) throw vectorError();
            return values.get(0);
        } finally {
            writeDigests.remove();
        }
    }

    public void requireTarget(RagSpaceDefinition space) {
        var schema = space.vectorSchema();
        if ((!plan.qwen() && !"listing.knowledge".equals(space.spaceId()))
                || !plan.target(space.spaceId()).equals(schema.collection())
                || !schema.collection().equals(space.elasticsearchIndex())
                || !vectorVersion().equals(schema.modelVersion()) || dimensions() != schema.dimension()
                || !plan.metric().equals(schema.metricType())) {
            throw new RagException(RagErrorCode.SPACE_NOT_READY, "embeddingModelVersion");
        }
    }

    @Override public int dimensions() { return plan.dimension(); }
    @Override public float[] embed(Document document) { return embed(document.getText()); }

    @Override public EmbeddingResponse call(EmbeddingRequest request) {
        var inputs = request.getInstructions();
        if (inputs.isEmpty() || (plan.qwen() && inputs.size() > 20)) throw invalid();
        // 千问兼容接口显式锁定维度，不能让服务默认值决定集合的写入形状。
        var body = new LinkedHashMap<String, Object>();
        body.put("model", plan.embedding().model());
        body.put("input", inputs);
        body.put("encoding_format", plan.binaryEmbedding() ? "base64" : "float");
        if (plan.qwen()) body.put("dimensions", dimensions());
        return post(plan.embedding(), embeddingKey, body, response -> {
            var data = response.path("data");
            if (!data.isArray() || data.size() != inputs.size()) throw vectorError();
            Embedding[] batch = new Embedding[inputs.size()];
            for (var row : data) {
                int index = index(row, batch.length, RagErrorCode.SPACE_NOT_READY);
                var values = row.path("embedding");
                if (batch[index] != null) throw vectorError();
                ByteBuffer binary = plan.binaryEmbedding() ? decodeBinary(values) : null;
                if (binary == null && (!values.isArray() || values.size() != dimensions())) throw vectorError();
                float[] vector = new float[dimensions()];
                double squared = 0;
                for (int j = 0; j < vector.length; j++) {
                    if (binary == null && !values.get(j).isNumber()) throw vectorError();
                    vector[j] = binary == null ? values.get(j).floatValue() : binary.getFloat();
                    if (!Float.isFinite(vector[j])) throw vectorError();
                    squared += (double) vector[j] * vector[j];
                }
                // 只接受服务实际输出的单位向量，禁止在客户端补齐、截断或再归一化。
                if (Math.abs(Math.sqrt(squared) - 1) > 1e-3) throw vectorError();
                batch[index] = new Embedding(vector, index);
            }
            var digests = Arrays.stream(batch).map(item -> vectorDigest(item.getOutput())).toList();
            if (writeDigests.get() != null) writeDigests.get().addAll(digests);
            return new Result<>(new EmbeddingResponse(List.of(batch)), digests);
        });
    }

    private ByteBuffer decodeBinary(JsonNode value) {
        // 原始小端 float32 逐位传给向量库，不允许补齐、截断或重新归一化。
        int size = dimensions() * Float.BYTES;
        if (!value.isTextual() || value.textValue().length() != (size + 2) / 3 * 4) throw vectorError();
        try {
            byte[] bytes = Base64.getDecoder().decode(value.textValue());
            if (bytes.length != size || !Base64.getEncoder().encodeToString(bytes).equals(value.textValue())) {
                throw vectorError();
            }
            return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        } catch (IllegalArgumentException malformed) {
            throw vectorError();
        }
    }

    public List<RagCandidate> rerank(String query, List<RagCandidate> candidates, RerankProfile profile) {
        if (!plan.profile().equals(profile)) throw new RagException(RagErrorCode.SCORING_PROFILE_MISMATCH);
        if (plan.qwen() && (candidates.isEmpty() || candidates.size() > 500)) throw invalid();
        var documents = candidates.stream().map(RagCandidate::content).toList();
        var body = new LinkedHashMap<String, Object>();
        body.put("model", plan.rerank().model());
        body.put("query", query);
        body.put("documents", documents);
        body.put("top_n", candidates.size());
        body.put("return_documents", false);
        return post(plan.rerank(), rerankKey, body, response -> {
            var rows = response.path("results");
            if (!rows.isArray() || rows.size() != candidates.size()) throw new RagException(RagErrorCode.RERANK_PROTOCOL_ERROR);
            var results = new ArrayList<RerankValidator.RankedIndex>();
            var raw = ByteBuffer.allocate(candidates.size() * Double.BYTES);
            for (var row : rows) {
                int index = index(row, candidates.size(), RagErrorCode.RERANK_PROTOCOL_ERROR);
                var score = row.path("relevance_score");
                if (!score.isNumber()) throw new RagException(RagErrorCode.RERANK_PROTOCOL_ERROR);
                results.add(new RerankValidator.RankedIndex(index, score.doubleValue()));
                raw.putDouble(index * Double.BYTES, score.doubleValue());
            }
            // 公共校验器再核对下标唯一、原分范围和候选绑定，摘要按输入位置生成。
            var ranked = new RerankValidator().apply(candidates, results, profile);
            return new Result<>(ranked, List.of(hash(raw.array())));
        });
    }

    private static int index(JsonNode row, int size, RagErrorCode error) {
        var i = row.path("index");
        if (!i.isIntegralNumber() || !i.canConvertToInt() || i.intValue() < 0 || i.intValue() >= size) {
            throw new RagException(error);
        }
        return i.intValue();
    }

    public static String vectorDigest(float[] vector) {
        var bytes = ByteBuffer.allocate(vector.length * Float.BYTES);
        for (float value : vector) bytes.putFloat(value);
        return hash(bytes.array());
    }

    private record Result<T>(T value, List<String> digests) { }

    private <T> T post(Service service, String key, Object body, Function<JsonNode, Result<T>> decode) {
        RagHttpDeadline.checkDispatch();
        String id = UUID.randomUUID().toString();
        boolean embedding = service == plan.embedding();
        var protocolError = embedding ? RagErrorCode.SPACE_NOT_READY : RagErrorCode.RERANK_PROTOCOL_ERROR;
        try {
            byte[] bytes = JSON.writeValueAsBytes(body);
            LOG.info("listing-model call={} stage={} search={} pair={} requestSha256={}", id,
                    embedding ? "embedding" : "rerank", MDC.get(SEARCH_ID), plan.pair(), hash(bytes));
            return client.post().uri(URI.create(service.endpoint())).contentType(MediaType.APPLICATION_JSON)
                    .headers(h -> { h.setBearerAuth(key); h.set("X-Request-ID", id); })
                    .body(bytes).exchange((sent, reply) -> {
                        int status = reply.getStatusCode().value();
                        String upstream = reply.getHeaders().getFirst("X-Request-ID");
                        LOG.info("listing-model call={} status={} upstreamIdSha256={}", id, status,
                                upstream == null ? "-" : hash(upstream));
                        if (status != 200) throw new RagException(statusError(status));
                        byte[] payload = reply.getBody().readNBytes(16 * 1024 * 1024 + 1);
                        if (payload.length > 16 * 1024 * 1024) throw new RagException(protocolError);
                        JsonNode response;
                        try { response = JSON.readTree(payload); }
                        catch (IOException malformed) { throw new RagException(protocolError); }
                        if (response == null || !service.model().equals(response.path("model").textValue())) {
                            throw new RagException(embedding ? RagErrorCode.SPACE_NOT_READY : RagErrorCode.SCORING_PROFILE_MISMATCH);
                        }
                        if (plan.qwen()) {
                            // 千问兼容接口在响应体中返回调用标识，和 HTTP 跟踪头分开登记。
                            String requestId = response.path("id").textValue();
                            if (requestId == null || requestId.isBlank() || response.hasNonNull("error")) {
                                throw new RagException(protocolError);
                            }
                            LOG.info("listing-model call={} provider=qwen responseIdSha256={}", id, hash(requestId));
                        }
                        var result = decode.apply(response);
                        LOG.info("listing-model call={} responseSha256={} valuesSha256={}", id, hash(payload), result.digests());
                        RagHttpDeadline.checkDispatch();
                        return result.value();
                    });
        } catch (RagException failure) {
            LOG.warn("listing-model call={} failure={}", id, failure.code());
            throw failure;
        } catch (IOException | RestClientException failure) {
            LOG.warn("listing-model call={} failure=DEPENDENCY_UNAVAILABLE", id);
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    private static RagErrorCode statusError(int status) {
        if (status >= 300 && status < 400) return RagErrorCode.ENDPOINT_POLICY_DENIED;
        return switch (status) {
            case 401 -> RagErrorCode.AUTHENTICATION_FAILED;
            case 403 -> RagErrorCode.FORBIDDEN;
            case 408, 504 -> RagErrorCode.TIMEOUT;
            case 429 -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
            default -> status >= 500 ? RagErrorCode.DEPENDENCY_UNAVAILABLE : RagErrorCode.INVALID_ARGUMENT;
        };
    }

    private static RagException vectorError() {
        return new RagException(RagErrorCode.SPACE_NOT_READY, "embeddingVector");
    }
}
