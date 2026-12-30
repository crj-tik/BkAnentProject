package com.bkanent.agent.studio;
import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.service.*;
import com.bkanent.common.authz.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import static org.mockito.Mockito.*;
/** 受控鉴权平台仍需验证每个原始签名和运行绑定；工作、原始运行与申请回执均由产品落盘。 */
final class BoundRunFixture {
    final AgentExecutionBindingCoordinator coordinator;
    final OrchestrationStore store;
    final SupervisorSessionOwnershipService ownership;
    final SupervisorGovernanceService governance;
    final com.bkanent.agent.memory.MemoryStoreClient memory;
    BoundRunFixture(StudioV3IngressFixture f,TestGateway gw,DefaultListableBeanFactory beans,AgentAuthorizationProperties p,Path repo)throws Exception{
        p.setKeyId("local-agent-bind");
        beans.registerSingleton("executionAuth",gw.auth.provider);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.FileSystemResource(repo.resolve("sql/migrations/20261004_supervisor_orchestration.sql"))).execute(f.ds);
        store=new OrchestrationStore(f.jdbc,f.mapper);
        coordinator=new AgentExecutionBindingCoordinator(p,beans.getBeanProvider(AuthAuthorizationRpcService.class),beans.getBeanProvider(AgentAuthorizationConsumer.class),store,Clock.systemUTC(),gw.agentPair.getPrivate());
        var sessions=new java.util.concurrent.ConcurrentHashMap<String,com.bkanent.common.agent.SessionMemoryResponse>();
        memory=mock(com.bkanent.agent.memory.MemoryStoreClient.class);
        when(memory.getSessionMemory(anyString())).thenAnswer(i->Optional.ofNullable(sessions.get(i.getArgument(0,String.class))));
        doAnswer(i->{com.bkanent.common.agent.SessionMemoryUpsertRequest req=i.getArgument(0);sessions.putIfAbsent(req.sessionId(),new com.bkanent.common.agent.SessionMemoryResponse(req.sessionId(),req.userId(),Map.of(),null,null,1));return null;}).when(memory).upsertSessionMemory(any());
        governance=mock(SupervisorGovernanceService.class);when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
        var runner=mock(SupervisorToolLoopRunner.class);
        doAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);AgentAuthorizationScope.current().requireActor(req.userId());return null;}).when(runner).assertRequestIdentity(any());
        ownership=new SupervisorSessionOwnershipService(memory);
        f.workspaces.setRunAdmission(runner,ownership,governance,coordinator);
        doAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);var entry=AgentAuthorizationScope.current();entry.requireRunAssociation();String id=entry.session().context().runId();
            if(!id.equals(req.requestId())||!req.sessionId().equals(entry.session().context().sessionId()))throw new IllegalStateException("请求与已绑定的工作执行不一致");
            if(StudioListingSubmissionExecution.affirmative(req.userMessage())){
                var lease=NativeListingMain.lease;lease.capture(id,req.userId());
                var executor=NativeListingMain.worker;
                var sync=new org.springframework.transaction.support.TransactionSynchronization(){
                    public void afterCommit(){executor.execute(()->{
                        try(var scope=lease.openLease(id,req.userId())){
                            var s=new ToolLoopState();s.request=store.originalRequest(id);s.userId=req.userId();s.sessionId=req.sessionId();s.runId=id;
                            var cap=NativeListingMain.execution.capability(s);if(cap==null)throw new IllegalStateException("未登记的办理目标");
                            cap.callback().call("{}",new org.springframework.ai.chat.model.ToolContext(Map.of("userId",s.userId,"sessionId",s.sessionId,"runId",s.runId)));
                        }catch(Exception failed){String code=failed instanceof AuthzException auth?auth.code().name():failed instanceof StudioException studio?studio.code():failed.getClass().getSimpleName();
                            System.err.println("受控原执行失败（未伪造业务回执）："+code);}
                        finally{lease.discard(id);}
                    });}
                };
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(sync);
            }
            return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),id,"async-"+f.issued.incrementAndGet(),"ACCEPTED",req.traceId());}).when(f.workflows).submitWorkflow(any());
    }
}
