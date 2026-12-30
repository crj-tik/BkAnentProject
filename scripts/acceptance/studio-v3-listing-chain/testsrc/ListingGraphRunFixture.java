package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.controller.AgentController;
import com.bkanent.agent.graph.official.*;
import com.bkanent.agent.mapper.*;
import com.bkanent.agent.mcp.AgentMcpClient;
import com.bkanent.agent.memory.SupervisorMemoryLifecycle;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.security.*;
import com.bkanent.agent.service.*;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.agent.workflow.DbGraphCheckpointStore;
import com.bkanent.common.skill.core.SkillRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.servlet.http.HttpServletRequest;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.context.annotation.*;
import org.springframework.transaction.support.*;
import org.springframework.web.context.annotation.RequestScope;
import static org.mockito.Mockito.*;

/** 增量隔离层：不直接调用工具；真实 Supervisor 编译图负责 Guard/Gate/ExecuteTool 和恢复。 */
final class ListingGraphRunFixture implements AutoCloseable {
    final StudioV3IngressFixture f;
    final SupervisorToolLoopGraph graph;
    final SupervisorToolLoopRunner runner;
    final SupervisorWorkflowQueryService queries;
    final AgentPermissionService permissions;
    final SessionStreamService events;
    final BoundRunFixture runs;
    ListingGraphRunFixture(StudioV3IngressFixture f,BoundRunFixture runs,AgentAuthorizationConsumer verifier,
                           AgentAuthorizationProperties policy,AgentRagConsumerProperties transport,Path repo)throws Exception{
        this.f=f;this.runs=runs;f.mapper.findAndRegisterModules();
        // 产品 MySQL 迁移原表按同字段/唯一约束翻译至本回环 H2；不改正式迁移。
        f.jdbc.execute("ALTER TABLE agent_orchestration_run ADD COLUMN cancel_requested INTEGER NOT NULL DEFAULT 0");
        f.jdbc.execute("ALTER TABLE agent_tool_invocation ADD COLUMN execution_metadata_json LONGTEXT");
        f.jdbc.execute("ALTER TABLE agent_tool_invocation ADD COLUMN authorization_stop_json LONGTEXT");
        String bootstrap=Files.readString(repo.resolve("sql/migrations/20261013_mysql_init_bootstrap.sql"));
        for(String name:List.of("agent_workflow_checkpoint","agent_workflow_approval_claim","agent_event_audit")){
            int start=bootstrap.indexOf("CREATE TABLE IF NOT EXISTS "+name+" (");
            int end=bootstrap.indexOf(") ENGINE=",start);
            if(start<0||end<0)throw new IllegalStateException("缺少原表："+name);
            String ddl=bootstrap.substring(start,end+1).replaceAll("(?m)^\\s+KEY [^\\n]+\\n","").replaceAll(",\\s*\\)\\s*$",")");
            f.jdbc.execute(ddl);
        }
        f.jdbc.execute("ALTER TABLE agent_workflow_approval_claim ADD COLUMN approval_subject_hash CHAR(64) NULL");
        f.jdbc.execute("ALTER TABLE agent_workflow_approval_claim ADD COLUMN approval_decision_hash CHAR(64) NULL");
        var cfg=new MybatisConfiguration();cfg.setMapUnderscoreToCamelCase(true);

        var mf=new MybatisSqlSessionFactoryBean();mf.setDataSource(f.ds);mf.setConfiguration(cfg);
        var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();global.setMetaObjectHandler(new AgentMetaObjectHandler());mf.setGlobalConfig(global);
        var sessions=new SqlSessionTemplate(Objects.requireNonNull(mf.getObject()));
        cfg.addMapper(AgentWorkflowCheckpointMapper.class);cfg.addMapper(AgentWorkflowApprovalClaimMapper.class);cfg.addMapper(AgentEventAuditMapper.class);
        var bus=new com.bkanent.agent.stream.InMemorySessionEventBus();
        var audit=new com.bkanent.agent.stream.SessionEventAuditService(new DistributedAgentProperties(),sessions.getMapper(AgentEventAuditMapper.class),f.mapper);
        events=new com.bkanent.agent.stream.InMemorySessionStreamService(new com.bkanent.agent.stream.LocalSessionEventBus(bus),bus,audit);
        var checkpoint=sessions.getMapper(AgentWorkflowCheckpointMapper.class);
        var props=new SupervisorOrchestrationProperties();
        if(Boolean.getBoolean("bkListingGraph.governance"))props.setApprovalCapabilities(Set.of("a2a:listing-agent"));
        permissions=new AgentPermissionService(NativeListingMain.account,mock(PermissionAuditService.class));permissions.setAuthorizationProperties(policy);
        var agents=mock(AgentRegistry.class);var mcp=mock(AgentMcpClient.class);
        var local=mock(ToolCallbackProvider.class);when(local.getToolCallbacks()).thenReturn(new ToolCallback[0]);
        var catalog=new SupervisorCapabilityCatalog(agents,mcp,permissions,mock(A2aExecutionService.class),local,f.mapper);
        var skills=mock(SkillRegistry.class);
        var model=mock(SupervisorModelTurn.class);
        // 受控模型只提议一次真实工具调用，不执行回调、不制造业务结果。
        AtomicBoolean selected=new AtomicBoolean(false);
        when(model.call(anyList(),anyList())).thenAnswer(i->{
            List<ToolCallback> tools=i.getArgument(1);
            boolean offered=tools.stream().anyMatch(t->"submitSelectedListingApplication".equals(t.getToolDefinition().name()));
            if(offered&&selected.compareAndSet(false,true))
                return AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("listing-graph-call","function","submitSelectedListingApplication","{}"))).build();
            return new AssistantMessage("本轮处理结束，业务结果以原回执为准。");
        });
        var memory=mock(SupervisorMemoryLifecycle.class);
        doAnswer(i->{ToolLoopState s=i.getArgument(0);s.memoryMode="V2";s.memoryDeliveryAccepted=true;s.memoryStatus="LOADED";return null;}).when(memory).prepare(any());
        when(memory.applies(any())).thenReturn(true);
        when(memory.beforeModel(any(),anyString())).thenAnswer(i->((ToolLoopState)i.getArgument(0)).messages.stream().map(StoredModelMessage::message).toList());
        graph=new SupervisorToolLoopGraph(catalog,model,skills,runs.store,f.mapper,props,events,new OfficialSupervisorGraphSchema(),new DatabaseCheckpointSaverFactory(checkpoint,f.mapper));
        graph.setMemory(memory);graph.bindStudioListing(NativeListingMain.execution);graph.setAuthorizationProperties(policy);
        graph.setAuthorizationConsumer(verifier);graph.setRagCredentials(NativeListingMain.lease);graph.setRagPolicy(transport);
        runner=new SupervisorToolLoopRunner(graph,runs.store,props,new ApprovalResumeClaimStore(sessions.getMapper(AgentWorkflowApprovalClaimMapper.class),f.mapper));
        runner.setExecutionBinding(runs.coordinator);runner.setRagCredentials(NativeListingMain.lease);
        queries=new SupervisorWorkflowQueryService(new DbGraphCheckpointStore(checkpoint,f.mapper),runs.memory,permissions,f.mapper);
        doAnswer(i->queries.findWorkflow(i.getArgument(0,String.class),i.getArgument(1,String.class))).when(f.queries).findWorkflow(anyString(),anyString());
        doAnswer(i->queries.findWorkflow(i.getArgument(0,String.class))).when(f.queries).findWorkflow(anyString());
        f.workspaces.setRunAdmission(runner,runs.ownership,runs.governance,runs.coordinator);
        doAnswer(i->{
            SupervisorTaskRequest req=i.getArgument(0);var entry=AgentAuthorizationScope.current();entry.requireRunAssociation();
            String id=entry.session().context().runId();
            if(!id.equals(req.requestId())||!req.sessionId().equals(entry.session().context().sessionId()))throw new IllegalStateException("运行身份未绑定");
            // 原真实签名和持久绑定跨事务交给 Runner；仅调度器/模型/记忆模拟。
            var lease=NativeListingMain.lease;lease.capture(id,req.userId());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
                public void afterCommit(){NativeListingMain.worker.execute(()->{
                    try(var scope=lease.openLease(id,req.userId())){runner.execute(req);}
                    catch(Exception failure){System.err.println("真实 Supervisor 运行未完成："+failure.getClass().getSimpleName());failure.printStackTrace(System.err);}
                    finally{lease.discard(id);}
                });}
            });
            return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),id,"graph-async-"+f.issued.incrementAndGet(),"ACCEPTED",req.traceId());
        }).when(f.workflows).submitWorkflow(any());
    }
    @Configuration(proxyBeanMethods=false)
    static class GraphRoutes {
        @Bean AgentChatProperties graphChatProperties(){return new AgentChatProperties();}
        @Bean AgentExecutionBindingCoordinator executionBinding(){return NativeListingMain.runs.coordinator;}
        @Bean(destroyMethod="") SupervisorToolLoopRunner toolLoopRunner(){return NativeListingMain.graph.runner;}
        @Bean AgentRagCredentialLeaseStore graphCredentials(){return NativeListingMain.lease;}
        @Bean @RequestScope AgentController actualAgentController(HttpServletRequest request){
            var g=NativeListingMain.graph;
            return new AgentController(null,null,null,null,null,null,null,null,null,null,
                new SupervisorWorkflowService(g.runner),g.queries,null,null,null,null,g.events,g.permissions,g.runs.governance,null,
                new AgentPrincipalContext(request,NativeListingMain.account,NativeListingMain.policy),g.runs.ownership);
        }
    }
    Map<String,Object> witness(){
        var checkpoints=f.jdbc.query("SELECT task_id,workflow_status,checkpoint_version,snapshot_json FROM agent_workflow_checkpoint ORDER BY task_id,checkpoint_version",(r,n)->{
            var out=new LinkedHashMap<String,Object>();
            out.put("taskId",r.getString(1));out.put("status",r.getString(2));out.put("version",r.getInt(3));
            try{var v=f.mapper.readTree(r.getString(4));out.put("node",v.path("nodeId").asText());out.put("next",v.path("nextNodeId").asText());}catch(Exception failure){throw new IllegalStateException("检查点不可解析",failure);}return out;
        });
        // 证据只含受控业务引用、状态和计数，不放签名、审批摘要、私有模型内容。
        var authJdbc=(org.springframework.jdbc.core.JdbcTemplate)org.springframework.test.util.ReflectionTestUtils.getField(NativeListingMain.gateway.auth,"jdbc");
        return Map.of("checkpoints",checkpoints,
                "calls",f.jdbc.queryForList("SELECT run_id,call_id,capability_id,status FROM agent_tool_invocation ORDER BY run_id,call_id"),
                "events",f.jdbc.queryForList("SELECT task_id,event_type FROM agent_event_audit ORDER BY id"),
                "approvalClaims",f.jdbc.queryForList("SELECT task_id,approval_version,decision_status FROM agent_workflow_approval_claim"),
                "authBindings",authJdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_execution_binding",Integer.class),
                "submissionGrants",authJdbc.queryForObject("SELECT COUNT(*) FROM auth_studio_listing_submission",Integer.class));
    }
    public void close(){runner.close();graph.close();}
}
