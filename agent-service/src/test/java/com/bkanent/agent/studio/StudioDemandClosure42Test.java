package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorWorkflowView;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 实际Studio持久事件与命令入口；Auth/远端返回为受控替身，域业务提交由独立真实SDK/H2验收。 */
class StudioDemandClosure42Test {
    @Test void originalExplicitClosureIsDurableAndUnknownCannotBeReplacedByLaterDenial() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:studio-demand-42-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);var mapper=new ObjectMapper();
        try{
            for(String name:List.of("20261015_studio_workspace.sql","20261227_studio_customer_demand_closure.sql"))
                for(String statement:Files.readString(Path.of("../sql/migrations/"+name)).split(";"))
                    if(!statement.isBlank()&&!statement.stripLeading().startsWith("USE "))jdbc.execute(statement);
            var repo=new StudioRepository(jdbc,new DataSourceTransactionManager(ds));var json=new StudioJson(mapper);
            var queries=mock(SupervisorWorkflowQueryService.class);var orchestration=mock(OrchestrationStore.class);
            var works=new StudioWorkspaceService(repo,json,null,queries,orchestration,null);
            var binding=mock(AgentExecutionBindingCoordinator.class);var transport=mock(SupervisedWorkflowTransport.class);
            var closures=new StudioCustomerDemandClosureService(repo,json,mapper,orchestration,queries,binding,transport);
            works.bindDemandClosures(closures);
            var command=new StudioCommandService(repo,json,works,null,null);command.bindDemandClosures(closures);
            var created=works.create("42",Map.of("requestId","create-42","goal","客户需求","context",Map.of("refs",List.of(Map.of("type","customer","id","10")))));
            String work=created.get("workId").toString(), session=created.get("sessionId").toString(),run="original-run";
            long context=((Number)created.get("contextRevision")).longValue();
            var original=new SupervisorTaskRequest(session,"42",run,run,"本轮匹配",Map.of("workId",work,"customerId","10","contextRevision",context,
                    "customerMatch",Map.of("runtime",Map.of("expectedRevision",0))),"studio",true);
            when(orchestration.originalRequest(run)).thenReturn(original);
            when(queries.findWorkflow(run,"42")).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,run,"COMPLETED","customer-agent",
                    List.of(),List.of(),null,null,null,null,Map.of("customerMatch",Map.of("outcome","MATCHED")))));
            jdbc.update("""
                INSERT INTO studio_run(work_id,request_id,owner_id,run_id,async_workflow_id,context_revision,input_json,created_at_ms)
                VALUES(?,?,?,?,?,?,?,?)
                """,work,"match-request","42",run,"workflow",context,"{}",1);
            jdbc.update("""
                INSERT INTO studio_message(message_id,work_id,request_id,task_id,role,content,created_at_ms) VALUES(?,?,?,?,?,?,?)
                ""","source-message",work,"match-request",run,"user","明确本轮条件",1);
            when(transport.customerMatchingConfigured()).thenReturn(true);
            var entry=mock(AgentAuthorizationScope.Entry.class);var lease=mock(AuthorizationSession.class);
            var auth=mock(AuthorizationContext.class);when(entry.session()).thenReturn(lease);when(lease.context()).thenReturn(auth);
            when(auth.allowedOperations()).thenReturn(List.of("customer.update.own"));
            doAnswer(call->{if(!"customer.update.own".equals(call.getArgument(0)))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);return null;}).when(lease).requirePermission(anyString());
            var calls=new AtomicInteger();var originalBody=new java.util.concurrent.atomic.AtomicReference<JsonNode>();
            when(transport.exchangeCustomerDemandFinalize(anyString(),eq(session),any(),eq("customer.update.own"))).thenAnswer(call->{
                JsonNode envelope=call.getArgument(2), payload=envelope.path("payload");
                assertEquals("10",payload.path("customerId").asText());assertEquals(run,payload.path("sourceRunId").asText());
                assertEquals(1,payload.path("acceptedMessageSequence").longValue());
                assertEquals(payload.path("closureId").asText(),envelope.path("idempotencyKey").asText());
                int n=calls.incrementAndGet();
                if(n==1){originalBody.set(payload.deepCopy());throw new SupervisedWorkflowTransport.TransportException();}
                assertEquals(originalBody.get().toString(),payload.toString()); // 真实JSON字节完全相同，恢复后数字节点类型可不同。
                if(n==2)return mapper.readTree("{\"status\":\"FAILED\",\"payload\":{\"code\":\"CONTEXT_CONFLICT\"}}");
                return mapper.createObjectNode().put("status","SUCCEEDED").set("payload",mapper.createObjectNode()
                        .put("customerId","10").put("closureId",payload.path("closureId").asText()).put("outcome","UPDATED")
                        .put("demandVersion",2).put("previousDemandVersion",1).put("recordedAt","2026-12-27T00:00:00Z"));
            });
            var body=Map.<String,Object>of("actionId",StudioCustomerDemandClosureService.ACTION,"requestId","end-original",
                "expectedContextRevision",context,"artifactRefs",List.of(),"input",Map.of("runId",run,"sessionId",session,
                        "runtimeRef","runtime:1:1:1:"+"a".repeat(64),"runtimeRevision","1","baselineDemandVersion","1","roleVersion","1"));
            var recover=Map.<String,Object>of("actionId",StudioCustomerDemandClosureService.ACTION,"requestId","end-original",
                    "expectedContextRevision",context,"input",Map.of("recoverOriginal",true));
            assertThrows(AuthzException.class,()->command.execute("42",work,body));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM studio_customer_demand_closure",Integer.class));
            try(var ignored=AgentAuthorizationScope.open(entry)){
                assertThrows(SupervisedWorkflowTransport.TransportException.class,()->command.execute("42",work,body));
                var receipt=command.receipt("42",work,"end-original");
                String closure=receipt.get("closureId").toString();
                assertEquals("PENDING",receipt.get("status"));
                assertEquals("PENDING",closures.safeState("42",work).get("state"));
                assertThrows(StudioException.class,()->works.submit("42",work,Map.of("requestId","later-new","expectedContextRevision",context,"mode","NEW","message","其他")));
                assertThrows(StudioException.class,()->command.execute("42",work,recover));
                assertEquals("PENDING",command.receipt("42",work,"end-original").get("status"));
                var completed=command.execute("42",work,recover);
                assertEquals("COMPLETED",completed.get("status"));assertEquals("UPDATED",completed.get("outcome"));
                assertEquals("2",completed.get("demandVersion"));assertEquals(closure,completed.get("closureId"));
                assertNull(command.receipt("42",work,"end-original").get("demandVersion")); // 通用历史不复制域版本详情。
                var workRevision=jdbc.queryForObject("SELECT revision FROM studio_work WHERE work_id=?",Long.class,work);
                assertEquals(closure,command.execute("42",work,recover).get("closureId"));
                assertEquals(workRevision,jdbc.queryForObject("SELECT revision FROM studio_work WHERE work_id=?",Long.class,work));
                assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM studio_customer_demand_closure",Integer.class));
                assertEquals(3L,jdbc.queryForObject("SELECT attempt_count FROM studio_customer_demand_closure",Long.class));
                var reopened=closures.reopenInput("42",work,run,Map.of("previousRunId",run,"closureId",closure));
                assertFalse(reopened.containsKey("criteria"));
                assertEquals("closure-reopen:"+closure+":2",reopened.get("closureRef"));
                assertEquals(2L,jdbc.queryForObject("SELECT committed_demand_version FROM studio_customer_demand_closure",Long.class));
                assertThrows(StudioException.class,()->closures.reopenInput("42",work,run,Map.of("previousRunId",run,"closureId","another")));
                assertThrows(StudioException.class,()->command.receipt("43",work,"end-original"));
                System.out.println("CUSTOMER42_STUDIO_REAL_H2_EXPLICIT_END_ORIGINAL_SEQUENCE_UNKNOWN_RETRY_AND_REOPEN_EVENT_OK");
            }
        } finally {jdbc.execute("SHUTDOWN");}
    }
}
