package com.bkanent.rag.retrieval;

import com.bkanent.common.rag.*;
import com.bkanent.rag.retrieval.RagListingEvidence.State;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.bkanent.rag.retrieval.RagListingEvidence.assess;
import static org.junit.jupiter.api.Assertions.*;

class RagListingEvidenceTest {
    private RagCandidate doc(String title, long revision, String fields) {
        return new RagCandidate(title, "listing", title, "房源标题: " + title + "；" + fields,
                revision, "v1", List.of(RagRecallMode.KEYWORD), 1d, null, null, null, null, null, null, Map.of());
    }

    @Test
    void sameObjectNeverCombinesDifferentDocumentsOrVersionsAndRecountsAfterCut() {
        var intent = RagListingQuery.parse("交通、学区和装修");
        var a = doc("甲", 2, "交通: 步行300米至云站；装修: 2020年完成装修");
        var b = doc("乙", 1, "学区: 云实验小学划片记录");
        var c = doc("甲", 1, "学区: 云实验小学划片记录");
        var d = doc("丁", 1, "交通: 2号线；装修: 木地板；学区: 云实验小学划片记录");
        assertEquals(2, assess(intent, List.of(a, b, c)).coverage().covered());
        var ranked = List.of(a, b, doc("戊", 1, ""), doc("己", 1, ""), doc("庚", 1, ""), d);
        var initial = assess(intent, ranked);
        assertEquals(3, initial.coverage().required());
        assertEquals(3, initial.coverage().covered());
        assertEquals(2, assess(intent, ranked.subList(0, 5)).coverage().covered());
        assertFalse(initial.toString().contains("丁"));
    }

    @Test
    void independentEvidenceMustBelongToBoundTitle() {
        var intent = RagListingQuery.parse("分别查甲小区的交通、乙小区的装修、丙小区的学区说明");
        var a = doc("甲小区·1栋", 2, "交通: 步行300米至云站；学区: 云实验小学划片记录");
        var b = doc("乙小区", 1, "装修: 木地板");
        var wrong = doc("丙小区二期", 1, "学区: 云实验小学划片记录");
        var initial = assess(intent, List.of(a, a, b, wrong));
        assertEquals(2, initial.cells().size());
        assertEquals(2, initial.coverage().covered());
        assertEquals(2, initial.coverage().counts().get(State.SUPPORT));
        var correct = doc("丙小区", 1, "学区: 云实验小学划片记录");
        assertEquals(3, assess(intent, List.of(a, b, correct)).coverage().covered());
    }

    @Test
    void transitCategoryAloneCannotProveSpecificTransport() {
        var intent = RagListingQuery.parse("地铁信息和学区");
        assertEquals(0, assess(intent, List.of(doc("甲", 1, "交通: 步行300米至公交站"))).coverage().covered());
        assertEquals(1, assess(intent, List.of(doc("甲", 1, "交通: 步行300米至地铁站"))).coverage().covered());
    }

    @Test
    void labelsRefutationsAndDescriptionDoNotCountAsFacts() {
        var intent = RagListingQuery.parse("交通、学区和装修");
        var a = doc("甲", 1, "交通: 附近没有地铁；装修: 装修很新；学区: 学区");
        var b = doc("乙", 1, "交通: 距离地铁站300米，同一站距离又记为2000米；装修: 暂无；学区: 未知\n房源描述：学区: 小学划片");
        var c = doc("丙", 1, "交通: null；装修: 木地板；装修: 瓷砖；学区: 学校好");
        var result = assess(intent, List.of(a, b, c));
        assertEquals(0, result.coverage().covered());
        assertEquals(Map.of(State.CONFLICT, 2, State.REFUTED, 1, State.DESCRIPTION_ONLY, 1, State.UNKNOWN, 5),
                result.coverage().counts());
    }
}
