package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.security.*;
import com.bkanent.auth.authorization.SalesReportAuthFixture;
import com.bkanent.auth.authorization.SalesReportAuthFixture.Actor;
import com.bkanent.business.sales.SalesReportModel;
import com.bkanent.business.sales.SalesReportModel.*;
import com.bkanent.business.sales.SalesReportRepository;
import com.bkanent.businessreview.persistence.*;
import com.bkanent.businessreview.domain.*;
import com.bkanent.businessreview.security.*;
import com.bkanent.businessreview.service.*;
import com.bkanent.businessreview.web.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.web.context.request.*;
import java.nio.file.*;
import java.net.URI;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static com.bkanent.businessreview.service.ReviewApplicationService.*;

/** 真实原网关签入、Auth、原工作存储、平台复盘领域及HTTP。仅合成数据，服务传输进程内不伪造身份或月报。 */
public final class ReviewScopedComposedAcceptance {
    static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    static final String BASE="/platform-operations/reviews",AG="/agent/studio/v1/works";
    static final long CO=300, ORG=310, STORE=510, MANAGER=113, MANAGER2=114, OWNER=117, OUTSIDE=119;
    static final String PREPARE="10000000-0000-4000-8000-000000000001",CONFIRM="10000000-0000-4000-8000-000000000002";
    static final boolean V3=Boolean.getBoolean("review.scoped.v3");
    static final Clock CLOCK=Clock.systemUTC();
    static final Path OUTPUT=Path.of(System.getProperty("review.scoped.output","target/review-scoped-composed"));
    static void output(String name,JsonNode value)throws Exception{
        Files.createDirectories(OUTPUT);Files.writeString(OUTPUT.resolve(name+".json"),JSON.writeValueAsString(value));
    }
    // 真RPC构造器序列化逐层往返；本联验不用外部网络、注册中心或目标部署。
    static <T>T wire(T value,Class<T> type){
        try{
            var serializer=new com.bkanent.common.serialize.Fastjson2ConstructorSerialization();
            var buffer=new java.io.ByteArrayOutputStream();
            var out=serializer.serialize(null,buffer);out.writeObject(value);out.flushBuffer();
            return serializer.deserialize(null,new java.io.ByteArrayInputStream(buffer.toByteArray())).readObject(type);
        }catch(Exception failure){throw new IllegalStateException("ISOLATED_RPC_WIRE_CONTRACT",failure);}
    }
    static String nonce(){byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    @SuppressWarnings("unchecked") static <T>T tx(T target,DataSourceTransactionManager tm){
        var pf=new ProxyFactory(target);pf.setProxyTargetClass(true);
        pf.addAdvice(new TransactionInterceptor(tm,new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        return (T)pf.getProxy();
    }
    static final class Http {
        final MockMvc mvc;final SalesReportAuthFixture fx;final KeyPair gateway;final String audience;
        Http(MockMvc mvc,SalesReportAuthFixture fx,KeyPair gateway,String audience){this.mvc=mvc;this.fx=fx;this.gateway=gateway;this.audience=audience;}
        JsonNode call(long actor,String method,String path,Object body,int status)throws Exception{
            byte[] raw=body==null?new byte[0]:JSON.writeValueAsBytes(body);
            var response=raw(actor,fx.token(actor),method,path,raw);
            assertEquals(status,response.getStatus(),response.getContentAsString());var json=JSON.readTree(response.getContentAsByteArray());
            assertEquals(status==200,json.path("success").asBoolean(),json.toString());
            if(status!=200)assertTrue(json.path("data").isNull()||json.path("data").isMissingNode());
            return status==200?json.path("data"):json;
        }
        org.springframework.mock.web.MockHttpServletResponse raw(long actor,String token,String method,String path,byte[] raw)throws Exception{
            var uri=URI.create(path);
            long now=CLOCK.instant().getEpochSecond();String hash=AuthzCanonicalHash.bodyHash(raw);
            var binding=new RequestBinding("gateway",audience,method,uri.getPath(),uri.getPath(),AuthzWireCodec.parseQuery(uri.getRawQuery()),
                    UUID.randomUUID().toString(),null,null,hash,"c".repeat(64),nonce(),now,now+30);
            var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,
                    binding.requestId(),AuthzCanonicalHash.resolveRequestHash(token,binding),binding.nonce(),now,now+30,
                    AuthzContract.ALGORITHM,"sales32-gateway",null),gateway.getPrivate());
            var signed=fx.provider.resolveRequestAuthorization(token,binding,proof);
            var http=request(HttpMethod.valueOf(method),uri).header("Authorization","Bearer "+token)
                    .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(binding))
                    .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(signed));
            if(raw.length>0)http.contentType(MediaType.APPLICATION_JSON).content(raw);
            return mvc.perform(http).andReturn().getResponse();
        }
        JsonNode get(long actor,String path)throws Exception{return call(actor,"GET",path,null,200);}
        JsonNode post(long actor,String path,Object body)throws Exception{return call(actor,"POST",path,body,200);}
    }
    static final class StudioIdentityPerRequest extends StudioIdentity {
        final AuthPermissionRpcService identity;final AgentAuthorizationProperties auth;
        StudioIdentityPerRequest(AuthPermissionRpcService identity,AgentAuthorizationProperties auth){super(null,null,null);this.identity=identity;this.auth=auth;}
        private StudioIdentity currentIdentity(){
            var request=((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest();
            return new StudioIdentity(new AgentPrincipalContext(request,identity,auth),identity,request);
        }
        @Override public String owner(){return currentIdentity().owner();}
        @Override public void requireVersionedEntry(){currentIdentity().requireVersionedEntry();}
        @Override public AuthenticatedPrincipal authenticated(){return currentIdentity().authenticated();}
    }
    static OrchestrationStore orchestration()throws Exception{
        // 复用现行生产编排DDL的原H2适配，实际持久工作而非mock原会话。
        var m=Class.forName("com.bkanent.agent.orchestration.OrchestrationStoreTest").getDeclaredMethod("database",ObjectMapper.class);
        m.setAccessible(true);return (OrchestrationStore)m.invoke(null,JSON);
    }
    static String work(StudioWorkspaceService works,StudioRepository repo,OrchestrationStore original,long owner,String review)throws Exception{
        var w=works.create(Long.toString(owner),Map.of("requestId",UUID.randomUUID().toString(),"goal","合成经营复盘","context",Map.of()));
        String id=w.get("workId").toString(),session=w.get("sessionId").toString(),run=UUID.randomUUID().toString();
        if(owner==MANAGER&&!Files.exists(OUTPUT.resolve("dialogue-work.json")))output("dialogue-work",JSON.valueToTree(w));
        long context=((Number)w.get("contextRevision")).longValue();
        original.register(run,new SupervisorTaskRequest(session,Long.toString(owner),run,run,"对话明确复盘计划",Map.of(
                "workId",id,"contextRevision",context),"studio",true));
        repo.update("INSERT INTO studio_run(work_id,request_id,owner_id,run_id,async_workflow_id,context_revision,input_json,created_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                id,UUID.randomUUID().toString(),Long.toString(owner),run,UUID.randomUUID().toString(),context,"{}",System.currentTimeMillis());
        return id;
    }
    static Map<String,Object> prepare(long version,int diagnosis,String key,long actor){
        var a=new LinkedHashMap<String,Object>();a.put("description","核对合成签约来源");a.put("ownerActorId",actor);
        a.put("dueAt",new java.time.format.DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(
                Instant.now().plusSeconds(7200).truncatedTo(java.time.temporal.ChronoUnit.MINUTES)));
        var m=new LinkedHashMap<String,Object>();m.put("expectedMatterVersion",version);m.put("expectedDiagnosisRevision",diagnosis);
        m.put("expectedContextRevision",1);m.put("requestId",key);m.put("actions",List.of(a));return m;
    }
    static Map<String,Object> confirm(String id,String from,JsonNode plan,boolean approved){
        var m=new LinkedHashMap<String,Object>();m.put("expectedPlanVersion",plan.path("version").asInt());m.put("requestId",id);
        m.put("parameterHash",plan.path("parameterHash").asText());m.put("expectedContextRevision",1);m.put("prepareRequestId",from);
        m.put("approved",approved);return m;
    }
    public static void main(String[] args)throws Exception{
        var k=KeyPairGenerator.getInstance("Ed25519");var gateway=k.generateKeyPair();var sales=k.generateKeyPair();var direct=k.generateKeyPair();var scoped=k.generateKeyPair();var agent=k.generateKeyPair();
        var manager=new ArrayList<>(List.of(CREATE,READ,PLAN_WRITE,PLAN_CONFIRM,OBSERVATION_READ,SalesReportScopeReceipt.STORE,ReviewScopedDelegation.WORK_READ));
        if(V3)manager.add("agent.chat.use");
        var actionRole=List.of(ACTION_READ_OWN,ACTION_FEEDBACK_OWN);
        var fx=new SalesReportAuthFixture(gateway,sales,direct,agent,scoped,List.of(
                new Actor(MANAGER,null,CO,ORG,STORE,manager),new Actor(MANAGER2,null,CO,ORG,STORE,manager),
                new Actor(OWNER,217L,CO,ORG,STORE,actionRole),new Actor(OUTSIDE,null,CO,ORG+1,STORE+1,manager)));
        if(V3)fx.allowOriginalAgentIngress(Set.copyOf(manager));
        var auth=fx.provider;var identity=fx.identity();var keys=Map.of("sales32-auth",fx.authority.getPublic());
        var encoded=Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(fx.authority.getPublic()));
        var ds=new DriverManagerDataSource("jdbc:h2:mem:review-scoped-platform-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var j=new JdbcTemplate(ds);var tm=new DataSourceTransactionManager(ds);
        JdbcReviewRepositoryTest.createTables(j);
        String ddl=Files.readString(Path.of("../sql/migrations/20261228_platform_sales_report_versions.sql"))
                .replaceAll("(?i) CHARACTER SET ascii COLLATE ascii_bin","").replaceAll("(?i) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","");
        for(String sql:ddl.split(";"))if(!sql.isBlank())j.execute(sql);
        var reports=new SalesReportRepository(j,JSON,tm);
        String month="2026-11",scope=SalesReportModel.hash(String.join("|","sales-report-v1",month,"STORE",Long.toString(CO),
                        Long.toString(ORG),Long.toString(ORG),Long.toString(STORE)));
        var reportKey=new SalesReportModel.Key(scope,month,"STORE",CO,ORG,ORG,STORE);
        // 真实当前月报账内的合成事实；不调用或冒充未接入的Listing真实外部数据。
        var report=reports.lock(reportKey,()->reports.publish(reportKey,null,"a".repeat(64),Instant.now(),
                new Calculated(new Metrics(2L,"3000000.00",1L,"123.45","123.45","0.00","123.45"),null,null,List.of(),List.of())));
        var repo=tx(new JdbcReviewRepository(j,JSON),tm);
        var rosters=new ReviewAssigneeAccessClient(auth::checkReviewAssigneeScope,"platform-review-assignees-current",direct.getPrivate(),keys,CLOCK);
        var domain=tx(new ReviewApplicationService(repo,new FormalReviewSource(reports),new VerifiedStoreScopeAdapter(),rosters,new ObservationCalculator(),JSON),tm);
        var props=new BusinessReviewAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(encoded);
        var platform=new Http(MockMvcBuilders.standaloneSetup(new ReviewController(domain)).setControllerAdvice(new ReviewExceptionHandler(),new AuthzRestExceptionHandler())
                .addFilters(new BusinessReviewAuthorizationIngressFilter(props)).build(),fx,gateway,ReviewScopedDelegation.TARGET);
        var matter=platform.post(MANAGER,BASE,Map.of("storeId",STORE,"month",month,"reportId",report.reportId(),"reportVersion",report.version(),"requestId","review-create-isolated"));
        String review=matter.path("reviewId").asText(),path=BASE+"/"+review;
        assertEquals("REAL",matter.path("dataMode").asText());
        assertEquals("NOT_CONNECTED",matter.at("/evidence/0/attributes/directInterviewSource").asText());
        output("workbench-matter",matter);output("workbench-list",platform.get(MANAGER,BASE));
        output("workbench-report",JSON.valueToTree(report));output("workbench-assignees",platform.get(MANAGER,BASE+"/assignees"));
        output("workbench-diagnosis",platform.get(MANAGER,path+"/diagnosis-version"));output("workbench-plans-empty",platform.get(MANAGER,path+"/plans"));
        output("workbench-actions-empty",platform.get(MANAGER,path+"/actions"));
        var studioDb=new DriverManagerDataSource("jdbc:h2:mem:review-scoped-studio-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var sj=new JdbcTemplate(studioDb);
        for(String sql:Files.readString(Path.of("../sql/migrations/20261015_studio_workspace.sql")).split(";"))
            if(!sql.isBlank()&&!sql.stripLeading().startsWith("USE "))sj.execute(sql);
        if(V3)for(String migration:List.of("20261230_studio_v3_conversations.sql","20261230_studio_v3_notices.sql","20261230_studio_v3_ingress.sql","20261230_studio_v3_anchors.sql"))
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.FileSystemResource(Path.of("../sql/migrations/"+migration))).execute(studioDb);
        if(System.getProperty("review.scoped.ready")!=null)
            sj.execute("CREATE TABLE agent_event_audit(id BIGINT AUTO_INCREMENT PRIMARY KEY,event_id VARCHAR(64),session_id VARCHAR(64))");
        var sr=new StudioRepository(sj,new DataSourceTransactionManager(studioDb));var json=new StudioJson(JSON);var original=orchestration();
        var async=org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorAsyncWorkflowService.class);
        var mockQueries=org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorWorkflowQueryService.class);
        org.mockito.Mockito.when(mockQueries.findWorkflow(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.empty());
        var works=new StudioWorkspaceService(sr,json,async,mockQueries,original,null);
        String selectedWork=V3?null:work(works,sr,original,MANAGER,review),otherWork=work(works,sr,original,MANAGER,review),
                outsiderWork=work(works,sr,original,OUTSIDE,review),manager2Work=work(works,sr,original,MANAGER2,review);
        var ap=new AgentAuthorizationProperties(){@Override public PrivateKey signingKey(){return agent.getPrivate();}};
        ap.setEnabled(true);ap.setKeyId("review-scoped-agent");ap.setAuthorityPublicKeys(encoded);
        var consumer=new AgentAuthorizationConsumer(ap,new AuthorizationCache(20,1_000_000,Duration.ofMinutes(5),4),
                new AuthorizationVersionMonitor(users->Map.of(),keys,CLOCK),CLOCK,auth);
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("auth-rpc",auth);beans.registerSingleton("auth-consumer",consumer);beans.registerSingleton("principal-rpc",identity);
        var binding=new AgentExecutionBindingCoordinator(ap,beans.getBeanProvider(AuthAuthorizationRpcService.class),
                beans.getBeanProvider(AgentAuthorizationConsumer.class),original,CLOCK,agent.getPrivate());
        var fail=new AtomicBoolean();var loseReply=new AtomicBoolean();var replayProof=new AtomicBoolean();
        var lastReply=new java.util.concurrent.atomic.AtomicReference<ReviewScopedDelegationRpcService.Reply>();
        var executor=new ScopedReviewDelegationExecutor((a,p)->{if(fail.get())throw new IllegalStateException("ISOLATED_AUTH_UNAVAILABLE");return wire(auth.checkScopedReviewDelegation(wire(a,ReviewScopedDelegation.Admission.class),wire(p,CallerProof.class)),ReviewScopedDelegation.ScopeReceipt.class);},
                keys,Map.of("review-scoped-agent",agent.getPublic()),"review-scoped-platform",scoped.getPrivate(),domain,JSON,CLOCK);
        ReviewScopedDelegationRpcService target=new ReviewScopedDelegationRpcService(){
            public Reply prepare(ReviewScopedDelegation.Admission a,byte[] bytes){
                if(replayProof.getAndSet(false))return lastReply.get();
                var r=wire(executor.prepare(wire(a,ReviewScopedDelegation.Admission.class),wire(bytes,byte[].class)),Reply.class);lastReply.set(r);if(loseReply.getAndSet(false))throw new IllegalStateException("ISOLATED_REPLY_LOST");return r;}
            public Reply confirm(ReviewScopedDelegation.Admission a,byte[] bytes){var r=wire(executor.confirm(wire(a,ReviewScopedDelegation.Admission.class),wire(bytes,byte[].class)),Reply.class);if(loseReply.getAndSet(false))throw new IllegalStateException("ISOLATED_REPLY_LOST");return r;}
        };beans.registerSingleton("target-rpc",target);
        var proxyIdentity=new StudioIdentityPerRequest(identity,ap);
        var config=new AgentRagConsumerProperties();
        var service=new StudioReviewDelegationService(sr,works,json,JSON,original,binding,
                beans.getBeanProvider(ReviewScopedDelegationRpcService.class),ap,true,"review-scoped-platform",ServiceIdentityCrypto.encodePublicKey(scoped.getPublic()));
        var closed=new StudioReviewDelegationService(sr,works,json,JSON,original,binding,beans.getBeanProvider(ReviewScopedDelegationRpcService.class),ap,false,"","");
        var filter=new AgentRagCredentialFilter(new AgentRagCredentialLeaseStore(config,beans.getBeanProvider(AuthPermissionRpcService.class),CLOCK),ap,
                beans.getBeanProvider(AgentAuthorizationConsumer.class),beans.getBeanProvider(AuthAuthorizationRpcService.class),CLOCK);
        var conversations=new StudioConversationService(sr,json);
        var reviewGoal=new StudioReviewGoalSource(sr,json,service);
        var notices=new StudioConversationEvents(sr,json,conversations,mockQueries,List.of(reviewGoal));
        var model=org.mockito.Mockito.mock(com.bkanent.agent.orchestration.SupervisorModelTurn.class);
        var classification=new java.util.concurrent.atomic.AtomicReference<>("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"转原复盘事项\",\"reference\":null,\"goalEvidence\":\"REVIEW_PLAN_CONFIRM\"}");
        org.mockito.Mockito.when(model.call(org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.anyList())).thenAnswer(i->{
            var messages=i.getArgument(0,java.util.List.class);
            assertFalse(messages.toString().contains(review)); // 模型只见类型，不见待核事项编号或组织信息。
            return new org.springframework.ai.chat.messages.AssistantMessage(classification.get());
        });
        var ingress=new StudioConversationIngress(sr,json,conversations,works,new StudioConversationIntentGraph(model,JSON),List.of());
        ingress.bindReviewGoal(reviewGoal);
        var registry=org.mockito.Mockito.mock(com.bkanent.agent.registry.AgentRegistry.class);
        var card=new com.bkanent.common.agent.AgentCard("platform-operations-agent","平台经营","经营复盘能力","1.0.0",List.of(),List.of("platform-operations"),true,true,"http://platform-operations-service/a2a",List.of("text"),List.of("text"));
        org.mockito.Mockito.when(registry.listDescriptors()).thenReturn(List.of(new com.bkanent.agent.registry.RegisteredAgentDescriptor("platform-operations-agent","http://platform-operations-service","/.well-known/agent.json","/a2a",com.bkanent.agent.registry.AgentRuntimeType.ALIBABA_A2A,com.bkanent.agent.registry.AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var artifacts=new StudioArtifactsService(sr,json,mockQueries,works,null);
        var studio=new Http(MockMvcBuilders.standaloneSetup(new StudioReviewDelegationController(proxyIdentity,service),
            new StudioController(proxyIdentity,works,artifacts,new StudioCapabilityService(registry),new StudioCommandService(sr,json,works,artifacts,null)),
            new StudioConversationEventController(proxyIdentity,notices),new StudioConversationCommandController(proxyIdentity,ingress),
            new StudioConversationController(proxyIdentity,conversations)).setControllerAdvice(new StudioExceptionHandler(),new AuthzRestExceptionHandler())
            .addFilters(filter).build(),fx,gateway,ReviewScopedDelegation.AGENT);
        String cid=null;String eventPath=null;
        if(V3){
            // 使用原工作入口真实绑定 Auth/OrchestrationStore；仅替换异步排队与模型分类，不合成业务写入和结果。
            var sessionMemory=new java.util.concurrent.ConcurrentHashMap<String,com.bkanent.common.agent.SessionMemoryResponse>();
            var memory=org.mockito.Mockito.mock(com.bkanent.agent.memory.MemoryStoreClient.class);
            org.mockito.Mockito.when(memory.getSessionMemory(org.mockito.ArgumentMatchers.anyString())).thenAnswer(i->Optional.ofNullable(sessionMemory.get(i.getArgument(0,String.class))));
            org.mockito.Mockito.doAnswer(i->{com.bkanent.common.agent.SessionMemoryUpsertRequest req=i.getArgument(0);sessionMemory.putIfAbsent(req.sessionId(),
                new com.bkanent.common.agent.SessionMemoryResponse(req.sessionId(),req.userId(),Map.of(),null,null,1));return null;
            }).when(memory).upsertSessionMemory(org.mockito.ArgumentMatchers.any());
            var governance=org.mockito.Mockito.mock(com.bkanent.agent.service.SupervisorGovernanceService.class);
            org.mockito.Mockito.when(governance.applyGrayContext(org.mockito.ArgumentMatchers.any())).thenAnswer(i->i.getArgument(0));
            var runner=org.mockito.Mockito.mock(com.bkanent.agent.orchestration.SupervisorToolLoopRunner.class);
            org.mockito.Mockito.doAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);
                AgentAuthorizationScope.current().requireActor(req.userId());return null;
            }).when(runner).assertRequestIdentity(org.mockito.ArgumentMatchers.any());
            works.setRunAdmission(runner,new com.bkanent.agent.service.SupervisorSessionOwnershipService(memory),governance,binding);
            var queued=new java.util.concurrent.ConcurrentHashMap<String,com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowStatusResponse>();
            org.mockito.Mockito.when(async.queryStatus(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString())).thenAnswer(i->queued.get(i.getArgument(0,String.class)));
            org.mockito.Mockito.when(async.submitWorkflow(org.mockito.ArgumentMatchers.any())).thenAnswer(i->{
                SupervisorTaskRequest req=i.getArgument(0);var admitted=AgentAuthorizationScope.current();admitted.requireRunAssociation();
                assertEquals(req.sessionId(),admitted.session().context().sessionId());assertEquals(req.requestId(),admitted.session().context().runId());
                assertEquals(req.requestId(),original.originalRequest(req.requestId()).requestId());
                assertFalse(req.context().toString().contains(review));
                String asyncId=UUID.randomUUID().toString();
                queued.put(asyncId,new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowStatusResponse(req.sessionId(),req.requestId(),asyncId,"ACCEPTED",null,null,req.traceId()));
                return new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse(req.sessionId(),req.requestId(),asyncId,"ACCEPTED",req.traceId());
            });
            String ready=System.getProperty("review.scoped.ready");
            if(ready!=null){ReviewScopedLoopbackGateway.serve(Path.of(ready),studio,platform,review,matter.path("version").asLong(),OWNER,month,STORE);return;}
            cid=studio.post(MANAGER,"/agent/studio/v3/conversations",Map.of("requestId","v3-review-conversation","title","复盘对话")).path("conversationId").asText();
            String msgPath="/agent/studio/v3/conversations/"+cid+"/messages";eventPath="/agent/studio/v3/conversations/"+cid+"/events";
            var explicit=List.of(Map.of("type","REVIEW","id",review,"version",1));
            var denied=studio.post(MANAGER,msgPath,Map.of("requestId","review-negative","content","不要拟定计划","businessRefs",explicit));
            assertEquals("CLARIFY",denied.path("intent").asText());assertTrue(denied.path("workId").isNull());
            var bodySelection=Map.of("requestId","review-select","content","请为选中的经营复盘事项拟定行动计划并由我确认","businessRefs",explicit);
            var accepted=studio.post(MANAGER,msgPath,bodySelection);
            assertEquals("NEW_WORK",accepted.path("intent").asText());selectedWork=accepted.path("workId").asText();
            assertFalse(selectedWork.isBlank());assertEquals(accepted,studio.post(MANAGER,msgPath,bodySelection));
            assertEquals(accepted,studio.get(MANAGER,"/agent/studio/v3/conversations/"+cid+"/receipts/review-select"));
            assertFalse(sr.work(Long.toString(MANAGER),selectedWork,false).get("context_json").toString().contains(review));
            output("v3-ingress-accepted",accepted);
            System.out.println("REVIEW_V3_ACTUAL_CONVERSATION_INGRESS_BOUND_RUN_PRIVATE_SELECTION_OK");
        }
        final String work=selectedWork;
        String pathAgent=AG+"/"+work+"/review-plans/"+review;
        var disabled=new Http(MockMvcBuilders.standaloneSetup(new StudioReviewDelegationController(proxyIdentity,closed)).setControllerAdvice(new StudioExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(filter).build(),fx,gateway,ReviewScopedDelegation.AGENT);
        var opening=studio.get(MANAGER,pathAgent+"/delegation");assertTrue(opening.path("enabled").asBoolean());assertTrue(opening.path("canPrepare").asBoolean());
        assertTrue(opening.path("canConfirm").asBoolean());assertTrue(opening.path("prepared").isNull());assertEquals(1,opening.path("contextRevision").asInt());
        output("dialogue-before",opening);output("dialogue-disabled",disabled.get(MANAGER,pathAgent+"/delegation"));
        if(V3){
            assertEquals(review,studio.get(MANAGER,AG+"/"+work+"/review-selection").path("id").asText());
            String internal="v3.internal.review:"+json.hash(List.of(Long.toString(MANAGER),cid,"review-select"));
            var commands=new StudioCommandService(sr,json,works,null,null);
            assertThrows(StudioException.class,()->commands.receipt(Long.toString(MANAGER),work,internal));
            studio.call(MANAGER,"POST",pathAgent+"/prepare",prepare(1,1,internal,OWNER),400);
            assertTrue(platform.get(MANAGER,path+"/plans").isEmpty());
            studio.call(OUTSIDE,"GET",AG+"/"+work+"/review-selection",null,404);
            assertTrue(studio.get(MANAGER,eventPath).path("items").isEmpty());
            String unrelated=UUID.randomUUID().toString();
            studio.call(MANAGER,"POST",AG+"/"+work+"/review-plans/"+unrelated+"/prepare",prepare(1,1,"changed-selection",OWNER),409);
            studio.call(MANAGER,"POST",pathAgent+"/prepare",prepare(2,1,"changed-version",OWNER),409);
        }
        var body=prepare(1,1,PREPARE,OWNER);
        assertEquals("CAPABILITY_UNAVAILABLE",disabled.call(MANAGER,"POST",pathAgent+"/prepare",body,503).path("code").asText());
        output("dialogue-prepare-command",JSON.valueToTree(body));
        studio.call(MANAGER2,"POST",pathAgent+"/prepare",body,404);
        studio.call(OUTSIDE,"POST",pathAgent+"/prepare",body,404);
        output("dialogue-other-store",studio.call(OUTSIDE,"POST",AG+"/"+outsiderWork+"/review-plans/"+review+"/prepare",body,403));
        studio.call(MANAGER,"POST",pathAgent+"/prepare",prepare(1,1,"invalid-owner",OUTSIDE),403);
        var foreign=new LinkedHashMap<>(body);foreign.put("actorId",OUTSIDE);studio.call(MANAGER,"POST",pathAgent+"/prepare",foreign,400);
        assertTrue(platform.get(MANAGER,path+"/plans").isEmpty());assertTrue(platform.get(MANAGER,path+"/actions").isEmpty());
        fail.set(true);output("dialogue-unavailable",studio.call(MANAGER,"POST",pathAgent+"/prepare",body,503));fail.set(false);
        assertTrue(platform.get(MANAGER,path+"/plans").isEmpty());
        System.out.println("REVIEW_SCOPE11_REAL_HTTP_SIGNATURE_WORK_ACTOR_TARGET_BODY_SINGLE_OPERATION_ROSTER_FAIL_CLOSED_OK");
        // 实际领域先提交但回复丢失，用户明确以原键再次提交，不能产生新计划。
        loseReply.set(true);output("dialogue-prepare-unknown",studio.call(MANAGER,"POST",pathAgent+"/prepare",body,503));
        assertEquals(1,platform.get(MANAGER,path+"/plans").size());assertTrue(platform.get(MANAGER,path+"/actions").isEmpty());
        var prepared=studio.post(MANAGER,pathAgent+"/prepare",body);var plan=prepared.path("plan");
        assertEquals("PENDING",plan.path("status").asText());assertEquals(MANAGER,plan.path("createdByActorId").asLong());
        assertEquals(OWNER,plan.at("/actions/0/ownerActorId").asLong());assertEquals(1,plan.path("version").asInt());
        assertEquals(1,plan.path("sourceRevisions").size());assertTrue(plan.at("/sourceRevisions/0").asText().contains(report.reportId()));
        replayProof.set(true);output("dialogue-old-proof-denied",studio.call(MANAGER,"POST",pathAgent+"/prepare",body,409));
        assertEquals(prepared,studio.post(MANAGER,pathAgent+"/prepare",body));assertEquals(plan,platform.get(MANAGER,path+"/plans").get(0));
        System.out.println("REVIEW_SCOPE11_FRESH_ADMISSION_REPLY_REJECTS_OLD_SIGNED_REPLAY_SAME_KEY_RECOVERS_OK");
        var conflicting=new LinkedHashMap<>(body);conflicting.put("actions",List.of(Map.of("description","另一份内容","ownerActorId",OWNER,
                "dueAt",plan.at("/actions/0/dueAt").asText())));
        studio.call(MANAGER,"POST",pathAgent+"/prepare",conflicting,409);
        output("dialogue-prepared",prepared);output("workbench-pending",platform.get(MANAGER,path+"/plans"));
        output("workbench-pending-matter",platform.get(MANAGER,path));output("workbench-pending-actions",platform.get(MANAGER,path+"/actions"));
        output("workbench-pending-diagnosis",platform.get(MANAGER,path+"/diagnosis-version"));
        output("dialogue-after-prepare",studio.get(MANAGER,pathAgent+"/delegation"));
        var privateReceipt=sr.command(Long.toString(MANAGER),work,PREPARE);assertTrue(StudioReviewDelegationService.privateReceiptKind(privateReceipt.get("kind").toString()));
        String stored=privateReceipt.get("receipt_json").toString();assertFalse(stored.contains("核对合成签约来源"));assertFalse(stored.contains("Bearer"));
        assertTrue(platform.get(MANAGER,path+"/actions").isEmpty());
        System.out.println("REVIEW_SCOPE21_PREPARE_REAL_ORIGINAL_PLAN_PENDING_RECEIPT_REPORT_OWNER_DEADLINE_HASH_RECOVER_SAME_KEY_OK");
        if(V3)assertTrue(studio.get(MANAGER,eventPath).path("items").isEmpty());
        var approval=confirm(CONFIRM,PREPARE,plan,true);
        output("dialogue-confirm-command",JSON.valueToTree(approval));
        output("dialogue-not-approved",studio.call(MANAGER,"POST",pathAgent+"/confirm",confirm("not-approved",PREPARE,plan,false),403));
        studio.call(MANAGER2,"POST",pathAgent+"/confirm",approval,404);
        studio.call(MANAGER,"POST",AG+"/"+otherWork+"/review-plans/"+review+"/confirm",approval,403);
        var wrong=new LinkedHashMap<>(approval);wrong.put("parameterHash","b".repeat(64));
        output("dialogue-version-conflict",studio.call(MANAGER,"POST",pathAgent+"/confirm",wrong,409));
        assertTrue(platform.get(MANAGER,path+"/actions").isEmpty());
        loseReply.set(true);output("dialogue-confirm-unknown",studio.call(MANAGER,"POST",pathAgent+"/confirm",approval,503));
        assertEquals(1,platform.get(MANAGER,path+"/actions").size());
        if(V3)assertTrue(studio.get(MANAGER,eventPath).path("items").isEmpty()); // 实际提交但丢失签名回执，未核实不得报完成。
        var confirmed=studio.post(MANAGER,pathAgent+"/confirm",approval);var receipt=confirmed.path("receipt");
        assertEquals(confirmed,studio.post(MANAGER,pathAgent+"/confirm",approval));assertEquals(CONFIRM,confirmed.path("requestId").asText());
        assertNotEquals(CONFIRM,receipt.path("requestId").asText());assertEquals(MANAGER,receipt.path("confirmedByActorId").asLong());
        assertEquals(plan.path("parameterHash"),receipt.path("parameterHash"));assertEquals(1,receipt.path("actions").size());
        assertEquals("CONFIRMED",platform.get(MANAGER,path+"/plans").get(0).path("status").asText());
        assertEquals(receipt.at("/actions/0/actionId"),platform.get(MANAGER,path+"/actions").get(0).path("actionId"));
        if(V3){
            var event=studio.get(MANAGER,eventPath).path("items").get(0);
            assertNotNull(event);assertEquals("WORK_RESULT",event.path("kind").asText());assertEquals("SUCCEEDED",event.path("status").asText());
            assertEquals("REVIEW_CONFIRMATION",event.at("/objectOutcomes/0/receiptRef/type").asText());
            assertEquals(receipt.path("requestId"),event.at("/objectOutcomes/0/receiptRef/id"));
            assertEquals(work,event.path("workId").asText());assertEquals(1,studio.get(MANAGER,eventPath).path("items").size());
            studio.call(OUTSIDE,"GET",eventPath,null,404);
            output("v3-confirmed-event",event);

            System.out.println("REVIEW_V3_SELECTED_REAL_CONFIRMATION_NO_PREPARE_SUCCESS_OR_CROSS_ACTOR_LEAK_OK");
        }
        output("dialogue-confirmed",confirmed);output("dialogue-after-confirm",studio.get(MANAGER,pathAgent+"/delegation"));
        output("workbench-confirmed-plans",platform.get(MANAGER,path+"/plans"));output("workbench-actions",platform.get(MANAGER,path+"/actions"));
        output("workbench-confirmed-matter",platform.get(MANAGER,path));
        studio.call(MANAGER,"POST",pathAgent+"/confirm",confirm("duplicate-new-key",PREPARE,plan,true),409);
        fx.revoke(MANAGER,PLAN_CONFIRM);
        output("dialogue-revoked",studio.call(MANAGER,"POST",pathAgent+"/confirm",approval,403));
        output("dialogue-revoked-state",studio.get(MANAGER,pathAgent+"/delegation"));
        assertEquals(1,platform.get(MANAGER,path+"/actions").size());
        assertEquals(report, reports.version(reportKey,1));
        // 第二位同店经理由自己原工作准备，实际月报发布新版本后，原待确认计划不能被确认。
        var diag=platform.get(MANAGER2,path+"/diagnosis-version");
        String nextPath=AG+"/"+manager2Work+"/review-plans/"+review;
        var staleBody=prepare(diag.path("matterVersion").asLong(),diag.path("diagnosisRevision").asInt(),"real-stale-plan",OWNER);
        var stalePlan=studio.post(MANAGER2,nextPath+"/prepare",staleBody).path("plan");
        var replacement=reports.lock(reportKey,()->reports.publish(reportKey,null,"b".repeat(64),Instant.now(),
                new Calculated(new Metrics(3L,"3200000.00",1L,"125.45","125.45","0.00","125.45"),null,null,List.of(),List.of())));
        assertEquals(2,replacement.version());
        output("dialogue-source-stale",studio.call(MANAGER2,"POST",nextPath+"/confirm",
                confirm("stale-source-confirm","real-stale-plan",stalePlan,true),409));
        assertEquals(1,platform.get(MANAGER2,path+"/actions").size());
        assertEquals("STALE",platform.get(MANAGER2,path+"/plans").get(0).path("status").asText());
        assertEquals(report,reports.version(reportKey,1));
        System.out.println("REVIEW_SCOPE22_EXPLICIT_SAME_ACTOR_PLAN_HASH_ORIGINAL_RECEIPT_LOST_REPLY_REPLAY_REVOKE_NO_DUPLICATE_OK");
        if(V3){
            fx.revoke(MANAGER,READ);assertTrue(studio.get(MANAGER,eventPath).path("items").isEmpty());
        }
        assertFalse(ScopedReviewExecutionScope.active());assertNull(AgentAuthorizationScope.current());
        System.out.println("REVIEW_SCOPE31_ISOLATED_SHARED_WORKBENCH_DIALOGUE_DOMAIN_REAL_AUTH_AND_STUDIO_OK");
    }
}
