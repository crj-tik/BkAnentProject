package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.RagCandidate;
import com.bkanent.rag.retrieval.RagListingQuery.Aspect;
import com.bkanent.rag.retrieval.RagListingQuery.Intent;
import com.bkanent.rag.retrieval.RagListingQuery.Kind;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 只评估已复核房源的资料是否存在，不能据此判定质量、距离达标或入学资格。 */
final class RagListingEvidence {
    enum State { SUPPORT, REFUTED, CONFLICT, UNKNOWN, DESCRIPTION_ONLY }
    record Key(String documentId, long version, int goal) {
        @Override public String toString() { return "Key[goal=" + goal + "]"; }
    }
    record Coverage(int covered, int required, Map<State, Integer> counts) { }
    record Assessment(Map<Key, State> cells, Coverage coverage, Set<Aspect> available) {
        @Override public String toString() { return coverage.toString(); }
    }

    static Assessment assess(Intent intent, List<RagCandidate> candidates) {
        var required = intent.required();
        var cells = new HashMap<Key, State>();
        var counts = new EnumMap<State, Integer>(State.class);
        var available = java.util.EnumSet.noneOf(Aspect.class);
        var independent = new HashSet<Integer>();
        int best = 0;
        for (var doc : candidates) {
            var fields = Fields.read(doc.content());
            if (fields.matches("")) {
                for (var goal : required) {
                    if (fields.values().containsKey(goal.aspect().label)) available.add(goal.aspect());
                }
            }
            int supported = 0;
            for (int i = 0; i < required.size(); i++) {
                var goal = required.get(i);
                if (!fields.matches(goal.anchor())) continue;
                var key = new Key(doc.documentId(), doc.projectionVersion(), i);
                var value = fields.state(goal);
                if (cells.putIfAbsent(key, value) == null) counts.merge(value, 1, Integer::sum);
                if (value == State.SUPPORT) {
                    supported++;
                    independent.add(i);
                }
            }
            // 同一套房的证据只能取单篇当前版本的最大覆盖，不跨房源或修订求并集。
            best = Math.max(best, supported);
        }
        int covered = intent.kind() == Kind.INDEPENDENT ? independent.size() : best;
        return new Assessment(Map.copyOf(cells), new Coverage(covered, required.size(), Map.copyOf(counts)),
                Set.copyOf(available));
    }

    private static final Pattern EMPTY = Pattern.compile("暂无|未知|待核|待定|撤回|未提供|不详|待补|没有记录|无资料|无信息");
    private static final Pattern NEGATIVE = Pattern.compile("没有|无地铁|无公交|无学区|未装修|不属于|不在划片|未划片|不通|未开通|已停运|已拆除|已取消|已失效|不再|并非");
    private static final Pattern UNCONFIRMED = Pattern.compile("规划|拟建|预计|在建|计划|将于|有望|可能|意向|传闻|待确认|曾经|往年|原为|旧记录");
    private static final Pattern CONFLICT = Pattern.compile("冲突|矛盾|另记|又记|不一致");
    private static final Pattern TRAFFIC = Pattern.compile("[0-9]+\\s*(?:公里|米|分钟).{0,30}站|站.{0,20}[0-9]+\\s*(?:公里|米|分钟)|[0-9]+号线");
    private static final Pattern SCHOOL = Pattern.compile("(?:小学|中学|学校).{0,12}(?:划片|学区)|(?:划片|学区).{0,12}(?:小学|中学|学校)");
    private static final Pattern DECORATION = Pattern.compile("[0-9]{4}年.{0,20}(?:装修|翻新|完工)|木地板|瓷砖|毛坯|精装交付");

    private record Fields(Map<String, Set<String>> values, String description) {
        static Fields read(String content) {
            var parts = content.split("[\\r\\n]", 2);
            var values = new HashMap<String, Set<String>>();
            for (String field : RagListingQuery.normalize(parts[0]).split(";")) {
                int colon = field.indexOf(':');
                if (colon > 0) values.computeIfAbsent(field.substring(0, colon).strip(), k -> new HashSet<>())
                        .add(field.substring(colon + 1).strip());
            }
            return new Fields(values, parts.length > 1 ? parts[1] : "");
        }

        boolean matches(String anchor) {
            var titles = values.getOrDefault("房源标题", Set.of());
            if (titles.size() != 1) return false;
            String title = titles.iterator().next();
            return !title.isBlank() && (anchor.isEmpty() || title.equals(anchor) || title.startsWith(anchor + "·"));
        }

        State state(RagListingQuery.Goal goal) {
            Aspect aspect = goal.aspect();
            var entries = values.getOrDefault(aspect.label, Set.of());
            if (entries.size() > 1) return State.CONFLICT;
            String value = entries.isEmpty() ? "" : entries.iterator().next();
            if (CONFLICT.matcher(value).find()) return State.CONFLICT;
            if (value.isBlank() || value.equalsIgnoreCase("null") || EMPTY.matcher(value).find()
                    || value.equals(aspect.label)) {
                return description.contains(aspect.label) ? State.DESCRIPTION_ONLY : State.UNKNOWN;
            }
            if (!value.contains(goal.qualifier())) return State.UNKNOWN;
            if (NEGATIVE.matcher(value).find()) return State.REFUTED;
            // 规划、传闻和历史状态不能证明当前事实，即使正文出现线路号或装修年份。
            if (UNCONFIRMED.matcher(value).find()) return State.UNKNOWN;
            var pattern = switch (aspect) {
                case TRAFFIC -> TRAFFIC;
                case SCHOOL -> SCHOOL;
                case DECORATION -> DECORATION;
            };
            return pattern.matcher(value).find() ? State.SUPPORT : State.UNKNOWN;
        }

        @Override public String toString() { return "Fields[REDACTED]"; }
    }
}
