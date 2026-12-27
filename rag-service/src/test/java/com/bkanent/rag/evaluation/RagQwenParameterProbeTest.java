package com.bkanent.rag.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Collections;

import static com.bkanent.rag.evaluation.RagQwenParameterProbe.*;
import static org.junit.jupiter.api.Assertions.*;

class RagQwenParameterProbeTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void onlyApprovedQuestionAndThreeFormats(@TempDir Path dir) throws Exception {
        var bodies = requests(dir.resolve("input"));
        var order = order();
        assertEquals(60, order.size());
        for (var group : Group.values()) {
            assertEquals(20, Collections.frequency(order, group));
            var body = JSON.readTree(bodies.get(group));
            assertEquals(4, body.size());
            assertEquals(1, body.required("input").size());
            assertEquals(group == Group.A ? "float" : "base64", body.required("encoding_format").textValue());
            assertEquals(group == Group.C ? 2560 : 1024, body.required("dimensions").intValue());
        }
    }

    @Test
    void binaryReplayBindsOriginalBytesToTheVectorWithoutRounding() throws Exception {
        var evidence = new RagDevBinaryEmbedding();
        var buffer = ByteBuffer.allocate(2560 * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 1; i <= 2; i++) {
            buffer.putFloat(0, i == 1 ? 1f : Math.nextDown(1f)).putFloat(4, -0f);
            String encoded = Base64.getEncoder().encodeToString(buffer.array());
            var node = JSON.getNodeFactory().textNode(encoded);
            var decoded = decode(RagDevBinaryEmbedding.numbers(node), 2560);
            assertArrayEquals(decode(node, 2560), decoded);
            byte[] payload = JSON.writeValueAsBytes(java.util.Map.of("data", java.util.List.of(
                    java.util.Map.of("embedding", encoded))));
            var check = evidence.inspect(i, "EMBED_QUERY", "hash", payload);
            assertEquals(RagDataset.digest(buffer.array()), check.rawSha256());
            assertEquals(fingerprint(decoded), check.referenceSha256());
            assertEquals(i-1, check.changedComponents());
            assertEquals(1, check.firstCallId());
        }
        assertThrows(IllegalStateException.class, () -> RagDevBinaryEmbedding.numbers(JSON.createArrayNode()));
        assertThrows(IllegalStateException.class, () -> RagDevBinaryEmbedding.numbers(JSON.getNodeFactory().textNode("AAAA")));
    }

    @Test
    void base64PreservesFloatBitsAndRejectsInvalidLengthAndNorm() {
        for (int dim : new int[]{1024, 2560}) {
            byte[] raw = ByteBuffer.allocate(dim * 4).order(ByteOrder.LITTLE_ENDIAN)
                    .putFloat(-1f).putFloat(-0f).array();
            var encoded = JSON.valueToTree(Base64.getEncoder().encodeToString(raw));
            var vector = decode(encoded, dim);
            assertEquals(-1f, vector[0]);
            assertEquals(-0f, vector[1]);
            assertThrows(IllegalStateException.class, () -> decode(encoded, dim - 1));
            assertThrows(IllegalStateException.class, () -> decode(JSON.valueToTree(new float[dim]), dim));
            assertNotEquals(fingerprint(vector), fingerprint(new float[dim]));
        }
    }
}
