package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagSearchRequest;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 首轮计划只持有查询和配额，所有分支共用入口验证后的不可变过滤列表。 */
record RagListingPlan(RagListingQuery.Intent intent, List<Branch> branches,
                      int keywordReserve, int vectorReserve, Decision decision) {
    static final String VERSION = "listing-factors-v1";
    enum Decision { FIXED, ORIGINAL, CAPACITY, TIME, CONCURRENCY, DUPLICATE, EXPANDED }

    record Branch(String text, int keywords, int vectors) {
        @Override public String toString() { return "Branch[" + keywords + "," + vectors + "]"; }
    }

    RagListingPlan { branches = List.copyOf(branches); }

    static RagListingPlan create(RagSearchRequest request, boolean enabled, long remainingNanos, int concurrency) {
        int k = request.recall().keywordCandidates(), v = request.recall().vectorCandidates();
        var original = new Branch(request.query(), k, v);
        if (!enabled) return single(original, null, Decision.FIXED);
        var intent = RagListingQuery.parse(original.text());
        var required = intent.required();
        int n = required.size();
        if (intent.reason() != RagListingQuery.Reason.READY || n < 2 || n > 3) {
            return single(original, intent, Decision.ORIGINAL);
        }
        // 除两路在途名额外还要给非试点留一个线程。每批至少保留一个毫秒计时单位。
        if (concurrency < 3) return single(original, intent, Decision.CONCURRENCY);
        if (remainingNanos < TimeUnit.MILLISECONDS.toNanos(n + 1)) return single(original, intent, Decision.TIME);
        int percent = n == 3 ? 15 : 20;
        int dk = k * percent / 100, dv = v * percent / 100;
        if (dk == 0 || dv == 0) return single(original, intent, Decision.CAPACITY);
        // 不允许预留挤占约定返回容量。首轮结束后不回收未使用的额度。
        int spare = k + v - request.candidateLimit();
        int rk = n == 3 ? Math.min(k / 10, spare) : 0;
        int rv = n == 3 ? Math.min(v / 10, spare - rk) : 0;
        var branches = new ArrayList<Branch>();
        branches.add(new Branch(original.text(), k - n * dk - rk, v - n * dv - rv));
        var seen = new HashSet<String>();
        String normalized = RagListingQuery.normalize(original.text());
        seen.add(normalized.strip());
        for (var goal : required) {
            String token = normalized.substring(goal.start(), goal.end());
            String label = goal.aspect().label;
            String expression = (goal.anchor() + " " + token + (token.contains(label) ? "" : " " + label)).strip();
            if (!seen.add(expression)) return single(original, intent, Decision.DUPLICATE);
            branches.add(new Branch(expression, dk, dv));
        }
        return new RagListingPlan(intent, branches, rk, rv, Decision.EXPANDED);
    }

    private static RagListingPlan single(Branch original, RagListingQuery.Intent intent, Decision decision) {
        return new RagListingPlan(intent, List.of(original), 0, 0, decision);
    }

    boolean expanded() { return decision == Decision.EXPANDED; }
}
