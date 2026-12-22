package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagBaselineFlow.*;
import com.bkanent.rag.evaluation.RagDataset.Query;
import com.bkanent.rag.evaluation.RagOfflineScore.*;
import com.bkanent.rag.index.*;
import com.bkanent.rag.retrieval.RagRetrievalService;
import com.bkanent.rag.storage.RagSpaceRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.JSON;
import static com.bkanent.rag.evaluation.RagDataset.SPACE;
import static com.bkanent.rag.evaluation.RagDataset.write;

/** 只在独占且初始为空的 DEV 空间执行。写入、异常夹具、两种授权的质量回放共用一次窗口。 */
final class RagDevRun {
    private final Path data;
    private final Path output;
    private final RagDevModels models;
    private final RagSpaceRegistry registry;
    private final RagIndexService ledger;
    private final Stores stores;
    private final RagDevCaller caller = new RagDevCaller();

    RagDevRun(Path data, Path output, RagDevModels models, RagSpaceRegistry registry,
              RagIndexService ledger, Stores stores) {
        this.data = data;
        this.output = output;
        this.models = models;
        this.registry = registry;
        this.ledger = ledger;
        this.stores = stores;
    }

    private static void check(boolean ok) {
        if (!ok) throw new IllegalStateException("开发基线与执行条件不符");
    }

    // 单路滞后仅作用于指定的五次二版写入。拒绝必须发生在 Milvus 删除旧向量之前。
    private record LagSink(IndexSink vector, Set<String> documents) implements IndexSink {
        @Override public Backend backend() { return Backend.VECTOR; }
        @Override public Optional<StoredRevision> inspect(String space, String id) { return vector.inspect(space, id); }
        @Override public void delete(IndexDocument doc) { vector.delete(doc); }
        @Override public void upsert(IndexDocument doc) {
            if (SPACE.equals(doc.spaceId()) && doc.revision() == 2 && documents.contains(doc.documentId())) {
                throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            vector.upsert(doc);
        }
    }

    void load(JdbcRagIndexRepository repo, IndexSink keyword, IndexSink vector) throws IOException {
        var client = caller.client(registry, ledger, null, false, 7);
        var flow = new RagBaselineFlow(data, client, stores);
        Set<String> lag = new HashSet<>();
        for (var home : JSON.readValue(data.resolve("dev/listings.json").toFile(), RagDataset.Listing[].class)) {
            if (home.state().equals("LAG")) lag.add(home.documentId());
        }
        check(lag.size() == 5);
        try (var worker = new RagIndexWorker(repo, List.of(keyword, new LagSink(vector, lag)))) {
            for (var step : List.of(Step.SEED, Step.TOMBSTONES, Step.LAG, Step.STALE)) {
                int accepted = flow.submit(step, models::checkWindow, id -> {
                    worker.apply(SPACE, id);
                    var status = client.status(id);
                    // 真实写入异常不能冒充受控滞后。遇到非预期状态立即停止本批。
                    if (step == Step.LAG) {
                        check(status.state() == RagIndexState.RETRY_PENDING && status.keyword().appliedRevision() == 2
                                && status.vector().errorCode() == RagErrorCode.DEPENDENCY_UNAVAILABLE);
                    } else {
                        if (status.state() != RagIndexState.APPLIED) {
                            System.out.println("T05 INDEX " + step + " " + status.state()
                                    + " keyword=" + status.keyword().errorCode() + " vector=" + status.vector().errorCode());
                        }
                        check(status.state() == RagIndexState.APPLIED);
                    }
                });
                check(accepted == (step == Step.SEED ? 120 : step == Step.TOMBSTONES ? 10 : 5));
                write(output.resolve(step + ".json"), Map.of("accepted", accepted, "models", models.totals()));
                if (step != Step.STALE) stores.awaitRefresh();
            }
        }
        var verified = flow.inspect(Step.VERIFY);
        check(verified.equals(new Watermark(120, 110, 110, 100, 10, 5, 5)));
        write(output.resolve("loaded.json"), verified);
    }

    static Run stage(Result result, Stage stage) {
        var run = result.run();
        if (stage == Stage.RETURN) return run;
        if (stage != Stage.RECALL && stage != Stage.RERANK) throw new IllegalArgumentException("未实测领域回查");
        var outcomes = result.traces().stream().map(t -> new Outcome(t.requestId(), t.error(),
                stage == Stage.RECALL ? t.observed().input() : t.observed().output(), null)).toList();
        return new Run(run.runId(), run.sourceSha(), run.dataset(), run.conditions(), run.strategy(), stage, run.k(), outcomes);
    }

    void replay(boolean versioned, RagRetrievalService service, RagDevCapture capture, String conditions)
            throws IOException {
        var mode = versioned ? "versioned" : "legacy";
        var client = caller.client(registry, ledger, service, versioned, 7);
        var flow = new RagBaselineFlow(data, client, stores);
        var scorer = new RagOfflineScore(data);
        Map<Stage, Run> first = new EnumMap<>(Stage.class);
        for (int i = 1; i <= 2; i++) {
            var dir = Files.createDirectory(output.resolve(mode + "-" + i));
            capture.recordTo(dir);
            var result = flow.replay("RAG-T05-001-" + UUID.randomUUID(), conditions, mode, capture);
            write(dir.resolve("traces.json"), result.traces());
            write(dir.resolve("watermarks.json"), List.of(result.before(), result.after()));
            boolean valid = result.before().equals(result.after()) && result.traces().size() == 120;
            for (Stage stage : List.of(Stage.RECALL, Stage.RERANK, Stage.RETURN)) {
                var run = stage(result, stage);
                write(dir.resolve(stage + ".json"), run);
                var score = scorer.report(run);
                write(dir.resolve(stage + "-score.json"), score);
                var all = score.groups().get("all");
                valid &= all.failed() == 0 && all.violations() == 0 && all.answerable() == 80;
                if (i == 1) first.put(stage, run);
                else {
                    var repeat = scorer.repeat(first.get(stage), run);
                    write(output.resolve(mode + "-" + stage + "-repeat.json"), repeat);
                    valid &= repeat.differences().isEmpty();
                }
            }
            check(valid);
        }
        compatibility(client, versioned, mode);
    }

    private void compatibility(RagBaselineClient client, boolean versioned, String mode) throws IOException {
        var q = Arrays.stream(JSON.readValue(data.resolve("dev/queries.json").toFile(), Query[].class))
                .map(Query::request).filter(r -> r.requestId().equals("dev-same-11")).findFirst().orElseThrow();
        Map<String, Object> evidence = new TreeMap<>();
        for (var scenario : JSON.readValue(data.resolve("dev/compatibility.json").toFile(), RagDataset.Scenario[].class)) {
            if (!scenario.category().equals("mode") || !scenario.key().endsWith("-" + versioned)) continue;
            String[] key = scenario.key().split("-");
            var requested = RagSearchMode.valueOf(key[0]);
            boolean ranked = key[0].endsWith("_RERANK");
            boolean keyword = !key[0].startsWith("VECTOR"), vector = !key[0].startsWith("KEYWORD");
            var recall = new RagRecallOptions(keyword && vector, keyword && vector ? null
                    : keyword ? RagRecallMode.KEYWORD : RagRecallMode.VECTOR, keyword ? 100 : null, vector ? 100 : null);
            var request = new RagSearchRequest(1, UUID.randomUUID().toString(), SPACE, q.query(), q.filters(), recall,
                    q.fusion(), ranked, ranked ? 100 : null, 5, RagFailurePolicy.valueOf(key[1])).normalized();
            models.checkWindow();
            models.bindRpc(request.requestId());
            var response = client.search(request);
            models.closeRpc();
            check(request.requestId().equals(response.requestId()) && response.requestedMode() == requested
                    && response.effectiveMode() == requested && !response.degraded() && response.failedStages().isEmpty()
                    && !response.candidates().isEmpty() && response.candidates().size() <= 5);
            var kind = ranked ? RagScoreKind.SEMANTIC_NORMALIZED
                    : keyword && vector ? RagScoreKind.RANK_FUSION : RagScoreKind.RANK_SINGLE;
            for (var c : response.candidates()) {
                check(c.scoreKind() == kind && (ranked ? RagBaselineFlow.SCORE : "rrf-v1").equals(c.scoringVersion())
                        && c.fusionScore() != null && ranked == (c.rawRerankScore() != null)
                        && (!keyword || vector || c.keywordScore() != null && c.vectorScore() == null)
                        && (!vector || keyword || c.vectorScore() != null && c.keywordScore() == null));
            }
            evidence.put(scenario.key(), Map.of("rpcRequestId", request.requestId(), "stages", response.stageStats(),
                    "ranks", response.candidates().stream().map(RagLocalReplay.Rank::of).toList()));
        }
        check(evidence.size() == 12);
        write(output.resolve(mode + "-modes.json"), evidence);
    }
}
