package com.bkanent.rag.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/** 仅用于千问 2560 维独立测试条件。禁止网关静默回退到数字数组。 */
public final class RagDevBinaryEmbedding {
    private static final int DIMENSION = 2560;
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Input(String purpose, String hash) {}
    private record First(int call, int[] bits) {}
    private final Map<Input, First> first = new HashMap<>();

    record Evidence(String rawSha256, String referenceSha256, int firstCallId,
                    int changedComponents, double maxAbsDelta) {}

    public static JsonNode numbers(JsonNode encoding) {
        if (!encoding.isTextual()) throw invalid();
        byte[] raw = Base64.getDecoder().decode(encoding.textValue());
        if (raw.length != DIMENSION * Float.BYTES) throw invalid();
        var floats = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        var values = JsonNodeFactory.instance.arrayNode(DIMENSION);
        while (floats.hasRemaining()) {
            float value = floats.get();
            if (!Float.isFinite(value)) throw invalid();
            values.add(value);
        }
        // 原客户端继续核对下标、维度和单位范数。不能调整实际返回分量。
        return values;
    }

    Evidence inspect(int callId, String purpose, String requestHash, byte[] payload) {
        try {
            var values = JSON.readTree(payload).required("data").required(0).required("embedding");
            if (!values.isTextual()) throw invalid();
            byte[] raw = values.binaryValue();
            if (raw.length != DIMENSION * Float.BYTES) throw invalid();
            // 独立按字节还原 IEEE 754 位，不复用检索路径解码结果。
            int[] bits = new int[DIMENSION];
            var canonical = ByteBuffer.allocate(raw.length);
            for (int i = 0; i < DIMENSION; i++) {
                int p = i * Float.BYTES;
                bits[i] = (raw[p] & 255) | ((raw[p+1] & 255) << 8)
                        | ((raw[p+2] & 255) << 16) | (raw[p+3] << 24);
                if (!Float.isFinite(Float.intBitsToFloat(bits[i]))) throw invalid();
                canonical.putInt(bits[i]);
            }
            var initial = first.computeIfAbsent(new Input(purpose, requestHash), key -> new First(callId, bits));
            int changed = 0;
            double max = 0;
            for (int i = 0; i < DIMENSION; i++) {
                if (bits[i] != initial.bits()[i]) changed++;
                max = Math.max(max, Math.abs((double) Float.intBitsToFloat(bits[i])
                        - Float.intBitsToFloat(initial.bits()[i])));
            }
            return new Evidence(RagDataset.digest(raw), RagDataset.digest(canonical.array()), initial.call(), changed, max);
        } catch (IOException malformed) {
            throw invalid();
        }
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("千问 2560 维 Base64 向量格式异常");
    }
}
