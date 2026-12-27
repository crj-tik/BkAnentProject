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
