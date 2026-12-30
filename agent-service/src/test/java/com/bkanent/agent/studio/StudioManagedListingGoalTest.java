package com.bkanent.agent.studio;

import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实受管表、LangGraph/工作受理和事件投影；领域 RPC 权限边界另由 Listing 的签入/签出测试覆盖。 */
class StudioManagedListingGoalTest {
    StudioV3IngressFixture f;StudioManagedListingAdapter listing;StudioConversationIngress ingress;StudioConversationEvents events;String cid;
    @BeforeEach void init()throws Exception{
        f=new StudioV3IngressFixture();listing=mock(StudioManagedListingAdapter.class);when(listing.accepts("LISTING")).thenReturn(true);
        when(listing.resolve(eq("isolated-a"),eq("LISTING"),anyString(),any())).thenAnswer(call->{String id=call.getArgument(2);
            return Map.of("type","managedListing","id",id,"sourceSystem","listing-management","sourceRevision","row:5","label","仅本人可见","managedStatus","PENDING_REVIEW","readReceipt",f.json.hash(id));
        });
        ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(listing));
        var source=new StudioManagedListingGoalSource(f.db,f.json,listing);
        events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(source));
        cid=(String)f.conversations.create("isolated-a",Map.of("requestId","c")).get("conversationId");
    }
    Map<String,Object> submit(boolean justStatus){
        f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"reply\":\"\",\"selection\":null,\"goalEvidence\":"+(justStatus?"\"MANAGED_LISTING_STATUS\"":"null")+"}");
        return ingress.submit("isolated-a",cid,Map.of("requestId",justStatus?"q":"w","content",justStatus?"查看这两套房源的当前状态":"为这两套房源申请上架",
                "businessRefs",List.of(Map.of("type","LISTING","id","21"),Map.of("type","LISTING","id","22"))),()->{});
    }
    List<Map<String,Object>> result(){return f.json.objects(events.read("isolated-a",cid,null,20).get("items"));}
    @Test void successfulLookupCountsOnlyForRequestedReadGoalAndShowsOriginalIndividualReceipts(){
        var write=submit(false);assertTrue(result().isEmpty());
        var goal=submit(true);var rows=result();assertEquals(1,rows.size());var event=rows.get(0);
        assertEquals(goal.get("workId"),event.get("workId"));assertNotEquals(write.get("workId"),event.get("workId"));assertEquals("SUCCEEDED",event.get("status"));
        var objects=f.json.objects(event.get("objectOutcomes"));assertEquals(2,objects.size());
        assertEquals(Set.of(Map.of("type","LISTING_READ_RECEIPT","id",f.json.hash("21")),Map.of("type","LISTING_READ_RECEIPT","id",f.json.hash("22"))),Set.of(objects.get(0).get("receiptRef"),objects.get(1).get("receiptRef")));
        assertFalse(f.json.write(event).contains("仅本人可见"));assertEquals(event.get("eventId"),result().get(0).get("eventId"));
        assertThrows(StudioException.class,()->events.read("different",cid,null,20));
    }
    @Test void lossOfOneObjectHidesTheOldEventAndNeverPublishesTheOtherAsComplete(){
        submit(true);assertEquals(1,result().size());
        when(listing.resolve("isolated-a","LISTING","22",5L)).thenThrow(StudioException.missing());
        assertTrue(result().isEmpty());
        assertEquals(1,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_notice",Integer.class));
    }
}
