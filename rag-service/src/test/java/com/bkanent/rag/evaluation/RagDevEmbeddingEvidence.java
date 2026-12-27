package com.bkanent.rag.evaluation;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.filter.FilteringParserDelegate;
import com.fasterxml.jackson.core.filter.JsonPointerBasedFilter;
import com.fasterxml.jackson.core.filter.TokenFilter;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** 旁路核验千问单输入向量。只在本窗口内保留首次数组用于计算差异，不向检索或写入返回数值。 */
final class RagDevEmbeddingEvidence {
    private static final JsonFactory JSON = new JsonFactory();
    private static final int DIMENSION = 1024;
    private record Input(String purpose, String requestHash) {}
    private record Sample(int callId, float[] values) {}
    private final Map<Input, Sample> first = new HashMap<>();

    record Evidence(String decimalSha256, String referenceSha256, String directFloatSha256,
                    int firstCallId, int changedComponents, double maxAbsDelta) {}

    Evidence inspect(int callId, String purpose, String requestHash, byte[] payload) {
        var decimals = new StringBuilder();
        float[] reference = new float[DIMENSION];
        float[] direct = new float[DIMENSION];
        // 原客户端已校验响应模型、下标及长度。独立读取数字文本，排除响应 ID、时间和 JSON 排版。
        try (var tokens = new FilteringParserDelegate(JSON.createParser(payload),
                new JsonPointerBasedFilter("/data/0/embedding"), TokenFilter.Inclusion.ONLY_INCLUDE_ALL, false)) {
            if (tokens.nextToken() != JsonToken.START_ARRAY) throw invalid();
            for (int i = 0; i < DIMENSION; i++) {
                if (tokens.nextToken() == null || !tokens.currentToken().isNumeric()) throw invalid();
                String raw = tokens.getText();
                // 区分原始十进制值、原客户端 double 转 float 语义和十进制直接转 float 的舍入差异。
                decimals.append(new BigDecimal(raw).stripTrailingZeros()).append('\n');
                reference[i] = (float) Double.parseDouble(raw);
                direct[i] = Float.parseFloat(raw);
                if (!Float.isFinite(reference[i]) || !Float.isFinite(direct[i])) throw invalid();
            }
            if (tokens.nextToken() != JsonToken.END_ARRAY) throw invalid();
        } catch (IOException | NumberFormatException malformed) {
            throw invalid();
        }
        var initial = first.computeIfAbsent(new Input(purpose, requestHash), key -> new Sample(callId, reference));
        int changed = 0;
        double max = 0;
        for (int i = 0; i < DIMENSION; i++) {
            if (Float.compare(initial.values()[i], reference[i]) != 0) changed++;
            max = Math.max(max, Math.abs((double) initial.values()[i] - reference[i]));
        }
        return new Evidence(RagDataset.digest(decimals.toString().getBytes(StandardCharsets.UTF_8)),
                RagDevModels.vectorDigest(reference), RagDevModels.vectorDigest(direct),
                initial.callId(), changed, max);
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("千问单条向量响应无法独立复核");
    }
}
