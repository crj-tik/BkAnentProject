package com.bkanent.rag.evaluation;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertThrows;

class RagDevOutputGuardTest {
    @ParameterizedTest
    @ValueSource(strings = {"EMBED_QUERY", "EMBED_DOCUMENT", "RERANK_QUERY", "EMBED_PROBE", "RERANK_PROBE"})
    void firstNumericDifferenceStopsTheWholeWindow(String purpose) {
        var guard = new RagDevOutputGuard();
        guard.check(1, purpose, "a", "first");
        guard.check(2, purpose, "b", "other");
        guard.check(3, "another-purpose", "a", "other");
        guard.check(4, purpose, "a", "first");
        assertThrows(IllegalStateException.class, () -> guard.check(5, purpose, "a", "changed"));
        assertThrows(IllegalStateException.class, () -> guard.check(6, purpose, "a", "first"));
        new RagDevOutputGuard().check(1, purpose, "a", "changed");
    }
}
