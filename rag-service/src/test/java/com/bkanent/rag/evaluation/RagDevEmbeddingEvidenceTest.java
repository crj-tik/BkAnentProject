package com.bkanent.rag.evaluation;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class RagDevEmbeddingEvidenceTest {
    private static byte[] payload(String id, String first, int rest) {
        return ("{\"id\":\"" + id + "\",\"data\":[{\"index\":0,\"embedding\":[" + first
                + ",0".repeat(rest) + "]}]}").getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void compareOnlyIdenticalRequestsAndExcludeIdsAndNumberFormatting() {
        var session = new RagDevEmbeddingEvidence();
        var a = session.inspect(1, "EMBED_QUERY", "a", payload("one", "1.0", 1023));
        var b = session.inspect(2, "EMBED_QUERY", "a", payload("two", "1e0", 1023));
        assertEquals(a, b);
        assertEquals(a.referenceSha256(), a.directFloatSha256());
        var other = session.inspect(3, "EMBED_QUERY", "b", payload("three", "0.5", 1023));
        assertEquals(3, other.firstCallId());
        var c = session.inspect(4, "EMBED_QUERY", "a", payload("four", "1.00000011920928955078125", 1023));
        assertEquals(1, c.firstCallId());
        assertEquals(1, c.changedComponents());
        assertEquals(Math.ulp(1.0f), c.maxAbsDelta());
        assertNotEquals(a.decimalSha256(), c.decimalSha256());
        assertNotEquals(a.referenceSha256(), c.referenceSha256());
    }

    @Test
    void distinguishDoubleRoundingFromProviderOutputAndRejectBadDimensions() {
        var session = new RagDevEmbeddingEvidence();
        var mid = session.inspect(1, "EMBED_QUERY", "a", payload("one", "1.0000000596046447753906250001", 1023));
        assertNotEquals(mid.directFloatSha256(), mid.referenceSha256());
        float[] expected = new float[1024];
        expected[0] = 1;
        assertEquals(RagDevModels.vectorDigest(expected), mid.referenceSha256());
        for (int count : new int[]{1022, 1024}) {
            assertThrows(IllegalStateException.class, () -> session.inspect(2, "EMBED_QUERY", "a",
                    payload("bad", "1", count)));
        }
        assertThrows(IllegalStateException.class, () -> session.inspect(3, "EMBED_QUERY", "a",
                payload("bad", "\"1\"", 1023)));
    }
}
