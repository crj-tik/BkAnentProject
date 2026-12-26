package com.bkanent.common.a2a.workflow;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class MatchingHardCriteriaTest {
    private final ObjectMapper json=new ObjectMapper();
    @Test void amountsRangesLayoutsAndUnknowns(){
        assertEquals("3000000",MatchingHardCriteria.yuan(new BigDecimal("300.00"),"WAN_YUAN"));
        assertEquals("30000.01",MatchingHardCriteria.yuan(new BigDecimal("3.000001"),"WAN_YUAN"));
        assertEquals("3000000",MatchingHardCriteria.budgetRange(new BigDecimal("250"),new BigDecimal("300"),"WAN_YUAN"));
        assertEquals("3000000",MatchingHardCriteria.budgetRange(BigDecimal.ZERO,new BigDecimal("300"),"WAN_YUAN"));
        assertThrows(IllegalArgumentException.class,()->MatchingHardCriteria.budgetRange(new BigDecimal("-1"),new BigDecimal("300"),"WAN_YUAN"));
        assertThrows(IllegalArgumentException.class,()->MatchingHardCriteria.budgetRange(new BigDecimal("350"),new BigDecimal("300"),"WAN_YUAN"));
        assertThrows(IllegalArgumentException.class,()->MatchingHardCriteria.yuan(new BigDecimal("0"),"YUAN"));
        assertThrows(IllegalArgumentException.class,()->MatchingHardCriteria.yuan(new BigDecimal("1.001"),"YUAN"));
        assertThrows(IllegalArgumentException.class,()->MatchingHardCriteria.yuan(new BigDecimal("300"),"UNKNOWN"));
        assertEquals(new MatchingHardCriteria.Layout(3,2),MatchingHardCriteria.parseLayout("三房两厅"));
        assertEquals(new MatchingHardCriteria.Layout(3,null),MatchingHardCriteria.parseLayout("３室"));
        assertEquals(new MatchingHardCriteria.Layout(null,2),MatchingHardCriteria.parseLayout("两厅"));
        assertFalse(MatchingHardCriteria.parseLayout("三房或四房").present());
        assertFalse(MatchingHardCriteria.parseLayout("约三房两厅").present());
        assertTrue(MatchingHardCriteria.preciseRegion("４４０１０６"));
        assertFalse(MatchingHardCriteria.preciseRegion("天河区"));
    }
    @Test void hardFilterExcludesUnknownOrMismatchedRegardlessOfSoftPreferences(){
        var c=json.createObjectNode().put("budgetUpperYuan","3000000");c.putArray("regionRefs").add("440106");
        c.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
        var good=new MatchingHardCriteria.Layout(3,2);
        var facts=List.of(new MatchingHardCriteria.CandidateFacts<>("equal","440106",new BigDecimal("3000000"),good),
            new MatchingHardCriteria.CandidateFacts<>("over","440106",new BigDecimal("3100000"),good),
            new MatchingHardCriteria.CandidateFacts<>("different","440105",new BigDecimal("2500000"),good),
            new MatchingHardCriteria.CandidateFacts<>("bedroom","440106",new BigDecimal("2500000"),new MatchingHardCriteria.Layout(2,2)),
            new MatchingHardCriteria.CandidateFacts<>("living","440106",new BigDecimal("2500000"),new MatchingHardCriteria.Layout(3,1)),
            new MatchingHardCriteria.CandidateFacts<>("unknownLiving","440106",new BigDecimal("2500000"),new MatchingHardCriteria.Layout(3,null)),
            new MatchingHardCriteria.CandidateFacts<>("unknownPrice","440106",null,good),
            new MatchingHardCriteria.CandidateFacts<>("unknownRegion",null,new BigDecimal("2500000"),good));
        assertEquals(List.of("equal"),MatchingHardCriteria.filter(c,facts).stream().map(MatchingHardCriteria.CandidateFacts::source).toList());
        c.putObject("exactLayout").put("bedrooms",3);
        assertTrue(MatchingHardCriteria.accepts(c,"440106",new BigDecimal("2999999.99"),new MatchingHardCriteria.Layout(3,null)));
        c.remove("budgetUpperYuan");assertThrows(IllegalArgumentException.class,()->MatchingHardCriteria.filter(c,facts));
        assertEquals(List.of("budgetUpperYuan"),MatchingHardCriteria.missing(c));
        var reversed=json.createObjectNode();reversed.putObject("preferredArea").put("minimumSquareMetres","100").put("maximumSquareMetres","50");
        assertThrows(IllegalArgumentException.class,()->MatchingHardCriteria.normalizePartial(json,reversed));
    }
}
