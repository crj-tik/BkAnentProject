package com.bkanent.rag.rerank;

import com.bkanent.common.rag.*;
import java.util.*;

/** Both protocols must return every input exactly once, including low scoring documents. */
public final class RerankValidator {
    private static final Comparator<RagCandidate> ORDER = Comparator.comparing(RagCandidate::relevanceScore)
            .reversed().thenComparing(RagCandidate::documentId);

    public record RankedIndex(Integer index, Double score) { }

    public List<RagCandidate> apply(List<RagCandidate> candidates, List<RankedIndex> results,
                                    RerankProfile profile) {
        if (results == null || results.size() != candidates.size()) protocolError();
        Set<Integer> seen = new HashSet<>();
        List<RagCandidate> ranked = new ArrayList<>();
        for (RankedIndex result : results) {
            if (result == null || result.index() == null || result.index() < 0
                    || result.index() >= candidates.size() || !seen.add(result.index())
                    || result.score() == null || !Double.isFinite(result.score())) protocolError();
            ranked.add(scored(candidates.get(result.index()), result.score(), profile));
        }
        return ranked.stream().sorted(ORDER).toList();
    }

    private static RagCandidate scored(RagCandidate c, double raw, RerankProfile profile) {
        return new RagCandidate(c.documentId(), c.sourceType(), c.sourceId(), c.content(),
                c.projectionVersion(), c.schemaVersion(), c.sources(), c.keywordScore(), c.vectorScore(),
                c.fusionScore(), raw, profile.normalize(raw), RagScoreKind.SEMANTIC_NORMALIZED,
                profile.scoringVersion(), c.metadata());
    }

    /** 截断前复核整个融合池。适配器只能赋语义分和排序，不得替换已过账本的候选或改写路别原分。 */
    public static List<RagCandidate> verifyRanking(List<RagCandidate> pool, List<RagCandidate> ranked,
                                                   RerankProfile profile) {
        if (ranked == null || ranked.size() != pool.size()) protocolError();
        var pending = new HashMap<String, RagCandidate>();
        for (var candidate : pool) pending.put(candidate.documentId(), candidate);
        RagCandidate previous = null;
        var verified = new ArrayList<RagCandidate>(pool.size());
        for (var result : ranked) {
            if (result == null || result.rawRerankScore() == null) protocolError();
            var original = pending.remove(result.documentId());
            if (original == null || !result.equals(scored(original, result.rawRerankScore(), profile))
                    || previous != null && ORDER.compare(previous, result) > 0) protocolError();
            verified.add(result);
            previous = result;
        }
        if (!pending.isEmpty()) protocolError();
        return List.copyOf(verified);
    }

    private static void protocolError() { throw new RagException(RagErrorCode.RERANK_PROTOCOL_ERROR); }
}
