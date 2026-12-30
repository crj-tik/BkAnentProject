package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.listing.StudioListingApplication.Fact;
import org.junit.jupiter.api.*;
import org.springframework.ai.chat.model.ToolContext;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实会话、工作、原始对象选择、工作收据和结果表；领域 RPC 在独立双域回归中验证。 */
class StudioListingSubmissionExecutionTest {
    StudioV3IngressFixture f; StudioManagedListingAdapter listing;StudioListingSubmissionTransport transport;
    StudioListingSubmissionExecution exec;StudioConversationIngress ingress;StudioConversationEvents events;String cid;
    final String actor="isolated-a", phrase="请为这套房源申请上架";
    final Fact original=new Fact("286ef395-b8ee-4d4f-a41b-36272c85ac26",21,0,"PENDING");
    @BeforeEach void init() throws Exception {
        f=new StudioV3IngressFixture();listing=mock(StudioManagedListingAdapter.class);transport=mock(StudioListingSubmissionTransport.class);
        when(listing.accepts("LISTING")).thenReturn(true);
        when(listing.resolve(eq(actor),eq("LISTING"),anyString(),any())).thenAnswer(i->Map.of("type","managedListing","id",i.getArgument(2),"sourceSystem","listing-management","sourceRevision","row:0","managedStatus","PENDING_REVIEW","label","原登记","readReceipt","a".repeat(64)));
        ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(listing));
        exec=new StudioListingSubmissionExecution(f.db,f.json,transport);ingress.bindListingSubmission(exec);
        cid=(String)f.conversations.create(actor,Map.of("requestId","c")).get("conversationId");events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(exec));
        f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"LISTING_APPLICATION_SUBMIT\"}");
        when(transport.send(any())).thenReturn(original);when(transport.read(any())).thenReturn(original);
    }
    Map<String,Object> post(String id,String text,List<Map<String,Object>> refs){return ingress.submit(actor,cid,Map.of("requestId",id,"content",text,"businessRefs",refs),()->{});}
    List<Map<String,Object>> selection(){return List.of(Map.of("type","LISTING","id","21","version",0));}
    ToolLoopState state(Map<String,Object> rec){
        String work=(String)rec.get("workId");var state=new ToolLoopState();state.userId=actor;state.runId=(String)rec.get("runId");state.sessionId=(String)f.db.work(actor,work,false).get("session_id");
        state.request=new SupervisorTaskRequest(state.sessionId,actor,state.runId,"trace",phrase,Map.of("workId",work),"studio",false);return state;
    }
    List<Map<String,Object>> notices(){return f.json.objects(events.read(actor,cid,null,30).get("items"));}
    @Test void exactManualReferenceOneOriginalReceiptAndNoModelImpliedCompletion(){
        var rec=post("same",phrase,selection());var s=state(rec);assertTrue(exec.admitted(s));assertNull(exec.actualCompletion(s));assertTrue(notices().isEmpty());
        var cb=exec.capability(s).callback();var ctx=new ToolContext(Map.of("userId",actor,"runId",s.runId,"sessionId",s.sessionId));
        for(String field:List.of("{\"listingId\":22}","{\"version\":3}","{\"brokerId\":7}"))assertThrows(StudioException.class,()->cb.call(field,ctx));
        assertThrows(StudioException.class,()->cb.call("{}",new ToolContext(Map.of("userId","different","runId",s.runId,"sessionId",s.sessionId))));
        verify(transport,never()).send(any()); assertFalse(cb.call("{}",ctx).contains(original.applicationId()));
        assertTrue(exec.actualCompletion(s).contains("已受理"));assertFalse(exec.actualCompletion(s).contains(original.applicationId()));assertTrue(cb.call("{}",ctx).contains("PENDING"));
        assertEquals(rec.get("runId"),post("same",phrase,selection()).get("runId"));verify(transport,times(1)).send(any());
        var first=notices().get(0);var obj=f.json.objects(first.get("objectOutcomes")).get(0);var receipt=f.json.object(obj.get("receiptRef"));
        assertEquals("LISTING_APPLICATION",receipt.get("type"));assertEquals(original.applicationId(),receipt.get("id"));assertEquals(0,f.json.number(receipt.get("version")));
        assertFalse(f.json.write(first).contains("ON_SALE"));assertEquals(first.get("eventId"),notices().get(0).get("eventId"));
        when(transport.read(any())).thenThrow(StudioException.missing());assertNull(exec.actualCompletion(s));assertTrue(notices().isEmpty());
    }
    @Test void missingAmbiguousVersionQuestionNegationAndModelGuessNeverAuthorizeAWrite(){
        for(String request:List.of("请把这套房源上架","给刚才那套提交上架申请","请上架这套房源","请为这套房源申请上架"))assertTrue(StudioListingSubmissionExecution.affirmative(request));
        int i=0;for(String msg:List.of("怎么申请上架？","不要给这套房源申请上架","他说请为这套房源申请上架","请为这套房源申请上架并替我审核")){
            assertEquals("CLARIFY",post("weak"+(++i),msg,selection()).get("intent"));
        }
        assertEquals("CLARIFY",post("noVersion",phrase,List.of(Map.of("type","LISTING","id","21"))).get("intent"));
        assertEquals("CLARIFY",post("differentVersion",phrase,List.of(Map.of("type","LISTING","id","21","version",2))).get("intent"));
        assertEquals("CLARIFY",post("two",phrase,List.of(selection().get(0),Map.of("type","LISTING","id","22","version",0))).get("intent"));
        assertEquals(0,f.issued.get());assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_listing_submission",Integer.class)); verifyNoInteractions(transport);
    }
    @Test void deniedBeforeCreatingWorkAndDisabledWriteDoesNotFallBackToManualPath(){
        doThrow(new StudioException(org.springframework.http.HttpStatus.FORBIDDEN,"ACTION_NOT_ALLOWED","无权")).when(transport).requirePermission(actor);
        assertEquals(403,assertThrows(StudioException.class,()->post("no",phrase,selection())).status().value());
        ingress.bindListingSubmission(null);assertEquals(503,assertThrows(StudioException.class,()->post("off",phrase,selection())).status().value());
        assertEquals(0,f.issued.get());verify(transport,never()).send(any());
    }
}