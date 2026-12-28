package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static com.bkanent.rag.evaluation.RagLiveBusiness.*;
import static com.bkanent.rag.evaluation.RagLiveCompatibility.*;
import static com.bkanent.rag.evaluation.RagLiveReview.*;
import static com.bkanent.rag.evaluation.RagOfflineScore.*;
import static org.junit.jupiter.api.Assertions.*;

/** 合成记录只在临时目录验证拒绝边界，不能作为正式环境或真实调用的回执。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RagLiveReviewTest {
    private static final String ENV = "a".repeat(64);
    private static final String EXEC = "b".repeat(64);
    private static final String DIGEST = "c".repeat(64);
    private static final Meter METER = new Meter(1, 0, 0, 1, 52, 26, 1, 1, 5, 101, 500, 0, DIGEST);
    private static final Meter UNUSED = new Meter(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 500, 0, DIGEST);
    private final List<Round> rounds = new ArrayList<>();
    private final List<Case> cases = new ArrayList<>();
    private final List<Permit> permits = new ArrayList<>();
    private RagLiveReview review;
    private List<State> loaded;
    private Query[] queries;

    @BeforeAll
    void fixtures(@TempDir Path dir) throws Exception {
        var data = dir.resolve("data");
        RagDataset.main(new String[]{data.toString(), "dev"});
        review = new RagLiveReview(data);
        var dev = data.resolve("dev");
        loaded = expected(List.of(JSON.readValue(dev.resolve("listings.json").toFile(), Listing[].class)));
        queries = JSON.readValue(dev.resolve("queries.json").toFile(), Query[].class);
        var manifest = digest(dev.resolve("manifest.json"));
        var meters = new EnumMap<Component, Meter>(Component.class);
        for (var c : Component.values()) meters.put(c, METER);
        var proofs = new EnumMap<Stage, String>(Stage.class);
        for (var stage : Stage.values()) proofs.put(stage, DIGEST);
        for (String auth : List.of("legacy", "versioned")) {
            for (int n : List.of(1, 2)) {
                String run = auth + "-" + n;
                String conditions = auth.equals("legacy") ? ENV : EXEC;
                var traces = new ArrayList<Trace>();
                var outcomes = new ArrayList<Outcome>();
                for (var query : queries) {
                    String id = query.request().requestId();
                    var state = loaded.get(0);
                    var hits = id.equals("dev-single-0")
                            ? List.of(new Hit(state.documentId(), 1, state.targetHash(), Set.of())) : List.<Hit>of();
                    var rpc = new Rpc(run + id, 5, hits, ENV, EXEC, DIGEST, DIGEST, DIGEST, ENV, EXEC);
                    var measured = new EnumMap<>(meters);
                    if (hits.isEmpty()) measured.put(Component.RERANK, UNUSED);
                    traces.add(new Trace(id, auth, run, "REAL", List.of(rpc), POINTS, proofs, measured));
                    outcomes.add(new Outcome(id, null, hits, null));
                }
                var stages = new EnumMap<Stage, Run>(Stage.class);
                for (var stage : Stage.values()) {
                    stages.put(stage, new Run(run, BASE, manifest, conditions, "A", stage, 5, outcomes));
                }
                rounds.add(new Round(auth, run, conditions, loaded, loaded, stages, traces));
            }
            for (var policy : RagFailurePolicy.values()) {
                for (String mode : List.of("partial", "revoked", "outside", "unavailable")) {
                    boolean partial = mode.equals("partial");
                    var input = partial ? List.of(ENV) : List.<String>of();
                    String id = digest((auth + policy + mode).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    permits.add(new Permit(auth, mode, policy, PRIVATE, "REAL", id, id, List.of(ENV, EXEC),
                            mode.equals("outside") ? List.of(DIGEST) : input, input, input,
                            partial || mode.equals("revoked") ? null : "DEPENDENCY_UNAVAILABLE", false, 1, ENV, METER));
                }
            }
        }
        expectations().forEach((key, observed) -> {
            var parts = key.split("/");
            cases.add(new Case(parts[0], parts[1], "REAL", observed, ENV));
        });
    }

    private Snapshot sample() {
        return new Snapshot("T05-LIVE", BASE, ENV, EXEC, loaded, rounds, cases, permits);
    }

    @Test
    void allFourStagesBothAuthorizationsAndEveryWatermarkAreRequired(@TempDir Path work) throws Exception {
        assertEquals(110, loaded.stream().filter(s -> s.es() != null && s.milvus() != null).count());
        assertEquals(80, loaded.stream().filter(State::visible).count());
        assertEquals(5, loaded.stream().filter(s -> s.milvus() != null && s.es().revision() == 2
                && s.milvus().revision() == 1).count());
        var file = work.resolve("synthetic.json");
        JSON.writeValue(file.toFile(), sample());
        var summary = review.review(read(file), ENV, EXEC);
        assertEquals(2, summary.size());
        for (var row : summary.values()) {
            assertEquals(8, row.size());
            assertEquals(240, row.get(Component.AUTH).samples());
            assertEquals(101, row.get(Component.ES).p99());
        }
        assertThrows(IllegalArgumentException.class, () -> review.review(sample(), DIGEST, EXEC));
        assertThrows(IllegalArgumentException.class, () -> review.review(sample(), ENV, ENV));
    }

    @Test
    void rejectsCopiedRunsUnobservedStagesAndWrongProvenance() {
        var first = rounds.get(0);
        var duplicate = List.of(first, first, rounds.get(2), rounds.get(3));
        rejects(duplicate, "runId");
        var stages = new EnumMap<>(first.stages());
        stages.remove(Stage.DOMAIN);
        rejects(replace(first, stages, first.traces()), "stages");
        var traces = new ArrayList<>(first.traces());
        var old = traces.get(0);
        traces.set(0, new Trace(old.requestId(), old.authorization(), old.runId(), "OFFLINE_CONTRACT", old.calls(),
                old.points(), old.evidence(), old.meters()));
        rejects(replace(first, first.stages(), traces), "provenance");
        Collections.swap(traces, 0, 1);
        rejects(replace(first, first.stages(), traces), "provenance");
        var drift = new ArrayList<>(loaded);
        drift.set(119, loaded.get(0));
        assertThrows(IllegalArgumentException.class, () -> review.review(new Snapshot("T05-LIVE", BASE, ENV, EXEC,
                drift, rounds, cases, permits), ENV, EXEC));
    }

    private List<Round> replace(Round old, Map<Stage, Run> stages, List<Trace> traces) {
        var copy = new ArrayList<>(rounds);
        copy.set(0, new Round(old.authorization(), old.runId(), old.conditions(), loaded, loaded, stages, traces));
        return copy;
    }

    private void rejects(List<Round> values, String expected) {
        var fault = new Snapshot("T05-LIVE", BASE, ENV, EXEC, loaded, values, cases, permits);
        assertEquals(expected, assertThrows(IllegalArgumentException.class,
                () -> review.review(fault, ENV, EXEC)).getMessage());
    }

    @Test
    void missingMeterIsNotZeroAndNumericDriftStopsEvenWithTheSameTopFive(@TempDir Path dir) throws Exception {
        var first = rounds.get(0);
        var traces = new ArrayList<>(first.traces());
        var t = traces.get(0);
        var c = t.calls().get(0);
        var meters = new EnumMap<>(t.meters());
        meters.remove(Component.LEDGER);
        traces.set(0, new Trace(t.requestId(), t.authorization(), t.runId(), "REAL", t.calls(),
                t.points(), t.evidence(), meters));
        rejects(replace(first, first.stages(), traces), "components");
        for (boolean paired : List.of(false, true)) {
            var changed = new Rpc(c.rpcId(), 5, c.returned(), ENV, EXEC, ENV, paired ? ENV : DIGEST, DIGEST, ENV, EXEC);
            traces.set(0, new Trace(t.requestId(), t.authorization(), t.runId(), "REAL", List.of(changed),
                    t.points(), t.evidence(), t.meters()));
            rejects(replace(first, first.stages(), traces), paired ? "numericOrRankDrift" : "rpcEvidence");
        }
        ObjectNode json = JSON.valueToTree(sample());
        ((ObjectNode) json.at("/rounds/0/traces/0/meters/ES")).remove("sdkRetries");
        var path = dir.resolve("missing.json");
        JSON.writeValue(path.toFile(), json);
        assertThrows(IOException.class, () -> read(path));
    }

    @Test
    void refillNeedsAFullFirstPoolAndDomainCannotInventOrReorderHits() {
        var trace = rounds.get(0).traces().get(0);
        var all = loaded.stream().filter(State::visible).limit(6)
                .map(s -> new Hit(s.documentId(), 1, s.targetHash(), Set.of("交通"))).toList();
        var first = all.subList(0, 5);
        var hits = new EnumMap<Stage, List<Hit>>(Stage.class);
        hits.put(Stage.RECALL, all);
        hits.put(Stage.RERANK, all);
        hits.put(Stage.RETURN, first);
        hits.put(Stage.DOMAIN, List.of(all.get(0), all.get(5)));
        var calls = List.of(new Rpc("one", 5, first, ENV, EXEC, DIGEST, DIGEST, ENV, EXEC, ENV),
                new Rpc("two", 10, all, ENV, EXEC, DIGEST, DIGEST, ENV, EXEC, ENV));
        var meters = new EnumMap<>(trace.meters());
        var two = new Meter(2, 0, 0, 2, 30, 30, 12, 1, 10, 20, 50, 0, ENV);
        for (var c : List.of(Component.ES, Component.EMBEDDING, Component.MILVUS, Component.RERANK, Component.LEDGER)) {
            meters.put(c, two);
        }
        var sample = new Trace(trace.requestId(), trace.authorization(), trace.runId(), "REAL", calls, POINTS,
                trace.evidence(), meters);
        checkCalls(sample, hits, new HashSet<>());
        hits.put(Stage.DOMAIN, List.of(all.get(5), all.get(0)));
        assertThrows(IllegalArgumentException.class, () -> checkCalls(sample, hits, new HashSet<>()));
        hits.put(Stage.DOMAIN, List.of(new Hit(all.get(0).documentId(), 2, ENV, Set.of())));
        assertThrows(IllegalArgumentException.class, () -> checkCalls(sample, hits, new HashSet<>()));
        hits.put(Stage.DOMAIN, List.of());
        hits.put(Stage.RETURN, all.subList(0, 4));
        assertThrows(IllegalArgumentException.class, () -> checkCalls(sample, hits, new HashSet<>()));
    }

    @Test
    void rejectsUnexecutedCompatibilityAndUnauthorizedRerankInputs() {
        for (var incomplete : List.of(cases.subList(0, 52), Collections.nCopies(53, cases.get(0)))) {
            assertThrows(IllegalArgumentException.class, () -> review.review(new Snapshot("T05-LIVE", BASE, ENV, EXEC,
                    loaded, rounds, incomplete, permits), ENV, EXEC));
        }
        assertThrows(IllegalArgumentException.class, () -> review.review(new Snapshot("T05-LIVE", BASE, ENV, EXEC,
                loaded, rounds, cases, permits.subList(0, 15)), ENV, EXEC));
        for (var permit : permits) {
            var bad = new Permit(permit.authorization(), permit.scenario(), permit.policy(), PRIVATE, "REAL",
                    permit.requestSha(), permit.requestSha(), permit.pool(), permit.permitted(), List.of(EXEC),
                    permit.returned(), permit.error(), false, 1, ENV, METER);
            assertThrows(IllegalArgumentException.class, () -> verifyPermit(bad));
        }
    }

    @Test
    void onlyUnambiguousAgentParametersAndRealDomainMatchesAreAccepted() throws Exception {
        assertEquals(100, Arrays.stream(queries).filter(q -> agentBody(q.request()).isPresent()).count());
        var request = queries[0].request();
        var body = agentBody(request).orElseThrow();
        assertFalse(body.has("userId") || body.has("grades") || body.has("actor"));
        var candidate = new RagCandidate("listing:1", "LISTING", "1", "已回查", 1, "1",
                List.of(RagRecallMode.KEYWORD), 2d, null, .1, .8, .8, RagScoreKind.SEMANTIC_NORMALIZED, "v1", Map.of());
        var retrieval = new RagSearchResponse(1, "rpc", SPACE, "rrf-v1", request.requestedMode(), request.requestedMode(),
                false, List.of(), List.of(candidate), List.of());
        var response = JSON.createObjectNode().put("success", true).put("code", "0");
        var data = response.putObject("data").put("query", request.query()).put("assembledContext", "已回查");
        data.set("retrieval", JSON.valueToTree(retrieval));
        var match = data.putArray("matches").addObject().put("listingId", 1).put("content", "已回查")
                .put("keywordScore", 2d).putNull("vectorScore").put("rerankScore", .8);
        match.putArray("recallSources").add("KEYWORD");
        assertEquals(List.of(candidate), domain(request, "rpc", response));
        assertThrows(IllegalArgumentException.class, () -> domain(request, "another", response));
        match.put("content", "不同正文");
        assertThrows(IllegalArgumentException.class, () -> domain(request, "rpc", response));
    }
}
