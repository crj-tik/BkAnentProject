package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagFailurePolicy;
import com.bkanent.common.rag.RagSearchMode;

import java.util.*;

import static com.bkanent.rag.evaluation.RagLiveBusiness.*;

/** 固定兼容清单和真实许可的独立证据。只接受按实际行为分类的观测，不接受通用 PASS。 */
final class RagLiveCompatibility {
    record Case(String category, String key, String source, String observed, String evidenceSha) { }
    record Permit(String authorization, String scenario, RagFailurePolicy policy, String space, String source, String requestSha,
                  String callbackRequestSha, List<String> pool, List<String> permitted, List<String> rerankInput,
                  List<String> returned, String error, boolean degraded, int callbacks, String evidenceSha,
                  RagLiveReview.Meter meter) { }

    private static final Map<String, String> EXPECTED = Map.ofEntries(
            Map.entry("mode/empty", "EMPTY_NO_RERANK"), Map.entry("mode/refill", "ONE_DOMAIN_REFILL"),
            Map.entry("mode/max", "MAX_COUNTS"), Map.entry("mode/min", "MIN_COUNTS"),
            Map.entry("mode/overflow", "INVALID_ARGUMENT"), Map.entry("mode/underflow", "INVALID_ARGUMENT"),
            Map.entry("mode/pool", "INVALID_ARGUMENT"), Map.entry("mode/disabled", "NO_RETRIEVAL"),
            Map.entry("auth/tamper", "AUTHENTICATION_FAILED"), Map.entry("auth/expired", "AUTHENTICATION_EXPIRED"),
            Map.entry("auth/withdraw", "RECHECK_DENIED"), Map.entry("auth/private", "OWNER_ONLY"),
            Map.entry("auth/wrong-owner", "DENIED_BEFORE_RECALL"), Map.entry("auth/grant-down", "ZERO_CALLBACKS"),
            Map.entry("auth/service", "FORBIDDEN"), Map.entry("auth/admin", "ADMIN_OPERATIONS"),
            Map.entry("index/duplicate", "IDEMPOTENT"), Map.entry("index/conflict", "INDEX_CONFLICT"),
            Map.entry("index/deleted", "INVISIBLE"), Map.entry("index/partial", "INVISIBLE"),
            Map.entry("index/replay", "REPLAYED"), Map.entry("index/missing", "INVISIBLE"),
            Map.entry("fault/es", "TIMEOUT"), Map.entry("fault/vector", "KEYWORD_DEGRADED"),
            Map.entry("fault/rerank", "RANK_FUSION"), Map.entry("fault/dimension", "DIMENSION_REJECTED"),
            Map.entry("fault/profile", "SCORING_PROFILE_MISMATCH"), Map.entry("fault/ledger", "DEPENDENCY_UNAVAILABLE"),
            Map.entry("fault/cancel", "CANCELLED_RELEASED"));

    static Map<String, String> expectations() {
        var expected = new HashMap<>(EXPECTED);
        for (var mode : RagSearchMode.values()) {
            for (var policy : RagFailurePolicy.values()) {
                expected.put("mode/" + mode + "-" + policy + "-true", mode.name());
            }
        }
        return expected;
    }

    static void review(List<RagDataset.Scenario> scenarios, List<Case> cases, List<Permit> permits) {
        var expected = expectations();
        // 先校验冻结清单全部 53 个唯一键，再只接收 41 项现行证据，不能用历史记录抵数。
        var frozen = new HashSet<>(expected.keySet());
        for (var mode : RagSearchMode.values()) {
            for (var policy : RagFailurePolicy.values()) frozen.add("mode/" + mode + "-" + policy + "-false");
        }
        require(scenarios.size() == 53 && expected.size() == 41 && frozen.equals(new HashSet<>(scenarios.stream()
                .map(row -> row.category() + "/" + row.key()).toList())), "scenarioManifest");
        for (var row : cases) {
            String key = row.category() + "/" + row.key();
            String outcome = expected.remove(key);
            require(outcome != null && outcome.equals(row.observed()) && "REAL".equals(row.source())
                    && RagLiveReview.sha(row.evidenceSha()), "compatibility");
        }
        require(expected.isEmpty(), "missingScenarios");
        var remaining = new HashSet<String>();
        for (var auth : List.of("versioned")) {
            for (var scenario : List.of("partial", "revoked", "unavailable", "outside")) {
                for (var policy : RagFailurePolicy.values()) remaining.add(auth + "/" + scenario + "/" + policy);
            }
        }
        var ids = new HashSet<String>();
        for (var row : permits) {
            require(remaining.remove(row.authorization() + "/" + row.scenario() + "/" + row.policy())
                    && ids.add(row.requestSha()), "permitCase");
            verifyPermit(row);
        }
        require(remaining.isEmpty(), "missingPermits");
    }

    static void verifyPermit(Permit row) {
        // KI-413 旧约束空间没有回调。候选指纹必须绑定文档、版本及正文摘要，顺序取融合池。
        require(PRIVATE.equals(row.space()) && "REAL".equals(row.source()) && row.callbacks() == 1
                && RagLiveReview.sha(row.evidenceSha()) && RagLiveReview.sha(row.requestSha())
                && row.requestSha().equals(row.callbackRequestSha()) && !row.degraded()
                && !row.pool().isEmpty() && row.pool().stream().allMatch(RagLiveReview::sha)
                && Set.copyOf(row.pool()).size() == row.pool().size(), "permitBinding");
        RagLiveReview.validate(row.meter(), "unavailable".equals(row.scenario()));
        require(row.meter().logical() == 1, "permitCount");
        var allowed = Set.copyOf(row.permitted());
        require(allowed.size() == row.permitted().size(), "duplicatePermit");
        switch (row.scenario()) {
            case "partial" -> require(row.error() == null && !allowed.isEmpty() && allowed.size() < row.pool().size()
                    && row.pool().containsAll(allowed)
                    && row.rerankInput().equals(row.pool().stream().filter(allowed::contains).toList())
                    && allowed.containsAll(row.returned()) && Set.copyOf(row.returned()).size() == row.returned().size(),
                    "permitSubset");
            case "revoked" -> require(row.error() == null && allowed.isEmpty() && row.rerankInput().isEmpty()
                    && row.returned().isEmpty(), "revoked");
            case "unavailable", "outside" -> require("DEPENDENCY_UNAVAILABLE".equals(row.error())
                    && row.rerankInput().isEmpty() && row.returned().isEmpty()
                    && (row.scenario().equals("outside") ? !row.pool().containsAll(allowed) : allowed.isEmpty()),
                    "permitFailure");
            default -> throw new IllegalArgumentException("permitScenario");
        }
    }
}
