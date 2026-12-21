package com.bkanent.rag.security.http;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.classic.ExecChain;
import org.apache.hc.client5.http.classic.ExecChainHandler;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 在受管连接之前只放行两个固定的合成能力检查，不信任调用方传入的模型、用途或正文。 */
final class RagModelProbeGate implements ExecChainHandler {
    private static final String ORIGIN = "https://api.siliconflow.cn";
    private static final String TEXT = "RAG capability diagnostic";
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Map<String, JsonNode> PROBES = Map.of(
            ORIGIN + "/v1/embeddings", JSON.valueToTree(Map.of("model", "BAAI/bge-m3", "input", List.of(TEXT), "encoding_format", "float")),
            ORIGIN + "/v1/rerank", JSON.valueToTree(Map.of("model", "BAAI/bge-reranker-v2-m3", "query", TEXT,
                    "documents", List.of(TEXT), "top_n", 1, "return_documents", false)));
    private final Path file;

    RagModelProbeGate(String path) {
        this.file = Path.of(path);
        if (!file.isAbsolute()) throw RagModelBudget.denied();
    }

    @Override
    public ClassicHttpResponse execute(ClassicHttpRequest request, ExecChain.Scope scope, ExecChain chain)
            throws IOException, HttpException {
        JsonNode expected;
        try {
            expected = PROBES.get(request.getUri().toString());
            var route = scope.route;
            if (expected == null || !"POST".equals(request.getMethod()) || !route.isSecure() || route.getProxyHost() != null
                    || !"api.siliconflow.cn".equals(route.getTargetHost().getHostName()) || route.getTargetHost().getPort() != 443
                    || !request.getUri().equals(scope.originalRequest.getUri())) throw RagModelBudget.denied();
        } catch (URISyntaxException invalid) {
            throw RagModelBudget.denied();
        }
        var entity = request.getEntity();
        var bytes = ByteBuffer.allocate(512);
        if (entity == null || entity.getContentLength() > bytes.capacity()) throw RagModelBudget.denied();
        // Spring 的流式实体未必提供输入流或长度；实际写入也有上限，校验后不再执行原始正文回调。
        entity.writeTo(new OutputStream() {
            public void write(int value) {
                if (!bytes.hasRemaining()) throw RagModelBudget.denied();
                bytes.put((byte) value);
            }
            public void write(byte[] data, int off, int len) {
                if (len > bytes.remaining()) throw RagModelBudget.denied();
                bytes.put(data, off, len);
            }
        });
        try {
            if (!expected.equals(JSON.readTree(bytes.array(), 0, bytes.position()))) throw RagModelBudget.denied();
        } catch (IOException invalid) {
            throw RagModelBudget.denied();
        }
        // 仅保留认证头，重新生成固定正文和协议头；不转发调用方的路由、长度、编码或模型覆盖头。
        var auth = request.getHeaders("Authorization");
        if (auth.length > 1) throw RagModelBudget.denied();
        request.setHeaders(auth);
        request.setEntity(new ByteArrayEntity(JSON.writeValueAsBytes(expected), ContentType.APPLICATION_JSON));
        RagModelBudget.reserve(file);
        return chain.proceed(request, scope);
    }
}
