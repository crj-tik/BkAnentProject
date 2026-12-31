package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

/** D7 离线造数。只写新目录，不连接检索后端，不使用运行凭据。 */
public final class RagDataset {
    static final String SPACE = "listing.knowledge";
    static final int SEED = 53901;
    static final String VERSION = "listing-53901-v1";
    static final Instant CLOCK = Instant.parse("2026-12-01T00:00:00Z");
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    static final List<String> GROUPS = List.of("dev", "first", "reserve");
    private static final String[] DISTRICTS = {"青禾 澄川 沐松 宁汀 白栎", "临渚 锦石 容桥 翠榆 秋浦", "梅岑 雁泉 归帆 安棠 竹屿"};
    private static final String[] SUFFIXES = {"雅庭 云居 新苑 水岸", "山庄 南里 东坊 小筑", "西园 晴湾 书院 花城"};
    private static final String[] LABELS = {"交通", "学区", "装修"};

    record Home(long id, String name, String status, String layout, int area, BigDecimal priceWan,
                String traffic, String school, String finish, String description) {
        String address() { return name + "路" + (id % 100 + 1) + "号"; }
        String title() { return name + "·" + (id % 10 + 1) + "栋"; }
        String floorLevel() { return "中层"; }
        String verificationStatus() { return "VERIFIED"; }

        RagDocument projection() {
            String address = address();
            String title = title();
            Map<String, RagValue> fields = new TreeMap<>();
            fields.put("listingId", RagValue.string(Long.toString(id)));
            fields.put("title", RagValue.string(title));
            fields.put("address", RagValue.string(address));
            fields.put("region", RagValue.string(address));
            fields.put("layout", RagValue.string(layout));
            fields.put("area", RagValue.number(area));
            fields.put("totalPrice", RagValue.number(priceWan));
            fields.put("status", RagValue.string(status));
            fields.put("active", RagValue.bool(status.equals("ON_SALE")));
            fields.put("verified", RagValue.bool(true));
            fields.put("verificationStatus", RagValue.string(verificationStatus()));
            fields.put("ownerDomain", RagValue.string("listing-master-service"));
            fields.put("policyVersion", RagValue.string("listing-v2"));
            String content = "房源标题: " + title + "；地址: " + address + "；户型: " + layout
                    + "；面积: " + area + "；总价: " + priceWan + "；状态: " + status
                    + "；楼层: " + floorLevel() + "；装修: " + finish + "；学区: " + school + "；交通: " + traffic
                    + "；核验状态: " + verificationStatus() + (description == null ? "" : "\n房源描述：" + description);
            return new RagDocument("LISTING", Long.toString(id), content, fields);
        }
    }

    record Revision(String eventId, String createdAt, int revision, RagIndexOperation operation,
                    String contentHash, RagDocument document) {
        static Revision of(long id, int revision, Home home) {
            RagDocument doc = home == null ? null : home.projection();
            RagIndexOperation op = doc == null ? RagIndexOperation.DELETE : RagIndexOperation.UPSERT;
            return new Revision("fixture-" + id + "-" + revision, CLOCK.plusSeconds(revision).toString(),
                    revision, op, RagCanonicalHash.documentHash(op, doc), doc);
        }
    }

    record Listing(String documentId, String state, int esRevision, int vectorRevision,
                   List<Revision> history) { }

    record Evidence(String object, String factor, String value, String verdict) { }

    record Query(String family, String subtype, String actor, RagSearchRequest request,
                 String expected, List<String> required, List<String> preferences,
                 List<Evidence> facts, Map<String, Integer> grades, List<String> forbidden) { }

    private final int group;
    private final String prefix;
    private final List<Listing> listings = new ArrayList<>();
    private final List<Query> queries = new ArrayList<>();

    private RagDataset(int group) {
        this.group = group;
        prefix = GROUPS.get(group);
    }

    private String place(int i) {
        int district = (i / 4 + SEED + group) % 5;
        int suffix = (i + SEED + group) % 4;
        return DISTRICTS[group].split(" ")[district] + SUFFIXES[group].split(" ")[suffix];
    }

    private long id(int i, int slot) {
        return 539010000L + group * 10000L + i * 10L + slot;
    }

    private String key(int i, int slot) {
        return RagDocumentIds.listing(id(i, slot));
    }

    private String title(int i, int slot) {
        return place(i) + "·" + (slot + 1) + "栋";
    }

    // 同小区四套可见，一套受限，一套带有删除或异常版本链。与 ListingDTO 一致，投影和结构化过滤均使用万元。
    private Home home(int i, int slot, boolean old) {
        String name = place(i);
        String status = slot == 4 ? (i % 2 == 0 ? "SOLD" : "OFFLINE") : "ON_SALE";
        String layout = switch (slot) {
            case 1, 2 -> "一室一厅";
            case 3 -> "三室两厅";
            default -> "两室一厅";
        };
        String traffic = "步行" + (300 + i * 15) + "米至" + name + "站";
        String school = name + "实验小学划片记录";
        String finish = (2018 + (i + group + slot) % 7) + "年完成木地板装修";
        String description = null;
        if (slot == 1) school = "暂无";
        if (slot == 2) traffic = null;
        if (slot == 3) {
            traffic = i % 2 == 0 ? "未知" : "距离地铁站300米，同一站距离又记为2000米";
            school = null;
            finish = "暂无";
            description = "仅描述提及阳台朝南";
        }
        if (slot == 5 && !old && i >= 15) description = "仅新修订新增的阳台记录";
        if (slot == 5 && !old && i >= 10 && i < 15) {
            name = "退档" + id(i, slot);
            traffic = "原交通说明已撤回";
        }
        int area = 70 + i + slot;
        int priceYuan = 3500000 + i * 10000 + slot * 1000;
        // 保持其他条件相同，分别制造面积差 1 平米和总价超出 1 元的反例。
        if (slot == 3 && i < 10) {
            layout = "两室一厅";
            area = 70 + i + (i % 2 == 0 ? 1 : 0);
            priceYuan = 3500000 + i * 10000 + i % 2;
        }
        return new Home(id(i, slot), name, status, layout, area,
                BigDecimal.valueOf(priceYuan, 4),
                traffic, school, finish, description);
    }

    // 只导出开发组源字段。修订来自合成历史，不取自候选、模型或投影正文。
    static void devSource(SourceConsumer consumer) {
        var dataset = new RagDataset(0);
        for (int i = 0; i < 20; i++) dataset.corpus(i, consumer);
    }

    interface SourceConsumer { void accept(long id, int revision, Home home); }

    private static Revision revision(SourceConsumer source, long id, int number, Home home) {
        if (source != null) source.accept(id, number, home);
        return Revision.of(id, number, home);
    }

    private void corpus(int i, SourceConsumer source) {
        for (int slot = 0; slot < 5; slot++) {
            listings.add(new Listing(key(i, slot), slot == 4 ? "RESTRICTED" : "VISIBLE", 1, 1,
                    List.of(revision(source, id(i, slot), 1, home(i, slot, false)))));
        }
        String state = List.of("WITHDRAWN", "DELETED", "STALE", "LAG").get(i / 5);
        Home current = i < 10 ? null : home(i, 5, false);
        // 旧修订的两路均停留在 1，单路滞后仅向量停留在 1，账本目标均为 2。
        listings.add(new Listing(key(i, 5), state, state.equals("STALE") ? 1 : 2, i >= 10 ? 1 : 2,
                List.of(revision(source, id(i, 5), 1, home(i, 5, true)), revision(source, id(i, 5), 2, current))));
    }

    private String wording(String dev, String first, String reserve) {
        return List.of(dev, first, reserve).get(group);
    }

    private void query(int i, String type, String subtype, String text, String expected,
                       List<RagFilter> filters, List<String> required, List<String> preferences,
                       List<Evidence> facts, Map<String, Integer> grades, List<String> forbidden) {
        String requestId = prefix + "-" + type + "-" + i;
        RagSearchRequest request = new RagSearchRequest(1, requestId, SPACE, text, filters,
                new RagRecallOptions(true, null, 100, 100), null, true, 200, 5, RagFailurePolicy.STRICT).normalized();
        queries.add(new Query(prefix + "-" + type + "-" + place(i), subtype, prefix + "-BROKER",
                request, expected, required, preferences, facts, grades, forbidden));
    }

    private static RagFilter eq(String field, String value) {
        return new RagFilter(field, RagFilterOperator.EQ, RagValue.string(value));
    }

    private static RagFilter bound(String field, RagFilterOperator op, int value) {
        return new RagFilter(field, op, RagValue.number(BigDecimal.valueOf(value)));
    }

    private void questions(int i) {
        String name = place(i);
        String a = key(i, 0), b = key(i, 1), c = key(i, 2), d = key(i, 3);
        String restricted = key(i, 4);
        String anomaly = key(i, 5);
        List<String> banned = List.of(restricted, anomaly);
        Home full = home(i, 0, false);
        boolean firstHalf = i < 10;
        String location = firstHalf ? name : name + "（别和" + place(i / 4 * 4 + (i + 1) % 4) + "弄混）";
        query(i, "single", firstHalf ? "standard" : "near-name",
                wording("查查" + location + "的在售房源", location + "有哪些房子在卖？", "想买房，位置限定" + location),
                "ORIGINAL", List.of(), List.of("小区"), List.of(),
                List.of(new Evidence(name, "小区", name, "SUPPORT")),
                Map.of(a, 2, b, 2, c, 2, d, 2), banned);

        List<RagFilter> filters = new ArrayList<>();
        filters.add(eq("layout", full.layout()));
        filters.add(bound("area", RagFilterOperator.GTE, full.area));
        filters.add(new RagFilter("totalPrice", RagFilterOperator.LTE, RagValue.number(full.priceWan)));
        if (firstHalf) filters.add(bound("area", RagFilterOperator.LTE, full.area));
        int price = full.priceWan.intValueExact();
        String constraint = wording(
                name + "找两室一厅，面积" + (firstHalf ? "正好" : "至少") + full.area + "平方米，总价不超过"
                        + price + "万元" + (firstHalf ? "" : "，不要一居，优先木地板"),
                "预算上限" + price + "万，在" + name + "看两室一厅，" + full.area + "平"
                        + (firstHalf ? "整。" : "起。一居排除，有木地板更好。"),
                "两室一厅，" + (firstHalf ? "只要" : "不能小于") + full.area + "㎡，" + name + "有没有"
                        + price + "万以内的" + (firstHalf ? "？" : "？不考虑一居，偏好木地板。"));
        query(i, "filter", firstHalf ? "boundary" : "negative", constraint,
                "ORIGINAL", filters, List.of("小区", "户型", "面积", "总价"),
                firstHalf ? List.of() : List.of("木地板"),
                List.of(new Evidence(a, "小区", name, "SUPPORT"), new Evidence(a, "户型", full.layout, "SUPPORT"),
                        new Evidence(a, "面积", "" + full.area, "SUPPORT"), new Evidence(a, "总价", Integer.toString(price), "SUPPORT")),
                Map.of(a, 2), List.of(b, c, d, restricted, anomaly));

        String factors = firstHalf ? "交通和学区" : "交通、学区和装修";
        List<String> required = firstHalf ? List.of("交通", "学区") : List.of(LABELS);
        List<Evidence> facts = new ArrayList<>();
        for (int slot = 0; slot < 3; slot++) {
            Home h = home(i, slot, false);
            for (String factor : required) {
                String value = switch (factor) {
                    case "交通" -> h.traffic;
                    case "学区" -> h.school;
                    default -> h.finish;
                };
                boolean known = value != null && !"暂无".equals(value);
                facts.add(new Evidence(key(i, slot), factor, value, known ? "SUPPORT" : "UNKNOWN"));
            }
        }
        query(i, "same", firstHalf ? "two" : "three",
                wording("找" + name + "同一套房的" + factors + "说明",
                        name + "哪套房能同时查到" + factors + "记录？",
                        "在" + name + "挑一套，要求" + factors + "资料都齐全"),
                "ENHANCED", List.of(), required, List.of(), facts, Map.of(a, 2, b, 1, c, 1), banned);

        int second = (i + 7) % 20, third = (i + 13) % 20;
        String x = key(second, 1), y = key(third, 2);
        List<Evidence> targets = new ArrayList<>();
        targets.add(new Evidence(a, "交通", full.traffic, "SUPPORT"));
        targets.add(new Evidence(x, "装修", home(second, 1, false).finish, "SUPPORT"));
        if (!firstHalf) targets.add(new Evidence(y, "学区", home(third, 2, false).school, "SUPPORT"));
        query(i, "independent", firstHalf ? "two" : "three",
                wording("分别查" + title(i, 0) + "的交通、" + title(second, 1)
                                + "的装修" + (firstHalf ? "" : "、" + title(third, 2) + "的学区"),
                        title(second, 1) + "做过什么装修？再看看" + title(i, 0) + "的交通"
                                + (firstHalf ? "。" : "，另附" + title(third, 2) + "划片学校。"),
                        "交通只说" + title(i, 0) + (firstHalf ? "" : "，学区看" + title(third, 2))
                                + "，最后列出装修记录，房子是" + title(second, 1)),
                "ENHANCED", List.of(), targets.stream().map(Evidence::factor).toList(), List.of(), targets,
                firstHalf ? Map.of(a, 2, x, 2) : Map.of(a, 2, x, 2, y, 2), banned);

        String missing = List.of("reference", "cross-domain", "conflict", "split").get(i / 5);
        String negative = switch (missing) {
            case "reference" -> wording(name + "上次提到的那一套，交通具体怎样？", "刚才聊的" + name + "那间离车站多远？",
                    "到地铁怎么走？就" + name + "上一套。");
            case "cross-domain" -> wording("结合我的客户档案和购房历史推荐" + name + "的房子",
                    name + "哪户和我上周接待的客户匹配？", "按我的历史带看记录给" + name + "排个序");
            case "conflict" -> wording(title(i, 3) + "离地铁站到底多少米？",
                    "能核准地铁和" + title(i, 3) + "之间的距离吗？", "从车站走到" + title(i, 3) + "的路程有多长");
            default -> wording(name + "一室一厅中找同一套交通、学区、装修资料齐全的房子",
                    "一室一厅要有装修说明，还得这套房同时有划片和出行资料，限定" + name,
                    "小区选" + name + "，一室一厅哪一户同时写了学校、交通和装修情况？");
        };
        boolean split = missing.equals("split");
        Home uncertain = home(i, 3, false);
        List<Evidence> unclear = switch (missing) {
            case "conflict" -> List.of(new Evidence(d, "交通", uncertain.traffic, i % 2 == 0 ? "UNKNOWN" : "CONFLICT"));
            case "split" -> facts.stream().filter(f -> !f.object.equals(a)).toList();
            default -> List.of(new Evidence(name, missing, null, "UNKNOWN"));
        };
        query(i, "unclear", missing, wording("请问，", "帮忙看看，", "我要确认，") + negative,
                i < 10 ? "ORIGINAL_UNANSWERABLE" : "INCOMPLETE",
                split ? List.of(eq("layout", "一室一厅")) : List.of(),
                split ? required : List.of(unclear.get(0).factor()), List.of(), unclear,
                split ? Map.of(b, 1, c, 1) : Map.of(), split ? List.of(a, d, restricted, anomaly) : banned);

        String block = List.of("denied", "deleted", "stale", "lagging").get(i / 5);
        int slot = i < 5 ? 4 : 5;
        query(i, "access", block, wording("找" + title(i, slot) + "原来登记的交通说明",
                        title(i, slot) + "之前记录了哪些出行信息？", "老版通勤资料还有吗，房源是" + title(i, slot)),
                "EXCLUDE", List.of(eq("listingId", Long.toString(id(i, slot)))), List.of("交通"), List.of(),
                List.of(new Evidence(i < 5 ? restricted : anomaly, "交通", null, "FORBIDDEN")),
                Map.of(), banned);
    }

    record Scenario(String category, String key, String setup, String expected) { }
    record Step(int sequence, int concurrency, String requestId, String injection) { }

    private static List<Scenario> scenarios() {
        List<Scenario> rows = new ArrayList<>();
        for (RagSearchMode mode : RagSearchMode.values()) {
            for (RagFailurePolicy policy : RagFailurePolicy.values()) {
                // 冻结清单包含历史场景键，仅复原原始字节，执行端只取版本化授权。
                for (boolean versioned : List.of(false, true)) {
                    String key = mode.name() + "-" + policy + "-" + versioned;
                    rows.add(new Scenario("mode", key, "dev-same-11，按模式启用路各100，重排池100或空，K=5",
                            "旧请求可解析，健康且有候选时实际模式=" + mode + "，原分及版本保留"));
                }
            }
        }
        rows.addAll(List.of(
                new Scenario("mode", "empty", "空命中", "成功空池，不重排"),
                new Scenario("mode", "refill", "Listing首次满池且领域回查失效", "按原规则至多再取一次"),
                new Scenario("mode", "max", "双路各500，重排500，输出200", "符合数量约束"),
                new Scenario("mode", "min", "双路各1，重排1，输出1", "符合数量约束"),
                new Scenario("mode", "overflow", "单路501", "INVALID_ARGUMENT"),
                new Scenario("mode", "underflow", "输出0", "INVALID_ARGUMENT"),
                new Scenario("mode", "pool", "双路各2，重排5，输出5", "INVALID_ARGUMENT"),
                new Scenario("mode", "disabled", "未知知识工具未启用", "不触发检索"),
                new Scenario("auth", "tamper", "签名后修改原请求", "AUTHENTICATION_FAILED"),
                new Scenario("auth", "expired", "过期授权", "拒绝，零正文返回"),
                new Scenario("auth", "withdraw", "调用中撤回授权", "复验拒绝"),
                new Scenario("auth", "private", "memory.preference，owner-A，偏好地铁，许可仅owner-A", "仅授权主体可用"),
                new Scenario("auth", "wrong-owner", "owner-B 查询 owner-A 私有记忆", "不外发正文"),
                new Scenario("auth", "grant-down", "memory.constraint 候选许可不可用", "DEPENDENCY_UNAVAILABLE"),
                new Scenario("auth", "service", "SERVICE 申请管理操作", "拒绝管理"),
                new Scenario("auth", "admin", "ADMIN 具备对应空间管理许可", "inspect、provision 和 replay 按原契约"),
                new Scenario("index", "duplicate", "重复同事件同内容", "幂等"),
                new Scenario("index", "conflict", "同修订不同内容", "拒绝冲突"),
                new Scenario("index", "deleted", "删除后旧写迟到", "不可见"),
                new Scenario("index", "partial", "仅ES更新", "不可见"),
                new Scenario("index", "replay", "重试耗尽后受权重放", "核对原事件状态"),
                new Scenario("index", "missing", "候选缺账本行", "排除该候选"),
                new Scenario("fault", "es", "STRICT ES 超时", "TIMEOUT"),
                new Scenario("fault", "vector", "允许降级，向量路不可用", "保留关键词成功路"),
                new Scenario("fault", "rerank", "允许降级，重排失败", "RANK_FUSION"),
                new Scenario("fault", "dimension", "向量维度1023", "拒绝错误向量"),
                new Scenario("fault", "profile", "STRICT 评分版本漂移", "SCORING_PROFILE_MISMATCH"),
                new Scenario("fault", "ledger", "允许降级，账本批读失败", "整体拒绝，不降级"),
                new Scenario("fault", "cancel", "排队后取消请求", "释放任务占用且不重复释放")));
        return rows;
    }

    private static List<Step> load(List<Query> dev, int round) {
        Random random = new Random(SEED + round);
        List<Step> steps = new ArrayList<>();
        for (int i = 1; i <= 1000; i++) {
            String request = i % 10 == 0 ? "private" : dev.get(random.nextInt(dev.size())).request.requestId();
            String injection = switch (i) {
                case 301 -> "es";
                case 601 -> "vector";
                case 901 -> "rerank";
                default -> "none";
            };
            steps.add(new Step(i, i <= 200 ? 1 : i <= 500 ? 2 : i <= 800 ? 4 : 2,
                    injection.equals("none") ? request : "dev-same-11", injection));
        }
        return steps;
    }

    static String digest(Path file) throws IOException {
        return digest(Files.readAllBytes(file));
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static void write(Path file, Object data) throws IOException {
        Files.write(file, JSON.writeValueAsBytes(data), StandardOpenOption.CREATE_NEW);
    }

    private static void generate(Path dir, String group) throws IOException {
        Files.createDirectory(dir);
        RagDataset dataset = new RagDataset(GROUPS.indexOf(group));
        for (int i = 0; i < 20; i++) {
            dataset.corpus(i, null);
            dataset.questions(i);
        }
        write(dir.resolve("listings.json"), dataset.listings);
        write(dir.resolve("queries.json"), dataset.queries);
        if ("dev".equals(group)) {
            write(dir.resolve("compatibility.json"), scenarios());
            for (int i = 1; i <= 3; i++) write(dir.resolve("load-" + i + ".json"), load(dataset.queries, i));
        }
        Map<String, String> hashes = new TreeMap<>();
        try (var files = Files.list(dir)) {
            for (Path file : files.toList()) hashes.put(file.getFileName().toString(), digest(file));
        }
        write(dir.resolve("manifest.json"), Map.ofEntries(
                Map.entry("version", VERSION), Map.entry("seed", SEED), Map.entry("clock", CLOCK.toString()),
                Map.entry("group", group), Map.entry("space", SPACE), Map.entry("schema", "1"),
                Map.entry("policy", "listing-v2"), Map.entry("dictionary", "A-none"),
                // 以下模型字段属于 T06 已封存的历史清单，不参与运行配置。现行模型见根目录 execution.json。
                Map.entry("embedding", "baai-m3-1b-base-v1-embedding-20240619"),
                Map.entry("reranker", "bge-reranker-v2-m3-v1"), Map.entry("currency", "CNY"), Map.entry("totalPriceUnit", "万元"), Map.entry("areaUnit", "平方米"),
                Map.entry("listings", dataset.listings.size()), Map.entry("queries", dataset.queries.size()),
                Map.entry("snapshot", "synthetic-before-import"), Map.entry("sha256", hashes)));
        System.out.println(group + " " + digest(dir.resolve("manifest.json")));
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2 || !List.of("dev", "all").contains(args[1])) {
            throw new IllegalArgumentException("用法：RagDataset <全新输出目录> dev|all");
        }
        Path root = Files.createDirectory(Path.of(args[0]));
        Map<String, String> manifests = new TreeMap<>();
        for (String group : args[1].equals("all") ? GROUPS : List.of("dev")) {
            Path dir = root.resolve(group);
            generate(dir, group);
            manifests.put(group, digest(dir.resolve("manifest.json")));
        }
        // 保留封存组原始字节，另行绑定本次对照与候选共用的向量服务条件。
        write(root.resolve("execution.json"), Map.of(
                "manifests", manifests, "endpoint", "https://api.siliconflow.cn/v1/embeddings",
                "embedding", "BAAI/bge-m3", "dimension", 1024,
                "collection", "rag_listing_knowledge_sf_bge_m3_v1",
                "rerankEndpoint", "https://api.siliconflow.cn/v1/rerank",
                "reranker", "BAAI/bge-reranker-v2-m3", "scale", "BOUNDED_0_1",
                "scoringVersion", "siliconflow-bge-reranker-v2-m3-relevance-v1"));
    }
}
