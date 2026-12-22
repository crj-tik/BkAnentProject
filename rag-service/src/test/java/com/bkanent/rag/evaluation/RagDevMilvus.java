package com.bkanent.rag.evaluation;

import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.SearchResults;
import io.milvus.param.R;
import io.milvus.param.dml.SearchParam;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.bkanent.rag.evaluation.RagDataset.digest;

/** 观察原版 Spring AI 调用的 SDK search 边界，不另发查询或改变一致性设置。 */
final class RagDevMilvus {
    private RagDevMilvus() { }

    static Object observe(MilvusServiceClient target, RagDevCallLog log) {
        return RagDevCallLog.proxy(target, invocation -> {
            if (!invocation.getMethod().getName().equals("search")
                    || !(invocation.getArguments()[0] instanceof SearchParam search)) return invocation.proceed();
            var vector = log.takeVector();
            var params = parameters(search);
            log.event(vector.call(), "MILVUS_REQUEST", params);
            // 必须核实 SDK 最终收到的向量，不能根据题号或最近一次调用猜测。
            if (!vector.digest().equals(params.get("vectorSha256"))) {
                log.event(vector.call(), "MILVUS_MISMATCH", Map.of());
                throw new IllegalStateException("模型输出与检索向量不符");
            }
            long start = System.nanoTime();
            R<?> result;
            try {
                result = (R<?>) invocation.proceed();
            } catch (Throwable failure) {
                log.event(vector.call(), "MILVUS_ERROR", Map.of("nanos", System.nanoTime() - start));
                throw failure;
            }
            var fields = result(result, System.nanoTime() - start);
            log.event(vector.call(), "MILVUS_RESULT", fields);
            if (Boolean.TRUE.equals(fields.get("success"))) log.searched();
            return result;
        });
    }

    private static Map<String, Object> parameters(SearchParam param) {
        var args = new TreeMap<String, Object>();
        args.put("database", param.getDatabaseName());
        args.put("collection", param.getCollectionName());
        args.put("field", param.getVectorFieldName());
        args.put("topK", param.getTopK());
        args.put("metric", param.getMetricType());
        args.put("consistency", param.getConsistencyLevel());
        args.put("ignoreGrowing", param.isIgnoreGrowing());
        args.put("roundDecimal", param.getRoundDecimal());
        args.put("guaranteeTimestamp", param.getGuaranteeTimestamp());
        args.put("travelTimestamp", param.getTravelTimestamp());
        args.put("paramsSha256", hash(param.getParams()));
        args.put("filterSha256", hash(param.getExpr()));
        if (param.getVectors().size() != 1 || !(param.getVectors().get(0) instanceof List<?> values)
                || values.size() != 1024) throw new IllegalStateException("Milvus 查询向量形状异常");
        var floats = new float[values.size()];
        for (int i = 0; i < values.size(); i++) floats[i] = (Float) values.get(i);
        args.put("vectorSha256", RagDevModels.vectorDigest(floats));
        return args;
    }

    private static String hash(String value) {
        return value == null ? null : digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> result(R<?> result, long nanos) {
        var row = new TreeMap<String, Object>();
        row.put("nanos", nanos);
        row.put("sdkStatus", result == null ? null : result.getStatus());
        row.put("success", false);
        if (result == null || !(result.getData() instanceof SearchResults data)) return row;
        row.put("serverCode", data.hasStatus() ? data.getStatus().getCode() : null);
        row.put("errorCode", data.hasStatus() ? data.getStatus().getErrorCodeValue() : null);
        if (!data.hasResults()) return row;
        var hits = data.getResults();
        row.put("success", Integer.valueOf(0).equals(result.getStatus()) && result.getException() == null
                && data.getStatus().getCode() == 0 && data.getStatus().getErrorCodeValue() == 0);
        row.put("hits", hits.getScoresCount());
        row.put("numQueries", hits.getNumQueries());
        row.put("idsSha256", digest(hits.getIds().toByteArray()));
        var scores = ByteBuffer.allocate(hits.getScoresCount() * Float.BYTES);
        hits.getScoresList().forEach(scores::putFloat);
        row.put("scoresSha256", digest(scores.array()));
        return row;
    }
}
