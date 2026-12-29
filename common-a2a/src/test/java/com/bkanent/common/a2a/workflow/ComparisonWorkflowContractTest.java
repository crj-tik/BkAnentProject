package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ComparisonWorkflowContractTest {
    static final String A="listing-agent", V="1.0", P="listing.recommendation.prepare", C="listing.comparison.create-pair",
            R="listing.comparison.read", G="listing.comparison.regenerate";
    final WorkflowContractRegistry contracts=new WorkflowContractRegistry();
    final ObjectMapper json=new ObjectMapper();
    final JsonNode samples;
    ComparisonWorkflowContractTest() throws Exception {
        try(var stream=getClass().getResourceAsStream("/contracts/comparison11-examples.json")){samples=json.readTree(stream);}
    }
    ObjectNode envelope(String action,boolean output){
        var examples=WorkflowSchemas.readResource("examples/draft-workflow.json");
        ObjectNode node=(ObjectNode)examples.path(output?"listingResult":"listingRequest").deepCopy();
        node.put("action",action).set("payload",samples.path(action).path(output?1:0).deepCopy()); return node;
    }
    @Test void fourContractsUseSameClosedDefinitionsAtBothEndsAndFailuresAreRejected() {
        var factory=JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        var config=SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
        samples.fieldNames().forEachRemaining(action->{
            var in=envelope(action,false);var out=envelope(action,true);
            assertDoesNotThrow(()->contracts.validateRequest(A,action,V,in),action+" request");
            assertDoesNotThrow(()->contracts.validateResponse(A,action,V,in,out),action+" response");
            for(String dir:java.util.List.of("request","result")){
                var schema=contracts.comparisonActionSchema(action,dir);
                // 样例可只用已发布的本地定义校验，不能依赖网络解析另一份规范。
                assertFalse(schema.toString().contains("urn:bkanent:a2a:customer-matching"));
                var compiled=factory.getSchema(schema,config);
                assertTrue(compiled.validate(("request".equals(dir)?in:out).path("payload")).isEmpty(),action+dir);
                assertFalse(compiled.validate(json.createObjectNode().put("extra",true)).isEmpty());
            }
            assertThrows(IllegalArgumentException.class,()->contracts.validateRequest("customer-agent",action,V,in));
            assertThrows(IllegalArgumentException.class,()->contracts.validateRequest(A,action,"2.0",in));
            assertThrows(IllegalArgumentException.class,()->contracts.validateRequest(A,action,V,in.deepCopy().set("payload",json.createObjectNode())));
            assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,action,V,in,out.deepCopy().put("inReplyTo","different")));
            assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,action,V,in,out.deepCopy().set("payload",json.createObjectNode())));
        });
    }
    @Test void refusalAndReadRegenerationReferencesCannotReplaceOriginal(){
        var wrongBuyer=envelope(P,false);((ObjectNode)wrongBuyer.get("payload")).put("customerId","buyer-1");
        assertThrows(IllegalArgumentException.class,()->contracts.validateRequest(A,P,V,wrongBuyer));
        var pair=envelope(C,false);var b=(ObjectNode)pair.at("/payload/selection/1");b.put("expectedRevision","later").set("listingRef",pair.at("/payload/selection/0/listingRef"));
        assertThrows(IllegalArgumentException.class,()->contracts.validateRequest(A,C,V,pair));
        assertThrows(IllegalArgumentException.class,()->contracts.validateOutbound(A,C,V,pair));
        var read=envelope(R,true);((ObjectNode)read.path("payload")).put("reportId","other");
        assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,R,V,envelope(R,false),read));
        var regen=envelope(G,true);((ObjectNode)regen.at("/payload/report")).put("reportId","old");
        assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,G,V,envelope(G,false),regen));
        var miss=envelope(G,true);miss.putObject("payload").put("outcome","REGENERATION_UNAVAILABLE").put("reportId","old").put("reason","SOURCE_OFF_SALE").put("notice","原房源下架");
        contracts.validateResponse(A,G,V,envelope(G,false),miss);
        var p=envelope(P,true);((ObjectNode)p.at("/payload/candidates/0")).put("listingStatus","OFFLINE");
        assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,P,V,envelope(P,false),p));
        var history=envelope(R,true);((ObjectNode)history.path("payload")).withArray("cards").add(history.at("/payload/cards/0").deepCopy());
        contracts.validateResponse(A,R,V,envelope(R,false),history);
        var foreignHistory=envelope(R,true);
        ((ObjectNode)foreignHistory.at("/payload/cards/0")).putObject("totalPrice").put("currency","USD").put("unit","YUAN").put("amount","100");
        contracts.validateResponse(A,R,V,envelope(R,false),foreignHistory);
        var create=envelope(C,true);((ObjectNode)create.at("/payload/report")).withArray("cards").add(create.at("/payload/report/cards/0").deepCopy());
        assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,C,V,envelope(C,false),create));
    }
    @Test void originalRowsAreOptionalForLegacyButMustMatchCardIdentityAndFactsWhenPresent(){
        var request=envelope(C,false);var result=envelope(C,true);
        var report=(ObjectNode)result.at("/payload/report");
        var rows=report.putArray("rows");
        for(var card:report.path("cards")){
            var row=rows.addObject().put("title",card.path("title").textValue());
            row.set("listingRef",card.get("listingRef"));
            var values=row.putObject("values");
            for(String key:java.util.List.of("areaSquareMetres","totalPriceCny","unitPriceCnyPerSquareMetre",
                    "layout","floorLevel","decoration","schoolZone","traffic","verificationStatus","status"))values.put(key,"未知");
        }
        contracts.validateResponse(A,C,V,request,result);
        var foreign=result.deepCopy();var card=(ObjectNode)foreign.at("/payload/report/cards/0");
        card.putObject("totalPrice").put("currency","USD").put("unit","YUAN").put("amount","100");
        // 买方正式对比合同仍只允许CNY；通用历史领域卡片可保留原币种。
        assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,C,V,request,foreign));
        var swapped=result.deepCopy();swapped.withObject("/payload/report/rows/0")
            .set("listingRef",swapped.at("/payload/report/cards/1/listingRef"));
        assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,C,V,request,swapped));
        var invented=result.deepCopy();invented.withObject("/payload/report/rows/0/values").put("schoolZone","模型猜测学区");
        assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,C,V,request,invented));
        var extra=result.deepCopy();extra.withObject("/payload/report/rows/0/values").put("matchReason","推荐理由非报告事实");
        assertThrows(IllegalArgumentException.class,()->contracts.validateResponse(A,C,V,request,extra));
    }
    @Test void formalPairCannotOmitExactProjectAndTemporaryCannotInventOne(){
        var pair=envelope(C,false);var body=(ObjectNode)pair.path("payload");
        body.put("customerId","123");
        assertThrows(IllegalArgumentException.class,()->contracts.validateRequest(A,C,V,pair));
        body.put("projectKey","e".repeat(64));
        assertDoesNotThrow(()->contracts.validateRequest(A,C,V,pair));
        body.remove("customerId");
        assertThrows(IllegalArgumentException.class,()->contracts.validateRequest(A,C,V,pair));
    }
    @Test void explicitRegenerationAcceptsExactFormalIdentityPairButRejectsReplacementSelections(){
        var original=envelope(G,false);var payload=(ObjectNode)original.path("payload");
        payload.put("customerId","123");
        assertThrows(IllegalArgumentException.class,()->contracts.validateRequest(A,G,V,original));
        payload.put("projectKey","a".repeat(64));
        contracts.validateRequest(A,G,V,original);
        payload.putArray("selection").addObject().put("sourceId","other");
        assertThrows(IllegalArgumentException.class,()->contracts.validateRequest(A,G,V,original));
    }
    @Test void actualReadMetadataMatchesTheThreePublishedStatesAndSingleNotice(){
        var parsed=java.time.Instant.parse("2026-12-29T06:30:00Z");
        var factory=JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        var schema=factory.getSchema(contracts.comparisonActionSchema(R,"result"),SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build());
        for(var state:com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.values()){
            var response=envelope(R,true);var view=(ObjectNode)response.path("payload");
            var metadata=com.bkanent.common.listing.ComparisonFreshness.at(state,parsed.toString());
            view.set("freshness",json.valueToTree(metadata.wire()));
            assertTrue(schema.validate(view).isEmpty());
            contracts.validateResponse(A,R,V,envelope(R,false),response);
            var actual=json.valueToTree(metadata);
            assertEquals(view.get("freshness"),actual);
            var invalid=(ObjectNode)view.deepCopy();
            ((ObjectNode)invalid.get("freshness")).put("checkedAt","not-a-date");
            assertFalse(schema.validate(invalid).isEmpty());
            var malformed=(ObjectNode)view.deepCopy();var m=(ObjectNode)malformed.get("freshness");
            if(state==com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CURRENT)m.put("notice","重复提醒");
            else m.remove("notice");
            assertFalse(schema.validate(malformed).isEmpty());
        }
    }
    @Test void fingerprintsTrackSharedCandidatesWithoutChangingUnrelatedActions(){
        var e=WorkflowSchemas.readResource("a2a-workflow.schema.json");var l=WorkflowSchemas.readResource("listing-actions.schema.json");
        var m=WorkflowSchemas.readResource("marketing-actions.schema.json");var c=WorkflowSchemas.readResource("matching-actions.schema.json");
        var p=WorkflowSchemas.readResource("comparison-actions.schema.json");
        ((ObjectNode)c.at("/$defs/MatchItem/properties/matchReason")).put("maxLength",3);
        var changed=new WorkflowContractRegistry(new WorkflowSchemas(e,l,m,c,p));
        assertNotEquals(contracts.fingerprint(A,P,V),changed.fingerprint(A,P,V));
        assertEquals(contracts.fingerprint(A,R,V),changed.fingerprint(A,R,V));
        assertEquals(contracts.fingerprint(A,"listing.snapshot.read",V),changed.fingerprint(A,"listing.snapshot.read",V));
        assertEquals(3,changed.comparisonActionSchema(P,"result").at("/$defs/matching.MatchItem/properties/matchReason/maxLength").intValue());
        ((ObjectNode)p.at("/x-actions")).set("listing.snapshot.read",p.at("/x-actions/"+R));
        assertThrows(IllegalArgumentException.class,()->new WorkflowContractRegistry(new WorkflowSchemas(e,l,m,c,p)));
        ((ObjectNode)p.at("/$defs/RecommendRequest/properties/criteria")).put("$ref","urn:absent#/$defs/EffectiveCriteria");
        assertThrows(IllegalArgumentException.class,()->new WorkflowSchemas(e,l,m,c,p));
    }
}
