package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagDataset.Query;
import com.bkanent.rag.evaluation.RagLocalReplay.Rank;
import com.bkanent.rag.evaluation.RagOfflineScore.Hit;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.retrieval.RecallHit;
import com.bkanent.rag.storage.RagSpaceRegistry;

import java.util.*;
import java.util.function.Supplier;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

/** 每次只处理一道题。记录原版实际调用和池顺序，重排输入只作为融合后观察点。 */
final class RagDevCapture {
    record Attempt(RagRecallMode route, long nanos, List<Rank> ranks) { }
    record Sample(List<Attempt> attempts, int visibilityChecks, long visibilityNanos,
                  List<Hit> input, List<Rank> fused, List<Hit> output, List<Rank> reranked,
                  RagDevModels.Totals modelAttempts, RagDevModels.Evidence modelEvidence) { }

    private final RagDevModels models;
    private Path progress;
    private final List<Attempt> attempts = Collections.synchronizedList(new ArrayList<>());
    private RagDevModels.Totals before;
    private int checks;
    private long nanos;
    private List<RagCandidate> input = List.of(), output = List.of();

    RagDevCapture(RagDevModels models) { this.models = models; }

    void recordTo(Path dir) throws IOException {
        progress = Files.createFile(dir.resolve("progress.jsonl"));
    }

    void record(RagBaselineFlow.Trace trace) throws IOException {
        if (progress != null) Files.writeString(progress, RagDataset.JSON.writeValueAsString(trace) + "\n",
                StandardOpenOption.APPEND);
    }

    void begin(String query, String wire) {
        models.checkWindow();
        models.bindRpc(wire);
        models.beginQuery(query);
        attempts.clear();
        input = output = List.of();
        checks = 0;
        nanos = 0;
        before = models.totals();
    }

    private List<RecallHit> route(RagRecallMode route, Supplier<List<RecallHit>> call) {
        long start = System.nanoTime();
        List<RecallHit> hits = List.of();
        try {
            hits = call.get();
            return hits;
        } finally {
            attempts.add(new Attempt(route, System.nanoTime() - start,
                    hits.stream().map(h -> Rank.of(h.candidate())).toList()));
        }
    }

    RagRetrievalService observe(RagSpaceRegistry registry, RagRetrievalService.Recall keyword,
            RagRetrievalService.Recall vector, RagRetrievalService.Rerank rerank, RagIndexService ledger) {
        return new RagRetrievalService(registry,
                (s, q, f, n, t) -> route(RagRecallMode.KEYWORD, () -> keyword.search(s, q, f, n, t)),
                (s, q, f, n, t) -> route(RagRecallMode.VECTOR, () -> vector.search(s, q, f, n, t)),
                (q, candidates, profile) -> {
                    input = List.copyOf(candidates);
                    models.expectRerank(q, input);
                    output = rerank.apply(q, candidates, profile);
                    return output;
                }, (space, candidate) -> {
                    long start = System.nanoTime();
                    try {
                        return ledger.visible(space, candidate);
                    } finally {
                        checks++;
                        nanos += System.nanoTime() - start;
                    }
                }, 8);
    }

    Sample finish(Query query, List<RagCandidate> returned) {
        models.checkWindow();
        var after = models.totals();
        var cost = new RagDevModels.Totals(after.embeddings() - before.embeddings(), after.reranks() - before.reranks());
        // 原版双路重排只在融合池非空时调用模型。拒绝漏采、回填和未观察到的返回。
        if (attempts.stream().map(Attempt::route).distinct().count() != 2 || input.size() != output.size()
                || returned.size() != Math.min(output.size(), query.request().candidateLimit())
                || checks != attempts.stream().mapToInt(a -> a.ranks().size()).sum()) {
            throw new IllegalStateException("开发组调用轨迹不完整");
        }
        for (int i = 0; i < returned.size(); i++) {
            var candidate = returned.get(i);
            if (!Rank.of(candidate).equals(Rank.of(output.get(i)))
                    || !candidate.content().equals(output.get(i).content())) {
                throw new IllegalStateException("重排与返回不符");
            }
        }
        var evidence = models.finishQuery(query.request().query(), !input.isEmpty());
        models.closeRpc();
        return new Sample(List.copyOf(attempts), checks, nanos,
                input.stream().map(c -> RagLocalReplay.evidence(query, c, c)).toList(),
                input.stream().map(Rank::of).toList(),
                output.stream().map(c -> RagLocalReplay.evidence(query, c, c)).toList(),
                output.stream().map(Rank::of).toList(), cost, evidence);
    }
}
