package com.bkanent.agent.orchestration;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.common.a2a.workflow.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SupervisorRecommendationServiceTest {
    @Test void temporaryOnlyUsesCurrentRunAndProducesOriginalSharedProjection() throws Exception {
        var json=new ObjectMapper();var transport=mock(SupervisedWorkflowTransport.class);
        var service=new SupervisorRecommendationService(transport,json);
        var criteria=json.createObjectNode().put("budgetUpperYuan","3500000.00");criteria.putArray("regionRefs").add("440106");
        criteria.putObject("preferredArea").put("minimumSquareMetres","100");
        assertThrows(IllegalArgumentException.class,()->service.validateTemporary(criteria.deepCopy().put("customerId","1")));
        var fake=criteria.deepCopy();fake.putArray("provenanceRefs").add("runtime:fake");
        assertThrows(IllegalArgumentException.class,()->service.validateTemporary(fake));
        var context=mock(AuthorizationContext.class);when(context.runId()).thenReturn("run");when(context.sessionId()).thenReturn("session");
        when(context.companyId()).thenReturn(50L);when(context.businessIdentities()).thenReturn(Map.of("BROKER",41L,"COMPANY",50L));
        when(context.allowedOperations()).thenReturn(List.of("listing.read"));
        var session=mock(AuthorizationSession.class);when(session.context()).thenReturn(context);
        var entry=mock(AgentAuthorizationScope.Entry.class);when(entry.session()).thenReturn(session);
        when(transport.exchangeListingRecommendation(anyString(),eq("session"),any())).thenAnswer(inv->{
            JsonNode request=inv.getArgument(2);var actual=request.at("/payload/criteria");
            assertEquals("3500000",actual.path("budgetUpperYuan").asText());assertFalse(request.path("payload").has("customerId"));
            var source=ListingSnapshotFactory.create(new ListingRef("legacy-local","91"),"listing-v5",Instant.now(),ListingDataMode.UNKNOWN,"legacy-local",
                    new ListingSnapshotFacts("合成房源","90",new ListingMoney("3000000","CNY",ListingMoney.Unit.YUAN),
                            Map.of("districtCode","440106","status","ON_SALE","layout","三房两厅","address","合成地址"),List.of()));
            var response=json.createObjectNode().put("schemaVersion","1.0").put("kind","RESULT").put("messageId",UUID.randomUUID().toString())
                    .put("workflowId","run").put("inReplyTo",request.path("messageId").textValue()).put("sourceAgent","listing-agent")
                    .put("targetAgent","supervisor").put("action",SupervisorRecommendationService.ACTION).put("contractVersion","1.0")
                    .put("sentAt",Instant.now().toString()).put("status","SUCCEEDED");
            var result=response.putObject("payload").put("outcome","READY").put("criteriaHash",MatchingCandidateProjection.criteriaHash(actual));
            result.putObject("recommendationRef").put("artifactId","rec-"+UUID.randomUUID()).put("version",1);
            result.set("criteria",actual);result.putArray("candidates").add(MatchingCandidateProjection.rankedItem(json,source,actual));
            return response;
        });
        try(var scope=AgentAuthorizationScope.open(entry)){
            assertThrows(AuthzException.class,()->service.temporary(criteria,"wrong","session","call","1","trace"));
            var result=service.temporary(criteria,"run","session","call","1","trace");
            assertEquals("listing.recommendation",result.structuredOutput().get("contentType"));
            var raw=json.valueToTree(result.structuredOutput());assertEquals("RELAXED_PREFERENCES",raw.at("/candidates/0/matchTier").asText());
            assertTrue(raw.at("/candidates/0/matchReason").asText().contains("低于偏好下限"));assertFalse(raw.has("customerMatchSource"));
        }
    }
}
