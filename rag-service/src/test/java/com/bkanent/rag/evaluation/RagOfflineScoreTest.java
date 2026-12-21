package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.rag.evaluation.RagDataset.*;
import com.bkanent.rag.evaluation.RagOfflineScore.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RagOfflineScoreTest {
    @TempDir static Path root;
    private static RagOfflineScore scorer;
    private static String manifest;
    private static final Map<String, Query> questions = new TreeMap<>();
    private static final Map<String, Revision> revisions = new HashMap<>();
    private static final String SAME = "dev-same-11";
    private static final String INDEPENDENT = "dev-independent-11";

    @BeforeAll
    static void load() throws IOException {
        Path data = root.resolve("data");
        RagDataset.main(new String[]{data.toString(), "dev"});
        scorer = new RagOfflineScore(data);
        Path dir = data.resolve("dev");
        manifest = RagDataset.digest(dir.resolve("manifest.json"));
        for (Query q : RagDataset.JSON.readValue(dir.resolve("queries.json").toFile(), Query[].class)) {
            questions.put(q.request().requestId(), q);
        }
        for (Listing h : RagDataset.JSON.readValue(dir.resolve("listings.json").toFile(), Listing[].class)) {
            revisions.put(h.documentId(), h.history().get(0));
        }
    }

    private static Hit hit(String id, String... factors) {
        Revision revision = revisions.get(id);
        return new Hit(id, revision.revision(), revision.contentHash(), Set.of(factors));
    }

    private static List<Hit> matches(String key, int grade) {
        return questions.get(key).grades().entrySet().stream()
                .filter(e -> e.getValue() == grade).map(e -> hit(e.getKey(), "交通", "学区", "装修")).toList();
    }

    @Test
    void partialHomesCannotBeCombinedAndTopKDoesNotBackfill() {
        List<Hit> hits = new ArrayList<>(matches(SAME, 1));
        hits.addAll(matches("dev-same-4", 1));
        hits.addAll(matches("dev-same-5", 2));
        hits.addAll(matches(SAME, 2));
        var outcome = new Outcome(SAME, null, hits, true);
        Score returned = scorer.score(outcome, 5);
        assertEquals(2, returned.supported());
        assertEquals(3, returned.required());
        assertTrue(returned.falseClaim());
        assertFalse(returned.complete());
        assertTrue(scorer.score(outcome, 6).complete());
    }

    @Test
    void independentEvidenceMustRemainBoundToEachRequestedHome() {
        List<Hit> full = matches(INDEPENDENT, 2);
        Score result = scorer.score(new Outcome(INDEPENDENT, null, full, true), 5);
        assertTrue(result.complete());
        assertEquals(1, result.ndcg(), 1e-9);
        assertEquals(0.6, result.precision(), 1e-9);
        assertEquals(1, result.mrr());
        List<Hit> wrong = questions.get(INDEPENDENT).facts().stream()
                .map(f -> hit(f.object(), "学区".equals(f.factor()) ? "交通" : f.factor())).toList();
        assertEquals(2, scorer.score(new Outcome(INDEPENDENT, null, wrong, false), 5).supported());
    }

    @Test
    void invalidHitsConsumeRankButGiveNoEvidence() {
        Hit good = matches(SAME, 2).get(0);
        Hit stale = new Hit(good.documentId(), 9, good.contentHash(), good.retained());
        Hit mismatch = new Hit(good.documentId(), 1, "0".repeat(64), good.retained());
        Score result = scorer.score(new Outcome(SAME, null, List.of(stale, mismatch, good, good), null), 2);
        assertEquals(3, result.violations());
        assertEquals(0, result.supported());
        assertEquals(0, result.ndcg());
        assertFalse(result.complete());
    }

    @Test
    void unauthorizedAndOutOfRangeHitsAreViolations() {
        Query filter = questions.get("dev-filter-1");
        List<Hit> hits = filter.forbidden().stream().map(id -> hit(id, "总价")).toList();
        Score result = scorer.score(new Outcome(filter.request().requestId(), null, hits, true), 5);
        assertEquals(hits.size(), result.violations());
        assertEquals(0, result.recall());
        assertTrue(result.falseClaim());
    }

    private Run run(String conditions, List<Outcome> outcomes) {
        return new Run("synthetic", "0".repeat(40), manifest, conditions, "fixture", Stage.RETURN, 5, outcomes);
    }

    private List<Outcome> samples(boolean complete) {
        return questions.keySet().stream().map(id -> {
            if (id.equals(SAME)) return new Outcome(id, null, matches(SAME, complete ? 2 : 1), true);
            if (id.equals(INDEPENDENT)) return new Outcome(id, RagErrorCode.TIMEOUT, List.of(), null);
            return new Outcome(id, null, List.of(), null);
        }).toList();
    }

    @Test
    void pairedReportKeepsFailuresAndSeparatesUnanswerableRows() {
        Run a = run("same-env", samples(false)), b = run("same-env", samples(true));
        Difference diff = scorer.compare(a, b);
        assertEquals(List.of(SAME), diff.gained());
        assertTrue(diff.lost().isEmpty());
        assertEquals(1.0 / 40, diff.changes().get("target").completeRate());
        assertNull(diff.changes().get("access").completeRate());
        assertEquals(80, diff.candidate().groups().get("all").answerable());
        Summary target = diff.candidate().groups().get("target");
        assertEquals(1, target.failed());
        assertEquals(1.0 / 40, target.completeRate());
        assertNull(diff.candidate().groups().get("access").completeRate());
        assertNull(diff.candidate().groups().get("unclear").recall());
        assertEquals(1, diff.baseline().groups().get("target").falseClaimRate());
    }

    @Test
    void rejectsMissingRowsDuplicatesAndChangedConditions() {
        List<Outcome> rows = new ArrayList<>(samples(true));
        assertThrows(IllegalArgumentException.class, () -> scorer.compare(run("a", rows), run("b", rows)));
        rows.remove(0);
        assertThrows(IllegalArgumentException.class, () -> scorer.report(run("a", rows)));
        rows.add(rows.get(0));
        assertThrows(IllegalArgumentException.class, () -> scorer.report(run("a", rows)));
    }

    private Run repeatRun(String id, List<Outcome> rows) {
        return new Run(id, "a".repeat(40), manifest, "same-env", "A", Stage.RETURN, 5, rows);
    }

    private List<Outcome> replace(List<Outcome> rows, Outcome changed) {
        return rows.stream().map(row -> row.requestId().equals(changed.requestId()) ? changed : row).toList();
    }

    @Test
    void equalMetricsDoNotHideReorderedCandidates() {
        var rows = samples(false);
        var reversed = new ArrayList<>(matches(SAME, 1));
        assertEquals(2, reversed.size());
        Collections.reverse(reversed);
        Run a = repeatRun("one", rows);
        Run b = repeatRun("two", replace(rows, new Outcome(SAME, null, reversed, true)));
        assertEquals(scorer.report(a), scorer.report(b));
        assertEquals(Map.of(SAME, Set.of(Drift.RANK_ORDER)), scorer.repeat(a, b).differences());
    }

    @Test
    void distinguishesOrderFromErrorAndClaimChanges() {
        Run a = repeatRun("one", samples(true));
        var rows = new ArrayList<>(replace(a.outcomes(), new Outcome(INDEPENDENT,
                RagErrorCode.DEPENDENCY_UNAVAILABLE, List.of(), false)));
        int i = rows.indexOf(rows.stream().filter(row -> row.requestId().equals(INDEPENDENT)).findFirst().orElseThrow());
        int j = (i + 1) % rows.size();
        String other = rows.get(j).requestId();
        Collections.swap(rows, i, j);
        var check = scorer.repeat(a, repeatRun("two", rows));
        assertEquals(Map.of(INDEPENDENT, Set.of(Drift.REQUEST_ORDER, Drift.ERROR, Drift.CLAIM),
                other, Set.of(Drift.REQUEST_ORDER)), check.differences());
        assertEquals(1, check.firstFailures());
        assertEquals(1, check.secondFailures());
    }

    @Test
    void checksEvidenceBeyondKAndCandidateLoss() {
        var hits = matches(SAME, 1);
        var second = hits.get(1);
        var changed = new Hit(second.documentId(), second.revision(), second.contentHash(), Set.of());
        var rows = samples(false);
        Run a = new Run("one", "a".repeat(40), manifest, "env", "A", Stage.RECALL, 1, rows);
        Run b = new Run("two", a.sourceSha(), manifest, "env", "A", Stage.RECALL, 1,
                replace(rows, new Outcome(SAME, null, List.of(hits.get(0), changed), true)));
        assertEquals(scorer.report(a), scorer.report(b));
        assertEquals(Map.of(SAME, Set.of(Drift.EVIDENCE)), scorer.repeat(a, b).differences());
        assertEquals(Set.of(Drift.CANDIDATES), scorer.repeat(repeatRun("one", rows),
                repeatRun("two", samples(true))).differences().get(SAME));
    }

    @Test
    void rejectsReusedIdsChangedConditionsAndMissingRows() {
        var rows = samples(true);
        Run a = repeatRun("one", rows);
        for (Run invalid : List.of(a, repeatRun("two", rows.subList(1, rows.size())),
                new Run("two", "b".repeat(40), manifest, "same-env", "A", Stage.RETURN, 5, rows),
                new Run("two", a.sourceSha(), manifest, "other", "A", Stage.RETURN, 5, rows),
                new Run("two", a.sourceSha(), manifest, "same-env", "B", Stage.RETURN, 5, rows),
                new Run("two", a.sourceSha(), manifest, "same-env", "A", Stage.RECALL, 5, rows),
                new Run("two", a.sourceSha(), manifest, "same-env", "A", Stage.RETURN, 1, rows))) {
            assertThrows(IllegalArgumentException.class, () -> scorer.repeat(a, invalid));
        }
    }

    private String[] repeatArgs(Path dir, Run a, Run b) throws IOException {
        Path first = dir.resolve("first.json"), second = dir.resolve("second.json");
        RagDataset.write(first, a);
        RagDataset.write(second, b);
        return new String[]{"--repeat", root.resolve("data").toString(), first.toString(),
                second.toString(), dir.resolve("repeat.json").toString()};
    }

    @Test
    void repeatCommandKeepsFailureCountsAndDoesNotOverwrite(@TempDir Path dir) throws IOException {
        var rows = samples(true);
        String[] args = repeatArgs(dir, repeatRun("one", rows), repeatRun("two", rows));
        RagOfflineScore.main(args);
        var result = RagDataset.JSON.readTree(Path.of(args[4]).toFile());
        assertEquals(120, result.at("/repeat/count").asInt());
        assertEquals(1, result.at("/repeat/firstFailures").asInt());
        assertTrue(result.at("/repeat/differences").isObject());
        assertTrue(result.at("/repeat/differences").isEmpty());
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> RagOfflineScore.main(args));
    }

    @Test
    void writesDiagnosticBeforeRejectingDriftOrIdenticalViolations(@TempDir Path dir) throws IOException {
        var rows = samples(true);
        var good = matches(SAME, 2).get(0);
        var bad = new Hit(good.documentId(), 9, "f".repeat(64), Set.of());
        var invalid = replace(rows, new Outcome(SAME, null, List.of(bad), true));
        for (boolean both : List.of(false, true)) {
            Path output = java.nio.file.Files.createDirectory(dir.resolve(both ? "both" : "one"));
            String[] args = repeatArgs(output, repeatRun("one", both ? invalid : rows), repeatRun("two", invalid));
            assertThrows(IllegalArgumentException.class, () -> RagOfflineScore.main(args));
            var result = RagDataset.JSON.readTree(Path.of(args[4]).toFile()).path("repeat");
            assertEquals(1, result.path("secondViolations").asInt());
            if (both) assertTrue(result.path("differences").isEmpty());
            else assertEquals(List.of("REVISION", "CONTENT_HASH", "EVIDENCE"),
                    RagDataset.JSON.convertValue(result.path("differences").path(SAME), List.class));
            assertFalse(result.toString().contains(bad.contentHash()));
        }
    }

    @Test
    void offlineCommandKeepsVersionAndDoesNotOverwriteReports() throws IOException {
        Path input = root.resolve("run.json"), report = root.resolve("report.json");
        RagDataset.write(input, run("synthetic", samples(true)));
        String[] args = {root.resolve("data").toString(), input.toString(), report.toString()};
        RagOfflineScore.main(args);
        var json = RagDataset.JSON.readTree(report.toFile());
        assertEquals(manifest, json.at("/run/dataset").textValue());
        assertEquals(120, json.at("/report/groups/all/count").intValue());
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> RagOfflineScore.main(args));
    }
}
