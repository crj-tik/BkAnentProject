package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.bkanent.rag.retrieval.RagListingPlan.Decision;
import static com.bkanent.rag.retrieval.RagListingPlan.Mode;
import static com.bkanent.rag.retrieval.RagListingQuery.*;
import static org.junit.jupiter.api.Assertions.*;

class RagListingQueryTest {
    private static final String THREE = "找同时有地铁信息、学区说明和装修记录的房子";

    static RagSearchRequest query(String text, int k, int v, int limit) {
        return new RagSearchRequest(1, "test", "listing.knowledge", text,
                List.of(new RagFilter("region", RagFilterOperator.EQ, RagValue.string("南区"))),
                new RagRecallOptions(true, null, k, v), null, true, k + v, limit, RagFailurePolicy.STRICT).normalized();
    }

    private RagListingPlan plan(String text, int k, int v, int limit) {
        return RagListingPlan.create(query(text, k, v, limit), Mode.FIRST, TimeUnit.SECONDS.toNanos(1), 3);
    }

    @Test
    void protectedSpansKeepSignedNumbersHomophonesAndLocalNames() {
        var text = "珠城　≠　诸城，２０２６年，总价＜＝８００．５ 万，面积≥１５０㎡，三房";
        assertEquals("珠城 ≠ 诸城,2026年,总价<=800.5 万,面积≥150㎡,三房", normalize(text));
        assertEquals(text, plan(text, 100, 100, 5).branches().get(0).text());
        for (String name : List.of("珠城", "诸城", "珠江新城", "地铁花园", "学区新城", "轨道交通花园")) {
            var p = plan(name + "的出行和装潢", 100, 100, 5);
            assertEquals(List.of(name + "的出行和装潢", name + " 出行 交通", name + " 装潢 装修"),
                    p.branches().stream().map(RagListingPlan.Branch::text).toList());
            assertNull(RagListingTerms.expression(p.branches().get(0).text(), p.intent().goals().get(0), true));
        }
        assertEquals("listing-zh-v1", RagListingTerms.VERSION);
    }

    @Test
    void preferenceHasABoundedScopeAndNeverReplacesAnExplicitRequirement() {
        var text = "云庭的交通、偏好有学区、必须有装修";
        var p = plan(text, 100, 100, 5);
        assertEquals(List.of(text, "云庭 交通", "云庭 装修"),
                p.branches().stream().map(RagListingPlan.Branch::text).toList());
        assertEquals(List.of(false, true, false), p.intent().goals().stream().map(Goal::preference).toList());
        assertEquals(List.of("偏好有学区", "必须有装修"), p.intent().scopes().stream()
                .map(s -> text.substring(s.start(), s.end())).toList());
        var mixed = "最好近地铁，不考虑临街，三房";
        var fallback = plan(mixed, 100, 100, 5);
        assertEquals(Reason.NEGATED, fallback.intent().reason());
        assertEquals(List.of(Modifier.PREFERENCE, Modifier.NEGATION),
                fallback.intent().scopes().stream().map(Scope::modifier).toList());
        assertEquals(List.of("最好近地铁", "不考虑临街"), fallback.intent().scopes().stream()
                .map(s -> mixed.substring(s.start(), s.end())).toList());
        assertEquals(List.of(new RagListingPlan.Branch(mixed, 100, 100)), fallback.branches());
        assertTrue(fallback.intent().required().isEmpty());
    }

    @Test
    void rejectionIsExplicitAndNeverReturnsAnIncompleteSetOfGoals() {
        assertEquals(Reason.TOO_MANY, parse("交通、学区、装修和采光").reason());
        assertEquals(Reason.OTHER_DOMAIN, parse("结合我上次偏好、成交价和学校政策给建议").reason());
        assertEquals(Reason.OTHER_DOMAIN, parse("交通和学区，再参考贷款").reason());
        for (var text : List.of("上述小区的交通和学区", "分别查甲的学区、同上的交通", "交通和学区、最好有学区")) {
            assertEquals(Reason.AMBIGUOUS, parse(text).reason());
            assertTrue(parse(text).goals().isEmpty());
        }
    }

    @Test
    void originalSpansAndOneWayAliasesProtectNamesNumbersAndPreferences() {
        assertEquals("天河,800 万内,150 平以上", normalize("天河，８００　万内，１５０ 平以上"));
        assertEquals(Kind.FILTERED, parse("天河、８００ 万内、１５０ 平以上").kind());
        assertEquals(Kind.SINGLE, parse("珠城的交通").kind());
        String text = "找地铁花园·Ａ３栋同一套房的 轨道交通 和 学区，最好有装修";
        var plan = plan(text, 100, 100, 5);
        assertEquals(Kind.SAME, plan.intent().kind());
        assertEquals(3, plan.intent().goals().size());
        assertTrue(plan.intent().goals().get(2).preference());
        assertEquals(List.of("轨道交通", "学区"), plan.intent().required().stream()
                .map(g -> text.substring(g.start(), g.end())).toList());
        assertEquals(List.of(text, "地铁花园·A3栋 轨道交通", "地铁花园·A3栋 学区"),
                plan.branches().stream().map(RagListingPlan.Branch::text).toList());
        assertFalse(plan.toString().contains("地铁花园"));
        assertEquals("地铁花园", parse("地铁花园的交通和学区").required().get(0).anchor());
        assertEquals("珠城 交通", plan("珠城的交通和学区", 100, 100, 5).branches().get(1).text());
    }

    @Test
    void separateObjectsAreBoundToTheirOwnOriginalSpans() {
        String text = "  分别查甲小区的交通、乙小区的装修、丙小区的学区说明";
        var plan = plan(text, 101, 53, 5);
        assertEquals(Kind.INDEPENDENT, plan.intent().kind());
        assertEquals(List.of("交通", "装修", "学区"), plan.intent().required().stream()
                .map(g -> text.substring(g.start(), g.end())).toList());
        assertEquals(List.of(text, "甲小区 交通", "乙小区 装修", "丙小区 学区"),
                plan.branches().stream().map(RagListingPlan.Branch::text).toList());
        assertEquals(List.of(46, 15, 15, 15), plan.branches().stream().map(RagListingPlan.Branch::keywords).toList());
        assertEquals(List.of(27, 7, 7, 7), plan.branches().stream().map(RagListingPlan.Branch::vectors).toList());
        assertEquals(10, plan.keywordReserve());
        assertEquals(5, plan.vectorReserve());
    }

    @Test
    void twoAndThreeGoalBudgetsNeverSpendReturnCapacity() {
        var two = plan("交通、交通和学区", 100, 100, 5);
        assertEquals(List.of(60, 20, 20), two.branches().stream().map(RagListingPlan.Branch::keywords).toList());
        assertEquals(0, two.vectorReserve());
        var three = plan(THREE, 100, 100, 5);
        assertEquals(List.of(45, 15, 15, 15), three.branches().stream().map(RagListingPlan.Branch::vectors).toList());
        assertEquals("地铁信息 交通", three.branches().get(1).text());
        assertEquals(10, three.vectorReserve());
        for (int limit : List.of(5, 187, 191, 200)) {
            var p = plan(THREE, 100, 100, limit);
            int k = p.branches().stream().mapToInt(RagListingPlan.Branch::keywords).sum();
            int v = p.branches().stream().mapToInt(RagListingPlan.Branch::vectors).sum();
            assertTrue(k + v >= limit);
            assertEquals(100, k + p.keywordReserve());
            assertEquals(100, v + p.vectorReserve());
        }
    }

    @Test
    void firstAndGapShareTheSameBoundedInitialPlanEvenAtRoundingBoundaries() {
        var sizes = List.of(1, 4, 5, 6, 7, 9, 10, 11, 53, 100, 101, 199, 499, 500);
        for (var text : List.of(THREE, "交通和学区")) {
            int goals = text.equals(THREE) ? 3 : 2;
            for (int k : sizes) for (int v : sizes) {
                int capacity = Math.min(200, k + v);
                for (int limit : List.of(1, Math.max(1, capacity - 2), capacity - 1, capacity)) {
                    var request = new RagSearchRequest(1, "test", "listing.knowledge", text, List.of(),
                            new RagRecallOptions(true, null, k, v), null, true, Math.min(500, k + v), limit, null);
                    var p = RagListingPlan.create(request, Mode.FIRST, 10_000_000, 3);
                    assertEquals(p, RagListingPlan.create(request, Mode.GAP, 10_000_000, 3));
                    assertEquals(Math.min(k, v) >= (goals == 3 ? 7 : 5), p.expanded());
                    assertEquals(p.expanded() ? goals + 1 : 1, p.branches().size());
                    assertEquals(text, p.branches().get(0).text());
                    assertTrue(p.branches().stream().allMatch(b -> b.keywords() > 0 && b.vectors() > 0));
                    int initialK = p.branches().stream().mapToInt(RagListingPlan.Branch::keywords).sum();
                    int initialV = p.branches().stream().mapToInt(RagListingPlan.Branch::vectors).sum();
                    assertEquals(k, initialK + p.keywordReserve());
                    assertEquals(v, initialV + p.vectorReserve());
                    assertTrue(initialK + initialV >= limit);
                    boolean paired = goals == 3 && Math.min(k, v) >= 10 && k + v - limit >= 2;
                    assertEquals(paired, p.keywordReserve() > 0);
                    assertEquals(paired, p.vectorReserve() > 0);
                    assertTrue(p.keywordReserve() <= k / 10 && p.vectorReserve() <= v / 10);
                }
            }
        }
    }

    @Test
    void unsupportedRequestsCannotAcquireAFixedOrExpandedPlan() {
        var hybrid = new RagRecallOptions(true, null, 100, 100);
        for (var request : List.of(
                RagSearchRequest.defaults("test", "memory.private", THREE),
                new RagSearchRequest(1, "test", "listing.knowledge", THREE, null, hybrid, null, true, 100, 5,
                        RagFailurePolicy.ALLOW_DEGRADED),
                new RagSearchRequest(1, "test", "listing.knowledge", THREE, null, hybrid, null, false, null, 5, null),
                new RagSearchRequest(1, "test", "listing.knowledge", THREE, null,
                        new RagRecallOptions(false, RagRecallMode.VECTOR, null, 100), null, true, 100, 5, null),
                new RagSearchRequest(1, "test", "listing.knowledge", THREE, null,
                        new RagRecallOptions(false, RagRecallMode.KEYWORD, 100, null), null, true, 100, 5, null))) {
            for (var mode : Mode.values()) {
                var plan = RagListingPlan.create(request, mode, 10_000_000, 3);
                var recall = request.normalized().recall();
                assertEquals(Decision.ORIGINAL, plan.decision());
                assertNull(plan.intent());
                assertEquals(List.of(new RagListingPlan.Branch(THREE, recall.keywordCandidates() == null ? 0 : 100,
                        recall.vectorCandidates() == null ? 0 : 100)), plan.branches());
            }
        }
        for (var mode : List.of(Mode.LEGACY, Mode.INVALID)) {
            assertEquals(Decision.ORIGINAL, RagListingPlan.create(query(THREE, 100, 100, 5), mode, 10_000_000, 3).decision());
        }
    }

    @Test
    void insufficientResourcesKeepOneOriginalBranch() {
        assertEquals(Decision.CAPACITY, plan(THREE, 6, 100, 5).decision());
        var q = query(THREE, 100, 100, 5);
        assertEquals(Decision.TIME, RagListingPlan.create(q, Mode.FIRST, 100, 3).decision());
        assertEquals(Decision.CONCURRENCY, RagListingPlan.create(q, Mode.FIRST, 10_000_000, 2).decision());
        assertEquals(Decision.FIXED, RagListingPlan.create(q, Mode.FIXED, 10_000_000, 3).decision());
    }

    @ParameterizedTest
    @ValueSource(strings = {"结合我上次偏好、成交价和学校政策给建议", "最好近地铁，不考虑临街，三房",
            "甲和乙的交通和学区", "那边的学区和装修", "交通、学区、装修和采光", "交通和学区，排除装修",
            "交通和学区或者装修", "地铁信息、公交信息、学区和装修", "交通和学区以及其他",
            "无地铁的交通和装修", "该小区的交通和学区", "分别查甲的交通、、乙的学区",
            "分别查甲小区的交通、装修", "分别查甲的交通、乙的学区、丙的装修、丁的交通",
            "分别查甲的交通、甲的学区", "甲小区的交通和乙小区的学区", "近地铁和学区",
            "天河、800 万内、150 平以上", "交通和最好有装修", "没有地铁的房子，交通和学区"})
    void unsafeOrUnnecessarySplitPreservesOriginal(String text) {
        var p = plan(text, 100, 100, 5);
        assertFalse(p.expanded());
        assertEquals(List.of(new RagListingPlan.Branch(text, 100, 100)), p.branches());
    }
}
