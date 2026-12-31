package com.bkanent.agent.studio;

import com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerHandlerAutoConfiguration;
import com.alibaba.cloud.ai.a2a.core.route.JsonRpcA2aRouterProvider;
import com.alibaba.cloud.ai.a2a.core.server.JsonRpcA2aRequestHandler;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.bkanent.agent.authorization.*;
import com.bkanent.agent.client.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.graph.node.PersistArtifactsNode;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.agent.registry.*;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.agent.service.*;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.agent.workflow.SupervisorWorkflowState;
import com.bkanent.auth.authorization.SalesReportAuthFixture;
import com.bkanent.common.a2a.*;
import com.bkanent.common.agent.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.common.marketing.StudioMarketingGeneration;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.skill.core.*;
import com.bkanent.listing.a2a.ListingSnapshotWorkflowHttpTest.PairProbe;
import com.bkanent.marketing.a2a.MarketingOfficialA2aAgent;
import com.bkanent.marketing.config.MarketingAgentProperties;
import com.bkanent.marketing.draft.MarketingDraftWorkflowHandler;
import com.bkanent.marketing.draft.MarketingDraftWorkflowTest.StudioProbe;
import com.bkanent.marketing.tool.MarketingTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static com.bkanent.common.marketing.StudioMarketingGeneration.OPERATION;

import com.bkanent.agent.controller.AgentController;
import com.bkanent.agent.graph.official.*;
import com.bkanent.agent.mapper.*;
import com.bkanent.agent.mcp.AgentMcpClient;
import com.bkanent.agent.memory.SupervisorMemoryLifecycle;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.security.AgentPrincipalContext;
import com.bkanent.agent.workflow.DbGraphCheckpointStore;
import com.bkanent.agent.workflow.RemoteTaskArtifactStore;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.nio.file.*;
import static com.bkanent.agent.studio.StudioMarketingGenerationActual.*;

/** 独立纯生成真图验收：真实原授权、原/消息工作、既有审批Gate、原Callback、签名SDK与Memory。 */
public final class StudioMarketingGenerationGraphActual {
    private static Path repo(){return Path.of(System.getProperty("maven.multiModuleProjectDirectory","..")).toAbsolutePath();}
    private static final String CALLBACK="/agent/supervisor/approvals/callback";
    private static void graphTables(StudioV3IngressFixture f)throws Exception{
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.FileSystemResource(repo().resolve("sql/migrations/20261004_supervisor_orchestration.sql"))).execute(f.ds);
        f.jdbc.execute("ALTER TABLE agent_orchestration_run ADD COLUMN cancel_requested INTEGER NOT NULL DEFAULT 0");
        f.jdbc.execute("ALTER TABLE agent_tool_invocation ADD COLUMN execution_metadata_json LONGTEXT");
        f.jdbc.execute("ALTER TABLE agent_tool_invocation ADD COLUMN authorization_stop_json LONGTEXT");
        String bootstrap=Files.readString(repo().resolve("sql/migrations/20261013_mysql_init_bootstrap.sql"));
        for(String name:List.of("agent_workflow_checkpoint","agent_workflow_approval_claim","agent_event_audit")){
            int start=bootstrap.indexOf("CREATE TABLE IF NOT EXISTS "+name+" ("),end=bootstrap.indexOf(") ENGINE=",start);
            if(start<0||end<0)throw new IllegalStateException("缺少原表 "+name);
            f.jdbc.execute(bootstrap.substring(start,end+1));
        }
        f.jdbc.execute("ALTER TABLE agent_workflow_approval_claim ADD COLUMN approval_subject_hash CHAR(64) NULL");
        f.jdbc.execute("ALTER TABLE agent_workflow_approval_claim ADD COLUMN approval_decision_hash CHAR(64) NULL");
    }
    private record Ingress(AgentAuthorizationScope.Entry entry,AutoCloseable signed,AutoCloseable token,String bearer,AgentAuthorizationConsumer consumer) implements AutoCloseable {
        public void close()throws Exception {try{token.close();}finally{try{signed.close();}finally{consumer.releaseIngress(entry);}}}
        @Override public String toString(){return "Ingress[REDACTED]";}
    }
    private static Ingress ingress(SalesReportAuthFixture auth,KeyPair gateway,long actor,String method,String path,byte[] body,
            AgentAuthorizationConsumer consumer,AgentRagCredentialLeaseStore lease)throws Exception{
        long now=CLOCK.instant().getEpochSecond();String token=auth.token(actor),policy="c".repeat(64);
        var b=new RequestBinding("gateway","agent-service",method,path,path,List.of(),UUID.randomUUID().toString(),null,null,
            AuthzCanonicalHash.bodyHash(body),policy,nonce(),now,now+25);
        var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,b.requestId(),
            AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),now,now+25,AuthzContract.ALGORITHM,"sales32-gateway",null),gateway.getPrivate());
        var response=auth.provider.resolveRequestAuthorization(token,b,proof);
        var entry=consumer.verify(response,b,token,method,path,null,body);var signed=AgentAuthorizationScope.open(entry);
        return new Ingress(entry,signed,lease.openVerifiedAuthorization(token,entry),token,consumer);
    }
    private static MockHttpServletRequest identityRequest(Ingress in){
        var req=new MockHttpServletRequest();req.addHeader("Authorization","Bearer "+in.bearer());
        req.setAttribute(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,in.entry());req.setAttribute(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,in.entry().response());
        req.setAttribute(AgentAuthorizationScope.BINDING_ATTRIBUTE,in.entry().binding());return req;
    }
    private static void noBusiness(StudioMarketingDraftDomainIT f,StudioProbe marketing){
        assertEquals(0,marketing.revisions());assertEquals(0,marketing.approvals());assertEquals(0,marketing.applications());assertEquals(0,marketing.deliveries());
        assertEquals(0L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_draft_command",Long.class));
    }
    private static void graphAcceptance(StudioMarketingDraftDomainIT f,String cid,SalesReportAuthFixture auth,KeyPair gateway,KeyPair caller,String encoded,
            AgentRagConsumerProperties transport,StudioManagedListingAdapter managed,StudioMarketingGenerationAdmission admission,AgentRegistry registry,
            StudioProbe marketing,AtomicInteger calls,MarketingTools oldTools,long version)throws Exception{
        f.f.mapper.findAndRegisterModules();graphTables(f.f);
        var config=new MybatisConfiguration();config.setMapUnderscoreToCamelCase(true);
        var factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(f.f.ds);factory.setConfiguration(config);
        var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();global.setMetaObjectHandler(new AgentMetaObjectHandler());factory.setGlobalConfig(global);
        var mapperFactory=factory.getObject();config.addMapper(AgentWorkflowCheckpointMapper.class);config.addMapper(AgentWorkflowApprovalClaimMapper.class);config.addMapper(AgentEventAuditMapper.class);
        var mapperSession=new SqlSessionTemplate(mapperFactory);var checkpoint=mapperSession.getMapper(AgentWorkflowCheckpointMapper.class);
        var actualCheckpoint=new DbGraphCheckpointStore(checkpoint,f.f.mapper);var store=new OrchestrationStore(f.f.jdbc,f.f.mapper);
        var props=new AgentAuthorizationProperties(){@Override public PrivateKey signingKey(){return caller.getPrivate();}};
        props.setEnabled(true);props.setKeyId("review-scoped-agent");props.setAuthorityPublicKeys(Map.of("sales32-auth",encoded));
        transport.setVersionedAuthorizationRequired(true);var beans=new DefaultListableBeanFactory();
        var identity=auth.identity();beans.registerSingleton("authIdentity",identity);beans.registerSingleton("authExecution",auth.provider);
        var monitor=new AuthorizationVersionMonitor(users->Map.of(),props.authorityKeys(),CLOCK);
        // 测试没有外部Redis，真实Auth最新入口签证仍需在原有效期内完成；空head绝不续期。
        var verifier=new AgentAuthorizationConsumer(props,new AuthorizationCache(16,1024*1024,Duration.ofMinutes(2),4),monitor,CLOCK,auth.provider);
        beans.registerSingleton("verifiedAuthConsumer",verifier);
        var lease=new AgentRagCredentialLeaseStore(transport,beans.getBeanProvider(com.bkanent.common.rpc.AuthPermissionRpcService.class));
        var binding=new AgentExecutionBindingCoordinator(props,beans.getBeanProvider(AuthAuthorizationRpcService.class),beans.getBeanProvider(AgentAuthorizationConsumer.class),store,CLOCK,caller.getPrivate());
        var realMemory=StudioMarketingMemoryArtifactFixture.open(f.f.ds,f.f.mapper);
        when(f.memory.createArtifact(any())).thenAnswer(i->realMemory.create(i.getArgument(0)));
        when(f.memory.listArtifactsByTask(anyString(),anyString())).thenAnswer(i->realMemory.listByTaskId(i.getArgument(0),i.getArgument(1)));
        when(f.memory.findTaskArtifact(anyString(),anyString(),anyString())).thenAnswer(i->Optional.ofNullable(realMemory.getByArtifactId(i.getArgument(2),i.getArgument(0),i.getArgument(1))));
        var sessions=new java.util.concurrent.ConcurrentHashMap<String,SessionMemoryResponse>();
        when(f.memory.getSessionMemory(anyString())).thenAnswer(i->Optional.ofNullable(sessions.get(i.getArgument(0,String.class))));
        doAnswer(i->{SessionMemoryUpsertRequest req=i.getArgument(0);sessions.putIfAbsent(req.sessionId(),new SessionMemoryResponse(req.sessionId(),req.userId(),Map.of(),null,null,1));return null;}).when(f.memory).upsertSessionMemory(any());
        var ownership=new SupervisorSessionOwnershipService(f.memory);
        var governance=mock(SupervisorGovernanceService.class);when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
        var eventBus=new com.bkanent.agent.stream.InMemorySessionEventBus();
        var audit=new com.bkanent.agent.stream.SessionEventAuditService(new DistributedAgentProperties(),mapperSession.getMapper(AgentEventAuditMapper.class),f.f.mapper);
        var events=new com.bkanent.agent.stream.InMemorySessionStreamService(new com.bkanent.agent.stream.LocalSessionEventBus(eventBus),eventBus,audit);
        var permissions=new AgentPermissionService(identity,mock(PermissionAuditService.class));permissions.setAuthorizationProperties(props);
        var actualQueries=new SupervisorWorkflowQueryService(actualCheckpoint,f.memory,permissions,f.f.mapper);
        // 手工组合与生产 Spring 注入相同的真实窄读取守卫；不能用旧查询夹具绕过最新原工件现权/房源复核。
        beans.registerSingleton("studioMarketingGenerationAdmission",admission);
        var readGuard=new StudioMarketingGenerationReadGuard(f.f.db,f.f.json,
                beans.getBeanProvider(StudioMarketingGenerationAdmission.class),actualCheckpoint,f.memory);
        ReflectionTestUtils.setField(actualQueries,"marketingGenerationGuard",readGuard);
        ReflectionTestUtils.setField(f.f.conversations,"marketingGenerationGuard",readGuard);
        doAnswer(i->actualQueries.findWorkflow(i.getArgument(0,String.class),i.getArgument(1,String.class))).when(f.f.queries).findWorkflow(anyString(),anyString());
        doAnswer(i->actualQueries.findWorkflow(i.getArgument(0,String.class))).when(f.f.queries).findWorkflow(anyString());
        doAnswer(i->store.originalRequest(i.getArgument(0,String.class))).when(f.f.orchestration).originalRequest(anyString());
        var client=new OfficialA2aAgentClient(new OfficialA2aResponseNormalizer(f.f.mapper),lease,null,props);client.setStudioMarketingGeneration(admission);
        var service=new A2aExecutionService(client,events,permissions,new DistributedAgentProperties());service.setCredentials(lease);
        var artifacts=new StudioArtifactsService(f.f.db,f.f.json,actualQueries,f.f.workspaces,f.listing);
        ReflectionTestUtils.setField(artifacts,"marketingGenerationGuard",readGuard);
        var execution=new StudioMarketingGenerationExecution(admission,f.f.db,f.f.json,f.f.mapper,registry,service,actualQueries,f.memory,artifacts);
        var forbiddenGeneric=mock(A2aExecutionService.class);var genericMcp=mock(AgentMcpClient.class);var local=mock(ToolCallbackProvider.class);when(local.getToolCallbacks()).thenReturn(new ToolCallback[0]);
        var catalog=new SupervisorCapabilityCatalog(registry,genericMcp,permissions,forbiddenGeneric,local,f.f.mapper);
        var proposed=new AtomicInteger();var supervisorModel=mock(SupervisorModelTurn.class);
        when(supervisorModel.call(anyList(),anyList())).thenAnswer(i->{
            List<ToolCallback> definitions=i.getArgument(1);var names=definitions.stream().map(t->t.getToolDefinition().name()).toList();
            assertTrue(names.contains("generateSelectedMarketingDraft"));assertTrue(names.stream().allMatch(n->Set.of("generateSelectedMarketingDraft","request_input").contains(n)),names.toString());
            if(proposed.getAndIncrement()==0)return AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("pure-mkg-graph-call","function","generateSelectedMarketingDraft","{}"))).build();
            return new AssistantMessage("仅核实本次真实生成工件。");
        });
        var memory=mock(SupervisorMemoryLifecycle.class);doAnswer(i->{ToolLoopState s=i.getArgument(0);s.memoryMode="V2";s.memoryDeliveryAccepted=true;s.memoryStatus="LOADED";return null;}).when(memory).prepare(any());
        when(memory.applies(any())).thenReturn(true);when(memory.beforeModel(any(),anyString())).thenAnswer(i->((ToolLoopState)i.getArgument(0)).messages.stream().map(StoredModelMessage::message).toList());
        boolean safety=Boolean.getBoolean("bk.v3.explicitSafety");
        var defaults=new SupervisorOrchestrationProperties();
        if(safety)defaults.setApprovalCapabilities(Set.of("a2a:marketing-agent"));
        var graph=new SupervisorToolLoopGraph(catalog,supervisorModel,mock(SkillRegistry.class),store,f.f.mapper,defaults,events,new OfficialSupervisorGraphSchema(),new DatabaseCheckpointSaverFactory(checkpoint,f.f.mapper));
        graph.setMemory(memory);graph.setRagPolicy(transport);graph.setRagCredentials(lease);graph.setAuthorizationProperties(props);graph.setAuthorizationConsumer(verifier);
        graph.bindStudioV3ExecutableScope(new StudioV3RunScope(f.f.db,f.f.json));graph.bindStudioMarketingGeneration(execution);
        graph.setArtifacts(new PersistArtifactsNode(new RemoteTaskArtifactStore(f.memory),events));
        var runner=new SupervisorToolLoopRunner(graph,store,defaults,new ApprovalResumeClaimStore(mapperSession.getMapper(AgentWorkflowApprovalClaimMapper.class),f.f.mapper));
        runner.setExecutionBinding(binding);runner.setRagCredentials(lease);
        try {
            f.f.workspaces.setRunAdmission(runner,ownership,governance,binding);
            var scheduled=new java.util.concurrent.atomic.AtomicReference<SupervisorTaskRequest>();
            doAnswer(i->{SupervisorTaskRequest request=i.getArgument(0);var e=AgentAuthorizationScope.current();e.requireRunAssociation();
                assertEquals(request.requestId(),e.session().context().runId());assertEquals(store.executionHash(request),e.executionBinding().executionHash());
                assertTrue(scheduled.compareAndSet(null,request));lease.capture(request.requestId(),request.userId());
                return new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse(request.sessionId(),request.requestId(),"graph-async", "ACCEPTED",request.traceId());
            }).when(f.f.workflows).submitWorkflow(any()); // 只控制实际调度交接，原Graph不替身。
            f.f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"MARKETING_DRAFT_GENERATE\"}");
            var originalIngress=new StudioConversationIngress(f.f.db,f.f.json,f.f.conversations,f.f.workspaces,new StudioConversationIntentGraph(f.f.model,f.f.mapper),List.of(managed));originalIngress.bindMarketingGeneration(execution);
            String path="/agent/studio/v3/conversations/"+cid+"/messages";
            byte[] body=f.f.mapper.writeValueAsBytes(Map.of("requestId","graph-generation", "content",INSTRUCTION,"businessRefs",List.of(Map.of("type","LISTING","id",f.selectedListing,"version",version))));
            Map<String,Object> receipt;
            try(var scope=ingress(auth,gateway,123,"POST",path,body,verifier,lease)){
                var request=identityRequest(scope);var principal=new AgentPrincipalContext(request,identity,props);
                var mvc=MockMvcBuilders.standaloneSetup(new StudioConversationCommandController(new StudioIdentity(principal,identity,request),originalIngress)).setControllerAdvice(new StudioExceptionHandler(),new StudioV3AuthorizationAdvice()).build();
                var admitted=mvc.perform(post(path).header("Authorization","Bearer "+scope.bearer()).contentType(MediaType.APPLICATION_JSON).content(body)
                    .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,scope.entry()).requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,scope.entry().response())
                    .requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,scope.entry().binding())).andReturn().getResponse();
                assertEquals(200,admitted.getStatus(),admitted.getContentAsString());receipt=f.f.json.object(f.f.json.read(admitted.getContentAsString()).get("data"));
            }
            var original=scheduled.get();assertNotNull(original);String run=original.requestId(),session=original.sessionId(),work=receipt.get("workId").toString();
            assertEquals(run,receipt.get("runId"));assertEquals("NEW_WORK",receipt.get("intent"));
            assertEquals(Boolean.TRUE,original.context().get("requireApproval")); // 原 V2 默认字段保留
            SupervisorTaskResponse waiting;
            try(var bound=lease.openLease(run,OWNER)){waiting=runner.execute(original);}
            if(safety){
            assertEquals("WAITING_USER_APPROVAL",waiting.status(),waiting.toString());assertEquals(0,calls.get());assertEquals(0L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM task_artifact_memory",Long.class));noBusiness(f,marketing);
            var checkpointWaiting=actualCheckpoint.load(run).orElseThrow();var pending=checkpointWaiting.pendingApproval();assertNotNull(pending);
            assertEquals("WAITING_USER_APPROVAL",checkpointWaiting.workflowStatus().name());assertEquals(1,proposed.get());
            assertEquals(1L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_invocation WHERE run_id=? AND status='PENDING'",Long.class,run));
            assertEquals(0L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_command WHERE kind='V3_MARKETING_GENERATION_CALL'",Long.class));
            System.out.println("V3_GENERATION_REAL_GRAPH_WAITING_APPROVAL: no SDK call, no artifact or business write");
            var decision=new ApprovalCallbackRequest(pending.approvalId(),run,session,ApprovalStatus.APPROVED,OWNER,"本次仅生成文案",original.traceId(),pending.subjectVersion());
            byte[] approvalBody=f.f.mapper.writeValueAsBytes(decision);
            for(int i=0;i<2;i++){
                try(var signed=ingress(auth,gateway,123,"POST",CALLBACK,approvalBody,verifier,lease)){
                    var request=identityRequest(signed);var principal=new AgentPrincipalContext(request,identity,props);
                    var controller=new AgentController(null,null,null,null,null,null,null,null,null,null,new SupervisorWorkflowService(runner),actualQueries,
                        null,null,null,null,events,permissions,governance,null,principal,ownership);
                    var mvc=MockMvcBuilders.standaloneSetup(controller).build();
                    var response=mvc.perform(post(CALLBACK).header("Authorization","Bearer "+signed.bearer()).contentType(MediaType.APPLICATION_JSON).content(approvalBody)
                        .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,signed.entry()).requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,signed.entry().response())
                        .requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,signed.entry().binding())).andReturn().getResponse();
                    assertEquals(200,response.getStatus(),response.getContentAsString());var result=f.f.mapper.readTree(response.getContentAsByteArray());
                    assertTrue(result.path("success").asBoolean(),result.toString());assertEquals("COMPLETED",result.at("/data/status").asText(),result.toString());
                }
                assertEquals(1,calls.get());noBusiness(f,marketing);
            }
            var completed=actualCheckpoint.load(run).orElseThrow();assertEquals("COMPLETED",completed.workflowStatus().name());
            assertNotNull(completed.latestApprovalDecision());assertEquals(ApprovalStatus.APPROVED,completed.latestApprovalDecision().status());
            assertEquals(pending.approvalId(),completed.latestApprovalDecision().approvalId());assertEquals(OWNER,completed.latestApprovalDecision().reviewerId());
            assertEquals(1L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_workflow_approval_claim WHERE task_id=? AND approval_id=? AND decision_status='COMPLETED'",Long.class,run,pending.approvalId()));
            }else{
                assertEquals("COMPLETED",waiting.status(),waiting.toString());assertEquals(1,calls.get());
                var completed=actualCheckpoint.load(run).orElseThrow();assertNull(completed.latestApprovalDecision());assertNull(completed.pendingApproval());
                assertEquals(0L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_workflow_approval_claim WHERE task_id=?",Long.class,run));
                System.out.println("V3_GENERATION_REAL_GRAPH_NO_DEFAULT_APPROVAL: one real SDK call, no approval claim");
            }
            assertEquals(1L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_invocation WHERE run_id=? AND capability_id='a2a:marketing-agent' AND status='COMPLETED'",Long.class,run));
            assertEquals(1L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM task_artifact_memory WHERE task_id=? AND session_id=? AND artifact_type='copy_draft' AND version_no=1",Long.class,run,session));
            var primary=realMemory.listByTaskId(run,session).stream().filter(a->"copy_draft".equals(a.meta().artifactType())).findFirst().orElseThrow();
            try(var read=ingress(auth,gateway,123,"GET","/agent/studio/v3/conversations/"+cid+"/events",new byte[0],verifier,lease)){
                assertEquals(BODY,actualQueries.savedMarketingCopy(OWNER,session,run,primary.meta().artifactId(),1).orElseThrow());
                assertTrue(actualQueries.savedMarketingCopy("124",session,run,primary.meta().artifactId(),1).isEmpty());
                var scope=execution.list(OWNER,cid,work,run);var item=(Map<?,?>)((List<?>)scope.get("items")).get(0);
                assertEquals(item,execution.detail(OWNER,cid,work,run,item.get("seriesId").toString(),1,item.get("revisionId").toString()));
                var notices=new StudioConversationEvents(f.f.db,f.f.json,f.f.conversations,actualQueries,List.of(execution)).read(OWNER,cid,null,20);
                var items=f.f.json.objects(notices.get("items"));assertEquals(1,items.size());assertEquals("WORK_RESULT",items.get(0).get("kind"));assertEquals("SUCCEEDED",items.get(0).get("status"));
                assertEquals(work,items.get(0).get("workId"));assertEquals(run,items.get(0).get("runId"));
            }
            verifyNoInteractions(oldTools,forbiddenGeneric);noBusiness(f,marketing);
            System.out.println("V3_GENERATION_REAL_GRAPH_"+(safety?"EXPLICIT_SAFETY_APPROVED_ONCE":"DIRECT_WITHOUT_DEFAULT_APPROVAL")+": real SDK/Memory, original WORK_RESULT, 0 draft approval application delivery");
        }finally{runner.close();graph.close();}
    }
    public static void main(String[] args)throws Exception{
        var gen=KeyPairGenerator.getInstance("Ed25519");var gateway=gen.generateKeyPair();var caller=gen.generateKeyPair();
        var auth=new SalesReportAuthFixture(gateway,gen.generateKeyPair(),gen.generateKeyPair(),caller,gen.generateKeyPair(),
            List.of(new SalesReportAuthFixture.Actor(123,41L,50,881,1881,java.util.stream.Stream.concat(plus(OPERATION).stream(),java.util.stream.Stream.of("listing.read.all")).toList()),
                    new SalesReportAuthFixture.Actor(124,42L,50,881,1881,plus(WRITE))));
        var allowed=new HashSet<>(BASE);allowed.add(OPERATION);allowed.add(WRITE);allowed.add("listing.read.all");auth.allowOriginalAgentIngress(allowed);
        var f=new StudioMarketingDraftDomainIT();String cid=f.conversation("pure-generation-graph");
        try(var listing=new PairProbe(auth.authority,caller,"listing-source-fixture","listing-source-session");var marketing=new StudioProbe()){
            f.listingProbe=listing;listing.prepareLegacyStudio();
            assertEquals("AVAILABLE",listing.exchange(f.listingRequest("listing-source-fixture"),"listing.read").at("/payload/status").asText());
            var keyProps=(A2aAuthorizationProperties)ReflectionTestUtils.getField(listing,"keys");
            String encoded=ServiceIdentityCrypto.encodePublicKey(auth.authority.getPublic());
            keyProps.setAuthorityPublicKeys(Map.of("fixture-auth",encoded,"sales32-auth",encoded));
            when(f.listing.readCurrent(eq(OWNER),anyList())).thenAnswer(c->f.current(c.getArgument(1)));
            long version=f.rowVersion();
            var actualFixture=ReflectionTestUtils.getField(listing,"fixture");
            var db=(com.bkanent.listing.service.ListingMybatisH2Fixture)ReflectionTestUtils.getField(actualFixture,"db");
            // 同一真实行、原 MyBatis mapper；改用非本人在售 22 检验全读角色也绝不能生成。
            db.jdbc.update("UPDATE listing_info SET owner_user_id=124,broker_id=42 WHERE id=22");
            var actualSources=(com.bkanent.listing.source.ListingBusinessSourceService)ReflectionTestUtils.getField(actualFixture,"pairBusinessSource");
            var listingCfg=new com.bkanent.listing.config.ListingAuthorizationProperties();listingCfg.setEnabled(true);listingCfg.setAuthorityPublicKeys(Map.of("sales32-auth",encoded));
            var listingTransport=new com.bkanent.listing.config.ListingRagProperties();
            var agentTransport=new AgentRagConsumerProperties();agentTransport.setKeyId("studio-marketing-actual");agentTransport.setSigningSecret(nonce()+nonce());
            var trusted=new com.bkanent.listing.config.ListingRagProperties.TrustedCaller();trusted.setCallerService("agent-service");trusted.setSecret(agentTransport.getSigningSecret());
            listingTransport.setTrustedCallers(Map.of(agentTransport.getKeyId(),trusted));
            var beans=new org.springframework.beans.factory.support.StaticListableBeanFactory();
            var identity=new com.bkanent.listing.rag.ListingRagIdentity(listingTransport,beans.getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
            var manager=new com.bkanent.listing.service.impl.ListingManagementServiceImpl(db.newDomainService(),null,null,null,null,identity,null,null,null,null,null,null,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.jdbc.getDataSource()),null);
            var managedProvider=new com.bkanent.listing.rpc.StudioManagedListingRead(manager,listingTransport,listingCfg);
            ReflectionTestUtils.setField(managedProvider,"generationSources",actualSources);
            var rpc=new com.bkanent.listing.rpc.ListingBusinessSourceRpcServiceImpl(identity,listingCfg,actualSources,null,f.f.mapper);
            ReflectionTestUtils.setField(rpc,"managedListingRead",managedProvider);beans.addBean("listingBusiness",rpc);
            var managed=new StudioManagedListingAdapter(agentTransport,beans.getBeanProvider(com.bkanent.common.rpc.ListingBusinessSourceRpcService.class));
            var admission=new StudioMarketingGenerationAdmission(f.f.db,f.f.json,f.f.mapper,managed);
            var model=mock(ChatModel.class);var calls=new AtomicInteger();
            var skills=new SkillRegistry(new SkillFileLoader(),"");
            when(model.call(any(Prompt.class))).thenAnswer(c->{
                Prompt p=c.getArgument(0);String all=p.getInstructions().stream().map(x->x.getText()).collect(java.util.stream.Collectors.joining("\n"));
                assertTrue(all.contains(skills.getByName("marketing-draft").systemPrompt()));
                assertTrue(all.contains("XIAOHONGSHU"));
                assertFalse(all.contains("fixture-private-address"));
                calls.incrementAndGet();
                return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"contentType\":\"copy_draft\",\"listingId\":\"21\",\"platform\":\"XIAOHONGSHU\",\"draftText\":\""+BODY+"\"}"))));
            });
            var memoryHook=mock(A2aMemoryAgentHook.class);when(memoryHook.getHookPositions()).thenReturn(new HookPosition[0]);
            var hookFactory=mock(A2aMemoryHookFactory.class);when(hookFactory.create("marketing-content-service","marketing","marketing-agent",model)).thenReturn(memoryHook);
            var tools=mock(MarketingTools.class);
            new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(LiveSkillAgentCardAutoConfiguration.class,A2aServerHandlerAutoConfiguration.class))
                .withUserConfiguration(MarketingOfficialA2aAgent.class)
                .withBean(ObjectMapper.class,()->f.f.mapper).withBean(ChatModel.class,()->model)
                .withBean(MarketingAgentProperties.class,MarketingAgentProperties::new).withBean(MarketingTools.class,()->tools)
                .withBean(MarketingDraftWorkflowHandler.class,marketing::handler).withBean(SkillRegistry.class,()->skills)
                .withBean(A2aMemoryHookFactory.class,()->hookFactory).withBean(A2aTaskAuthorizationStore.class,()->new JdbcA2aTaskAuthorizationStore(marketing.jdbc()))
                .withPropertyValues("spring.application.name=marketing-content-service","server.address=127.0.0.1","server.port=8080",
                    "marketing.studio.v3.generation-enabled=true","agent.a2a.authorization.enabled=true",
                    "agent.a2a.authorization.authority-public-keys[sales32-auth]="+encoded,
                    "agent.a2a.authorization.trusted-caller-public-keys[review-scoped-agent]="+ServiceIdentityCrypto.encodePublicKey(caller.getPublic()))
                .run(ctx->{
                    assertNull(ctx.getStartupFailure());
                    var executor=ctx.getBean(A2aContextExecutorProvider.class).getA2aServerExecutor();
                    var mvc=MockMvcBuilders.routerFunctions(new JsonRpcA2aRouterProvider().getRouter(ctx.getBean(JsonRpcA2aRequestHandler.class))).build();
                    var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
                    String base="http://127.0.0.1:"+server.getAddress().getPort();
                    server.createContext("/",exchange->{
                        try {
                            String path=exchange.getRequestURI().getPath();
                            if(path.endsWith("/.well-known/agent.json")){
                                var card=f.f.mapper.valueToTree(ctx.getBean(io.a2a.spec.AgentCard.class));
                                ((com.fasterxml.jackson.databind.node.ObjectNode)card).put("url",base+"/a2a");
                                byte[] response=f.f.mapper.writeValueAsBytes(card);
                                exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,response.length);
                                exchange.getResponseBody().write(response);return;
                            }
                            var req=post("/a2a").contentType(MediaType.APPLICATION_JSON).content(exchange.getRequestBody().readAllBytes());
                            exchange.getRequestHeaders().forEach((k,v)->req.header(k,v.toArray()));
                            var response=mvc.perform(req).andReturn().getResponse();
                            byte[] body=response.getContentAsByteArray();exchange.getResponseHeaders().set("Content-Type","application/json");
                            exchange.sendResponseHeaders(response.getStatus(),body.length);exchange.getResponseBody().write(body);
                        }catch(Exception e){e.printStackTrace();exchange.sendResponseHeaders(500,-1);}finally{exchange.close();}
                    });
                    server.start();
                    try{
                        var card=new OfficialAgentCardDiscoveryClient(null).fetchAgentCard(base,"/.well-known/agent.json").orElseThrow();
                        var descriptor=new RegisteredAgentDescriptor("marketing-agent",base,"/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.DISCOVERED_CARD,card,Map.of());
                        var registry=mock(AgentRegistry.class);when(registry.getByAgentId("marketing-agent")).thenReturn(Optional.of(descriptor));when(registry.listDescriptors()).thenReturn(List.of(descriptor));
                        graphAcceptance(f,cid,auth,gateway,caller,encoded,agentTransport,managed,admission,registry,marketing,calls,tools,version);
                    }finally{server.stop(0);executor.shutdown();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));}
                });
        }
    }
}
