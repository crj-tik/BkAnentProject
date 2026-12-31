package com.bkanent.agent.studio;

import com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerHandlerAutoConfiguration;
import com.alibaba.cloud.ai.a2a.core.route.JsonRpcA2aRouterProvider;
import com.alibaba.cloud.ai.a2a.core.server.JsonRpcA2aRequestHandler;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.bkanent.agent.authorization.*;
import com.bkanent.agent.client.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.graph.node.PersistArtifactsNode;
import com.bkanent.agent.model.distributed.*;

import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.agent.registry.*;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.agent.service.*;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.agent.workflow.SupervisorWorkflowState;

import com.bkanent.common.a2a.*;
import com.bkanent.common.agent.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.common.marketing.StudioMarketingGeneration;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.skill.core.*;

import com.bkanent.marketing.a2a.MarketingOfficialA2aAgent;
import com.bkanent.marketing.config.MarketingAgentProperties;
import com.bkanent.marketing.draft.MarketingDraftWorkflowHandler;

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



import com.bkanent.auth.authorization.StudioListingAuthFixture;
import com.bkanent.common.authz.StudioScopedAction.Action;
import com.bkanent.common.rpc.*;
import com.bkanent.interview.service.StudioOwnerTradeRealFixture;
import com.bkanent.marketing.draft.StudioIndependentTextProviderTest;
import com.bkanent.listing.rag.StudioBookingOriginalChain;
import com.bkanent.agent.memory.MemoryStoreClient;
import static com.bkanent.agent.studio.StudioConversationEvents.*;
/** 同源隔离真实 Auth 原目录、短票、/messages、原图、原域数据库与事件回读。仅模型与调度传输受控。 */
public final class StudioScopedGraphActual {
    private static final Clock CLOCK=Clock.systemUTC();
    private static Path repo(){return Path.of(System.getProperty("maven.multiModuleProjectDirectory")).toAbsolutePath();}
    private static String nonce(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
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

    public static final class Suite implements AutoCloseable{
        final StudioV3IngressFixture f=new StudioV3IngressFixture();
        final KeyPair issuer,gateway,caller;final StudioListingAuthFixture auth;final AgentAuthorizationProperties keys;final AuthPermissionRpcService identity;
        final AgentAuthorizationConsumer verifier;final AgentRagCredentialLeaseStore lease;final OrchestrationStore store;
        final AgentExecutionBindingCoordinator binding;final DefaultListableBeanFactory beans=new DefaultListableBeanFactory();
        final SupervisorWorkflowQueryService queries;final SupervisorSessionOwnershipService ownership;final SupervisorGovernanceService governance;
        final SupervisorToolLoopGraph graph;final SupervisorToolLoopRunner runner;final AgentRagConsumerProperties rag=new AgentRagConsumerProperties();final DbGraphCheckpointStore checkpoint;
        final AtomicInteger selected=new AtomicInteger();final java.util.concurrent.atomic.AtomicReference<SupervisorTaskRequest> scheduled=new java.util.concurrent.atomic.AtomicReference<>();
        final AgentPermissionService permissions;final String cid;final com.bkanent.agent.stream.InMemorySessionStreamService events;
        Suite(long company,long org,long business,boolean safety,boolean department)throws Exception{
            var gen=KeyPairGenerator.getInstance("Ed25519");issuer=gen.generateKeyPair();gateway=gen.generateKeyPair();caller=gen.generateKeyPair();
            var allowed=new TreeSet<>(List.of("agent.workflow.read","agent.workflow.artifact.read","listing.read","agent.chat.use","customer.read","listing.viewing.appointment.read.own","interview.read","interview.session.read.own","marketing.draft.review.own","customer.inquiry.read.own","customer.temporary-buyer.read.own"));
            for(var a:Action.values())allowed.addAll(a.permissions());
            auth=new StudioListingAuthFixture(issuer,"k-auth",gateway,"k-gateway",caller,"k-agent",123,41,org,business,company,allowed);
            auth.enableScopedActionWithDaySource(123,company,org,business);auth.allowScopedBrowserOriginals();
            if(department)auth.addScopedDepartment(123,company,87);
            identity=auth.identity();keys=new AgentAuthorizationProperties(){@Override public PrivateKey signingKey(){return caller.getPrivate();}};
            keys.setEnabled(true);keys.setKeyId("k-agent");keys.setAuthorityPublicKeys(Map.of("k-auth",ServiceIdentityCrypto.encodePublicKey(issuer.getPublic())));
            f.mapper.findAndRegisterModules();graphTables(f);store=new OrchestrationStore(f.jdbc,f.mapper);
            var conf=new MybatisConfiguration();conf.setMapUnderscoreToCamelCase(true);
            var factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(f.ds);factory.setConfiguration(conf);
            var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();global.setMetaObjectHandler(new AgentMetaObjectHandler());factory.setGlobalConfig(global);
            var mf=factory.getObject();conf.addMapper(AgentWorkflowCheckpointMapper.class);conf.addMapper(AgentWorkflowApprovalClaimMapper.class);conf.addMapper(AgentEventAuditMapper.class);
            var ms=new SqlSessionTemplate(mf);var cm=ms.getMapper(AgentWorkflowCheckpointMapper.class);checkpoint=new DbGraphCheckpointStore(cm,f.mapper);
            var monitor=new AuthorizationVersionMonitor(users->Map.of(),keys.authorityKeys(),CLOCK);
            verifier=new AgentAuthorizationConsumer(keys,new AuthorizationCache(16,1024*1024,Duration.ofMinutes(2),4),monitor,CLOCK,auth.provider);
            beans.registerSingleton("authIdentity",identity);beans.registerSingleton("authExecution",auth.provider);beans.registerSingleton("authVerifier",verifier);
            rag.setVersionedAuthorizationRequired(true);lease=new AgentRagCredentialLeaseStore(rag,beans.getBeanProvider(AuthPermissionRpcService.class));
            binding=new AgentExecutionBindingCoordinator(keys,beans.getBeanProvider(AuthAuthorizationRpcService.class),beans.getBeanProvider(AgentAuthorizationConsumer.class),store,CLOCK,caller.getPrivate());
            var memoryRpc=mock(MemoryStoreClient.class);var sessions=new java.util.concurrent.ConcurrentHashMap<String,SessionMemoryResponse>();
            when(memoryRpc.getSessionMemory(anyString())).thenAnswer(i->Optional.ofNullable(sessions.get(i.getArgument(0,String.class))));
            doAnswer(i->{SessionMemoryUpsertRequest req=i.getArgument(0);sessions.putIfAbsent(req.sessionId(),new SessionMemoryResponse(req.sessionId(),req.userId(),Map.of(),null,null,1));return null;}).when(memoryRpc).upsertSessionMemory(any());
            ownership=new SupervisorSessionOwnershipService(memoryRpc);governance=mock(SupervisorGovernanceService.class);when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
            var bus=new com.bkanent.agent.stream.InMemorySessionEventBus();
            events=new com.bkanent.agent.stream.InMemorySessionStreamService(new com.bkanent.agent.stream.LocalSessionEventBus(bus),bus,new com.bkanent.agent.stream.SessionEventAuditService(new DistributedAgentProperties(),ms.getMapper(AgentEventAuditMapper.class),f.mapper));
            permissions=new AgentPermissionService(identity,mock(PermissionAuditService.class));permissions.setAuthorizationProperties(keys);
            queries=new SupervisorWorkflowQueryService(checkpoint,memoryRpc,permissions,f.mapper);
            doAnswer(i->queries.findWorkflow(i.getArgument(0,String.class),i.getArgument(1,String.class))).when(f.queries).findWorkflow(anyString(),anyString());
            doAnswer(i->queries.findWorkflow(i.getArgument(0,String.class))).when(f.queries).findWorkflow(anyString());
            doAnswer(i->store.originalRequest(i.getArgument(0,String.class))).when(f.orchestration).originalRequest(anyString());
            var registry=mock(AgentRegistry.class);var local=mock(ToolCallbackProvider.class);when(local.getToolCallbacks()).thenReturn(new ToolCallback[0]);
            var catalog=new SupervisorCapabilityCatalog(registry,mock(AgentMcpClient.class),permissions,mock(A2aExecutionService.class),local,f.mapper);
            var model=mock(SupervisorModelTurn.class);
            when(model.call(anyList(),anyList())).thenAnswer(i->{
                List<ToolCallback> definitions=i.getArgument(1);var names=definitions.stream().map(t->t.getToolDefinition().name()).toList();
                var active=names.stream().filter(n->n.startsWith("studioScoped_")).toList();assertEquals(1,active.size(),names.toString());
                assertTrue(names.stream().allMatch(n->n.equals(active.get(0))||n.equals("request_input")),names.toString());
                if(selected.getAndIncrement()==0)return AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("scoped-"+UUID.randomUUID(),"function",active.get(0),"{}"))).build();
                return new AssistantMessage("办理以原事实为准");
            });
            var memory=mock(SupervisorMemoryLifecycle.class);doAnswer(i->{ToolLoopState s=i.getArgument(0);s.memoryMode="V2";s.memoryDeliveryAccepted=true;s.memoryStatus="LOADED";return null;}).when(memory).prepare(any());
            when(memory.applies(any())).thenReturn(true);when(memory.beforeModel(any(),anyString())).thenAnswer(i->((ToolLoopState)i.getArgument(0)).messages.stream().map(StoredModelMessage::message).toList());
            var defaults=new SupervisorOrchestrationProperties();if(safety)defaults.setApprovalCapabilities(Set.of("a2a:interview-agent","a2a:customer-agent","a2a:listing-agent","a2a:marketing-agent"));
            graph=new SupervisorToolLoopGraph(catalog,model,mock(SkillRegistry.class),store,f.mapper,defaults,events,new OfficialSupervisorGraphSchema(),new DatabaseCheckpointSaverFactory(cm,f.mapper));
            graph.setMemory(memory);graph.setRagPolicy(rag);graph.setRagCredentials(lease);graph.setAuthorizationProperties(keys);graph.setAuthorizationConsumer(verifier);
            graph.bindStudioV3ExecutableScope(new StudioV3RunScope(f.db,f.json));runner=new SupervisorToolLoopRunner(graph,store,defaults,new ApprovalResumeClaimStore(ms.getMapper(AgentWorkflowApprovalClaimMapper.class),f.mapper));
            runner.setExecutionBinding(binding);runner.setRagCredentials(lease);f.workspaces.setRunAdmission(runner,ownership,governance,binding);
            doAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);var e=AgentAuthorizationScope.current();e.requireRunAssociation();
                assertTrue(scheduled.compareAndSet(null,req));lease.capture(req.requestId(),req.userId());
                return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),req.requestId(),"scope-async-"+req.requestId(),"ACCEPTED",req.traceId());
            }).when(f.workflows).submitWorkflow(any());
            cid=f.conversations.create("123",Map.of("requestId","scoped-conversation","title","隔离受限办理")).get("conversationId").toString();
        }
        record Scope(AgentAuthorizationScope.Entry entry,AutoCloseable signed,AutoCloseable token,AgentAuthorizationConsumer verifier) implements AutoCloseable{
            public void close()throws Exception{try{token.close();}finally{try{signed.close();}finally{verifier.releaseIngress(entry);}}}
        }
        Scope open(String method,String path,byte[] body)throws Exception{return openAs(method,path,body,auth.token());}
        Scope openAs(String method,String path,byte[] body,String token)throws Exception{
            long now=CLOCK.instant().getEpochSecond();
            var rb=new RequestBinding("gateway","agent-service",method,path,path,List.of(),UUID.randomUUID().toString(),null,null,AuthzCanonicalHash.bodyHash(body),"c".repeat(64),nonce(),now,now+30);
            var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,rb.requestId(),AuthzCanonicalHash.resolveRequestHash(token,rb),rb.nonce(),now,now+30,AuthzContract.ALGORITHM,"k-gateway",null),gateway.getPrivate());
            var reply=auth.provider.resolveRequestAuthorization(token,rb,proof);var e=verifier.verify(reply,rb,token,method,path,null,body);
            var signed=AgentAuthorizationScope.open(e);return new Scope(e,signed,lease.openVerifiedAuthorization(token,e),verifier);
        }
        MockHttpServletRequest identityRequest(Scope in){
            var r=new MockHttpServletRequest();r.addHeader("Authorization","Bearer "+auth.token());r.setAttribute(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,in.entry());r.setAttribute(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,in.entry().response());r.setAttribute(AgentAuthorizationScope.BINDING_ATTRIBUTE,in.entry().binding());return r;
        }
        Map<String,Object> send(StudioConversationIngress ingress,String path,byte[] body)throws Exception{
            try(var in=open("POST",path,body)){
                var req=identityRequest(in);var principal=new AgentPrincipalContext(req,identity,keys);
                var mvc=MockMvcBuilders.standaloneSetup(new StudioConversationCommandController(new StudioIdentity(principal,identity,req),ingress)).setControllerAdvice(new StudioExceptionHandler(),new StudioV3AuthorizationAdvice()).build();
                var resp=mvc.perform(post(path).header("Authorization","Bearer "+auth.token()).contentType(MediaType.APPLICATION_JSON).content(body)
                    .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,in.entry()).requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,in.entry().response()).requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,in.entry().binding())).andReturn().getResponse();
                assertEquals(200,resp.getStatus(),resp.getContentAsString());return f.json.object(f.json.read(resp.getContentAsString()).get("data"));
            }
        }
        private com.fasterxml.jackson.databind.JsonNode callback(ApprovalCallbackRequest decision,String token)throws Exception{
            var response=callback(f.mapper.writeValueAsBytes(decision),token);
            assertTrue(response.getStatus()<500,"原批准入口未处理请求");return f.mapper.readTree(response.getContentAsByteArray());
        }
        org.springframework.mock.web.MockHttpServletResponse callback(byte[] body,String token)throws Exception{
            String cb="/agent/supervisor/approvals/callback";try(var in=openAs("POST",cb,body,token)){
                var req=identityRequest(in);req.removeHeader("Authorization");req.addHeader("Authorization","Bearer "+token);
                var principal=new AgentPrincipalContext(req,identity,keys);
                var controller=new AgentController(null,null,null,null,null,null,null,null,null,null,new SupervisorWorkflowService(runner),queries,null,null,null,null,events,permissions,governance,null,principal,ownership);
                var rr=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new StudioExceptionHandler(),new StudioV3AuthorizationAdvice()).build().perform(post(cb)
                    .header("Authorization","Bearer "+token).contentType(MediaType.APPLICATION_JSON).content(body)
                    .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,in.entry()).requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,in.entry().response())
                    .requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,in.entry().binding())).andReturn().getResponse();
                return rr;
            }
        }
        Outcome run(StudioScopedActionAdapter adapter,List<StudioConversationIngress.RefAdapter> refs,String goal,String instruction,List<Map<String,Object>> selection,boolean safety)throws Exception{
            var execution=new StudioScopedActionExecution(f.db,f.json,f.mapper,new StudioScopedActionTransport(store,keys,beans.getBeanProvider(AuthAuthorizationRpcService.class)),List.of(adapter));
            graph.bindStudioScopedActions(execution);
            var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),refs);ingress.bindScopedActions(execution);
            f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\""+goal+"\"}");
            selected.set(0);scheduled.set(null);String path="/agent/studio/v3/conversations/"+cid+"/messages",requestId="scoped-"+UUID.randomUUID();
            byte[] body=f.mapper.writeValueAsBytes(Map.of("requestId",requestId,"content",instruction,"businessRefs",selection));
            var receipt=send(ingress,path,body);assertEquals("NEW_WORK",receipt.get("intent"));assertEquals(receipt,send(ingress,path,body));
            var original=scheduled.get();assertNotNull(original);String run=original.requestId(),work=receipt.get("workId").toString(),session=original.sessionId();
            assertEquals(run,receipt.get("runId"));SupervisorTaskResponse response;try(var bound=lease.openLease(run,"123")){response=runner.execute(original);}
            if(safety){
                assertEquals("WAITING_USER_APPROVAL",response.status(),response.toString());
                assertEquals(0L,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_command WHERE work_id=? AND kind='V3_SCOPED_ACTION' AND status='COMPLETED'",Long.class,work));
                var pending=checkpoint.load(run).orElseThrow().pendingApproval();assertNotNull(pending);
                var decision=new ApprovalCallbackRequest(pending.approvalId(),run,session,ApprovalStatus.APPROVED,"123","合成显式风险确认",original.traceId(),pending.subjectVersion());
                int prior=auth.scopedWrites();
                var wrongVersion=new ApprovalCallbackRequest(pending.approvalId(),run,session,ApprovalStatus.APPROVED,"123","合成显式风险确认",original.traceId(),pending.subjectVersion()+1);
                var wrongApproval=new ApprovalCallbackRequest(UUID.randomUUID().toString(),run,session,ApprovalStatus.APPROVED,"123","合成显式风险确认",original.traceId(),pending.subjectVersion());
                for(var wrong:List.of(wrongVersion,wrongApproval)){
                    var rejected=callback(wrong,auth.token());
                    assertNotEquals("COMPLETED",rejected.at("/data/status").asText(),rejected.toString());
                    assertEquals(prior,auth.scopedWrites());
                    assertEquals(pending.approvalId(),checkpoint.load(run).orElseThrow().pendingApproval().approvalId());
                }
                if(goal.equals("SELLER_INTERVIEW_ELIGIBILITY")){
                    String other=auth.addScopedReviewer(456,51,Set.of("agent.workflow.read","agent.chat.use","interview.read","interview.initiate"));
                    var wrongActor=new ApprovalCallbackRequest(pending.approvalId(),run,session,ApprovalStatus.APPROVED,"456","合成显式风险确认",original.traceId(),pending.subjectVersion());
                    var deniedOther=callback(wrongActor,other);assertNotEquals("COMPLETED",deniedOther.at("/data/status").asText());
                    assertEquals(prior,auth.scopedWrites());assertEquals(pending.approvalId(),checkpoint.load(run).orElseThrow().pendingApproval().approvalId());
                }
                if(Boolean.getBoolean("bk.v3.revokeSafety")&&goal.equals("SELLER_INTERVIEW_START")){
                    auth.revokeScopedPermission("interview.initiate");
                    var denied=callback(decision,auth.token());
                    assertNotEquals("COMPLETED",denied.at("/data/status").asText(),denied.toString());assertEquals(prior,auth.scopedWrites());
                    assertEquals(0L,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_command WHERE work_id=? AND kind='V3_SCOPED_ACTION' AND status='COMPLETED'",Long.class,work));
                    System.out.println("SCOPED_GRAPH_"+goal+"_EXPLICIT_APPROVAL_REVOKED_NO_WRITE PASS");return null;
                }
                var accepted=callback(decision,auth.token());
                assertEquals("COMPLETED",accepted.at("/data/status").asText(),accepted.toString());
                assertEquals(prior+1,auth.scopedWrites());
                var replay=callback(decision,auth.token());
                assertEquals("COMPLETED",replay.at("/data/status").asText(),replay.toString());
                assertEquals(prior+1,auth.scopedWrites());
                assertNotNull(checkpoint.load(run).orElseThrow().latestApprovalDecision());
            }else{
                assertEquals("COMPLETED",response.status(),response.toString());assertNull(checkpoint.load(run).orElseThrow().latestApprovalDecision());
                assertEquals(0L,f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_workflow_approval_claim WHERE task_id=?",Long.class,run));
            }
            try(var read=open("GET","/agent/studio/v3/conversations/"+cid+"/events",new byte[0])){
                var source=execution.read("123",new Run(work,run,session));assertEquals(1,source.size());assertEquals(1,source.get(0).outcomes().size());
                var out=source.get(0).outcomes().get(0);assertEquals("SUCCEEDED",out.status());
                var event=new StudioConversationEvents(f.db,f.json,f.conversations,queries,List.of(execution)).read("123",cid,null,20);
                assertTrue(f.json.objects(event.get("items")).stream().anyMatch(row->work.equals(row.get("workId"))&&run.equals(row.get("runId"))&&"WORK_RESULT".equals(row.get("kind"))&&"SUCCEEDED".equals(row.get("status"))));
                System.out.println("SCOPED_GRAPH_"+goal+"_"+(safety?"EXPLICIT_APPROVAL":"DIRECT")+" PASS");return out;
            }
        }
        public void close(){runner.close();graph.close();}
    }
    public static void main(String[] args)throws Exception{
        switch(args[0]){
            case "viewing" -> {
                boolean safety=Boolean.getBoolean("bk.v3.explicitSafety");
                try(var suite=new Suite(100,900,1900,safety,false);var domain=StudioBookingOriginalChain.open(repo(),Map.of("k-auth",ServiceIdentityCrypto.encodePublicKey(suite.issuer.getPublic())))){
                    var adapter=StudioBookingAgentFixture.adapter(domain,suite.f.db,suite.f.json);long planned=Instant.now().plusSeconds(3600).toEpochMilli();
                    var a=suite.run(adapter,List.of(adapter),"VIEWING_BOOKING_CREATE","请按选定时间预约带看",List.of(Map.of("type","VIEWING_BOOKING_TARGET","id","FORMAL:11:39:"+planned,"version",5)),safety);
                    var b=suite.run(adapter,List.of(adapter),"VIEWING_BOOKING_CREATE","请按选定时间预约带看",List.of(Map.of("type","VIEWING_BOOKING_TARGET","id","TEMPORARY:11:"+domain.temporaryRef()+":"+planned,"version",5)),safety);
                    assertNotEquals(a.receiptRef().id(),b.receiptRef().id());
                }
            }
            case "seller" -> {
                boolean safety=Boolean.getBoolean("bk.v3.explicitSafety");var interview=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                try(var suite=new Suite(101,51,151,safety,false);var fixture=StudioOwnerTradeRealFixture.open("k-auth",suite.issuer,"k-agent",suite.caller,"k-interview",interview)){
                    suite.beans.registerSingleton("owner-trade-source",fixture.provider());
                    var a=new StudioOwnerTradeAdapter(suite.keys,suite.beans.getBeanProvider(StudioOwnerTradeRpcService.class),"k-interview",ServiceIdentityCrypto.encodePublicKey(interview.getPublic()));
                    var target=fixture.target();var refs=List.<Map<String,Object>>of(Map.of("type","OWNER_TRADE_SOURCE","id",target.id(),"version",target.version()));
                    suite.run(a,List.of(a),"SELLER_INTERVIEW_ELIGIBILITY","请核验所选已成交卖方访谈资格",refs,safety);
                    assertEquals(0,fixture.counts().get("sessions"));
                    suite.run(a,List.of(a),"SELLER_INTERVIEW_START","请发起所选已成交卖方访谈",refs,safety);
                    assertEquals(Boolean.getBoolean("bk.v3.revokeSafety")?0:1,fixture.counts().get("sessions"));assertEquals(0,fixture.counts().get("invitations"));assertEquals(0,fixture.counts().get("respondLeases"));
                }
            }
            case "signing" -> {
                boolean safety=Boolean.getBoolean("bk.v3.explicitSafety");
                try(var suite=new Suite(100,88,8,safety,false);var fixture=StudioSigningAgentFixture.open(repo(),Map.of("k-auth",ServiceIdentityCrypto.encodePublicKey(suite.issuer.getPublic())))){
                    var refs=fixture.targets();var refsApi=List.<StudioConversationIngress.RefAdapter>of(fixture.listings,fixture.buyers);
                    suite.run(fixture.adapter,refsApi,"SIGNING_PRECHECK","请核验所选房源和买方的签约资格",refs,safety);assertEquals(0,fixture.domain.draftCount());
                    suite.run(fixture.adapter,refsApi,"SIGNING_DRAFT","请为所选房源和买方登记签约草稿",refs,safety);
                    assertEquals(1,fixture.domain.draftCount());assertEquals(0,fixture.domain.primaryCount());assertEquals(0,fixture.domain.registrationCount());
                }
            }
            case "marketing" -> {
                boolean safety=Boolean.getBoolean("bk.v3.explicitSafety");
                try(var suite=new Suite(100,900,1900,safety,true)){
                    String secret=nonce()+nonce(),kid="scoped-marketing";var probe=StudioIndependentTextProviderTest.graphProbe(repo(),suite.keys.authorityKeys(),kid,secret.getBytes(java.nio.charset.StandardCharsets.UTF_8),123,100,87,1);
                    suite.beans.registerSingleton("independent-text",probe.provider());
                    var a=new StudioIndependentTextActionAdapter(suite.beans.getBeanProvider(StudioIndependentTextRpcService.class),kid,secret);
                    var refs=List.<Map<String,Object>>of(Map.of("type","MARKETING_INDEPENDENT_TEXT","id",probe.targetId(),"version",1));
                    var first=suite.run(a,List.of(),"MARKETING_INDEPENDENT_TEXT_SUBMIT","请将这份独立原文送审",refs,safety);
                    assertEquals(0,probe.counts().get("decisions"));assertEquals(0,probe.counts().get("applications"));probe.approve(first.receiptRef().id());probe.enableTarget();
                    suite.run(a,List.of(),"MARKETING_DEPARTMENT_APPLICATION","请为这份已审核原文申请部门发布",refs,safety);
                    assertEquals(1,probe.counts().get("applications"));assertEquals(0,probe.counts().get("enqueues"));
                }
            }
            default -> throw new IllegalArgumentException("unknown isolated suite");
        }
    }
}
