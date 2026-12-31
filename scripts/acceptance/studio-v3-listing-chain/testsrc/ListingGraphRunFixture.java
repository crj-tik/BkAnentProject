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
    final boolean frozenScope=Boolean.getBoolean("bkListingGraph.scope");
    final java.util.concurrent.ConcurrentMap<String,List<List<String>>> modelOfferings=new java.util.concurrent.ConcurrentHashMap<>();
    final A2aExecutionService genericExecution=mock(A2aExecutionService.class);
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
        if(frozenScope){
            // 只注册产品原目录有限的 listing.read 映射，broker 本来就持签名权限；不调用、不新增业务权限。
            policy.setBaselineCapabilities(Set.of("a2a:listing-agent"));
            var card=new com.bkanent.common.agent.AgentCard("listing-agent","房源","现有房源只读", "1.0", List.of(),List.of("listing"),
                    false,true,"/a2a",List.of("application/json"),List.of("application/json"));
            when(agents.listDescriptors()).thenReturn(List.of(new com.bkanent.agent.registry.RegisteredAgentDescriptor("listing-agent",
                    "http://127.0.0.1:1","/.well-known/agent.json","/a2a",com.bkanent.agent.registry.AgentRuntimeType.ALIBABA_A2A,
                    com.bkanent.agent.registry.AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        }
        var catalog=new SupervisorCapabilityCatalog(agents,mcp,permissions,genericExecution,local,f.mapper);
        var skills=mock(SkillRegistry.class);
        var model=mock(SupervisorModelTurn.class);
        // 受控模型只提议一次真实工具调用，不执行回调、不制造业务结果。
        AtomicBoolean selected=new AtomicBoolean(false);
        when(model.call(anyList(),anyList())).thenAnswer(i->{
            List<ToolCallback> tools=i.getArgument(1);
            if(frozenScope){
                // 模型观察真实工具定义，但仅提出原澄清控制或答复，绝不实际尝试未获冻授权的域调用。
                var active=AgentAuthorizationScope.current();active.requireRunAssociation();String r=active.session().context().runId();
                var offeredNames=tools.stream().map(t->t.getToolDefinition().name()).sorted().toList();
                modelOfferings.computeIfAbsent(r,ignored->new java.util.concurrent.CopyOnWriteArrayList<>()).add(offeredNames);
                return AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("legacy-scope-clarify","function","request_input",
                        "{\"question\":\"请明确需要核对什么？\",\"missingFields\":[\"业务目标\"]}"))).build();
            }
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
        graph.bindStudioV3ExecutableScope(new StudioV3RunScope(f.db,f.json));
        graph.bindStudioManagementRead(new StudioManagedListingGoalSource(f.db,f.json,NativeListingMain.adapter));
        graph.setAuthorizationConsumer(verifier);graph.setRagCredentials(NativeListingMain.lease);graph.setRagPolicy(transport);
        runner=new SupervisorToolLoopRunner(graph,runs.store,props,new ApprovalResumeClaimStore(sessions.getMapper(AgentWorkflowApprovalClaimMapper.class),f.mapper));
        runner.setExecutionBinding(runs.coordinator);runner.setRagCredentials(NativeListingMain.lease);
        queries=new SupervisorWorkflowQueryService(new DbGraphCheckpointStore(checkpoint,f.mapper),runs.memory,permissions,f.mapper);
        doAnswer(i->queries.findWorkflow(i.getArgument(0,String.class),i.getArgument(1,String.class))).when(f.queries).findWorkflow(anyString(),anyString());
        doAnswer(i->queries.findWorkflow(i.getArgument(0,String.class))).when(f.queries).findWorkflow(anyString());
        f.workspaces.setRunAdmission(runner,runs.ownership,runs.governance,runs.coordinator);
        // 旧测试替身查询通过真实原运行账回读；CONTINUE 不能使用新的用户消息请求ID代替原 Run。
        doAnswer(i->runs.store.originalRequest(i.getArgument(0,String.class))).when(f.orchestration).originalRequest(anyString());
        doAnswer(i->{
            SupervisorTaskRequest req=i.getArgument(0);var entry=AgentAuthorizationScope.current();entry.requireRunAssociation();
            String id=entry.session().context().runId();
            String effective=req.continueRunId()==null?req.requestId():req.continueRunId();
            if(!id.equals(effective)||!req.sessionId().equals(entry.session().context().sessionId()))throw new IllegalStateException("运行身份未绑定");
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
        @Bean StudioController originalStudioController(StudioIdentity identity){
            var g=NativeListingMain.graph;
            // 浏览器通过真实原 Work、消息、工件和待办读取；无工件时返回原空页。
            var artifacts=new StudioArtifactsService(g.f.db,g.f.json,g.queries,g.f.workspaces,null);
            var registry=mock(AgentRegistry.class);
            var card=new com.bkanent.common.agent.AgentCard("listing-agent","listing","实际原房源模块","1.0.0",List.of(),List.of("listing"),true,true,"http://listing-master-service/a2a",List.of("text"),List.of("text"));
            when(registry.listDescriptors()).thenReturn(List.of(new com.bkanent.agent.registry.RegisteredAgentDescriptor("listing-agent","http://listing-master-service","/.well-known/agent.json","/a2a",
                com.bkanent.agent.registry.AgentRuntimeType.ALIBABA_A2A,com.bkanent.agent.registry.AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
            return new StudioController(identity,g.f.workspaces,artifacts,new StudioCapabilityService(registry),null);
        }
        @Bean @RequestScope AgentController actualAgentController(HttpServletRequest request){
            var g=NativeListingMain.graph;
            return new AgentController(null,null,null,null,null,null,null,null,null,null,
                new SupervisorWorkflowService(g.runner),g.queries,null,null,null,null,g.events,g.permissions,g.runs.governance,null,
                new AgentPrincipalContext(request,NativeListingMain.account,NativeListingMain.policy),g.runs.ownership);
        }
    }
    static final class FrozenScopeMode implements org.springframework.context.annotation.Condition {
        public boolean matches(org.springframework.context.annotation.ConditionContext c,org.springframework.core.type.AnnotatedTypeMetadata m){return Boolean.getBoolean("bkListingGraph.scope");}
    }
    Map<String,Object> witness(){
        var checkpoints=f.jdbc.query("SELECT task_id,workflow_status,checkpoint_version,snapshot_json FROM agent_workflow_checkpoint ORDER BY task_id,checkpoint_version",(r,n)->{
            var out=new LinkedHashMap<String,Object>();
            out.put("taskId",r.getString(1));out.put("status",r.getString(2));out.put("version",r.getInt(3));
            try{var v=f.mapper.readTree(r.getString(4));out.put("node",v.path("nodeId").asText());out.put("next",v.path("nextNodeId").asText());}catch(Exception failure){throw new IllegalStateException("检查点不可解析",failure);}return out;
        });
        // 证据只含受控业务引用、状态和计数，不放签名、审批摘要、私有模型内容。
        var authJdbc=(org.springframework.jdbc.core.JdbcTemplate)org.springframework.test.util.ReflectionTestUtils.getField(NativeListingMain.gateway.auth,"jdbc");
        var evidence=new LinkedHashMap<String,Object>(Map.of("checkpoints",checkpoints,
                "calls",f.jdbc.queryForList("SELECT run_id,call_id,capability_id,status FROM agent_tool_invocation ORDER BY run_id,call_id"),
                "events",f.jdbc.queryForList("SELECT task_id,event_type FROM agent_event_audit ORDER BY id"),
                "approvalClaims",f.jdbc.queryForList("SELECT task_id,approval_version,decision_status FROM agent_workflow_approval_claim"),
                "authBindings",authJdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_execution_binding",Integer.class),
                "submissionGrants",authJdbc.queryForObject("SELECT COUNT(*) FROM auth_studio_listing_submission",Integer.class)));
        if(frozenScope){
            // 无域调用不是模型自报。Mockito 实际执行入口未被使用，原调用账和域计数另有断言。
            verifyNoInteractions(genericExecution);
            evidence.put("genericA2aInvocations",0);
            evidence.put("modelOfferings",modelOfferings);
            evidence.put("scopeRows",f.jdbc.queryForList("SELECT owner_id,work_id,request_id,kind,status FROM studio_command WHERE kind='V3_RUN_SCOPE' ORDER BY work_id,request_id"));
            evidence.put("runAssociations",f.jdbc.queryForList("SELECT work_id,run_id,request_id FROM studio_run ORDER BY work_id,created_at_ms"));
            var policies=new ArrayList<Map<String,Object>>();
            var admissionChecks=new ArrayList<Map<String,Object>>();
            var scopedWorks=new HashSet<>(f.jdbc.queryForList("SELECT work_id FROM studio_command WHERE kind='V3_RUN_SCOPE'",String.class));
            for(String id:f.jdbc.queryForList("SELECT run_id FROM agent_orchestration_run ORDER BY run_id",String.class)){
                var original=runs.store.originalRequest(id);
                com.alibaba.cloud.ai.graph.state.StateSnapshot snapshot=org.springframework.test.util.ReflectionTestUtils.invokeMethod(runner,"snapshot",id);
                if(snapshot==null)continue;
                var state=graph.stateOf(snapshot.state());var current=state.request;
                var a=new LinkedHashMap<String,Object>(original.context());var b=new LinkedHashMap<String,Object>(current.context());a.remove("userId");b.remove("userId");
                var fields=new TreeSet<String>(a.keySet());fields.addAll(b.keySet());var diffs=new ArrayList<Map<String,String>>();
                for(String k:fields)if(!Objects.equals(a.get(k),b.get(k)))diffs.add(Map.of("field",k,"persistedType",a.get(k)==null?"null":a.get(k).getClass().getSimpleName(),
                        "checkpointType",b.get(k)==null?"null":b.get(k).getClass().getSimpleName()));
                // 只报告结构/类型与规范 JSON 同异，绝不输出用户上下文内容。
                policies.add(Map.of("runId",id,"canonicalEqual",runs.store.canonical(runs.store.json(a)).equals(runs.store.canonical(runs.store.json(b))),
                        "mapEqual",a.equals(b),"differentFields",diffs));
                if(scopedWorks.contains(a.get("workId"))&&"WAITING_USER_INPUT".equals(state.status)){
                    // 对同本人、原真实 Run 的只读 admission 做字段/缺省/策略差异验证；不绑定新权限、不提交、不执行任何业务。
                    var context=new LinkedHashMap<>(original.context());
                    runner.assertRequestIdentity(admissionProbe(original,id,context,original.allowMcp()));
                    var otherVersion=new LinkedHashMap<>(context);otherVersion.put("contextRevision",f.json.number(context.get("contextRevision"))+1);
                    var otherWork=new LinkedHashMap<>(context);otherWork.put("workId","different-isolated-work");
                    deniedPolicy(()->runner.assertRequestIdentity(admissionProbe(original,id,otherVersion,original.allowMcp())));
                    deniedPolicy(()->runner.assertRequestIdentity(admissionProbe(original,id,otherWork,original.allowMcp())));
                    deniedPolicy(()->runner.assertRequestIdentity(admissionProbe(original,id,Map.of(),original.allowMcp())));
                    deniedPolicy(()->runner.assertRequestIdentity(admissionProbe(original,id,context,!state.allowMcp)));
                    admissionChecks.add(Map.of("runId",id,"exactOriginal",true,"deniedChangedVersion",true,"deniedChangedWork",true,
                        "deniedEmptyContext",true,"deniedChangedPolicy",true));
                }
            }
            evidence.put("originalPolicyShapes",policies);
            evidence.put("admissionChecks",admissionChecks);
        }
        return evidence;
    }
    private static SupervisorTaskRequest admissionProbe(SupervisorTaskRequest original,String run,Map<String,Object> context,Boolean mcp){
        return new SupervisorTaskRequest(original.sessionId(),original.userId(),"scope-read-only-admission-test",original.traceId(),
                "只检查原条件相等性",context,original.channel(),original.stream(),original.skill(),run,mcp);
    }
    private static void deniedPolicy(Runnable check){
        try{check.run();}catch(IllegalArgumentException denied){
            if("CONTINUATION_POLICY_CHANGED".equals(denied.getMessage()))return;
            throw denied;
        }
        throw new AssertionError("不同原运行政策不得通过只读准入核对");
    }
    public void close(){runner.close();graph.close();}
}
