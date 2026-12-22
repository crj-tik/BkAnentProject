package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.common.rag.RagFailurePolicy;
import com.bkanent.common.rag.RagSearchMode;
import com.bkanent.common.rag.RagSearchRequest;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.storage.RagSpaceDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.stream.Stream;

/** 召回后的账本复核。只改变读取方式，路内顺序和命中身份保留到融合阶段。 */
final class RagHitVisibility {
    record Routes(List<RecallHit> keywords, List<RecallHit> vectors) { }

    private final BiPredicate<String, RagCandidate> single;
    private final RagIndexService batch;

    RagHitVisibility(BiPredicate<String, RagCandidate> single) {
        this.single = single;
        this.batch = null;
    }

    RagHitVisibility(RagIndexService ledger, String mode) {
        this.single = ledger::visible;
        // 未配置或拼写错误时保留原逐条路径，不能在批读失败后再执行一遍。
        this.batch = "batch-v1".equals(mode) ? ledger : null;
    }

    boolean useBatch(RagSpaceDefinition space, RagSearchRequest request) {
        return batch != null && "listing.knowledge".equals(space.spaceId())
                && space.spaceId().equals(request.spaceId()) && !space.candidateAuthorizationRequired()
                && request.failurePolicy() == RagFailurePolicy.STRICT
                && request.requestedMode() == RagSearchMode.HYBRID_RERANK;
    }

    Routes check(RagSpaceDefinition space, RagSearchRequest request,
                 List<RecallHit> keywords, List<RecallHit> vectors) {
        if (!useBatch(space, request)) {
            return new Routes(authorized(space.spaceId(), keywords), authorized(space.spaceId(), vectors));
        }
        return checkedBatch(space, keywords, vectors, null);
    }

    Routes checkedBatch(RagSpaceDefinition space, List<RecallHit> keywords, List<RecallHit> vectors,
                        Runnable beforeRead) {
        var candidates = Stream.concat(keywords.stream(), vectors.stream()).map(RecallHit::candidate).toList();
        var allowed = beforeRead == null ? batch.visibleBatch(space.spaceId(), candidates)
                : batch.visibleBatch(space.spaceId(), candidates, beforeRead);
        return new Routes(retain(keywords, allowed, 0), retain(vectors, allowed, keywords.size()));
    }

    private List<RecallHit> authorized(String spaceId, List<RecallHit> hits) {
        List<RecallHit> current = new ArrayList<>();
        for (RecallHit hit : hits) {
            if (single.test(spaceId, hit.candidate())) current.add(hit);
        }
        return List.copyOf(current);
    }

    private static List<RecallHit> retain(List<RecallHit> hits, List<Boolean> allowed, int offset) {
        List<RecallHit> current = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            var hit = hits.get(i);
            // 账本已检查候选元数据，再确认融合所用的路内摘要与之相同。
            if (allowed.get(offset + i) && hit.contentHash() != null
                    && hit.contentHash().equals(hit.candidate().metadata().get("contentHash").scalar())) {
                current.add(hit);
            }
        }
        return List.copyOf(current);
    }
}
