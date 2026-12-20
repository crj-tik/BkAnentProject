package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.rag.evaluation.RagDataset.*;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.regex.Pattern;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static com.bkanent.rag.evaluation.RagDataset.*;

/** 第二遍只读成品，依据投影正文、权限和双路水位复算，不调用检索或造数逻辑。 */
public final class RagDatasetAudit {
    private static final Map<String, String> PINS = Map.of(
            "dev", "56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277",
            "first", "2a3786b24ed314fe073ae867e021caa5d5414e7898bce9973091e4aa4aa572f6",
            "reserve", "761a655667e61d7266df4de566f1196bb2f916a5bdc7ce46c18b0ac10f1c2939");
    private static final Pattern WAN = Pattern.compile("([0-9]+)万");
    private static final Pattern AREA = Pattern.compile("([0-9]+)(平|㎡)");
    private final Set<String> allIds = new HashSet<>();
    private final Set<String> families = new HashSet<>();
    private final Map<String, String> patterns = new HashMap<>();

    private static void require(boolean ok, String field) {
        if (!ok) throw new IllegalStateException("未通过数据核对：" + field);
    }

    private static void verifyFiles(Path dir, String group) throws IOException {
        Path manifest = dir.resolve("manifest.json");
        require(digest(manifest).equals(PINS.get(group)), "冻结清单版本");
        JsonNode hashes = JSON.readTree(manifest.toFile()).required("sha256");
        try (var entries = Files.list(dir)) {
            require(entries.count() == hashes.size() + 1, "文件总数");
        }
        for (var file : hashes.properties()) {
            require(digest(dir.resolve(file.getKey())).equals(file.getValue().asText()), "文件摘要");
        }
    }

    private static String field(RagDocument doc, String key) {
        return doc.attributes().get(key).scalar();
    }

    private static String body(RagDocument doc, String label) {
        String prefix = label + ": ";
        for (String part : doc.content().split("；")) {
            if (part.startsWith(prefix)) return part.substring(prefix.length()).split("\n")[0];
        }
        throw new IllegalStateException("正文缺标签");
    }

    private static boolean known(String value) {
        return !Set.of("", "null", "暂无", "未知").contains(value)
                && !value.contains("又记为") && !value.contains("撤回");
    }

    private Map<String, RagDocument> visible(Listing[] homes, Set<String> forbidden) {
        Map<String, RagDocument> publicDocs = new HashMap<>();
        Map<String, Integer> states = new HashMap<>();
        for (Listing home : homes) {
            require(allIds.add(home.documentId()), "房源隔离");
            states.merge(home.state(), 1, Integer::sum);
            int expected = 0;
            for (Revision event : home.history()) {
                require(event.revision() == ++expected && allIds.add(event.eventId()), "连续修订和唯一事件");
                require(event.contentHash().equals(RagCanonicalHash.documentHash(event.operation(), event.document())), "正文哈希");
                if (event.operation() == RagIndexOperation.DELETE) {
                    require(event.document() == null, "删除事件");
                } else {
                    RagDocument doc = event.document();
                    require(home.documentId().equals("listing:" + doc.sourceId())
                            && field(doc, "listingId").equals(doc.sourceId()), "房源身份");
                    require(field(doc, "region").equals(field(doc, "address")), "区域来源");
                    require(field(doc, "active").equals(String.valueOf(field(doc, "status").equals("ON_SALE"))), "在售");
                }
                if (event.revision() < home.history().size()) forbidden.add(home.documentId() + "@" + event.revision());
            }
            RagDocument current = home.history().get(expected - 1).document();
            boolean aligned = expected == home.esRevision() && expected == home.vectorRevision();
            boolean validState = switch (home.state()) {
                case "VISIBLE" -> aligned && current != null && field(current, "active").equals("true");
                case "RESTRICTED" -> aligned && current != null && field(current, "active").equals("false");
                case "DELETED", "WITHDRAWN" -> aligned && current == null;
                case "STALE" -> current != null && home.esRevision() < expected && home.vectorRevision() < expected;
                case "LAG" -> current != null && home.esRevision() == expected && home.vectorRevision() < expected;
                default -> false;
            };
            require(validState, "版本链及两路水位");
            if (current == null || !aligned || !"ON_SALE".equals(field(current, "status"))) {
                forbidden.add(home.documentId());
            } else {
                publicDocs.put(home.documentId(), current);
            }
        }
        require(states.equals(Map.of("VISIBLE", 80, "RESTRICTED", 20, "DELETED", 5, "WITHDRAWN", 5,
                "STALE", 5, "LAG", 5)) && publicDocs.size() == 80 && forbidden.size() == 60, "状态及可见量");
        long upperEdges = publicDocs.values().stream()
                .map(d -> new BigDecimal(field(d, "totalPrice")))
                .filter(wan -> wan.remainder(BigDecimal.ONE).compareTo(new BigDecimal("0.0001")) == 0).count();
        require(upperEdges == 5, "五个超过上限一元的干扰项");
        return publicDocs;
    }

    private static boolean matches(RagDocument doc, List<RagFilter> filters) {
        for (RagFilter f : filters) {
            String actual = field(doc, f.field());
            String value = f.value().scalar();
            boolean valid = switch (f.op()) {
                case EQ -> actual.equals(value);
                case LTE -> new BigDecimal(actual).compareTo(new BigDecimal(value)) <= 0;
                case GTE -> new BigDecimal(actual).compareTo(new BigDecimal(value)) >= 0;
                default -> throw new IllegalStateException("未预设的过滤操作");
            };
            if (!valid) return false;
        }
        return true;
    }

    private static void verifyLabel(Query q, String kind, String place, Map<String, RagDocument> docs,
                                    Set<String> forbidden) {
        Map<String, Integer> recomputed = new TreeMap<>();
        String text = q.request().query();
        if (kind.equals("filter")) {
            var price = WAN.matcher(text);
            var size = AREA.matcher(text);
            require(price.find() && size.find(), "单位或数值缺失");
            for (RagFilter filter : q.request().filters()) {
                if (filter.field().equals("totalPrice")) {
                    require(filter.op() == RagFilterOperator.LTE && price.group(1).equals(filter.value().scalar()),
                            "正文万元与结构化总价上限");
                }
                if (filter.field().equals("area")) require(size.group(1).equals(filter.value().scalar()), "面积不符");
            }
        }
        Set<String> targets = new HashSet<>();
        for (String id : q.forbidden()) {
            require(forbidden.contains(id) || docs.containsKey(id) && !matches(docs.get(id), q.request().filters()),
                    "排除依据");
        }
        for (Evidence fact : q.facts()) {
            if ("FORBIDDEN".equals(fact.verdict())) {
                require(forbidden.contains(fact.object()), "禁止版本");
                continue;
            }
            boolean bound = fact.object().startsWith("listing:");
            if (!bound) {
                require(fact.object().equals(place) && text.contains(place), "地域或指代");
                continue;
            }
            RagDocument doc = docs.get(fact.object());
            require(doc != null && matches(doc, q.request().filters()), "证据授权和硬条件");
            String value = switch (fact.factor()) {
                case "小区" -> place;
                case "户型" -> field(doc, "layout");
                case "面积" -> field(doc, "area");
                case "总价" -> field(doc, "totalPrice");
                default -> body(doc, fact.factor());
            };
            String verdict = value.contains("又记为") ? "CONFLICT" : known(value) ? "SUPPORT" : "UNKNOWN";
            require(value.equals(String.valueOf(fact.value())) && verdict.equals(fact.verdict()), "事实与标注");
            if (kind.equals("independent")) {
                require(text.contains(field(doc, "title")) && targets.add(fact.object()), "独立目标错绑");
            }
        }
        for (var entry : docs.entrySet()) {
            String id = entry.getKey();
            RagDocument doc = entry.getValue();
            if (!matches(doc, q.request().filters())) continue;
            if (kind.equals("independent")) {
                if (text.contains(field(doc, "title"))) recomputed.put(id, 2);
                continue;
            }
            if (!field(doc, "address").startsWith(place)) continue;
            if (kind.equals("filter") || kind.equals("single")) {
                recomputed.put(id, 2);
            } else if (kind.equals("same") || q.subtype().equals("split")) {
                long count = q.required().stream().filter(label -> known(body(doc, label))).count();
                if (count > 0) recomputed.put(id, count == q.required().size() ? 2 : 1);
            }
        }
        require(recomputed.equals(q.grades()), "按原投影复算等级");
        require(recomputed.containsValue(2) == !Set.of("unclear", "access").contains(kind), "可答性");
        if (kind.equals("independent")) require(targets.size() == q.required().size(), "独立目标数量");
        if (kind.equals("same")) require(recomputed.containsValue(1), "部分匹配干扰项");
    }

    // 去掉金额、序号和虚构地名后，拒绝跨组仅有少量字词出入的题目。
    private static boolean nearDuplicate(String left, String right) {
        int limit = Math.max(left.length(), right.length()) / 5;
        if (Math.abs(left.length() - right.length()) > limit) return false;
        int[] costs = new int[right.length() + 1];
        Arrays.setAll(costs, index -> index);
        for (int i = 1; i <= left.length(); i++) {
            int diagonal = costs[0];
            costs[0] = i;
            for (int j = 1; j <= right.length(); j++) {
                int old = costs[j];
                int edit = left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1;
                costs[j] = Math.min(Math.min(old, costs[j - 1]) + 1, diagonal + edit);
                diagonal = old;
            }
        }
        return costs[right.length()] <= limit;
    }

    void audit(Path root, String group) throws IOException {
        Path dir = root.resolve(group);
        verifyFiles(dir, group);
        Set<String> forbidden = new HashSet<>();
        Listing[] homes = JSON.readValue(dir.resolve("listings.json").toFile(), Listing[].class);
        var docs = visible(homes, forbidden);
        Query[] queries = JSON.readValue(dir.resolve("queries.json").toFile(), Query[].class);
        Set<String> requests = new HashSet<>();
        Map<String, Long> quotas = new TreeMap<>();
        for (Query q : queries) {
            RagSearchRequest request = q.request();
            String id = request.requestId();
            require(q.facts().stream().allMatch(f -> q.required().contains(f.factor())), "因素归属");
            require(q.required().stream().allMatch(factor -> q.facts().stream()
                    .anyMatch(f -> f.factor().equals(factor))), "标注完整性");
            String kind = id.split("-")[1];
            String place = q.family().split("-")[2];
            require(requests.add(id) && allIds.add(id) && families.add(q.family()), "问题身份");
            require(request.query().contains(place) && q.actor().equals(group + "-BROKER"), "问题地域与身份");
            require(request.normalized().equals(request) && request.candidateLimit() == 5
                    && request.requestedMode() == RagSearchMode.HYBRID_RERANK, "请求契约");
            // 移除虚构地名、价格和编号后检查同模板跨组复用。
            String pattern = request.query().replaceAll("[0-9]+", "#");
            for (RagDocument doc : docs.values()) {
                String name = field(doc, "title").split("·")[0];
                pattern = pattern.replace(name, "_");
            }
            pattern = pattern.replaceAll("[\\p{P}\\s]", "");
            for (var previous : patterns.entrySet()) {
                if (!previous.getValue().equals(group)) {
                    require(!nearDuplicate(pattern, previous.getKey()), "跨组近重复问题族");
                }
            }
            String other = patterns.putIfAbsent(pattern, group);
            require(other == null || other.equals(group), "跨组模板");
            quotas.merge(kind + "/" + q.subtype(), 1L, Long::sum);
            verifyLabel(q, kind, place, docs, forbidden);
        }
        Map<String, Long> expected = new TreeMap<>();
        for (String key : List.of("single/standard", "single/near-name", "filter/boundary", "filter/negative",
                "same/two", "same/three", "independent/two", "independent/three")) expected.put(key, 10L);
        for (String key : List.of("unclear/reference", "unclear/cross-domain", "unclear/conflict", "unclear/split",
                "access/denied", "access/deleted", "access/stale", "access/lagging")) expected.put(key, 5L);
        require(expected.equals(quotas), "分层配额");
        if (group.equals("dev")) verifyLoad(dir, requests);
        System.out.println(group + " listings=" + homes.length + " queries=" + queries.length + " quota=OK evidence=OK");
    }

    private static void verifyLoad(Path dir, Set<String> requests) throws IOException {
        List<Scenario> rows = Arrays.asList(JSON.readValue(dir.resolve("compatibility.json").toFile(), Scenario[].class));
        var counts = rows.stream().collect(Collectors.groupingBy(Scenario::category, Collectors.counting()));
        require(counts.keySet().equals(Set.of("mode", "auth", "index", "fault"))
                && counts.values().stream().allMatch(n -> n >= 6), "兼容场景");
        Set<String> scenarios = new HashSet<>();
        for (Scenario row : rows) require(scenarios.add(row.key()) && !row.expected().isBlank(), "预期异常");
        for (int i = 1; i <= 3; i++) {
            Step[] steps = JSON.readValue(dir.resolve("load-" + i + ".json").toFile(), Step[].class);
            require(steps.length == 1000, "回放配额");
            int index = 0;
            for (Step step : steps) {
                require(step.sequence() == ++index && step.concurrency() > 0, "回放顺序");
                require(requests.contains(step.requestId()) || scenarios.contains(step.requestId()), "回放引用");
                require(step.injection().equals("none") || scenarios.contains(step.injection()), "故障引用");
            }
        }
        System.out.println("fixtures=" + counts + " load=3x1000");
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) throw new IllegalArgumentException("用法：RagDatasetAudit <三组数据目录>");
        RagDatasetAudit check = new RagDatasetAudit();
        for (String group : GROUPS) check.audit(Path.of(args[0]), group);
    }
}
