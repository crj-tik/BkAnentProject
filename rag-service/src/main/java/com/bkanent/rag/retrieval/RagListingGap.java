package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.rag.retrieval.RagListingEvidence.Assessment;
import com.bkanent.rag.retrieval.RagListingEvidence.Key;
import com.bkanent.rag.retrieval.RagListingEvidence.State;
import com.bkanent.rag.retrieval.RagListingPlan.Branch;
import com.bkanent.rag.retrieval.RagListingQuery.Goal;
import com.bkanent.rag.retrieval.RagListingQuery.Kind;

import java.util.List;

/** 只在首轮合格池上决定一次补检。流序号 0 为原句，其余序号对应必要因素的原文顺序。 */
record RagListingGap(Reason reason, int stream, Branch branch) {
    static final String VERSION = "listing-gap-v1";
    enum Reason { SHORTAGE, FACTOR, COVERED, NO_RESERVE, NO_FIELD, NO_EXPRESSION, BLOCKED }

    static RagListingGap decide(RagListingPlan plan, List<RagCandidate> unique, Assessment evidence, int limit) {
        if (!plan.expanded() || plan.keywordReserve() < 1 || plan.vectorReserve() < 1) return skip(Reason.NO_RESERVE);
        String original = plan.branches().get(0).text();
        // 唯一合格结果不足时先补原句，不能再为单因素多派一批。
        if (unique.size() < limit) return search(plan, Reason.SHORTAGE, 0, original);
        var coverage = evidence.coverage();
        if (coverage.covered() == coverage.required()) return skip(Reason.COVERED);

        var goals = plan.intent().required();
        boolean independent = plan.intent().kind() == Kind.INDEPENDENT;
        Reason reason = Reason.BLOCKED;
        for (int i = 0; i < goals.size(); i++) {
            var goal = goals.get(i);
            if (independent ? !missingIndependent(evidence, i)
                    : !missingOnBestDocument(unique, evidence, i)) continue;
            if (!evidence.available().contains(goal.aspect())) {
                reason = Reason.NO_FIELD;
                continue;
            }
            String expression = alternative(original, goal);
            if (expression == null || plan.branches().stream().anyMatch(b -> b.text().equals(expression))) {
                reason = Reason.NO_EXPRESSION;
                continue;
            }
            return search(plan, Reason.FACTOR, i + 1, expression);
        }
        return skip(reason);
    }

    private static boolean missingIndependent(Assessment evidence, int index) {
        // 已支持、明确反驳或互相矛盾的目标不再扩写。目标没有命中时仍需保留原锚点。
        return evidence.cells().entrySet().stream().filter(e -> e.getKey().goal() == index)
                .allMatch(e -> missing(e.getValue()));
    }

    private static boolean missingOnBestDocument(List<RagCandidate> unique, Assessment evidence, int index) {
        for (var doc : unique) {
            var cells = evidence.cells();
            if (!missing(cells.get(new Key(doc.documentId(), doc.projectionVersion(), index)))) continue;
            int supported = 0;
            for (int i = 0; i < evidence.coverage().required(); i++) {
                if (cells.get(new Key(doc.documentId(), doc.projectionVersion(), i)) == State.SUPPORT) supported++;
            }
            // 不跨房源拼证据，优先补能完善同一套房的缺项。
            if (supported == evidence.coverage().covered()) return true;
        }
        return false;
    }

    private static boolean missing(State state) {
        return state == State.UNKNOWN || state == State.DESCRIPTION_ONLY;
    }

    private static String alternative(String original, Goal goal) {
        // 只替换无修饰的类别词，不把特定地铁或公交要求放宽为一般出行。
        String token = RagListingQuery.normalize(original.substring(goal.start(), goal.end()));
        if (!goal.qualifier().isEmpty() || !goal.aspect().label.equals(token)) return null;
        String alias = switch (goal.aspect()) {
            case TRAFFIC -> "出行";
            case SCHOOL -> "划片学校";
            case DECORATION -> "装潢";
        };
        return (goal.anchor() + " " + alias).strip();
    }

    private static RagListingGap search(RagListingPlan plan, Reason reason, int stream, String text) {
        return new RagListingGap(reason, stream, new Branch(text, plan.keywordReserve(), plan.vectorReserve()));
    }

    private static RagListingGap skip(Reason reason) { return new RagListingGap(reason, -1, null); }
}
