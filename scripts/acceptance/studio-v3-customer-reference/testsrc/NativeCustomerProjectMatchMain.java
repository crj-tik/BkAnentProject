package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.config.*;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.security.*;
import com.bkanent.agent.service.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.a2a.CustomerMatchRecordService;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.controller.*;
import com.bkanent.customer.security.CustomerAuthorizationIngressFilter;
import com.bkanent.customer.service.CustomerBuyerProjectRelationService;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.startup.Tomcat;
import org.springframework.ai.chat.messages.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.*;
import org.springframework.web.context.annotation.RequestScope;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.mockito.Mockito.*;

/** 原 Customer SDK 测试用同一 H2 关系、候选调用和记录库驱动真实 V3 浏览器回环。 */
public final class NativeCustomerProjectMatchMain {
 static StudioV3IngressFixture f;static ReferenceGateway gateway;static AgentAuthorizationProperties policy;
 static CustomerBuyerProjectRelationService relations;static CustomerMatchRecordService records;
 static CustomerAuthorizationProperties customerPolicy;static StudioCustomerReferenceAdapter adapter;
 static StudioConversationIngress ingress;static AuthPermissionRpcService account;
 static com.bkanent.customer.a2a.CustomerDemandRuntimeService runtimes;
 static StudioCommandService commands;static StudioArtifactsService artifacts;
 static final AtomicReference<SupervisorTaskRequest> dispatched=new AtomicReference<>();
 static final AtomicReference<SupervisorWorkflowView> original=new AtomicReference<>();
 static final AtomicReference<Throwable> failure=new AtomicReference<>();
 @EnableWebMvc @Configuration(proxyBeanMethods=false)
 @Import(org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration.class)
 static class Routes {
    @Bean org.springframework.web.servlet.config.annotation.WebMvcConfigurer bootJson(com.fasterxml.jackson.databind.ObjectMapper mapper){
        return new org.springframework.web.servlet.config.annotation.WebMvcConfigurer(){
            public void extendMessageConverters(List<org.springframework.http.converter.HttpMessageConverter<?>> all){
                for(var c:all)if(c instanceof org.springframework.http.converter.json.MappingJackson2HttpMessageConverter json)json.setObjectMapper(mapper);
            }};
    }
    @Bean @RequestScope StudioIdentity identity(HttpServletRequest r){return new StudioIdentity(new AgentPrincipalContext(r,account,policy),account,r);}
    @Bean StudioConversationController reads(StudioIdentity identity){return new StudioConversationController(identity,f.conversations);}
    @Bean StudioConversationCommandController writes(StudioIdentity identity){return new StudioConversationCommandController(identity,ingress);}
    @Bean StudioConversationEventController events(StudioIdentity identity){return new StudioConversationEventController(identity,
        new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(new StudioProjectMatchGoalSource(f.db,f.json,adapter,f.queries))));}
    @Bean StudioController originalWorks(StudioIdentity identity){return new StudioController(identity,f.workspaces,artifacts,null,commands);}
    @Bean StudioExceptionHandler se(){return new StudioExceptionHandler();}
    @Bean AuthzRestExceptionHandler ae(){return new AuthzRestExceptionHandler();}
    @Bean CustomerBuyerProjectRelationController projects(){return new CustomerBuyerProjectRelationController(relations);}
    @Bean CustomerMatchRecordController matchingRecords(){return new CustomerMatchRecordController(records);}
    @Bean @Conditional(ClosureMode.class) CustomerDemandRuntimeController currentRuntime(){return new CustomerDemandRuntimeController(runtimes);}
 }
 static final class ClosureMode implements org.springframework.context.annotation.Condition {
    public boolean matches(org.springframework.context.annotation.ConditionContext c,org.springframework.core.type.AnnotatedTypeMetadata m){return Boolean.getBoolean("studioCustomerClosure.loopback");}
 }

 /** Customer 现行 JUnit 真实 SDK fixture 调用此方法；sender 捕获原真实 Customer 结果，而非合成 JSON。 */
 public static void verify(CustomerStudioReferenceRpcService refRpc,Supplier<AuthzResponse> login,KeyPair authority,KeyPair agent,
        Function<Map<String,Object>,JsonNode> sender,String secret,CustomerBuyerProjectRelationService actualRelations,
        CustomerMatchRecordService actualRecords,JdbcTemplate customerJdbc)throws Exception{
    verify(refRpc,login,authority,agent,sender,secret,actualRelations,actualRecords,customerJdbc,null,null);
 }
 public static void verify(CustomerStudioReferenceRpcService refRpc,Supplier<AuthzResponse> login,KeyPair authority,KeyPair agent,
        Function<Map<String,Object>,JsonNode> sender,String secret,CustomerBuyerProjectRelationService actualRelations,
        CustomerMatchRecordService actualRecords,JdbcTemplate customerJdbc,
        com.bkanent.customer.a2a.CustomerDemandRuntimeService actualRuntime,Function<Map<String,Object>,JsonNode> finalizeSender)throws Exception{
    Path dir=Path.of(System.getProperty("studioCustomerMatch.fixture","")).toAbsolutePath();
    if(!Files.getPosixFilePermissions(dir).equals(PosixFilePermissions.fromString("rwx------"))||Files.isSymbolicLink(dir))
        throw new IllegalArgumentException("需要本人私有测试目录");
    var source=login.get().context();long actor=Long.parseLong(source.actorId()),broker=source.businessIdentities().get("BROKER"),company=source.companyId();
    gateway=new ReferenceGateway(authority,source.keyId(),secret,actor,124,broker,42,company,881,true);
    var keys=Map.of(source.keyId(),ServiceIdentityCrypto.encodePublicKey(authority.getPublic()));
    customerPolicy=new CustomerAuthorizationProperties();customerPolicy.setEnabled(true);customerPolicy.setAuthorityPublicKeys(keys);
    relations=actualRelations;records=actualRecords;runtimes=actualRuntime;
    var beans=new DefaultListableBeanFactory();beans.registerSingleton("source",refRpc);
    adapter=new StudioCustomerReferenceAdapter(com.bkanent.common.customer.StudioCustomerRef.DEFAULT_KEY_ID,secret,
        beans.getBeanProvider(CustomerStudioReferenceRpcService.class));
    f=new StudioV3IngressFixture();
    // 原工作详情先读事件 watermark；受控调度未产生审计事件，保留真实空表而不伪造序号。
    f.jdbc.execute("CREATE TABLE IF NOT EXISTS agent_event_audit(id BIGINT PRIMARY KEY,event_id VARCHAR(128),session_id VARCHAR(128))");
    var intents=new StudioConversationIntentGraph(f.model,f.mapper);
    when(f.model.call(anyList(),anyList())).thenAnswer(i->{List<Message> m=i.getArgument(0);String text=f.mapper.readTree(m.get(1).getText()).path("instruction").asText();
        return new AssistantMessage("匹配房源，地区编码 440106，预算上限 100 万元".equals(text)
                ?"{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"BUYER_PROJECT_MATCH\"}"
                :"{\"intent\":\"CHAT\",\"selection\":null,\"reply\":\"隔离测试答复\"}");
    });
    ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,intents,List.of(adapter));
    var governance=mock(SupervisorGovernanceService.class);when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
    f.workspaces.setRunAdmission(mock(SupervisorToolLoopRunner.class),mock(SupervisorSessionOwnershipService.class),governance,mock(AgentExecutionBindingCoordinator.class));
    var worker=Executors.newSingleThreadExecutor();
    var transport=mock(SupervisedWorkflowTransport.class);when(transport.customerMatchingConfigured()).thenReturn(true);
    when(transport.exchangeCustomerMatch(anyString(),anyString(),any())).thenAnswer(i->
        sender.apply(Map.of("taskId",i.getArgument(0),"sessionId",i.getArgument(1),"request",i.getArgument(2))));
    var projection=new CustomerMatchRunProjection(transport,f.orchestration,f.mapper);
    final OrchestrationStore originalStore;
    if(finalizeSender!=null){
        // 原命令读取真实持久原运行，而非模型/客户端提供的 customerId 或运行 ID。
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory"));
        for(String file:List.of("20261004_supervisor_orchestration.sql","20261227_studio_customer_demand_closure.sql"))
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.FileSystemResource(root.resolve("sql/migrations").resolve(file))).execute(f.ds);
        originalStore=new OrchestrationStore(f.jdbc,f.mapper);
        when(f.orchestration.originalRequest(anyString())).thenAnswer(i->originalStore.originalRequest(i.getArgument(0,String.class)));
        f.workspaces.bindMatchRevisions(mock(CustomerMatchRevisionInputStore.class));
        var closures=new StudioCustomerDemandClosureService(f.db,f.json,f.mapper,originalStore,f.queries,mock(AgentExecutionBindingCoordinator.class),transport);
        f.workspaces.bindDemandClosures(closures);
        artifacts=mock(StudioArtifactsService.class);
        commands=new StudioCommandService(f.db,f.json,f.workspaces,artifacts,null);commands.bindDemandClosures(closures);
        when(transport.exchangeCustomerDemandFinalize(anyString(),anyString(),any(),eq("customer.update.own"))).thenAnswer(i->{
            // Agent Auth 签发和调度同原 native fixture 受控；Customer 的原 SDK 真实验证、角色、关系、事务及回执不替换。
            var entry=AgentAuthorizationScope.current();entry.requireActor(Long.toString(actor));entry.session().requirePermission("customer.update.own");
            return finalizeSender.apply(Map.of("taskId",i.getArgument(0),"sessionId",i.getArgument(1),"request",i.getArgument(2)));
        });
    }else originalStore=null;
    doAnswer(i->{
        SupervisorTaskRequest req=i.getArgument(0);var active=AgentAuthorizationScope.current();active.requireActor(req.userId());
        // 同一实际原入口已入 Work/Run 事务，提交后才模拟调度；唯一外部动作是原 Customer SDK 匹配。
        if(CustomerMatchRunProjection.requested(req)){
            if(!dispatched.compareAndSet(null,req))throw new IllegalStateException("本隔离用例只运行一次原匹配");
            AuthzResponse ingress=active.response();
            if(originalStore!=null)originalStore.register(req.requestId(),req);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
                @Override public void afterCommit(){worker.execute(()->{
                    try{
                        if(gateway.didRevoke.get())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                        var state=new ToolLoopState();state.userId=req.userId();state.sessionId=req.sessionId();state.runId=req.requestId();state.request=req;
                        // 测试 Auth 私钥只在隔离运行签发该原 actor/run/session；实际 SDK 再独立验 A2A 和当前项目。
                        var c=ingress.context();
                        var bound=AuthzSignature.sign(new AuthorizationContext(c.actorId(),c.permissionRevision(),c.credentialEpoch(),c.permissionHash(),
                            c.allowedOperations(),c.audience(),c.requestId(),state.runId,state.sessionId,c.policyDigest(),c.requestHash(),c.nonce(),
                            c.issuedAtEpochSecond(),c.expiresAtEpochSecond(),c.runHardDeadlineEpochSecond(),c.businessIdentities(),c.algorithm(),c.keyId(),null),
                            authority.getPrivate());
                        JsonNode result;
                        try(var scope=AgentAuthorizationScope.open(StudioCustomerV3ComposedTest.entry(
                                new AuthzResponse(ingress.snapshot(),bound,ingress.freshness()),authority))){
                            result=org.springframework.test.util.ReflectionTestUtils.invokeMethod(projection,"execute",state);
                        }
                        if(result==null||!result.path("recordId").asText().matches("match-[0-9a-f-]{36}")
                                ||!Set.of("MATCHED","NO_MATCH").contains(result.path("outcome").asText()))throw new IllegalStateException("原匹配没有实际记录");
                        original.set(new SupervisorWorkflowView(req.sessionId(),req.requestId(),"trace","COMPLETED",null,List.of(),List.of(),
                            null,null,null,"",Map.of("customerMatch",f.json.read(result.toString()))));
                    }catch(Throwable failed){failure.set(failed);System.err.println("原 SDK 匹配未完成："+failed.getClass().getSimpleName());}
                });}
            });
        }
        return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),req.requestId(),"async-"+f.issued.incrementAndGet(),"ACCEPTED",req.traceId());
    }).when(f.workflows).submitWorkflow(any());
    when(f.queries.findWorkflow(anyString(),anyString())).thenAnswer(i->{
        var result=original.get();return result!=null&&result.taskId().equals(i.getArgument(0))&&Long.toString(actor).equals(i.getArgument(1))?Optional.of(result):Optional.empty();
    });
    policy=new AgentAuthorizationProperties();policy.setEnabled(true);policy.setAuthorityPublicKeys(keys);
    account=mock(AuthPermissionRpcService.class);when(account.resolvePrincipal(gateway.token)).thenReturn(new AuthenticatedPrincipal(actor));
    when(account.resolvePrincipal(gateway.other)).thenReturn(new AuthenticatedPrincipal(124L));
    when(account.hasPermission(anyLong(),anyString())).thenAnswer(i->gateway.grants(i.getArgument(0,Long.class)).contains(i.getArgument(1,String.class)));
    beans.registerSingleton("account",account);
    var lease=new AgentRagCredentialLeaseStore(new AgentRagConsumerProperties(),beans.getBeanProvider(AuthPermissionRpcService.class));
    var verifier=new AgentAuthorizationConsumer(policy,new AuthorizationCache(32,1048576,Duration.ofMinutes(1),8),
        new AuthorizationVersionMonitor(users->Map.of(),policy.authorityKeys(),Clock.systemUTC()),Clock.systemUTC());
    beans.registerSingleton("authorization",verifier);
    var tomcat=new Tomcat();tomcat.setBaseDir(dir.resolve("container").toString());tomcat.setPort(0);
    var conn=tomcat.getConnector();conn.setProperty("address","127.0.0.1");var ctx=tomcat.addContext("",dir.toString());
    NativeCustomerReferenceMain.filter(ctx,new AgentRagCredentialFilter(lease,policy,beans.getBeanProvider(AgentAuthorizationConsumer.class)),"agent","/agent/*");
    NativeCustomerReferenceMain.filter(ctx,new CustomerAuthorizationIngressFilter(customerPolicy),"customer","/customers/*");
    var web=new AnnotationConfigWebApplicationContext();web.register(Routes.class);
    var servlet=Tomcat.addServlet(ctx,"mvc",new DispatcherServlet(web));servlet.setLoadOnStartup(1);ctx.addServletMappingDecoded("/","mvc");
    Path ready=dir.resolve("ready.json");
    try{
        tomcat.start();gateway.start("http://127.0.0.1:"+conn.getLocalPort());
        var fields=Map.ofEntries(Map.entry("origin",gateway.origin()),Map.entry("token",gateway.token),Map.entry("otherToken",gateway.other),
            Map.entry("revokedToken",gateway.revoked),Map.entry("brokerUserId",actor),Map.entry("brokerId",broker),
            Map.entry("companyId",company),Map.entry("relationId",100),Map.entry("relationVersion",1));
        Path tmp=Files.createTempFile(dir,"ready-new-",".json",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(tmp,f.mapper.writeValueAsString(fields));Files.move(tmp,ready,StandardCopyOption.ATOMIC_MOVE);
        long until=System.nanoTime()+Duration.ofMinutes(12).toNanos();while(Files.exists(ready)&&System.nanoTime()<until)Thread.sleep(200);
        if(failure.get()!=null)throw new IllegalStateException("原匹配失败",failure.get());
        var expected=dispatched.get();var actual=original.get();
        if(expected==null||actual==null)throw new IllegalStateException("本轮没有真实业务结果");
        var found=customerJdbc.queryForList("""
            SELECT record_id,run_id,session_id,actor_id,role_version FROM customer_match_record WHERE run_id=? AND session_id=?
            """,expected.requestId(),expected.sessionId());
        if(found.size()!=1)throw new IllegalStateException("原匹配记录不唯一");
        var witness=new LinkedHashMap<String,Object>(Map.of("matchRows",found,"studioRunCount",f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_run",Integer.class),
                "goalCount",f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_v3_customer_goal",Integer.class),"listingTransport","CONTROLLED_SIGNED_CANDIDATE_SOURCE"));
        if(originalStore!=null){
            witness.put("agentClosureRows",f.jdbc.queryForList("SELECT work_id,source_run_id,session_id,state,committed_demand_version FROM studio_customer_demand_closure"));
            witness.put("domainClosureRows",customerJdbc.queryForList("SELECT customer_id,closure_id,source_run_id,session_id,baseline_version,demand_version FROM customer_demand_commit_receipt WHERE source_run_id=? AND session_id=?",expected.requestId(),expected.sessionId()));
            witness.put("boundProject",customerJdbc.queryForList("SELECT b.relation_id,b.relation_version FROM customer_project_match_binding b JOIN customer_match_record r ON r.record_id=b.record_id WHERE r.run_id=? AND r.session_id=?",expected.requestId(),expected.sessionId()));
            witness.put("originalRunCount",f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_orchestration_run",Integer.class));
        }
        Files.writeString(dir.resolve("evidence.json"),f.mapper.writeValueAsString(witness));
    }finally{Files.deleteIfExists(ready);gateway.close();worker.shutdownNow();tomcat.stop();tomcat.destroy();web.close();}
 }
}
