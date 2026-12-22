package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.rag.rerank.BgeRerankService;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.JSON;
import static com.bkanent.rag.evaluation.RagDataset.digest;

/** 每次 HTTP 尝试单独登记。仅保留可关联的状态与摘要，不保存模型正文、向量或任意响应头。 */
final class RagDevCallLog {
    private final Path file;
    private final Clock clock;
    private final ThreadLocal<Call> current = new ThreadLocal<>();
    private final ThreadLocal<Vector> pending = new ThreadLocal<>();
    private volatile boolean broken;
    private int outputs;
    private int searches;
    private int queries;

    record Call(int id, String purpose, String rpc, long started) { }
    record Vector(Call call, String digest) { }

    RagDevCallLog(Path journal, Clock clock) throws IOException {
        file = Files.createFile(journal.resolveSibling(journal.getFileName() + ".jsonl"));
        this.clock = clock;
    }

    boolean broken() { return broken; }

    synchronized void event(Call call, String phase, Map<String, ?> fields) {
        var row = new TreeMap<String, Object>(fields);
        row.put("callId", call.id());
        row.put("phase", phase);
        row.put("at", clock.instant().toString());
        row.put("rpcRequestId", call.rpc());
        try {
            Files.writeString(file, JSON.writeValueAsString(row) + "\n",
                    StandardOpenOption.APPEND, StandardOpenOption.SYNC);
        } catch (IOException failure) {
            broken = true;
            throw new IllegalStateException("调用证据未落盘");
        }
    }

    ClientHttpResponse exchange(int id, String purpose, String model, String rpc, HttpRequest request,
                                byte[] bytes, ClientHttpRequestExecution execution) throws IOException {
        var call = new Call(id, purpose, rpc, System.nanoTime());
        event(call, "REQUEST", Map.of("purpose", purpose, "model", model,
                "requestSha256", digest(bytes), "requestBytes", bytes.length));
        current.remove();
        if ("EMBED_QUERY".equals(purpose)) pending.remove();
        ClientHttpResponse response = null;
        long start = System.nanoTime();
        try {
            response = execution.execute(request, bytes);
            int status = response.getStatusCode().value();
            var data = new TreeMap<String, Object>();
            data.put("httpStatus", status);
            data.put("nanos", System.nanoTime() - start);
            String trace = response.getHeaders().getFirst("x-siliconcloud-trace-id");
            // 只接收标准十六进制追踪号，不透传未受信的头值。
            if (trace != null && trace.matches("(?i)[0-9a-f]{32}|[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                data.put("providerTraceId", trace);
            } else if (trace != null && !trace.isBlank()) {
                data.put("providerTraceSha256", digest(trace.getBytes(StandardCharsets.UTF_8)));
            }
            event(call, "HTTP", data);
            if (status >= 200 && status < 300) current.set(call);
            return response;
        } catch (IOException | RuntimeException failure) {
            if (response != null) response.close();
            if (!broken) event(call, "TRANSPORT_ERROR", Map.of("nanos", System.nanoTime() - start));
            throw failure;
        }
    }

    // 原版客户端同步解析，取本次 HTTP 返回所在线程的编号。解析失败也要有结尾，不能借用下一次结果。
    void failed() {
        Call call = current.get();
        current.remove();
        if (call != null) event(call, "OUTPUT_ERROR", Map.of("nanos", System.nanoTime() - call.started()));
    }

    private synchronized Call output(boolean embedding, String hash, int size) {
        Call call = current.get();
        current.remove();
        if (call == null || embedding != call.purpose().startsWith("EMBED")) {
            broken = true;
            throw new IllegalStateException("模型响应缺少对应请求");
        }
        event(call, "OUTPUT", Map.of(embedding ? "vectorSha256" : "scoresSha256", hash, "size", size,
                "nanos", System.nanoTime() - call.started()));
        outputs++;
        if ("EMBED_QUERY".equals(call.purpose())) queries++;
        return call;
    }

    String vector(float[] vector) {
        String hash = RagDevModels.vectorDigest(vector);
        Call call = output(true, hash, vector.length);
        if ("EMBED_QUERY".equals(call.purpose())) pending.set(new Vector(call, hash));
        return hash;
    }

    Vector takeVector() {
        var vector = pending.get();
        pending.remove();
        if (vector == null) {
            broken = true;
            throw new IllegalStateException("Milvus 查询缺少本次向量");
        }
        return vector;
    }

    synchronized void searched() { searches++; }

    synchronized boolean complete(int attempts) {
        return !broken && outputs == attempts && searches == queries;
    }

    static Object proxy(Object target, MethodInterceptor advice) {
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(advice);
        return factory.getProxy();
    }

    // 按输入下标而非得分顺序摘要，避免同分返回次序、JSON 格式和平台追踪号影响比较。
    Object reranker(BgeRerankService target) {
        return proxy(target, invocation -> {
            if (!invocation.getMethod().getName().equals("rerank")) return invocation.proceed();
            var input = (List<?>) invocation.getArguments()[1];
            if (input.isEmpty()) return invocation.proceed();
            try {
                var result = (List<?>) invocation.proceed();
                var scores = new HashMap<String, Double>();
                for (Object item : result) {
                    var c = (RagCandidate) item;
                    scores.put(c.documentId(), c.rawRerankScore());
                }
                var bytes = ByteBuffer.allocate(input.size() * Double.BYTES);
                for (Object item : input) bytes.putDouble(scores.get(((RagCandidate) item).documentId()));
                output(false, digest(bytes.array()), input.size());
                return result;
            } catch (Throwable failure) {
                failed();
                throw failure;
            }
        });
    }
}
