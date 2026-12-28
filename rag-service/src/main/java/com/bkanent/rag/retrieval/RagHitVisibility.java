package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagSearchRequest;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.storage.RagSpaceDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.stream.Stream;

/** 召回后的账本复核。只改变读取方式，路内顺序和命中身份保留到融合阶段。 */
final class RagHitVisibility {
    record Routes(List<RecallHit> keywords, List<RecallHit> vectors) { }

    private final BiPredicate<String, RagCandidate> single;
    private final RagIndexService ledger;
    private final RagIndexService batch;

    RagHitVisibility(BiPredicate<String, RagCandidate> single) {
        this.single = single;
        this.ledger = null;
        this.batch = null;
    }

    RagHitVisibility(RagIndexService ledger, String mode) {
        this.single = ledger::visible;
        this.ledger = ledger;
        // 未配置或拼写错误时保留原逐条路径，不能在批读失败后再执行一遍。
        this.batch = "batch-v1".equals(mode) ? ledger : null;
    }

    boolean useBatch(RagSpaceDefinition space, RagSearchRequest request) {
        return batch != null && space.spaceId().equals(request.spaceId())
                && !space.candidateAuthorizationRequired() && RagListingPlan.supports(request);
    }

    Routes check(RagSpaceDefinition space, RagSearchRequest request,
                 List<RecallHit> keywords, List<RecallHit> vectors) {
        return check(space, request, keywords, vectors, true);
    }

    Routes check(RagSpaceDefinition space, RagSearchRequest request,
                 List<RecallHit> keywords, List<RecallHit> vectors, boolean allowBatch) {
        if (ledger != null && space.candidateAuthorizationRequired() && keywords.size() + vectors.size() > 1) {
            var hits = Stream.concat(keywords.stream(), vectors.stream()).map(RecallHit::candidate).toList();
            var allowed = ledger.visibleIndividually(space.spaceId(), hits);
            return new Routes(approved(keywords, allowed, 0), approved(vectors, allowed, keywords.size()));
        }
        if (!allowBatch || !useBatch(space, request)) {
            return new Routes(authorized(space.spaceId(), keywords), authorized(space.spaceId(), vectors));
        }
        return checkedBatch(space, keywords, vectors, null);
    }

    Routes checkedBatch(RagSpaceDefinition space, List<RecallHit> keywords, List<RecallHit> vectors,
                        Runnable beforeRead) {
        return checkedBranches(space, List.of(new Routes(keywords, vectors)), beforeRead).get(0);
    }

    List<Routes> checkedBranches(RagSpaceDefinition space, List<Routes> branches, Runnable beforeRead) {
        var candidates = branches.stream().flatMap(b -> Stream.concat(b.keywords().stream(), b.vectors().stream()))
                .map(RecallHit::candidate).toList();
        var allowed = beforeRead == null ? batch.visibleBatch(space.spaceId(), candidates)
                : batch.visibleBatch(space.spaceId(), candidates, beforeRead);
        if (allowed == null || allowed.size() != candidates.size() || allowed.stream().anyMatch(Objects::isNull)) {
            throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE, "ledgerBatch");
        }
        // 只在账本内部合并读取键。按原下标还原分支，防止同 ID 的旧版借用新版许可。
        int offset = 0;
        var result = new ArrayList<Routes>();
        for (var branch : branches) {
            var keywords = retain(branch.keywords(), allowed, offset);
            offset += branch.keywords().size();
            var vectors = retain(branch.vectors(), allowed, offset);
            offset += branch.vectors().size();
            result.add(new Routes(keywords, vectors));
        }
        return List.copyOf(result);
    }

    private List<RecallHit> authorized(String spaceId, List<RecallHit> hits) {
        List<RecallHit> current = new ArrayList<>();
        for (RecallHit hit : hits) {
            if (single.test(spaceId, hit.candidate())) current.add(hit);
        }
        return List.copyOf(current);
    }

    private static List<RecallHit> approved(List<RecallHit> hits, List<Boolean> allowed, int offset) {
        var current = new ArrayList<RecallHit>();
        for (int i = 0; i < hits.size(); i++) {
            if (allowed.get(offset + i)) current.add(hits.get(i));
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
