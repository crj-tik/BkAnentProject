package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagRecallMode;
import com.bkanent.common.rag.RagStage;
import com.bkanent.common.rag.RagStageStats;
import com.bkanent.rag.retrieval.RagHitVisibility.Routes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 仅本请求持有各批原始命中，补检后的账本检查要从头逐命中执行。 */
final class RagListingRound {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RagListingRound.class);
    private final RagListingPlan plan;
    private final List<Routes> raw = new ArrayList<>();
    private long keywordMillis;
    private long vectorMillis;

    record Change(int retained, int removed, int added) { }

    record Pool(Routes routes, List<RagCandidate> unique, RagListingEvidence.Assessment evidence) {
        Set<String> documentIds() {
            return unique.stream().map(RagCandidate::documentId).collect(Collectors.toUnmodifiableSet());
        }

        Change changeFrom(Pool initial) {
            // 按版本计数，以免同 ID 的新修订掩盖旧正文已经退出重排池。
            var previous = initial.unique().stream().collect(
                    Collectors.toMap(RagCandidate::documentId, RagCandidate::projectionVersion));
            int retained = 0;
            for (var doc : unique) {
                if (Long.valueOf(doc.projectionVersion()).equals(previous.get(doc.documentId()))) retained++;
            }
            return new Change(retained, previous.size() - retained, unique.size() - retained);
        }

        @Override public String toString() { return "Pool[count=" + unique.size() + "]"; }
    }

    RagListingRound(RagListingPlan plan) { this.plan = plan; }

    static List<RecallHit> capture(List<RecallHit> hits, RagRecallMode route) {
        // 适配器返回时固定名次流。融合按路投票，缺原分或路别错配不能靠所在列表补造来源。
        if (hits == null) throw new RagException(RagErrorCode.INDEX_CONFLICT);
        var source = List.of(route);
        for (var hit : hits) {
            var candidate = hit == null ? null : hit.candidate();
            if (candidate == null || !candidate.sources().equals(source)) {
                throw new RagException(RagErrorCode.INDEX_CONFLICT);
            }
            boolean keywordOnly = candidate.keywordScore() != null && candidate.vectorScore() == null;
            boolean vectorOnly = candidate.vectorScore() != null && candidate.keywordScore() == null;
            if (route == RagRecallMode.KEYWORD ? !keywordOnly : !vectorOnly) {
                throw new RagException(RagErrorCode.INDEX_CONFLICT);
            }
        }
        return List.copyOf(hits);
    }

    void add(RagListingDispatcher.Recall pair) {
        raw.add(new Routes(pair.keywords().value(), pair.vectors().value()));
        keywordMillis += pair.keywords().millis();
        vectorMillis += pair.vectors().millis();
    }

    List<Routes> raw() { return List.copyOf(raw); }

    Pool review(List<Routes> checked, int supplementStream) {
        if (LOG.isDebugEnabled()) {
            for (int i = 0; i < checked.size(); i++) {
                boolean extra = i == plan.branches().size();
                LOG.debug("listingBranch={} supplement={} keywordLimit={} vectorLimit={} rawK={} rawV={} allowedK={} allowedV={}",
                        extra ? supplementStream : i, extra,
                        extra ? plan.keywordReserve() : plan.branches().get(i).keywords(),
                        extra ? plan.vectorReserve() : plan.branches().get(i).vectors(),
                        raw.get(i).keywords().size(), raw.get(i).vectors().size(),
                        checked.get(i).keywords().size(), checked.get(i).vectors().size());
            }
        }
        if (!plan.expanded()) return new Pool(checked.get(0), List.of(), null);
        var streams = new ArrayList<>(checked);
        if (supplementStream >= 0) {
            // 补检延续对应的名次流，不另开一票，也不抢其他因素的轮转位置。
            var extra = streams.remove(streams.size() - 1);
            var source = streams.get(supplementStream);
            streams.set(supplementStream, new Routes(append(source.keywords(), extra.keywords()),
                    append(source.vectors(), extra.vectors())));
        }
        var merged = RagListingMerge.merge(streams);
        var unique = new LinkedHashMap<String, RecallHit>();
        Stream.concat(merged.keywords().stream(), merged.vectors().stream()).forEach(hit -> {
            var previous = unique.putIfAbsent(hit.candidate().documentId(), hit);
            if (previous != null) RrfFusion.requireCompatible(previous, hit);
        });
        var docs = unique.values().stream().map(RecallHit::candidate).toList();
        return new Pool(merged, docs, RagListingEvidence.assess(plan.intent(), docs));
    }

    void recordStats(Pool pool, List<RagStageStats> stats) {
        stats.add(new RagStageStats(RagStage.KEYWORD, pool.routes().keywords().size(), keywordMillis));
        stats.add(new RagStageStats(RagStage.VECTOR, pool.routes().vectors().size(), vectorMillis));
    }

    private static List<RecallHit> append(List<RecallHit> first, List<RecallHit> extra) {
        return Stream.concat(first.stream(), extra.stream()).toList();
    }
}
