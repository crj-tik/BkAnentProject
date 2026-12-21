package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagDataset.Evidence;
import com.bkanent.rag.evaluation.RagDataset.Listing;
import com.bkanent.rag.evaluation.RagDataset.Query;
import com.bkanent.rag.evaluation.RagDataset.Revision;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.JSON;

/** T05 开发组离线计分。按固定标注复核真实留存的证据，不解析或重排用户请求。 */
public final class RagOfflineScore {
    enum Stage { RECALL, RERANK, RETURN, DOMAIN }

    record Hit(String documentId, int revision, String contentHash, Set<String> retained) {
        Hit {
            Objects.requireNonNull(documentId);
            Objects.requireNonNull(contentHash);
            retained = Set.copyOf(retained);
        }
    }

    record Outcome(String requestId, RagErrorCode error, List<Hit> hits, Boolean claimedComplete) {
        Outcome {
            hits = List.copyOf(hits);
            require(error == null || hits.isEmpty(), "失败请求不能同时返回候选");
        }
    }

    record Run(String runId, String sourceSha, String dataset, String conditions, String strategy,
               Stage stage, int k, List<Outcome> outcomes) { }

    record Score(boolean answerable, boolean failed, int supported, int required, boolean complete,
                 Boolean falseClaim, int violations, double recall, double precision, double mrr, double ndcg) { }

    record Summary(int count, int answerable, int failed, int violations, int claimDenominator,
                   Double falseClaimRate, Double completeRate, Double coverage,
                   Double recall, Double precision, Double mrr, Double ndcg) { }

    record Report(Map<String, Summary> groups, Map<String, Score> details) { }
    record Delta(Double completeRate, Double coverage, Double recall, Double precision, Double mrr, Double ndcg,
                 int failed, int violations) { }
    record Difference(Report baseline, Report candidate, Map<String, Delta> changes,
                      List<String> gained, List<String> lost) { }

    enum Drift { REQUEST_ORDER, ERROR, CLAIM, CANDIDATES, RANK_ORDER, REVISION, CONTENT_HASH, EVIDENCE }

    record RepeatCheck(int count, int firstFailures, int secondFailures, int firstViolations, int secondViolations,
                       Map<String, Set<Drift>> differences) { }

    private final Map<String, Query> queries = new TreeMap<>();
    private final Map<String, Revision> active = new HashMap<>();
    private final String manifest;

    RagOfflineScore(Path root) throws IOException {
        new RagDatasetAudit().audit(root, "dev");
        Path dir = root.resolve("dev");
        manifest = RagDataset.digest(dir.resolve("manifest.json"));
        for (Query query : JSON.readValue(dir.resolve("queries.json").toFile(), Query[].class)) {
            queries.put(query.request().requestId(), query);
        }
        for (Listing home : JSON.readValue(dir.resolve("listings.json").toFile(), Listing[].class)) {
            if (home.state().equals("VISIBLE")) active.put(home.documentId(), home.history().get(home.history().size() - 1));
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }

    private boolean valid(Query query, Hit hit) {
        Revision current = active.get(hit.documentId);
        if (current == null || hit.revision != current.revision() || !hit.contentHash.equals(current.contentHash())
                || query.forbidden().contains(hit.documentId)) return false;
        return RagDatasetAudit.matches(current.document(), query.request().filters());
    }

    private static double gain(int grade, int rank) {
        return ((1 << grade) - 1) * Math.log(2) / Math.log(rank + 1);
    }

    Score score(Outcome result, int k) {
        Query q = queries.get(result.requestId);
        require(q != null && k > 0, "未知题号或无效 K");
        boolean answerable = q.grades().containsValue(2);
        boolean independent = result.requestId.startsWith("dev-independent-");
        Set<String> seen = new HashSet<>();
        Set<String> combined = new HashSet<>();
        int best = 0, matched = 0, violations = 0, rank = 0;
        double dcg = 0, mrr = 0;
        for (Hit hit : result.hits) {
            rank++;
            // 非法和重复位置不补位，K 外泄漏也要记录。
            if (!valid(q, hit) || !seen.add(hit.documentId)) {
                violations++;
                continue;
            }
            if (rank > k) continue;
            int grade = q.grades().getOrDefault(hit.documentId, 0);
            if (grade == 0) continue;
            matched++;
            if (mrr == 0) mrr = 1.0 / rank;
            dcg += gain(grade, rank);
            Set<String> supported = new HashSet<>();
            for (Evidence fact : q.facts()) {
                if (!fact.verdict().equals("SUPPORT") || !hit.retained.contains(fact.factor())) continue;
                boolean location = fact.factor().equals("小区") && !fact.object().startsWith("listing:");
                if (location || fact.object().equals(hit.documentId)) supported.add(fact.factor());
            }
            best = Math.max(best, supported.size());
            combined.addAll(supported);
        }
        int supported = independent ? combined.size() : best;
        int required = q.required().size();
        boolean complete = answerable && supported == required;
        Boolean falseClaim = result.claimedComplete == null || complete ? null : result.claimedComplete;
        List<Integer> ideal = q.grades().values().stream().sorted(Comparator.reverseOrder()).limit(k).toList();
        double idealDcg = 0;
        for (int i = 0; i < ideal.size(); i++) idealDcg += gain(ideal.get(i), i + 1);
        return new Score(answerable, result.error != null, supported, required, complete, falseClaim, violations,
                q.grades().isEmpty() ? 0 : (double) matched / q.grades().size(),
                (double) matched / k, mrr, idealDcg == 0 ? 0 : dcg / idealDcg);
    }

    private static Double ratio(double numerator, int denominator) {
        return denominator == 0 ? null : numerator / denominator;
    }

    private static Summary summarize(List<Score> scores) {
        int answerable = 0, complete = 0, failed = 0, violations = 0, assessed = 0, falseClaims = 0;
        double coverage = 0, recall = 0, precision = 0, mrr = 0, ndcg = 0;
        for (Score score : scores) {
            if (score.failed) failed++;
            violations += score.violations;
            if (score.falseClaim != null) {
                assessed++;
                if (score.falseClaim) falseClaims++;
            }
            // 空答、异常留在可答分母。无合法答案的题只核违规及错误支持。
            if (!score.answerable) continue;
            answerable++;
            if (score.complete) complete++;
            coverage += (double) score.supported / score.required;
            recall += score.recall;
            precision += score.precision;
            mrr += score.mrr;
            ndcg += score.ndcg;
        }
        return new Summary(scores.size(), answerable, failed, violations, assessed, ratio(falseClaims, assessed),
                ratio(complete, answerable), ratio(coverage, answerable), ratio(recall, answerable),
                ratio(precision, answerable), ratio(mrr, answerable), ratio(ndcg, answerable));
    }

    Report report(Run run) {
        require(manifest.equals(run.dataset) && run.sourceSha.matches("[a-f0-9]{40}")
                && run.stage != null && !run.conditions.isBlank() && !run.strategy.isBlank()
                && !run.runId.isBlank(), "缺少可比版本或开发组数据不符");
        Map<String, Score> details = new TreeMap<>();
        Map<String, List<Score>> groups = new TreeMap<>();
        for (Outcome result : run.outcomes) {
            Score row = score(result, run.k);
            Query query = queries.get(result.requestId);
            require(run.k <= query.request().candidateLimit(), "超出请求上限的 K");
            if (run.stage == Stage.RECALL || run.stage == Stage.RERANK) {
                int max = run.stage == Stage.RECALL ? query.request().recall().capacity()
                        : query.request().rerankCandidates();
                require(result.hits.size() <= max, "阶段候选超过物理上限");
            }
            if (run.stage == Stage.RETURN || run.stage == Stage.DOMAIN) {
                require(result.hits.size() <= query.request().candidateLimit(), "返回量越界");
            }
            require(details.putIfAbsent(result.requestId, row) == null, "同一题重复");
            String type = result.requestId.split("-")[1];
            groups.computeIfAbsent(type, key -> new ArrayList<>()).add(row);
            if (type.equals("same") || type.equals("independent")) {
                groups.computeIfAbsent("target", key -> new ArrayList<>()).add(row);
            }
        }
        require(details.keySet().equals(queries.keySet()), "缺少题目，失败项须显式提交");
        Map<String, Summary> summaries = new TreeMap<>();
        groups.forEach((name, scores) -> summaries.put(name, summarize(scores)));
        summaries.put("all", summarize(List.copyOf(details.values())));
        return new Report(summaries, details);
    }

    Difference compare(Run a, Run b) {
        require(a.k == b.k && a.stage == b.stage && Objects.equals(a.conditions, b.conditions),
                "阶段、K 或环境版本不可比");
        Report base = report(a), candidate = report(b);
        List<String> gained = new ArrayList<>(), lost = new ArrayList<>();
        base.details.forEach((id, before) -> {
            boolean now = candidate.details.get(id).complete;
            if (!before.complete && now) gained.add(id);
            if (before.complete && !now) lost.add(id);
        });
        Map<String, Delta> changes = new TreeMap<>();
        base.groups.forEach((name, before) -> {
            Summary after = candidate.groups.get(name);
            changes.put(name, new Delta(delta(before.completeRate, after.completeRate),
                    delta(before.coverage, after.coverage), delta(before.recall, after.recall),
                    delta(before.precision, after.precision), delta(before.mrr, after.mrr),
                    delta(before.ndcg, after.ndcg), after.failed - before.failed, after.violations - before.violations));
        });
        return new Difference(base, candidate, changes, gained, lost);
    }

    RepeatCheck repeat(Run first, Run second) {
        require(!Objects.equals(first.runId, second.runId), "重复回放必须使用独立运行编号");
        require(Objects.equals(first.sourceSha, second.sourceSha) && Objects.equals(first.strategy, second.strategy)
                && Objects.equals(first.conditions, second.conditions) && first.stage == second.stage
                && first.k == second.k, "同版回放的源码、策略、环境、阶段或 K 不一致");
        // 两轮分别核验清单、题号、数量与越权命中，不能只比较共同出现的题目。
        Summary a = report(first).groups.get("all");
        Summary b = report(second).groups.get("all");
        Map<String, Integer> positions = new HashMap<>();
        for (int i = 0; i < second.outcomes.size(); i++) positions.put(second.outcomes.get(i).requestId, i);
        Map<String, Set<Drift>> differences = new TreeMap<>();
        for (int i = 0; i < first.outcomes.size(); i++) {
            Outcome before = first.outcomes.get(i);
            int j = positions.get(before.requestId);
            Outcome after = second.outcomes.get(j);
            Set<Drift> drift = EnumSet.noneOf(Drift.class);
            if (i != j) drift.add(Drift.REQUEST_ORDER);
            if (before.error != after.error) drift.add(Drift.ERROR);
            if (!Objects.equals(before.claimedComplete, after.claimedComplete)) drift.add(Drift.CLAIM);
            compareHits(before.hits, after.hits, drift);
            if (!drift.isEmpty()) differences.put(before.requestId, drift);
        }
        return new RepeatCheck(a.count, a.failed, b.failed, a.violations, b.violations, differences);
    }

    private static void compareHits(List<Hit> first, List<Hit> second, Set<Drift> drift) {
        if (first.equals(second)) return;
        // 比较完整池，包括 K 之外的命中。按同一文档的出现顺序配对，不把换位误报为版本漂移。
        Map<String, Deque<Hit>> remaining = new HashMap<>();
        for (Hit hit : second) remaining.computeIfAbsent(hit.documentId, ignored -> new ArrayDeque<>()).add(hit);
        for (Hit a : first) {
            Deque<Hit> matches = remaining.get(a.documentId);
            if (matches == null || matches.isEmpty()) {
                drift.add(Drift.CANDIDATES);
                continue;
            }
            Hit b = matches.removeFirst();
            if (a.revision != b.revision) drift.add(Drift.REVISION);
            if (!a.contentHash.equals(b.contentHash)) drift.add(Drift.CONTENT_HASH);
            if (!a.retained.equals(b.retained)) drift.add(Drift.EVIDENCE);
        }
        if (first.size() != second.size()) drift.add(Drift.CANDIDATES);
        if (!drift.contains(Drift.CANDIDATES)
                && !first.stream().map(Hit::documentId).toList().equals(second.stream().map(Hit::documentId).toList())) {
            drift.add(Drift.RANK_ORDER);
        }
    }

    private static Double delta(Double before, Double after) {
        return before == null || after == null ? null : after - before;
    }

    private static Map<String, Object> identity(Run run) {
        return Map.of("runId", run.runId, "sourceSha", run.sourceSha, "dataset", run.dataset,
                "conditions", run.conditions, "strategy", run.strategy, "stage", run.stage, "k", run.k);
    }

    public static void main(String[] args) throws IOException {
        if (args.length > 0 && "--repeat".equals(args[0])) {
            require(args.length == 5, "用法：RagOfflineScore --repeat <数据根目录> <首轮> <次轮> <新报告>");
            var scorer = new RagOfflineScore(Path.of(args[1]));
            Run first = JSON.readValue(Path.of(args[2]).toFile(), Run.class);
            Run second = JSON.readValue(Path.of(args[3]).toFile(), Run.class);
            RepeatCheck check = scorer.repeat(first, second);
            RagDataset.write(Path.of(args[4]), Map.of("first", identity(first), "second", identity(second), "repeat", check));
            // 保留差异证据，再以非零退出码阻止自动化将漂移或重复出现的违规判为通过。
            require(check.differences.isEmpty() && check.firstViolations == 0 && check.secondViolations == 0,
                    "回放存在差异或违规命中，请检查报告");
            return;
        }
        if (args.length != 3 && args.length != 4) {
            throw new IllegalArgumentException("用法：RagOfflineScore <数据根目录> <A.json> [候选.json] <新报告.json>");
        }
        RagOfflineScore scorer = new RagOfflineScore(Path.of(args[0]));
        Run a = JSON.readValue(Path.of(args[1]).toFile(), Run.class);
        if (args.length == 3) {
            RagDataset.write(Path.of(args[2]), Map.of("run", identity(a), "report", scorer.report(a)));
        } else {
            Run b = JSON.readValue(Path.of(args[2]).toFile(), Run.class);
            RagDataset.write(Path.of(args[3]), Map.of("a", identity(a), "b", identity(b), "diff", scorer.compare(a, b)));
        }
    }
}
