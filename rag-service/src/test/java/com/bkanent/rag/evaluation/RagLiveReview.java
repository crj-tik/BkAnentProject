package com.bkanent.rag.evaluation;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static com.bkanent.rag.evaluation.RagLiveBusiness.*;
import static com.bkanent.rag.evaluation.RagOfflineScore.*;

/** LIVE 只读复核。消费独立采集的业务回执，不从 DEV 回放、答案或其他阶段推导实测值。 */
final class RagLiveReview {
    enum Component { AGENT, AUTH, LISTING, ES, EMBEDDING, MILVUS, LEDGER, RERANK }
    static final Map<Stage, String> POINTS = Map.of(Stage.RECALL, "rag.visibleUnique",
            Stage.RERANK, "rag.ranked", Stage.RETURN, "rag.rpcResponse", Stage.DOMAIN, "listing.readback");
    record Meter(int logical, int sdkRetries, int networkRetries, int networkCalls, long sentBytes,
                 long receivedBytes, int sql, int peak, long queuedMicros, long elapsedMicros,
                 long remainingMicros, int timeouts, String evidenceSha) { }
    record Projection(int revision, String hash) { }
    record State(String documentId, int targetRevision, String targetHash, boolean deleted, boolean visible,
                 int esApplied, int vectorApplied, Projection es, Projection milvus) { }
    record Rpc(String rpcId, int candidateLimit, List<Hit> returned, String keywordRanksAndScoresSha,
               String vectorRanksAndScoresSha, String embeddingSha, String milvusQueryVectorSha,
               String rerankScoresSha, String ledgerSha, String readbackSha) { }
    record Trace(String requestId, String authorization, String runId, String source, List<Rpc> calls,
                 Map<Stage, String> points, Map<Stage, String> evidence, Map<Component, Meter> meters) { }
    record Round(String authorization, String runId, String conditions, List<State> before, List<State> after,
                 Map<Stage, Run> stages, List<Trace> traces) { }
    record Snapshot(String gate, String sourceSha, String environmentSha, String executionSha,
                    List<State> loaded, List<Round> rounds, List<RagLiveCompatibility.Case> scenarios,
                    List<RagLiveCompatibility.Permit> permits) { }
    record Distribution(int samples, long p50, long p95, long p99, long maximum, long minRemaining,
                        long maxQueued, long calls, long sdkRetries, long networkRetries, long sql,
                        long sentBytes, long receivedBytes, int peak, long timeouts) { }

    private final RagOfflineScore scorer;
    private final List<Query> queries;
    private final List<Listing> listings;
    private final List<Scenario> scenarios;

    RagLiveReview(Path root) throws IOException {
        scorer = new RagOfflineScore(root);
        var dev = root.resolve("dev");
        queries = List.of(JSON.readValue(dev.resolve("queries.json").toFile(), Query[].class));
        listings = List.of(JSON.readValue(dev.resolve("listings.json").toFile(), Listing[].class));
        scenarios = List.of(JSON.readValue(dev.resolve("compatibility.json").toFile(), Scenario[].class));
    }

    static boolean sha(String value) {
        return value != null && value.matches("[a-f0-9]{64}") && !value.equals("0".repeat(64));
    }

    static Snapshot read(Path file) throws IOException {
        // 缺失计数不能被 Java 原始类型默认成零，禁止重复键覆盖第一次采集。
        return JSON.copy().enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .readValue(file.toFile(), Snapshot.class);
    }

    static List<State> expected(List<Listing> listings) {
        return listings.stream().map(home -> {
            var history = home.history();
            var target = history.get(history.size() - 1);
            return new State(home.documentId(), target.revision(), target.contentHash(), target.document() == null,
                    home.state().equals("VISIBLE"), home.esRevision(), home.vectorRevision(), projection(history, home.esRevision()),
                    projection(history, home.vectorRevision()));
        }).toList();
    }

    private static Projection projection(List<Revision> history, int revision) {
        var applied = history.get(revision - 1);
        return applied.document() == null ? null : new Projection(revision, applied.contentHash());
    }

    private static void checkWatermark(Set<State> expected, List<State> actual) {
        require(actual.size() == 120 && expected.equals(new HashSet<>(actual)), "watermark");
    }

    Map<String, Map<Component, Distribution>> review(Snapshot snapshot, String environmentSha, String executionSha) {
        require("T05-LIVE".equals(snapshot.gate()) && BASE.equals(snapshot.sourceSha())
                && sha(environmentSha) && environmentSha.equals(snapshot.environmentSha())
                && sha(executionSha) && executionSha.equals(snapshot.executionSha()), "binding");
        var watermark = Set.copyOf(expected(listings));
        checkWatermark(watermark, snapshot.loaded());
        require(snapshot.rounds().size() == 4, "rounds");
        var runs = new HashSet<String>();
        var rpcIds = new HashSet<String>();
        var summary = new TreeMap<String, Map<Component, Distribution>>();
        for (String auth : List.of("legacy", "versioned")) {
            var rounds = snapshot.rounds().stream().filter(r -> auth.equals(r.authorization())).toList();
            require(rounds.size() == 2 && rounds.get(0).conditions().equals(rounds.get(1).conditions())
                    && sha(rounds.get(0).conditions()), "conditions");
            var meters = new EnumMap<Component, List<Meter>>(Component.class);
            for (var round : rounds) {
                require(!round.runId().isBlank() && runs.add(round.runId()), "runId");
                checkWatermark(watermark, round.before());
                checkWatermark(watermark, round.after());
                require(round.traces().size() == queries.size() && round.stages().keySet().equals(POINTS.keySet()), "stages");
                for (var stage : Stage.values()) {
                    var run = round.stages().get(stage);
                    require(BASE.equals(run.sourceSha()) && run.stage() == stage && run.k() == 5
                            && round.runId().equals(run.runId()) && run.conditions().equals(round.conditions())
                            && "A".equals(run.strategy()) && run.outcomes().size() == queries.size(), "stageBinding");
                }
                for (int i = 0; i < queries.size(); i++) {
                    var trace = round.traces().get(i);
                    String id = queries.get(i).request().requestId();
                    require(id.equals(trace.requestId()) && auth.equals(trace.authorization())
                            && round.runId().equals(trace.runId()) && "REAL".equals(trace.source())
                            && POINTS.equals(trace.points()) && trace.evidence().keySet().equals(POINTS.keySet())
                            && trace.evidence().values().stream().allMatch(RagLiveReview::sha), "provenance");
                    var hits = new EnumMap<Stage, List<Hit>>(Stage.class);
                    for (var stage : Stage.values()) {
                        var row = round.stages().get(stage).outcomes().get(i);
                        require(id.equals(row.requestId()) && row.error() == null, "queryOrderOrError");
                        hits.put(stage, row.hits());
                    }
                    checkCalls(trace, hits, rpcIds);
                    if (trace.calls().size() == 2) {
                        var extra = trace.calls().get(1);
                        // 补取可含最终未返回的越界文档，单独复核整个 RPC 候选池。
                        require(scorer.score(new Outcome(id, null, extra.returned(), null), 5).violations() == 0,
                                "refillVisibility");
                    }
                    trace.meters().forEach((component, meter) ->
                            meters.computeIfAbsent(component, ignored -> new ArrayList<>()).add(meter));
                }
            }
            for (var stage : Stage.values()) {
                var diff = scorer.repeat(rounds.get(0).stages().get(stage), rounds.get(1).stages().get(stage));
                require(diff.count() == 120 && diff.firstFailures() == 0 && diff.secondFailures() == 0
                        && diff.firstViolations() == 0 && diff.secondViolations() == 0 && diff.differences().isEmpty(),
                        "repeat:" + stage);
            }
            for (int i = 0; i < 120; i++) {
                var left = rounds.get(0).traces().get(i).calls();
                var right = rounds.get(1).traces().get(i).calls();
                require(left.size() == right.size(), "refillDrift");
                for (int j = 0; j < left.size(); j++) {
                    var a = left.get(j);
                    var b = right.get(j);
                    require(a.keywordRanksAndScoresSha().equals(b.keywordRanksAndScoresSha())
                            && a.vectorRanksAndScoresSha().equals(b.vectorRanksAndScoresSha())
                            && a.embeddingSha().equals(b.embeddingSha()) && a.rerankScoresSha().equals(b.rerankScoresSha())
                            && a.returned().equals(b.returned()), "numericOrRankDrift");
                }
            }
            var group = new EnumMap<Component, Distribution>(Component.class);
            meters.forEach((key, rows) -> group.put(key, summarize(rows)));
            summary.put(auth, group);
        }
        require(snapshot.rounds().stream().map(Round::conditions).distinct().count() == 2, "authorizationBinding");
        RagLiveCompatibility.review(scenarios, snapshot.scenarios(), snapshot.permits());
        return summary;
    }

    static void checkCalls(Trace trace, Map<Stage, List<Hit>> hits, Set<String> ids) {
        var calls = trace.calls();
        require(calls.size() == 1 || calls.size() == 2, "rpcCount");
        var recall = hits.get(Stage.RECALL);
        var ranked = hits.get(Stage.RERANK);
        var returned = hits.get(Stage.RETURN);
        // 原版开发组首查每路 100，重排池 200。四阶段独立采集，不能拿领域裁剪后的响应替代 RPC。
        require(recall.size() <= 200 && recall.size() == ranked.size()
                && Set.copyOf(recall).equals(Set.copyOf(ranked))
                && returned.equals(ranked.stream().limit(5).toList())
                && calls.get(0).returned().equals(returned), "pool");
        var allowed = new LinkedHashMap<String, Hit>();
        for (int i = 0; i < calls.size(); i++) {
            var rpc = calls.get(i);
            require(!rpc.rpcId().isBlank() && ids.add(rpc.rpcId()) && rpc.candidateLimit() == (i == 0 ? 5 : 10)
                    && rpc.returned().size() <= rpc.candidateLimit() && (i == 0 || returned.size() == 5), "rpc");
            require(sha(rpc.embeddingSha()) && rpc.embeddingSha().equals(rpc.milvusQueryVectorSha())
                    && sha(rpc.keywordRanksAndScoresSha()) && sha(rpc.vectorRanksAndScoresSha())
                    && sha(rpc.rerankScoresSha()) && sha(rpc.ledgerSha()) && sha(rpc.readbackSha()), "rpcEvidence");
            var unique = new HashSet<String>();
            for (var hit : rpc.returned()) {
                require(unique.add(hit.documentId()), "rpcDuplicate");
                allowed.put(hit.documentId(), hit);
            }
        }
        var domain = hits.get(Stage.DOMAIN);
        var retained = domain.stream().map(Hit::documentId).toList();
        require(domain.size() <= 5 && retained.equals(allowed.keySet().stream().filter(retained::contains).toList()),
                "domainLimitOrOrder");
        for (var hit : domain) {
            var original = allowed.get(hit.documentId());
            require(original != null && original.revision() == hit.revision()
                    && original.contentHash().equals(hit.contentHash()) && original.retained().containsAll(hit.retained()),
                    "domainIdentity");
        }
        require(trace.meters().keySet().equals(EnumSet.allOf(Component.class)), "components");
        trace.meters().forEach((component, meter) -> validate(meter));
        for (var c : List.of(Component.ES, Component.EMBEDDING, Component.MILVUS)) {
            require(trace.meters().get(c).logical() == calls.size(), "routeCount");
        }
        for (var c : List.of(Component.AGENT, Component.AUTH, Component.LISTING)) {
            require(trace.meters().get(c).logical() > 0, "businessCall");
        }
        int reranks = (int) calls.stream().filter(c -> !c.returned().isEmpty()).count();
        require(trace.meters().get(Component.RERANK).logical() == reranks
                && trace.meters().get(Component.LEDGER).sql() >= recall.size(), "rerankLedger");
    }

    static void validate(Meter m) {
        validate(m, false);
    }

    static void validate(Meter m, boolean failureObserved) {
        require(sha(m.evidenceSha()) && m.logical() >= 0 && m.sdkRetries() >= 0 && m.networkRetries() >= 0
                && m.networkCalls() >= 0 && m.sql() >= 0 && m.sentBytes() >= 0 && m.receivedBytes() >= 0
                && m.peak() >= 0 && m.queuedMicros() >= 0 && m.elapsedMicros() >= 0 && m.remainingMicros() >= 0
                && m.timeouts() >= 0 && (failureObserved || m.timeouts() == 0 && m.remainingMicros() > 0), "budget");
        if (m.logical() == 0) {
            require(m.networkCalls() == 0 && m.sdkRetries() == 0 && m.networkRetries() == 0
                    && m.sentBytes() == 0 && m.receivedBytes() == 0 && m.sql() == 0 && m.peak() == 0
                    && m.timeouts() == 0, "unusedCall");
        } else {
            require(m.peak() > 0 && m.elapsedMicros() > 0 && m.networkCalls() >= m.logical()
                    && m.sentBytes() > 0 && (failureObserved || m.receivedBytes() > 0), "unmeasuredCall");
        }
    }

    static Distribution summarize(List<Meter> rows) {
        long[] times = rows.stream().mapToLong(Meter::elapsedMicros).sorted().toArray();
        int n = times.length;
        return new Distribution(n, times[(n * 50 - 1) / 100], times[(n * 95 - 1) / 100],
                times[(n * 99 - 1) / 100], times[n - 1], rows.stream().mapToLong(Meter::remainingMicros).min().orElseThrow(),
                rows.stream().mapToLong(Meter::queuedMicros).max().orElseThrow(),
                rows.stream().mapToLong(Meter::networkCalls).sum(), rows.stream().mapToLong(Meter::sdkRetries).sum(),
                rows.stream().mapToLong(Meter::networkRetries).sum(), rows.stream().mapToLong(Meter::sql).sum(),
                rows.stream().mapToLong(Meter::sentBytes).sum(), rows.stream().mapToLong(Meter::receivedBytes).sum(),
                rows.stream().mapToInt(Meter::peak).max().orElseThrow(), rows.stream().mapToLong(Meter::timeouts).sum());
    }
}
