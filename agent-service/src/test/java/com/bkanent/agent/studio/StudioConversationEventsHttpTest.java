package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.SupervisorWorkflowView;
import com.bkanent.common.agent.ApprovalRequest;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StudioConversationEventsHttpTest {
    StudioV3IngressFixture f;MockMvc mvc;String cid,run,work,session;String url;AtomicReference<List<StudioConversationEvents.Goal>> goals=new AtomicReference<>(List.of());
    @BeforeEach void setup() throws Exception{
        f=new StudioV3IngressFixture();cid=(String)f.conversations.create("isolated-a",Map.of("requestId","new")).get("conversationId");f.choose("NEW_WORK",null);
        var rc=f.ingress.submit("isolated-a",cid,Map.of("requestId","r","content","发起多场访谈"),()->{});run=(String)rc.get("runId");work=(String)rc.get("workId");session=(String)f.db.work("isolated-a",work,false).get("session_id");
        var events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of((owner,r)->goals.get()));
        mvc=MockMvcBuilders.standaloneSetup(new StudioConversationEventController(f.identity,events)).setControllerAdvice(new StudioExceptionHandler()).build();
        url="/agent/studio/v3/conversations/"+cid+"/events";
    }
    JsonNode read(String cursor)throws Exception{
        var req=get(url);if(cursor!=null)req.param("cursor",cursor);
        return f.mapper.readTree(mvc.perform(req).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
    }
    StudioConversationEvents.Outcome out(String id,String status,String receipt){
        return new StudioConversationEvents.Outcome("INTERVIEW",id,1L,status,"已核对当前场次",receipt==null?null:new StudioConversationEvents.BusinessRef("INTERVIEW_RECEIPT",receipt,1L));
    }
    StudioConversationEvents.Goal goal(long v,StudioConversationEvents.Outcome...o){
        return new StudioConversationEvents.Goal("interview.create",v,Set.of("INTERVIEW:1","INTERVIEW:2"),List.of(o),"按原目标核实两场访谈");
    }
    @Test void plainRunCompletionNeverSubstitutesForAuthoritativeObjectReceipts()throws Exception{
        when(f.queries.findWorkflow(run,"isolated-a")).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,"trace","COMPLETED",null,List.of(),List.of(),null,null,null,"全部完成！")));
        var page=read(null);assertThat(page.path("items").isEmpty()).isTrue();String watermark=page.path("watermark").asText();
        goals.set(List.of(goal(1,out("1","SUCCEEDED","rc1"),out("2","PENDING",null))));var part=read(watermark);assertThat(part.at("/items/0/status").asText()).isEqualTo("PARTIAL");
        assertThat(read(part.path("watermark").asText()).path("items").isEmpty()).isTrue();
        goals.set(List.of(goal(2,out("2","SUCCEEDED","rc2"),out("1","SUCCEEDED","rc1"))));var done=read(part.path("watermark").asText());
        assertThat(done.at("/items/0/status").asText()).isEqualTo("SUCCEEDED");assertThat(done.at("/items/0/eventId")).isEqualTo(part.at("/items/0/eventId"));assertThat(done.at("/items/0/version").asInt()).isEqualTo(2);
        var proof=done.at("/items/0/objectOutcomes/0/receiptRef");assertThat(proof.get("id").asText()).isEqualTo("rc1");assertThat(proof.get("type").asText()).isEqualTo("INTERVIEW_RECEIPT");assertThat(proof.get("version").asInt()).isEqualTo(1);
        assertThat(read(null).path("items").size()).isOne();goals.set(List.of());assertThat(read(null).path("items").isEmpty()).isTrue();
    }
    @Test void missingDuplicateOrChangedEvidenceDoesNotProduceCompleteEvent()throws Exception{
        goals.set(List.of(goal(1,out("1","SUCCEEDED","r1"))));mvc.perform(get(url)).andExpect(status().isServiceUnavailable());
        goals.set(List.of(goal(1,out("1","SUCCEEDED","r1"),out("1","SUCCEEDED","r1"))));mvc.perform(get(url)).andExpect(status().isServiceUnavailable());
        goals.set(List.of(goal(1,out("1","SUCCEEDED","r1"),out("2","SUCCEEDED",null))));mvc.perform(get(url)).andExpect(status().isServiceUnavailable());
        goals.set(List.of(goal(1,out("1","SUCCEEDED","r1"),out("2","PENDING",null))));read(null);
        goals.set(List.of(goal(1,out("1","SUCCEEDED","r1"),out("2","SUCCEEDED","r2"))));mvc.perform(get(url)).andExpect(status().isConflict());
    }
    @Test void originalCheckpointFromProductionQueryEnforcesOwnerAndDismissesResolvedDecision()throws Exception {
        String actor="73";String own=(String)f.conversations.create(actor,Map.of("requestId","mine")).get("conversationId");
        var receipt=f.ingress.submit(actor,own,Map.of("requestId","run","content","核实原工具审批"),()->{});
        String w=(String)receipt.get("workId"),r=(String)receipt.get("runId"),s=(String)f.db.work(actor,w,false).get("session_id");
        var store=new com.bkanent.agent.workflow.InMemoryGraphCheckpointStore();var a=new ApprovalRequest(
                "confirmed-original",r,s,"TOOL_CALL","TOOL_BATCH","opaque",3,"原工具","已登记",Map.of("private","never-visible"),"ExecuteTool","Complete","Complete",0,0,"trace");
        var state=new com.bkanent.agent.workflow.SupervisorWorkflowState(s,r,"trace",actor,"原工作",
                com.bkanent.common.agent.WorkflowStatus.WAITING_USER_APPROVAL,null,Map.of(),List.of(),List.of(),null,a,null,null);store.save(state);
        var perms=new com.bkanent.agent.service.AgentPermissionService(mock(com.bkanent.common.rpc.AuthPermissionRpcService.class),mock(com.bkanent.agent.service.PermissionAuditService.class));
        var props=new com.bkanent.agent.config.AgentAuthorizationProperties();props.setEnabled(true);perms.setAuthorizationProperties(props);
        var resolver=new com.bkanent.agent.service.SupervisorWorkflowQueryService(store,null,perms,f.mapper);
        var projector=new StudioConversationEvents(f.db,f.json,f.conversations,resolver,List.of());
        try(var scope=com.bkanent.agent.authorization.AgentAuthorizationScope.open(
                com.bkanent.agent.authorization.StudioListingReaderAuthorizationTest.liveEntry(List.of("agent.workflow.read")))){
            var list=f.json.objects(projector.read(actor,own,null,20).get("items"));assertThat(list).hasSize(1);
            assertThat(list.get(0).get("decisionRef")).isEqualTo(Map.of("id","confirmed-original","nodeId","ApprovalGate","runId",r));
            assertThat(f.json.write(list)).doesNotContain("never-visible");assertThatThrownBy(()->resolver.findWorkflow(r,"74")).isInstanceOf(RuntimeException.class);
            store.save(state.withWorkflowStatus(com.bkanent.common.agent.WorkflowStatus.COMPLETED));
            assertThat(f.json.objects(projector.read(actor,own,null,20).get("items"))).isEmpty();
        }
    }
    @Test void onlyOriginalPendingDecisionAndValidatedAuthorizationStopBecomeNotices()throws Exception {
        var a=new ApprovalRequest("original-approval",run,session,"TOOL_CALL","TOOL_BATCH","opaque",1,"T","S",Map.of("private","not-visible"),"ExecuteTool","Complete","Complete",0,0,"trace");
        var v=new SupervisorWorkflowView(session,run,"trace","WAITING_USER_APPROVAL",null,List.of(),List.of(),a,null,null,"");
        when(f.queries.findWorkflow(run,"isolated-a")).thenReturn(Optional.of(v));var one=read(null);
        assertThat(one.at("/items/0/decisionRef/id").asText()).isEqualTo("original-approval");assertThat(one.toString()).doesNotContain("not-visible");
        var stop=new SupervisorWorkflowView(session,run,"trace","FAILED",null,List.of(),List.of(),null,null,null,"",Map.of("authorizationStop",Map.of("kind","AUTHORIZATION_INVALIDATED","originalCallOutcome","OUTCOME_UNKNOWN")));
        when(f.queries.findWorkflow(run,"isolated-a")).thenReturn(Optional.of(stop));var denied=read(one.path("watermark").asText());
        assertThat(denied.at("/items/0/kind").asText()).isEqualTo("AUTHORIZATION_STOP");assertThat(denied.at("/items/0/objectOutcomes").isEmpty()).isTrue();assertThat(read(null).toString()).doesNotContain("original-approval");
        when(f.identity.owner()).thenReturn("other");mvc.perform(get(url)).andExpect(status().isNotFound());
    }
}
