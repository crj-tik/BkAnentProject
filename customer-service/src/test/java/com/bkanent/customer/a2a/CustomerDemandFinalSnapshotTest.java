package com.bkanent.customer.a2a;

import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class CustomerDemandFinalSnapshotTest {
    private final ObjectMapper json=new ObjectMapper();
    private ObjectNode base(){
        var value=json.createObjectNode().put("budgetLowerYuan","2000000").put("budgetUpperYuan","3000000").put("preferredLayout","通风").put("intention","购房");
        value.putArray("regionRefs").add("440106");
        value.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
        value.putObject("preferredArea").put("minimumSquareMetres","90").put("maximumSquareMetres","120");
        return value;
    }
    private CustomerDemandRuntimeService.ClosureSource source(ObjectNode value,Set<String> clears,Set<String> resets){
        return new CustomerDemandRuntimeService.ClosureSource(value,clears,resets,1);
    }
    @Test void sameFinalValueIsUnchangedButPreviouslyUnknownUnitBecomesConfirmed(){
        var prior=base();
        var restored=json.createObjectNode().put("budgetUpperYuan","3000000");
        restored.putArray("regionRefs").add("440106");
        assertEquals(prior,CustomerDemandFinalSnapshot.merge(prior,source(restored,Set.of(),Set.of())));
        var unknown=prior.deepCopy().putNull("budgetUpperYuan");
        var actual=CustomerDemandFinalSnapshot.merge(unknown,source(restored,Set.of(),Set.of()));
        assertEquals("3000000",actual.path("budgetUpperYuan").asText());assertNotEquals(unknown,actual);
        assertTrue(unknown.path("budgetUpperYuan").isNull());
    }
    @Test void explicitClearAndPartialNestedChangesNeverSilentlyRemoveUnmentionedFacts(){
        var prior=base();var partial=json.createObjectNode();
        partial.putObject("exactLayout").put("bedrooms",4);
        var added=CustomerDemandFinalSnapshot.merge(prior,source(partial,Set.of("preferredLayout"),Set.of("preferredLayout")));
        assertTrue(added.path("preferredLayout").isNull());assertEquals(2,added.at("/exactLayout/livingRooms").asInt());
        assertEquals("2000000",added.path("budgetLowerYuan").asText());
        var reset=CustomerDemandFinalSnapshot.merge(prior,source(partial,Set.of(),Set.of("exactLayout")));
        assertFalse(reset.path("exactLayout").has("livingRooms"));assertEquals(4,reset.at("/exactLayout/bedrooms").asInt());
        assertEquals("通风",prior.path("preferredLayout").asText());
        assertThrows(AuthzException.class,()->CustomerDemandFinalSnapshot.merge(prior,source(json.createObjectNode().put("budgetUpperYuan","1000000"),Set.of(),Set.of())));
    }
}
