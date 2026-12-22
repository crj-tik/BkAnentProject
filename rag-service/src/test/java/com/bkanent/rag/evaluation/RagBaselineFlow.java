package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagDataset.Listing;
import com.bkanent.rag.evaluation.RagDataset.Query;
import com.bkanent.rag.evaluation.RagDataset.Revision;
import com.bkanent.rag.evaluation.RagOfflineScore.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;

/** T05 单次执行。以分开的批次提交，下一批开始前重新读取三方实际水位。 */
final class RagBaselineFlow {
    static final String BASE = "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8";
    static final String EXECUTION = "b358467ed45cae703b7a703425f9f874deceaca0c42285205d1248fc0bd2b250";
    static final String SCORE = "siliconflow-bge-reranker-v2-m3-relevance-v1";

    enum Step { SEED, TOMBSTONES, LAG, STALE, VERIFY, RETURN }
    record Stored(long revision, String hash) { }
    interface Stores {
        Map<String, Stored> read(RagRecallMode route) throws IOException;
        default void awaitRefresh() throws IOException { }
    }
    record Watermark(int documents, int keywords, int vectors, int applied, int tombstones, int lag, int stale) { }
    record Trace(String requestId, String rpcRequestId, long elapsedNanos, RagErrorCode error,
                 RagSearchMode requested, RagSearchMode effective, String strategy,
                 List<RagStageStats> stages, List<RagLocalReplay.Rank> ranks, RagDevCapture.Sample observed) { }
    record Result(Run run, List<Trace> traces, Watermark before, Watermark after) { }

    private final List<Listing> homes;
    private final List<Query> queries;
    private final Map<String, Listing> byId = new HashMap<>();
    private final RagBaselineClient client;
    private final Stores stores;
    private final String manifest;

    RagBaselineFlow(Path root, RagBaselineClient client, Stores stores) throws IOException {
        audit(root);
        this.client = client;
        this.stores = stores;
        Path dev = root.resolve("dev");
        manifest = digest(dev.resolve("manifest.json"));
        homes = List.of(JSON.readValue(dev.resolve("listings.json").toFile(), Listing[].class));
        queries = List.of(JSON.readValue(dev.resolve("queries.json").toFile(), Query[].class));
        for (Listing home : homes) byId.put(home.documentId(), home);
    }

    static void audit(Path root) throws IOException {
        new RagDatasetAudit().audit(root, "dev");
        require(EXECUTION.equals(digest(root.resolve("execution.json"))), "开发组运行映射不符");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static int target(Listing home, Step step) {
        return switch (home.state()) {
            case "WITHDRAWN", "DELETED" -> step.ordinal() >= Step.LAG.ordinal() ? 2 : 1;
            case "LAG" -> step.ordinal() >= Step.STALE.ordinal() ? 2 : 1;
            case "STALE" -> step == Step.VERIFY || step == Step.RETURN ? 2 : 1;
            default -> 1;
        };
    }

    private static void expected(Map<String, Stored> rows, Listing home, int version) {
        Revision revision = home.history().get(version - 1);
        if (revision.document() != null) rows.put(home.documentId(), new Stored(version, revision.contentHash()));
    }

    Watermark inspect(Step step) throws IOException {
        return inspect(step, new HashMap<>());
    }

    private Watermark inspect(Step step, Map<String, Stored> verified) throws IOException {
        Map<String, Stored> keywords = new HashMap<>(), vectors = new HashMap<>();
        int applied = 0, deleted = 0, lag = 0, stale = 0;
        for (Listing home : homes) {
            var status = client.status(home.documentId());
            if (step == Step.SEED) {
                require(status == null, "初始账本已有同名房源");
                continue;
            }
            int version = target(home, step);
            Revision revision = home.history().get(version - 1);
            require(status != null && status.latestAcceptedRevision() == version && status.revision() == version
                    && revision.eventId().equals(status.eventId()) && revision.contentHash().equals(status.contentHash())
                    && status.tombstone() == (revision.document() == null), "账本事件、版本或摘要不符");
            long k = status.keyword().appliedRevision(), v = status.vector().appliedRevision();
            if (version == 2 && "STALE".equals(home.state())) {
                require(status.state() == RagIndexState.ACCEPTED && k == 1 && v == 1, "旧修订现场未保持");
                stale++;
            } else if (version == 2 && "LAG".equals(home.state())) {
                // 原版写入失败会清零确认值。物理向量仍须独立读到修订 1，不能用确认值代替。
                require(status.state() == RagIndexState.RETRY_PENDING && k == 2 && v == 0
                        && status.keyword().errorCode() == null && status.vector().errorCode() != null,
                        "单路滞后没有真实的失败及确认记录");
                lag++;
            } else {
                require(status.state() == RagIndexState.APPLIED && k == version && v == version
                        && status.errorCode() == null && status.keyword().errorCode() == null
                        && status.vector().errorCode() == null, "双路尚未应用完成");
                if (status.tombstone()) deleted++;
                else applied++;
            }
            expected(keywords, home, Math.min(version, home.esRevision()));
            expected(vectors, home, Math.min(version, home.vectorRevision()));
        }
        var actual = stores.read(RagRecallMode.KEYWORD);
        require(keywords.equals(actual), "关键词物理水位不符");
        require(vectors.equals(stores.read(RagRecallMode.VECTOR)), "向量物理水位不符");
        verified.putAll(actual);
        return new Watermark(step == Step.SEED ? 0 : homes.size(), keywords.size(), vectors.size(),
                applied, deleted, lag, stale);
    }

    int submit(Step step) throws IOException {
        return submit(step, () -> {}, ignored -> {});
    }

    int submit(Step step, Runnable check, java.util.function.Consumer<String> apply) throws IOException {
        if (step == Step.VERIFY || step == Step.RETURN) throw new IllegalArgumentException("只读步骤");
        // 先检查整批。超时和冲突后不重试、不自动回滚、不覆盖已有现场。
        inspect(step);
        int submitted = 0;
        for (Listing home : homes) {
            boolean selected = switch (step) {
                case SEED -> true;
                case TOMBSTONES -> Set.of("WITHDRAWN", "DELETED").contains(home.state());
                case LAG, STALE -> step.name().equals(home.state());
                default -> false;
            };
            if (selected) {
                check.run();
                client.submit(home, step == Step.SEED ? 1 : 2);
                if (step != Step.STALE) apply.accept(home.documentId());
                submitted++;
            }
        }
        return submitted;
    }

    private Hit evidence(Query query, RagCandidate candidate, Stored actual) {
        var home = byId.get(candidate.documentId());
        require(home != null && home.state().equals("VISIBLE") && actual != null
                && actual.revision == candidate.projectionVersion() && "1".equals(candidate.schemaVersion()),
                "候选越权或版本异常");
        var document = home.history().get(Math.toIntExact(actual.revision) - 1).document();
        require(document.content().equals(candidate.content()) && document.sourceId().equals(candidate.sourceId())
                && document.sourceType().equals(candidate.sourceType()) && !candidate.metadata().containsKey("contentHash")
                && RagDatasetAudit.matches(document, query.request().filters()), "候选来源、内容或硬过滤不符");
        require(candidate.scoreKind() == RagScoreKind.SEMANTIC_NORMALIZED && SCORE.equals(candidate.scoringVersion())
                && candidate.rawRerankScore() != null && candidate.relevanceScore() != null
                && candidate.fusionScore() != null, "语义评分或版本缺失");
        Set<String> retained = new TreeSet<>();
        for (var fact : query.facts()) {
            if (!"SUPPORT".equals(fact.verdict()) || fact.value() == null) continue;
            if (fact.object().startsWith("listing:") && !candidate.documentId().equals(fact.object())) continue;
            if (RagLocalReplay.supports(candidate.content(), fact)) retained.add(fact.factor());
        }
        return new Hit(candidate.documentId(), Math.toIntExact(actual.revision), actual.hash, retained);
    }

    Result replay(String runId, String conditions, String mode) throws IOException {
        return replay(runId, conditions, mode, null);
    }

    Result replay(String runId, String conditions, String mode, RagDevCapture capture) throws IOException {
        Map<String, Stored> observed = new HashMap<>();
        Watermark before = inspect(Step.RETURN, observed);
        List<Outcome> outcomes = new ArrayList<>();
        List<Trace> traces = new ArrayList<>();
        // 公开候选不返回内部哈希，采用本轮核实的实际索引摘要，不用预期标签回填。
        for (Query query : queries) {
            var q = query.request();
            String wire = UUID.randomUUID().toString();
            var request = new RagSearchRequest(1, wire, SPACE, q.query(), q.filters(), q.recall(),
                    q.fusion(), q.semanticRerank(), q.rerankCandidates(), q.candidateLimit(), q.failurePolicy());
            if (capture != null) capture.begin(q.query(), wire);
            long start = System.nanoTime();
            RagSearchResponse response;
            try {
                response = client.search(request);
            } catch (RagException failure) {
                if (capture != null) capture.record(new Trace(q.requestId(), wire, System.nanoTime() - start,
                        failure.code(), request.requestedMode(), null, null, List.of(), List.of(), null));
                if (capture != null || (failure.code() != RagErrorCode.TIMEOUT && failure.code() != RagErrorCode.DEPENDENCY_UNAVAILABLE)) {
                    throw failure;
                }
                traces.add(new Trace(q.requestId(), wire, System.nanoTime() - start, failure.code(),
                        request.requestedMode(), null, null, List.of(), List.of(), null));
                outcomes.add(new Outcome(q.requestId(), failure.code(), List.of(), null));
                continue;
            }
            long elapsed = System.nanoTime() - start;
            require(response != null && response.contractVersion() == 1 && wire.equals(response.requestId())
                    && SPACE.equals(response.spaceId()) && request.requestedMode() == response.requestedMode()
                    && response.requestedMode() == response.effectiveMode() && !response.degraded()
                    && response.failedStages().isEmpty() && response.candidates().size() <= q.candidateLimit()
                    && response.candidates().stream().map(RagCandidate::documentId).distinct().count() == response.candidates().size(),
                    "响应身份、模式、数量或降级状态异常");
            var hits = response.candidates().stream().map(c -> evidence(query, c, observed.get(c.documentId()))).toList();
            outcomes.add(new Outcome(q.requestId(), null, hits, null));
            traces.add(new Trace(q.requestId(), wire, elapsed, null, response.requestedMode(), response.effectiveMode(),
                    response.strategyVersion(), response.stageStats(),
                    response.candidates().stream().map(RagLocalReplay.Rank::of).toList(),
                    capture == null ? null : capture.finish(query, response.candidates())));
            if (capture != null) capture.record(traces.get(traces.size() - 1));
        }
        Watermark after = inspect(Step.RETURN);
        var run = new Run(runId, BASE, manifest, conditions + "-" + mode, "A", Stage.RETURN, 5, outcomes);
        return new Result(run, traces, before, after);
    }
}
