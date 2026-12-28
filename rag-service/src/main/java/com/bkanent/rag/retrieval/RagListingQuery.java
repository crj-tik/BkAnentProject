package com.bkanent.rag.retrieval;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static com.bkanent.rag.retrieval.RagListingTerms.FACTOR;

/** 仅识别有明确归属的房源资料查询。原文区间使用 Java 字符串的左闭右开下标。 */
final class RagListingQuery {
    enum Kind { SINGLE, FILTERED, SAME, INDEPENDENT, UNSUPPORTED }
    enum Reason { READY, SINGLE, CONDITIONS, AMBIGUOUS, OTHER_DOMAIN, NEGATED, TOO_MANY }
    enum Aspect {
        TRAFFIC("交通"), SCHOOL("学区"), DECORATION("装修");
        final String label;
        Aspect(String label) { this.label = label; }
    }

    record Goal(String anchor, Aspect aspect, int start, int end, boolean preference, String qualifier) {
        @Override public String toString() { return "Goal[" + aspect + "," + start + ".." + end + "]"; }
    }

    enum Modifier { PREFERENCE, NEGATION, REQUIRED }
    record Scope(Modifier modifier, int start, int end) { }

    record Intent(Kind kind, Reason reason, List<Goal> goals, List<Scope> scopes) {
        Intent {
            goals = List.copyOf(goals);
            scopes = List.copyOf(scopes);
        }
        Intent(Kind kind, Reason reason, List<Goal> goals) { this(kind, reason, goals, List.of()); }
        List<Goal> required() { return goals.stream().filter(g -> !g.preference()).toList(); }
    }

    // 只做等长全半角折叠，保持数字、单位、地名及在原句中的下标，不做全局同音替换。
    static String normalize(String input) {
        var out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= '！' && c <= '～') c -= 0xfee0;
            out.append(Character.isWhitespace(c) || Character.isSpaceChar(c) ? ' ' : c);
        }
        return out.toString();
    }

    private static final Pattern OUTSIDE = Pattern.compile("客户|历史|我的偏好|成交|政策|资格|上次|上周|上回|之前|刚才|上一套|那一?套|记忆|跨区|贷款|税费|天气");
    private static final Pattern NEGATIVE = Pattern.compile("不|(?<!分)别|没|无|排除|禁止|拒绝|避免|非|勿|免谈");
    private static final Pattern OPTIONAL = Pattern.compile("最好|优先|偏好|希望|尽量");
    private static final Pattern REQUIRED = Pattern.compile("必须|务必|一定要");
    private static final Pattern MODIFIER = Pattern.compile("(?<preferred>" + OPTIONAL + ")|(?<required>" + REQUIRED + ")|" + NEGATIVE);
    private static final Pattern BOUNDARY = Pattern.compile("[,、;。?!]|以及|并且|还有|和|与");
    private static final Pattern CONDITION = Pattern.compile("总价|预算|面积|户型|楼层|[0-9一二两三四五六七八九十] *[万平房室]|㎡|以上|以内|以下|单价");
    private static final Pattern EXTRA = Pattern.compile("朝向|采光|车位|电梯|阳台|物业|楼龄|租金|噪音|配套|房龄");
    private static final Pattern DIFFERENT = Pattern.compile("^(?:请|帮我)?分别(?:查询|查找|查看|了解|查|看)? *");
    private static final Pattern SAME = Pattern.compile("同一套(?:房源|房子|房)?|同一房源|哪套房(?:子)?|同时(?:有|查到|具备|包含)?");
    private static final Pattern PLACE = Pattern.compile("[\\p{IsHan}a-zA-Z0-9·. -]{1,48}");
    private static final Pattern VAGUE = Pattern.compile("这套|这边|这里|那里|那边|该小区|这个|那个|某个|另一个|另一套|前者|后者|它|此处|上述|同上|刚刚|分别|的|以及|还有|或|都要|和|与|附近|靠近|最近|近$|有没有|要求|比较|更好|必须|务必|一定要");
    private static final Pattern NAMED_PLACE = Pattern.compile("(?:花园|小区|公寓|新城|家园|社区|苑|里|湾|庭)(?:·[0-9A-Za-z]+栋)? *的");
    private static final Pattern END = Pattern.compile("(?:的?(?:相关)?(?:信息|说明|记录|资料|情况|细节))?(?:的房子|的房源|都齐全|齐全)?[。?!]?");
    private static final Pattern JOIN = Pattern.compile("(?:的?(?:信息|说明|记录|资料|情况))?(?:、|,|;|和|与|及|以及|并且|还有)(?:最好|优先|偏好|希望|尽量|必须|务必|一定要)?(?:有|看)?");

    static Intent parse(String original) {
        if (original.length() > 512) return reject(Reason.AMBIGUOUS);
        String text = normalize(original);
        var intent = interpret(text);
        // 即使整题退出，也保留修饰语在原文的作用区间。区间不能转为过滤、许可或正向扩展。
        var scopes = new ArrayList<Scope>();
        var markers = MODIFIER.matcher(text);
        while (markers.find()) {
            var modifier = markers.group("preferred") != null ? Modifier.PREFERENCE
                    : markers.group("required") != null ? Modifier.REQUIRED : Modifier.NEGATION;
            var boundary = BOUNDARY.matcher(text).region(markers.end(), text.length());
            int end = boundary.find() ? boundary.start() : text.length();
            scopes.add(new Scope(modifier, markers.start(), end));
        }
        return new Intent(intent.kind(), intent.reason(), intent.goals(), scopes);
    }

    private static Intent interpret(String text) {
        if (OUTSIDE.matcher(text).find()) return reject(Reason.OTHER_DOMAIN);
        if (NEGATIVE.matcher(text).find()) return reject(Reason.NEGATED);
        if (EXTRA.matcher(text).find()) return reject(Reason.TOO_MANY);
        var separate = DIFFERENT.matcher(text.stripLeading());
        if (separate.find()) {
            int start = text.length() - text.stripLeading().length() + separate.end();
            return independent(text, start);
        }
        if (text.contains("分别") || text.contains("或者") || text.contains("或是")) return reject(Reason.AMBIGUOUS);
        return same(text);
    }

    private static Intent independent(String text, int start) {
        if (Pattern.compile("(?:^|[,、;]) *(?:[,、;]|$)").matcher(text.substring(start)).find()) {
            return reject(Reason.AMBIGUOUS);
        }
        var items = Pattern.compile("[^,、;]+").matcher(text).region(start, text.length());
        var goals = new ArrayList<Goal>();
        while (items.find()) {
            if (goals.size() == 3) return reject(Reason.TOO_MANY);
            String item = items.group();
            int boundary = item.lastIndexOf('的');
            if (boundary < 1) return reject(Reason.AMBIGUOUS);
            String anchor = item.substring(0, boundary).strip();
            var factor = FACTOR.matcher(item).region(boundary + 1, item.length());
            if (!validAnchor(anchor) || !factor.find() || !item.substring(boundary + 1, factor.start()).isBlank()
                    || !END.matcher(item.substring(factor.end()).strip()).matches()
                    || goals.stream().anyMatch(g -> g.anchor().equals(anchor))) return reject(Reason.AMBIGUOUS);
            goals.add(RagListingTerms.goal(factor.group(), items.start() + factor.start(), anchor, false));
        }
        return goals.size() < 2 ? reject(Reason.AMBIGUOUS) : new Intent(Kind.INDEPENDENT, Reason.READY, goals);
    }

    private static Intent same(String text) {
        var marker = SAME.matcher(text);
        int from = marker.find() ? marker.end() : 0;
        // 地名中可能含“地铁”等类别词，先识别带地名后缀的完整对象再搜因素。
        var place = NAMED_PLACE.matcher(text);
        int start = from == 0 && place.find() ? place.end() : from;
        var factors = FACTOR.matcher(text).region(start, text.length());
        if (!factors.find()) return simple(text, List.of());
        String prefix = text.substring(0, factors.start()).strip();
        boolean preferred = OPTIONAL.matcher(prefix).find();
        String subject = from == 0 ? prefix : text.substring(0, marker.start());
        if (from > 0 && !text.substring(from, factors.start()).replace(" ", "")
                .matches("(?:的|有|能|查到|具备|包含|最好|优先|偏好|希望|尽量|必须|务必|一定要)*")) return reject(Reason.AMBIGUOUS);
        String anchor = subject.strip().replaceFirst("^(?:请问,|请|帮我)? *(?:查找|查询|查看|查一下|找|看|查|在)? *", "")
                .replaceFirst(" *的$", "").strip();
        if (from == 0) {
            anchor = anchor.replaceFirst("(?:最好|优先|偏好|希望|尽量|必须|务必|一定要)(?:有|看)?$", "")
                    .strip().replaceFirst(" *的$", "").strip();
        }
        if (CONDITION.matcher(anchor).find()) return simple(text, List.of());
        if (!anchor.isEmpty() && !validAnchor(anchor)) return reject(Reason.AMBIGUOUS);

        var goals = new ArrayList<Goal>();
        int last = factors.start();
        do {
            String gap = text.substring(last, factors.start()).replace(" ", "");
            if (!goals.isEmpty() && !JOIN.matcher(gap).matches()) return reject(Reason.AMBIGUOUS);
            // 只允许明确的必要性标记结束偏好范围，不能把后续必需因素误留在偏好内。
            if (REQUIRED.matcher(gap).find()) preferred = false;
            else if (OPTIONAL.matcher(gap).find()) preferred = true;
            var next = RagListingTerms.goal(factors.group(), factors.start(), anchor, preferred);
            // 只有原词相同才合并，不能把地铁和公交两个具体要求缩成一次交通检索。
            var duplicate = goals.stream().filter(g -> g.aspect() == next.aspect()).findFirst();
            if (duplicate.isEmpty()) goals.add(next);
            else if (duplicate.get().preference() != preferred
                    || !text.substring(duplicate.get().start(), duplicate.get().end()).equals(factors.group())) {
                return reject(Reason.AMBIGUOUS);
            }
            last = factors.end();
        } while (factors.find());
        if (goals.stream().filter(g -> !g.preference()).count() < 2) return simple(text, goals);
        if (!END.matcher(text.substring(last).replace(" ", "")).matches()) return reject(Reason.AMBIGUOUS);
        return new Intent(Kind.SAME, Reason.READY, goals);
    }

    private static boolean validAnchor(String anchor) {
        return PLACE.matcher(anchor).matches() && !VAGUE.matcher(anchor).find()
                && !OPTIONAL.matcher(anchor).find() && !CONDITION.matcher(anchor).find();
    }

    private static Intent simple(String text, List<Goal> goals) {
        return CONDITION.matcher(text).find() ? new Intent(Kind.FILTERED, Reason.CONDITIONS, goals)
                : new Intent(Kind.SINGLE, Reason.SINGLE, goals);
    }

    private static Intent reject(Reason reason) { return new Intent(Kind.UNSUPPORTED, reason, List.of()); }
}
