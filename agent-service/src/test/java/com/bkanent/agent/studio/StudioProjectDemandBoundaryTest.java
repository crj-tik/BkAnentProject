package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.CustomerMatchRevisionInputStore;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 持久原 Work/Run 输入与原结束请求守卫；Customer 提交真实性由原 SDK 集成另验。 */
class StudioProjectDemandBoundaryTest {
    @Test void projectWorkCannotFallBackToWholeProfileMatchingOrCloseAnotherProject()throws Exception{
        var f=new StudioV3IngressFixture();
        var root=Path.of(System.getProperty("maven.multiModuleProjectDirectory","..")).toAbsolutePath();
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.FileSystemResource(
            root.resolve("sql/migrations/20261227_studio_customer_demand_closure.sql"))).execute(f.ds);
        f.jdbc.execute("CREATE TABLE IF NOT EXISTS agent_event_audit(id BIGINT PRIMARY KEY,event_id VARCHAR(128),session_id VARCHAR(128))");
        var bind=mock(AgentExecutionBindingCoordinator.class);var transport=mock(SupervisedWorkflowTransport.class);
        when(transport.customerMatchingConfigured()).thenReturn(true);
        var closure=new StudioCustomerDemandClosureService(f.db,f.json,f.mapper,f.orchestration,f.queries,bind,transport);
        f.workspaces.bindDemandClosures(closure);f.workspaces.bindMatchRevisions(mock(CustomerMatchRevisionInputStore.class));
        var refs=List.of(Map.of("type","buyerProjectRelation","id","100","sourceSystem","customer-role-reference","sourceRevision","source:4"),
                Map.of("type","customer","id","10","sourceSystem","customer-project-match-only","sourceRevision","source:4"));
        var created=f.workspaces.create("42",Map.of("requestId","new-project","goal","明确楼盘匹配","context",Map.of("refs",refs)));
        String work=created.get("workId").toString(),session=created.get("sessionId").toString(),run="project-original";
        long revision=f.json.number(created.get("contextRevision"));
        java.util.function.Function<String,SupervisorTaskRequest> original=relation->new SupervisorTaskRequest(session,"42",run,run,"本轮匹配",
            Map.of("workId",work,"contextRevision",revision,"customerId","10","customerMatch",Map.of(
                    "projectRelation",Map.of("relationId",relation,"expectedVersion","4","bindingRef","b".repeat(64)),"runtime",Map.of("expectedRevision",0))),"studio",true);
        when(f.orchestration.originalRequest(run)).thenReturn(original.apply("100"));
        when(f.queries.findWorkflow(run,"42")).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,run,"COMPLETED","customer-agent",
            List.of(),List.of(),null,null,null,null,Map.of("customerMatch",Map.of("outcome","MATCHED")))));
        f.jdbc.update("INSERT INTO studio_run(work_id,request_id,owner_id,run_id,async_workflow_id,context_revision,input_json,created_at_ms) VALUES(?,?,?,?,?,?,?,?)",
            work,"project-match","42",run,"async",revision,"{\"action\":\"customer.listings.match\"}",1);
        f.jdbc.update("INSERT INTO studio_message(message_id,work_id,request_id,task_id,role,content,created_at_ms) VALUES(?,?,?,?,?,?,?)",
            "project-message",work,"project-match",run,"user","本次明确条件",1);
        var view=f.json.object(f.workspaces.snapshot("42",work).get("activeRun"));
        assertEquals(false,view.get("matchingRevisionAvailable"));assertEquals(true,view.get("demandClosureAvailable"));
        assertEquals(false,view.get("matchingReopenAvailable"));assertEquals(false,view.get("matchingRebaseAvailable"));
        assertThrows(StudioException.class,()->f.workspaces.context("42",work,Map.of("requestId","strip-project","expectedContextRevision",revision,
            "changes",Map.of("refs",List.of(Map.of("type","customer","id","10"))))));
        for(String key:List.of("matchingRevision","matchingHistory","matchingReopen","matchingRebase","matchingProject")){
            var next=new LinkedHashMap<String,Object>(Map.of("mode","NEW","action","customer.listings.match","requestId","deny-"+key,
                "expectedContextRevision",revision,"message","另一个项目","baseArtifactRefs",List.of(),key,Map.of("previousRunId",run)));
            assertThrows(StudioException.class,()->f.workspaces.submit("42",work,next));
        }
        assertThrows(StudioException.class,()->f.workspaces.submit("42",work,Map.of("mode","NEW","action","customer.listings.match",
            "requestId","deny-unscoped","expectedContextRevision",revision,"message","重新匹配")));
        verify(f.workflows,never()).submitWorkflow(any());
        var body=Map.<String,Object>of("actionId",StudioCustomerDemandClosureService.ACTION,"requestId","explicit-old-end",
            "expectedContextRevision",revision,"artifactRefs",List.of(),"input",Map.of("runId",run,"sessionId",session,
                "runtimeRef","runtime:1:1:1:"+"a".repeat(64),"runtimeRevision","1","baselineDemandVersion","1","roleVersion","1"));
        var recovery=Map.<String,Object>of("actionId",StudioCustomerDemandClosureService.ACTION,"requestId","explicit-old-end",
            "expectedContextRevision",revision,"input",Map.of("recoverOriginal",true));
        var entry=mock(AgentAuthorizationScope.Entry.class);var auth=mock(AuthorizationSession.class);var context=mock(AuthorizationContext.class);
        when(entry.session()).thenReturn(auth);when(auth.context()).thenReturn(context);when(context.allowedOperations()).thenReturn(List.of("customer.update.own"));
        when(f.orchestration.originalRequest(run)).thenReturn(original.apply("101"));
        try(var ignored=AgentAuthorizationScope.open(entry)){
            assertThrows(StudioException.class,()->closure.execute("42",work,body,f.workspaces));
            assertEquals(0L,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_customer_demand_closure",Long.class));
            verify(bind,never()).bindCustomerDemandClosure(anyString(),anyString(),anyString(),anyString(),any(),anyString());
            var good=original.apply("100");
            var stale=new LinkedHashMap<String,Object>(good.context());stale.put("contextRevision",revision+1);
            when(f.orchestration.originalRequest(run)).thenReturn(new SupervisorTaskRequest(session,"42",run,run,"本轮匹配",stale,"studio",true));
            assertThrows(StudioException.class,()->closure.execute("42",work,body,f.workspaces));
            assertEquals(0L,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_customer_demand_closure",Long.class));
            when(f.orchestration.originalRequest(run)).thenReturn(good);
            when(transport.exchangeCustomerDemandFinalize(anyString(),eq(session),any(),eq("customer.update.own"))).thenAnswer(i->{
                JsonNode envelope=i.getArgument(2);assertEquals(run,envelope.path("workflowId").asText());
                var payload=envelope.path("payload");assertEquals("10",payload.path("customerId").asText());
                assertEquals(run,payload.path("sourceRunId").asText());assertFalse(payload.has("projectRelation"));
                throw new SupervisedWorkflowTransport.TransportException(); // 未证实远端提交，不编造成功。
            });
            assertThrows(SupervisedWorkflowTransport.TransportException.class,()->closure.execute("42",work,body,f.workspaces));
            assertEquals("PENDING",closure.safeState("42",work).get("state"));assertEquals(1L,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_customer_demand_closure",Long.class));
            when(f.orchestration.originalRequest(run)).thenReturn(original.apply("101"));
            assertThrows(StudioException.class,()->closure.execute("42",work,recovery,f.workspaces));
            when(f.orchestration.originalRequest(run)).thenReturn(original.apply("100"));
            doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(auth).requirePermission("customer.update.own");
            assertThrows(AuthzException.class,()->closure.execute("42",work,recovery,f.workspaces));
            verify(transport,times(1)).exchangeCustomerDemandFinalize(anyString(),anyString(),any(),anyString());
        }
    }
}
