package com.bkanent.agent.studio;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** H2 中验证双角色不混淆、楼盘责任变化可撤见；查资料不等于已实名或已完成匹配。 */
class StudioCustomerConversationTest {
    static Map<String,Object> ref(String t,String id,long version){var m=new LinkedHashMap<String,Object>();
        m.put("type",StudioCustomerReferenceAdapter.workType(t));m.put("id",id);m.put("customerRefType",t);m.put("sourceSystem","customer-role-reference");
        m.put("sourceRevision","source:"+version);m.put("readReceipt","c".repeat(64));
        if("BUYER_PROJECT_RELATION".equals(t)){m.put("matchSourceProfileId","1");m.put("matchBindingRef","b".repeat(64));m.put("currentBinding","b".repeat(64));}
        return m;}
    @Test void sameNumericIdDifferentRolesAreDistinctAndOriginalReceiptIsReauthorized()throws Exception{
        var f=new StudioV3IngressFixture();var a=mock(StudioCustomerReferenceAdapter.class);
        when(a.accepts(anyString())).thenAnswer(i->com.bkanent.common.customer.StudioCustomerRef.supported(i.getArgument(0)));
        when(a.resolve(eq("u"),anyString(),eq("1"),any())).thenAnswer(i->ref(i.getArgument(1),"1",3));
        var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(a));
        var events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(new StudioCustomerReadGoalSource(f.db,f.json,a)));
        var cid=(String)f.conversations.create("u",Map.of("requestId","c")).get("conversationId");
        f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"CUSTOMER_REFERENCE_READ\"}");
        var req=Map.<String,Object>of("requestId","a","content","核对买卖方当前资料","businessRefs",List.of(Map.of("type","BUYER","id","1"),Map.of("type","OWNER","id","1")));
        var receipt=ingress.submit("u",cid,req,()->{});assertEquals(receipt,ingress.submit("u",cid,req,()->{}));
        var body=f.json.objects(events.read("u",cid,null,40).get("items"));assertEquals(1,body.size());
        var outcomes=f.json.objects(body.get(0).get("objectOutcomes"));assertEquals(2,outcomes.size());assertEquals(Set.of("BUYER","OWNER"),outcomes.stream().map(m->f.json.object(m.get("ref")).get("type")).collect(java.util.stream.Collectors.toSet()));
        assertFalse(f.json.write(outcomes).contains("已认证"));assertFalse(f.json.write(outcomes).contains("binding"));
        when(a.resolve("u","OWNER","1",3L)).thenThrow(StudioException.missing());assertTrue(f.json.objects(events.read("u",cid,null,40).get("items")).isEmpty());
        assertThrows(StudioException.class,()->events.read("v",cid,null,10));
    }
    @Test void assertedReadDoesNotTurnARefusalOrUnrelatedMutationIntoCompletion(){
        assertTrue(StudioCustomerReadGoalSource.affirmativeRead("核对所选买方档案的版本"));
        assertFalse(StudioCustomerReadGoalSource.affirmativeRead("不要查看所选人资料"));
        assertFalse(StudioCustomerReadGoalSource.affirmativeRead("帮我修改买方档案"));
    }
    @Test void explicitLocalProjectConditionsDoNotUseStoredPersonOrAssumeUnstatedFilters(){
        var rel=ref("BUYER_PROJECT_RELATION","100",1);var cmd=StudioProjectMatchInput.prepare("为所选楼盘匹配房源，地区编码 440106，预算上限 350 万元",List.of(rel));
        assertEquals("100",cmd.get("relationId"));assertEquals("1",cmd.get("expectedVersion"));assertEquals(Map.of("regionRefs",List.of("440106"),"budgetUpperYuan","3500000"),cmd.get("criteria"));
        assertNull(StudioProjectMatchInput.prepare("按客户之前的预算匹配房源",List.of(rel)));
        assertNull(StudioProjectMatchInput.prepare("匹配房源，地区编码440106，预算上限350万元，还必须三房",List.of(rel)));
        assertNull(StudioProjectMatchInput.prepare("匹配房源，地区编码440106，预算上限350万元",List.of(ref("OWNER","100",1))));
        var readonly=new HashMap<>(rel);readonly.remove("matchSourceProfileId");assertThrows(StudioException.class,()->StudioProjectMatchInput.prepare("匹配房源",List.of(readonly)));
    }
    @Test void missingOrAmbiguousProjectInputDoesNotCreateGenericOrPartialMatchingWork()throws Exception{
        var f=new StudioV3IngressFixture();var a=mock(StudioCustomerReferenceAdapter.class);when(a.accepts("BUYER_PROJECT_RELATION")).thenReturn(true);
        when(a.resolve("u","BUYER_PROJECT_RELATION","100",1L)).thenReturn(ref("BUYER_PROJECT_RELATION","100",1));
        var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(a));
        var cid=(String)f.conversations.create("u",Map.of("requestId","c")).get("conversationId");f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"BUYER_PROJECT_MATCH\"}");
        var out=ingress.submit("u",cid,Map.of("requestId","a","content","按以往客户的预算为我匹配房源","businessRefs",List.of(Map.of("type","BUYER_PROJECT_RELATION","id","100","version",1))),()->{});
        assertEquals("CLARIFY",out.get("intent"));assertNull(out.get("workId"));assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_work",Integer.class));
    }
}
