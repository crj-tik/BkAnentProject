package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MatchingSoftPreferencesTest {
    private final ObjectMapper json=new ObjectMapper();
    private ObjectNode criteria(){
        var c=json.createObjectNode().put("preferredLayout","三房两厅").put("budgetUpperYuan","3000000");
        c.putArray("regionRefs").add("440106");
        c.putObject("preferredArea").put("minimumSquareMetres","100").put("maximumSquareMetres","150");
        return c;
    }
    @Test void exactAndRelaxedAndUnknownFactsCarryPreciselyTheRequestedDifferences(){
        var c=criteria();
        var exact=MatchingSoftPreferences.evaluate(c,"3室2厅","100");
        assertTrue(exact.exact());assertEquals(2,exact.satisfied());assertTrue(exact.differences().isEmpty());
        assertTrue(MatchingSoftPreferences.evaluate(c,"三房两厅","150.00").exact());
        var relaxed=MatchingSoftPreferences.evaluate(c,"两房两厅","90");
        assertEquals(MatchingSoftPreferences.RELAXED,relaxed.tier());
        assertEquals(List.of("layout","areaSquareMetres"),relaxed.differences().stream().map(MatchingSoftPreferences.Difference::field).toList());
        assertEquals("三房两厅",relaxed.differences().get(0).preferred());
        assertEquals("两房两厅",relaxed.differences().get(0).actual());
        assertEquals("100–150",relaxed.differences().get(1).preferred());assertEquals("90",relaxed.differences().get(1).actual());
        assertTrue(relaxed.reasonSuffix().contains("90㎡低于偏好下限 100㎡"));
        assertTrue(MatchingSoftPreferences.evaluate(c,"三房两厅","151").reasonSuffix().contains("高于偏好上限"));
        var unknown=MatchingSoftPreferences.evaluate(c,null,null);
        assertFalse(unknown.exact());assertEquals(0,unknown.satisfied());
        assertTrue(unknown.differences().stream().allMatch(d->d.actual()==null&&d.description().contains("未知")));
        assertTrue(unknown.jsonDifferences(json).get(0).path("actual").isNull());
        assertFalse(MatchingSoftPreferences.evaluate(c,"三室","110").exact());
        c.put("preferredLayout","三房");
        assertTrue(MatchingSoftPreferences.evaluate(c,"三房两厅","110").exact());
        c.put("preferredLayout","复式或平层");
        assertFalse(MatchingSoftPreferences.evaluate(c,"复式","110").exact());
        var noPreferences=MatchingSoftPreferences.evaluate(json.createObjectNode(),null,null);
        assertTrue(noPreferences.exact());assertEquals(0,noPreferences.requested());
    }
    @Test void groupPriorityDominatesHigherControlledScoreAndNoScoreIsInvented(){
        var c=criteria();
        var exact=MatchingSoftPreferences.evaluate(c,"三房两厅","130");
        var relaxed=MatchingSoftPreferences.evaluate(c,"三房两厅","160");
        var keys=List.of(new MatchingSoftPreferences.RankKey<>("relaxed99",relaxed,99,"legacy-local","1"),
                new MatchingSoftPreferences.RankKey<>("exact50",exact,50,"legacy-local","2"),
                new MatchingSoftPreferences.RankKey<>("exact70",exact,70,"legacy-local","3"),
                new MatchingSoftPreferences.RankKey<>("relaxed80",relaxed,80,"legacy-local","4"));
        assertEquals(List.of("exact70","exact50","relaxed99","relaxed80"),MatchingSoftPreferences.ordered(keys).stream().map(MatchingSoftPreferences.RankKey::value).toList());
        var absent=List.of(new MatchingSoftPreferences.RankKey<>("relaxed",relaxed,null,"legacy-local","1"),new MatchingSoftPreferences.RankKey<>("exact",exact,null,"legacy-local","5"));
        assertEquals(List.of("exact","relaxed"),MatchingSoftPreferences.ordered(absent).stream().map(MatchingSoftPreferences.RankKey::value).toList());
        assertTrue(MatchingSoftPreferences.ordered(absent).stream().allMatch(k->k.score()==null));
        var payload=json.createObjectNode();var arr=payload.putArray("matches");
        arr.add(item(c,"2","三房两厅","130",50));arr.add(item(c,"1","三房两厅","160",99));
        assertDoesNotThrow(()->MatchingSoftPreferences.requireResult(c,payload));
        var wrong=payload.deepCopy();
        var first=wrong.withArray("matches").remove(0);wrong.withArray("matches").add(first);
        assertThrows(IllegalArgumentException.class,()->MatchingSoftPreferences.requireResult(c,wrong));
        var lie=payload.deepCopy();var second=(ObjectNode)lie.at("/matches/1");
        second.put("matchTier",MatchingSoftPreferences.EXACT);second.putArray("preferenceDifferences");
        assertThrows(IllegalArgumentException.class,()->MatchingSoftPreferences.requireResult(c,lie));
    }
    private ObjectNode item(ObjectNode criteria,String id,String layout,String area,Integer score){
        var ev=MatchingSoftPreferences.evaluate(criteria,layout,area);
        var item=json.createObjectNode().put("matchTier",ev.tier()).put("matchReason","原硬理由"+ev.reasonSuffix());
        item.set("preferenceDifferences",ev.jsonDifferences(json));if(score!=null)item.put("matchScore",score);
        item.putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId",id);
        item.putObject("summary").put("layout",layout).put("areaSquareMetres",area);
        return item;
    }
}
