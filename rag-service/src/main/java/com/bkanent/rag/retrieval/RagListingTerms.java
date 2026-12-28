package com.bkanent.rag.retrieval;

import com.bkanent.rag.retrieval.RagListingQuery.Aspect;
import com.bkanent.rag.retrieval.RagListingQuery.Goal;

import java.util.Comparator;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 仅限房源资料。词典随制品冻结，每个词只允许一次单向匹配。 */
final class RagListingTerms {
    static final String VERSION = "listing-zh-v1";
    record Term(Aspect aspect, String qualifier) { }

    private static final Term TRAFFIC = new Term(Aspect.TRAFFIC, "");
    private static final Term SCHOOL = new Term(Aspect.SCHOOL, "");
    private static final Term DECORATION = new Term(Aspect.DECORATION, "");
    private static final Term METRO = new Term(Aspect.TRAFFIC, "地铁");
    private static final Map<String, Term> TERMS = Map.ofEntries(
            Map.entry("交通", TRAFFIC), Map.entry("通勤", TRAFFIC), Map.entry("出行", TRAFFIC),
            Map.entry("轨道交通", new Term(Aspect.TRAFFIC, "轨道交通")),
            Map.entry("地铁信息", METRO), Map.entry("地铁", METRO),
            Map.entry("公交信息", new Term(Aspect.TRAFFIC, "公交")),
            Map.entry("学区", SCHOOL), Map.entry("划片学校", SCHOOL), Map.entry("划片", SCHOOL),
            Map.entry("装修", DECORATION), Map.entry("装潢", DECORATION));
    static final Pattern FACTOR = Pattern.compile(TERMS.keySet().stream()
            .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()))
            .map(Pattern::quote).collect(Collectors.joining("|")));

    static Goal goal(String token, int start, String anchor, boolean preference) {
        Term term = TERMS.get(token);
        return new Goal(anchor, term.aspect(), start, start + token.length(), preference, term.qualifier());
    }

    static String expression(String original, Goal goal, boolean supplement) {
        // 只能从原词区间生成，禁止再次解析派生结果或将具体交通方式放宽为一般出行。
        String token = RagListingQuery.normalize(original.substring(goal.start(), goal.end()));
        String label = goal.aspect().label;
        if (supplement) {
            if (!goal.qualifier().isEmpty() || !label.equals(token)) return null;
            token = switch (goal.aspect()) {
                case TRAFFIC -> "出行";
                case SCHOOL -> "划片学校";
                case DECORATION -> "装潢";
            };
        } else if (!token.contains(label)) {
            token += " " + label;
        }
        return (goal.anchor() + " " + token).strip();
    }

    private RagListingTerms() { }
}
