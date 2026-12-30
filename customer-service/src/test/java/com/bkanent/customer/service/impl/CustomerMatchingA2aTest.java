package com.bkanent.customer.service.impl;

import com.bkanent.common.a2a.*;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.a2a.*;
import com.bkanent.customer.converter.CustomerConverter;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.service.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.alibaba.cloud.ai.a2a.core.server.JsonRpcA2aRequestHandler;
import io.a2a.spec.*;
import io.a2a.util.Utils;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.servlet.function.ServerRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 本地合成真实 SDK 守卫、任务状态及 H2 角色源；候选完成事实仅受控端口，不使用真实 RAG 或模型。 */
class CustomerMatchingA2aTest {
    private final ObjectMapper json=new ObjectMapper();
    private static final String HASH="a".repeat(64);
    private static final String RUN="matching-run",SESSION="matching-session";
    private static final String ACTION=CustomerMatchingWorkflowHandler.ACTION;
    private com.bkanent.common.memory.MemoryV2RpcService historyMemoryRpc;
    private com.bkanent.customer.rpc.CustomerHistorySourceService historySources;
    private KeyPair historyAuthority,historyAgent,historyReceiver;
    private final Map<String,Long> historyDeadlines=new java.util.HashMap<>();
    private record GrantActors(com.bkanent.memory.runtime.MemoryRpcClient source,com.bkanent.memory.runtime.MemoryRpcClient target){}
    private final Map<String,GrantActors> grantActors=new java.util.HashMap<>();
    private long historyDeadline(String run){return historyDeadlines.computeIfAbsent(run,key->Instant.now().getEpochSecond()+240);}
    private String keyFile(KeyPair pair)throws Exception{
        Path file=Files.createTempFile("synthetic-memory-key-",".pem");
        Files.writeString(file,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
        file.toFile().deleteOnExit();return file.toString();
    }
    private com.bkanent.common.memory.CustomerHistoryExport.Plan publishHistory(ObjectNode envelope,String session,String task){
        try{
            String run=envelope.path("workflowId").textValue();long now=Instant.now().getEpochSecond(),deadline=historyDeadline(run);
            var nonce=nonce();
            var ctx=AuthzSignature.sign(new AuthorizationContext("123",1,0,HASH,List.of("customer.match.own","listing.read","agent.chat.use"),
                    "agent-service","history-approval",run,session,HASH,HASH,nonce,now,Math.min(now+90,deadline),deadline,
                    Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,50L),"Ed25519","fixture-auth",null),historyAuthority.getPrivate());
            var fresh=AuthzSignature.sign(new AuthzFreshness("123",1,0,AuthorizationStatus.ACTIVE,HASH,now,now+20,nonce,"Ed25519","fixture-auth",null),historyAuthority.getPrivate());
            var query=com.bkanent.common.a2a.workflow.CustomerHistoryRequest.from(envelope.path("payload"),ctx,fresh);
            var proof=com.bkanent.common.memory.CustomerHistorySources.sign("agent-service",
                    com.bkanent.common.memory.CustomerHistorySources.digest(query),"fixture-agent",historyAgent.getPrivate());
            var refs=historySources.resolve(query,proof);
            var client=new com.bkanent.memory.runtime.MemoryRpcClient(historyMemoryRpc,"agent-service","fixture-agent",historyAgent.getPrivate(),
                    ()->new com.bkanent.memory.runtime.MemoryRpcClient.Actor(new com.bkanent.common.rpc.AuthenticatedPrincipal(123L),fresh.notAfterEpochSecond(),ctx,fresh));
            var plan=com.bkanent.memory.runtime.CustomerHistoryGrantPublisher.publish(client,query,task,refs);
            // 专有用途不能借一般消息来源建立许可，避免目标端误收旧正文。
            var g=plan.grant();
            var unrelated=new com.bkanent.common.memory.MemorySourceRef(com.bkanent.common.memory.MemorySourceRef.Kind.MESSAGE,
                    g.sourceContext(),"unrelated-message","unrelated-event",1L,new com.bkanent.common.memory.MemoryRevision(1,HASH,"synthetic-message.v1"));
            var counterfeit=new com.bkanent.common.memory.MemoryShareGrant(new com.bkanent.common.memory.MemoryGrantRef("synthetic-non-domain",1),
                    g.sourceContext(),g.scope(),g.matterId(),g.purpose(),g.recipients(),g.projections(),List.of(unrelated),g.validFrom(),g.validUntil(),g.state());
            assertEquals(com.bkanent.common.memory.MemoryErrorCode.FORBIDDEN,assertThrows(com.bkanent.common.memory.MemoryException.class,
                    ()->client.createShareGrant(g.sourceContext(),counterfeit)).code());
            // 真实原键重复发布仅取得同一提交回执。
            assertEquals(plan.ref(),com.bkanent.memory.runtime.CustomerHistoryGrantPublisher.publish(client,query,task,refs).ref());
            var receiver=new com.bkanent.memory.runtime.MemoryRpcClient(historyMemoryRpc,"customer-service","fixture-customer",historyReceiver.getPrivate(),
                    ()->new com.bkanent.memory.runtime.MemoryRpcClient.Actor(new com.bkanent.common.rpc.AuthenticatedPrincipal(123L),fresh.notAfterEpochSecond(),ctx,fresh));
            assertThrows(com.bkanent.common.memory.MemoryException.class,()->receiver.getGrant(
                    new com.bkanent.common.memory.MemoryContextKey("123","customer","customer-agent","unrelated-session"),
                    plan.ref(),plan.grant().scope(),plan.grant().matterId(),plan.grant().purpose()));
            com.bkanent.common.memory.CustomerHistoryExport.requireGrant(plan,receiver.getGrant(plan.recipient(),plan.ref(),
                    plan.grant().scope(),plan.grant().matterId(),plan.grant().purpose()));
            var preferenceDenied=assertThrows(com.bkanent.common.memory.MemoryException.class,()->receiver.preferenceHistory(
                    plan.recipient(),"synthetic-private-preference",null,1,Instant.now(),plan.grant().matterId()));
            assertEquals(com.bkanent.common.memory.MemoryErrorCode.FORBIDDEN,preferenceDenied.code());
            grantActors.put(plan.exportId(),new GrantActors(client,receiver));
            assertEquals(Set.of("facts"),plan.payload().properties().keySet());
            assertEquals(Set.of("customerId","recordId","runtimeRef","demandVersion"),plan.payload().properties().get("facts").properties().keySet());
            System.out.println("CUSTOMER44_REAL_MEMORY_DURABLE_SOURCE_GRANT_REPLAY_AND_WRONG_TARGET_DENIED_OK");
            return plan;
        }catch(RuntimeException invalid){throw invalid;}
    }

    @Test void realSignedSdkUsesOriginalBuyerAndMapsWaitFailureAndStrictControlledSuccess() throws Exception {
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        jdbc.execute("CREATE TABLE customer_profile_role(profile_id BIGINT,role_code VARCHAR(16),owner_user_id BIGINT,broker_id BIGINT,role_version BIGINT)");
        jdbc.execute("CREATE TABLE customer_profile_creation_origin(profile_id BIGINT,company_id BIGINT)");
        jdbc.execute("CREATE TABLE customer_profile_original_store(profile_id BIGINT,company_id BIGINT)");
        jdbc.update("INSERT INTO customer_profile_role VALUES(1,'CUSTOMER',123,41,3),(2,'CUSTOMER',124,42,4),(3,'OWNER',123,41,1),(4,'CUSTOMER',124,42,1)");
        jdbc.update("INSERT INTO customer_profile_creation_origin VALUES(1,50),(2,50),(3,50),(4,51)");
        String ddl=Files.readString(Path.of("../sql/migrations/20261026_a2a_task_authorization.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin","")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci","");
        for(String sql:ddl.split(";"))if(!sql.isBlank())jdbc.execute(sql);

        String recordDdl=Files.readString(Path.of("../sql/migrations/20261227_customer_match_record.sql"))
                .replace("USE bk_customer;","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin","");
        for(String sql:recordDdl.split(";"))if(!sql.isBlank())jdbc.execute(sql);
        var domain=mock(CustomerDomainService.class);
        var roles=new CustomerProfileRoleStore(jdbc);
        doAnswer(i->roles.requireWorkflowMatch(i.getArgument(0))).when(domain).requireWorkflowMatchRole(any(CustomerEntity.class));
        doAnswer(i->roles.requireMemoryMatch(i.getArgument(0),i.getArgument(1))).when(domain).requireMemoryMatchRole(any(CustomerEntity.class),any(AuthorizationContext.class));
        doAnswer(i->roles.requireRead(i.getArgument(0),i.getArgument(1),i.getArgument(2))).when(domain)
                .requireRecordMatchRole(any(CustomerEntity.class),anyString(),nullable(String.class));
        for(long id=1;id<=4;id++){
            long owner=id==2||id==4?124:123;
            var e=new CustomerEntity();e.setId(id);e.setProfileType(id==3?"OWNER":"CUSTOMER");
            e.setOwnerUserId(owner);e.setBrokerId(owner==123?41L:42L);
            if(id==1){e.setPreferredArea("440106");e.setPreferredLayout("三房两厅");
                e.setBudgetMin(java.math.BigDecimal.ZERO);e.setBudgetMax(new java.math.BigDecimal("300"));}
            if(id==2)e.setPreferredArea("自由区域名");
            when(domain.getById(id)).thenReturn(e);
        }
        var listings=mock(ListingReadClient.class);
        var management=new CustomerManagementServiceImpl(domain,null,null,null,new CustomerConverter(),listings,null);
        var container=new DefaultListableBeanFactory();
        // 真实 Customer 原 SDK、候选编排与签名读客户端；跨域传输在此测试中明确受控，不冒充真实 Listing 网络。
        var mode=new java.util.concurrent.atomic.AtomicReference<String>("CANDIDATES");
        var last=new java.util.concurrent.atomic.AtomicReference<com.bkanent.common.listing.ListingBuyerMatchRead.Reply>();
        var bridge=mock(com.bkanent.common.rpc.ListingBusinessSourceRpcService.class);
        var reads=new java.util.concurrent.atomic.AtomicInteger();
        var originalLease=new java.util.concurrent.atomic.AtomicReference<A2aCredentialContext.Lease>();
        when(bridge.buyerMatchRead(any(),any())).thenAnswer(call->{
            com.bkanent.common.rag.RagContextAuthorizedBuyerMatchReadRequest r=call.getArgument(0);
            com.bkanent.common.rag.RagAuthEnvelope a=call.getArgument(1);reads.incrementAndGet();
            originalLease.set(A2aCredentialContext.snapshot());
            return controlledSource(r,a,mode.get(),last);
        });
        var client=new ListingBuyerMatchClient("customer-read-current",READ_SECRET);
        org.springframework.test.util.ReflectionTestUtils.setField(client,"source",bridge);
        var provider=new CustomerMatchingCandidateService(client,json);
        var handler=new CustomerMatchingWorkflowHandler(management,json,container.getBeanProvider(CustomerMatchingWorkflowHandler.CompletedMatchingFacts.class),provider);
        jdbc.execute("""
            CREATE TABLE customer_profile(id BIGINT PRIMARY KEY,profile_type VARCHAR(16),deleted INT,owner_user_id BIGINT,broker_id BIGINT,
            updated_at TIMESTAMP,intention VARCHAR(64),preferred_area VARCHAR(128),preferred_layout VARCHAR(64),
            budget_min DECIMAL(12,2),budget_max DECIMAL(12,2),preferred_area_min DECIMAL(10,2),preferred_area_max DECIMAL(10,2))
            """);
        jdbc.update("INSERT INTO customer_profile(id,profile_type,deleted,owner_user_id,broker_id,intention,preferred_area,preferred_layout,budget_min,budget_max,preferred_area_min,preferred_area_max) VALUES(1,'CUSTOMER',0,123,41,'购房','440106','三房两厅',0,300,90,120),(2,'CUSTOMER',0,124,42,NULL,'自由区域名',NULL,NULL,NULL,NULL,NULL)");
        for(String file:List.of("20261227_customer_demand_revision.sql","20261227_customer_demand_runtime.sql","20261227_customer_demand_commit_receipt.sql","20261228_customer_project_match_binding.sql")){
            var ddlText=Files.readString(Path.of("../sql/migrations/"+file)).replace("USE bk_customer;","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin","");
            for(String sql:ddlText.split(";"))if(!sql.isBlank())jdbc.execute(sql);
        }
        // H2 适配实际新迁移的原run+message键及回执字段；真实MySQL物理升级仍为上线门禁。
        jdbc.execute("ALTER TABLE customer_demand_runtime_revision DROP CONSTRAINT uk_demand_runtime_run");
        jdbc.execute("ALTER TABLE customer_demand_runtime_revision ADD CONSTRAINT uk_demand_runtime_run_message UNIQUE(actor_id,session_id,run_id,message_id)");
        jdbc.execute("CREATE INDEX idx_demand_runtime_run_revision ON customer_demand_runtime_revision(actor_id,session_id,run_id,runtime_revision)");
        jdbc.execute("ALTER TABLE customer_demand_runtime_revision ADD response_json CLOB");
        for(String column:List.of("next_resume_message_id","resume_parent_message_id","resume_approval_id","resume_decision_id"))
            jdbc.execute("ALTER TABLE customer_demand_runtime_revision ADD "+column+" VARCHAR(128)");
        jdbc.execute("ALTER TABLE customer_demand_runtime_revision ADD CONSTRAINT uk_demand_runtime_approval UNIQUE(actor_id,resume_approval_id)");
        jdbc.execute("ALTER TABLE customer_demand_runtime_revision ADD CONSTRAINT uk_demand_runtime_decision UNIQUE(actor_id,resume_decision_id)");
        var baseline=new CustomerDemandRevisionStore(jdbc,json);
        var runtime=new CustomerDemandRuntimeService(jdbc,json,management,baseline);
        var runtimeProxy=transactional(runtime,jdbc,"record","requireOriginal","readCurrent","closurePreview","rememberWait","resume","rememberResume","resolveCurrentReference");
        var closure=new com.bkanent.customer.a2a.CustomerDemandClosureService(jdbc,json,management,baseline,runtime);
        var closureProxy=transactional(closure,jdbc,"finalizeDemand");
        doAnswer(i->roles.requireWorkflowDemandWrite(i.getArgument(0))).when(domain).requireWorkflowDemandWriteRole(any(CustomerEntity.class));
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var authority=keys.generateKeyPair();var agent=keys.generateKeyPair();
        if(Boolean.getBoolean("customer44.composed")){
            historyAuthority=authority;historyAgent=agent;historyReceiver=keys.generateKeyPair();var memoryKey=keys.generateKeyPair();
            var props=new A2aAuthorizationProperties();props.setEnabled(true);
            props.setAuthorityPublicKeys(Map.of("fixture-auth",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
            props.setTrustedCallerPublicKeys(Map.of("fixture-agent",ServiceIdentityCrypto.encodePublicKey(agent.getPublic())));
            historySources=new com.bkanent.customer.rpc.CustomerHistorySourceService(jdbc,json,props,management,baseline,
                ServiceIdentityCrypto.encodePublicKey(memoryKey.getPublic()),"fixture-memory");
            var memoryFixture=Class.forName("com.bkanent.memory.service.CustomerHistoryMemoryFixture");
            var actualMemory=memoryFixture.getConstructor(com.bkanent.common.memory.CustomerHistorySources.class,KeyPair.class,KeyPair.class,KeyPair.class,String.class)
                    .newInstance(historySources,authority,agent,historyReceiver,keyFile(memoryKey));
            historyMemoryRpc=(com.bkanent.common.memory.MemoryV2RpcService)memoryFixture.getMethod("rpc").invoke(actualMemory);
            var consumer=new CustomerHistoryGrantConsumer(jdbc,json,historySources,"fixture-customer",keyFile(historyReceiver));
            org.springframework.test.util.ReflectionTestUtils.setField(consumer,"memory",historyMemoryRpc);
            org.springframework.test.util.ReflectionTestUtils.setField(handler,"historyGrants",consumer);
        }
        // 真实 Spring 配置条件、starter 路由、common guard BPP 与 SDK 任务执行器均从现行装配取得。
        // 不创建任何 graph.Agent 或模型替身来满足 starter 条件。
        var runner=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
                        LiveSkillAgentCardAutoConfiguration.class,
                        com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerHandlerAutoConfiguration.class,
                        com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerAutoConfiguration.class))
                .withUserConfiguration(CustomerMatchingA2aConfiguration.class)
                .withBean(javax.sql.DataSource.class,jdbc::getDataSource)
                .withBean(ObjectMapper.class,()->json)
                .withBean(CustomerDemandRuntimeService.class,()->runtimeProxy)
                .withBean(com.bkanent.customer.a2a.CustomerDemandClosureService.class,()->closureProxy)
                .withBean(CustomerMatchingWorkflowHandler.class,()->handler)
                .withPropertyValues("spring.application.name=customer-service",
                        "spring.ai.alibaba.a2a.server.enabled=true","spring.ai.alibaba.a2a.server.message-url=/a2a",
                        "spring.ai.alibaba.a2a.server.agent-card-url=/.well-known/agent.json",
                        "customer.matching.a2a-url=https://customer.example/a2a",
                        "agent.a2a.authorization.enabled=true",
                        "agent.a2a.authorization.authority-public-keys.fixture-auth="+ServiceIdentityCrypto.encodePublicKey(authority.getPublic()),
                        "agent.a2a.authorization.trusted-caller-public-keys.fixture-agent="+ServiceIdentityCrypto.encodePublicKey(agent.getPublic()));
        runner.run(ctx->{
            assertNull(ctx.getStartupFailure());
            var official=ctx.getBean(JsonRpcA2aRequestHandler.class);
            assertEquals("customer-agent",official.getAgentCard().name());
            assertEquals(List.of(ACTION,"customer.demand.finalize"),official.getAgentCard().skills().stream().map(io.a2a.spec.AgentSkill::id).toList());
            var activeCatalog=new com.bkanent.common.a2a.workflow.WorkflowContractRegistry();
            assertNotNull(activeCatalog.fingerprint("customer-agent",ACTION,"1.0"));
            // 当前固定能力目录不把管理端咨询、跟进或后续结束落档假注册为可执行动作。
            assertNotNull(activeCatalog.fingerprint("customer-agent","customer.demand.finalize","1.0"));
            for(String notRegistered:List.of("customer.inquiry.create","customer.follow.write"))
                assertThrows(IllegalArgumentException.class,()->activeCatalog.fingerprint("customer-agent",notRegistered,"1.0"));
            var router=ctx.getBean(org.springframework.web.servlet.function.RouterFunction.class);
            var inbound=new org.springframework.mock.web.MockHttpServletRequest("POST","/a2a");
            inbound.setContentType("application/json");
            var routed=org.springframework.web.servlet.function.ServerRequest.create(inbound,List.of(
                    new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json)));
            assertTrue(router.route(routed).isPresent(),"原正式 A2A HTTP 路由须实际装配");
            assertTrue(ctx.getBeansOfType(com.alibaba.cloud.ai.graph.agent.Agent.class).isEmpty());
            var waiting=send(official,authority,agent,request("1",false),"customer.match.own");
            assertEquals("WAITING_HUMAN",waiting.path("status").textValue());
            assertEquals("3",waiting.at("/payload/subject/revision").textValue());
            assertEquals("1",waiting.at("/payload/view/customerId").textValue());
            // 即使实际原档有预算，未确认旧单位/采用仍不猜；只补真正缺项。
            assertEquals(List.of("regionRefs","budgetUpperYuan"),json.convertValue(waiting.at("/payload/view/requiredConfirmation"),List.class));
            var partial=request("1",false);
            ((ObjectNode)partial.path("payload")).putObject("criteria").put("budgetUpperYuan","3000000");
            var part=send(official,authority,agent,partial,"customer.match.own");
            assertEquals(List.of("regionRefs"),json.convertValue(part.at("/payload/view/requiredConfirmation"),List.class));
            assertEquals("3000000",part.at("/payload/view/confirmedCriteria/budgetUpperYuan").textValue());
            var archive=request("1",false);
            ((ObjectNode)archive.path("payload")).putObject("useArchive").put("region",true).put("exactLayout",true);
            var archiveWait=send(official,authority,agent,archive,"customer.match.own");
            assertEquals(List.of("budgetUpperYuan"),json.convertValue(archiveWait.at("/payload/view/requiredConfirmation"),List.class));
            assertEquals("440106",archiveWait.at("/payload/view/confirmedCriteria/regionRefs/0").textValue());
            assertEquals(3,archiveWait.at("/payload/view/confirmedCriteria/exactLayout/bedrooms").intValue());
            assertTrue(archiveWait.at("/payload/view/confirmedCriteria/provenanceRefs/0").textValue().startsWith("archive:1:3:"));
            var unknown=request("2",false);
            ((ObjectNode)unknown.path("payload")).putObject("useArchive").put("region",true).put("budgetUnit","YUAN");
            var unknownWait=send(official,authority,agent,unknown,"customer.match.all");
            assertEquals(List.of("regionRefs","budgetUpperYuan"),json.convertValue(unknownWait.at("/payload/view/requiredConfirmation"),List.class));
            var archiveFull=request("1",false);
            ((ObjectNode)archiveFull.path("payload")).putObject("useArchive").put("region",true).put("exactLayout",true).put("budgetUnit","WAN_YUAN");
            var notReady=send(official,authority,agent,archiveFull,"customer.match.own");
            assertEquals("MATCHING_RECORD_NOT_READY",notReady.at("/payload/code").textValue());
            var absent=send(official,authority,agent,request("1",true),"customer.match.own");
            assertEquals("MATCHING_RECORD_NOT_READY",absent.at("/payload/code").textValue());
            assertEquals("PERMISSION_DENIED",send(official,authority,agent,request("2",false),"customer.match.own").at("/payload/code").textValue());
            assertEquals("PERMISSION_DENIED",send(official,authority,agent,request("3",false),"customer.match.all").at("/payload/code").textValue());
            assertEquals("PERMISSION_DENIED",send(official,authority,agent,request("4",false),"customer.match.all").at("/payload/code").textValue());
            assertEquals("PERMISSION_DENIED",send(official,authority,agent,request("1",false),"customer.read.all").at("/payload/code").textValue());
            assertEquals("WAITING_HUMAN",send(official,authority,agent,request("2",false),"customer.match.all").path("status").textValue());
            int before=reads.get();
            var noRead=send(official,authority,agent,request("1",true),"customer.match.own",false);
            assertEquals("PERMISSION_DENIED",noRead.at("/payload/code").textValue());assertEquals(before,reads.get());
            var unresolved=request("1",true);
            ((ObjectNode)unresolved.at("/payload/criteria")).putArray("regionRefs").add("天河区");
            var waitRegion=send(official,authority,agent,unresolved,"customer.match.own");
            assertEquals("WAITING_HUMAN",waitRegion.path("status").textValue());
            assertEquals("天河区",waitRegion.at("/payload/view/unresolvedRegionRefs/0").textValue());
            assertEquals(List.of("regionRefs"),json.convertValue(waitRegion.at("/payload/view/requiredConfirmation"),List.class));assertEquals(before,reads.get());
            mode.set("OLD_REPLY");
            var cached=send(official,authority,agent,request("1",true),"customer.match.own");
            assertEquals("FAILED",cached.path("status").textValue());assertFalse(cached.path("payload").has("matches"));
            mode.set("UNAVAILABLE");
            var offline=send(official,authority,agent,request("1",true),"customer.match.own");
            assertEquals("FAILED",offline.path("status").textValue());assertFalse(offline.path("payload").has("matches"));
            mode.set("EMPTY");
            var count=new java.util.concurrent.atomic.AtomicInteger();
            container.registerSingleton("controlledCompletedFacts",(CustomerMatchingWorkflowHandler.CompletedMatchingFacts)(id,revision,criteria,prepared)->{
                assertEquals(1L,id);assertEquals(3L,revision);int call=count.incrementAndGet();
                ObjectNode result=json.createObjectNode().put("customerId",Long.toString(id)).put("demandHash",HASH)
                        .put("observedAt",Instant.now().toString()).put("outcome",call==1?"NO_MATCH":"MATCHED")
                        .put("matchRecordId","controlled-fixture-record-"+call);
                var matches=result.putArray("matches");
                if(call==1){assertTrue(prepared.candidates().isEmpty());result.put("reason","受控成功零候选");}
                else if(call<=7){
                    assertEquals(1,prepared.candidates().size(),"下架/陈旧两条不得交付");
                    var item=prepared.ranked().get(0).item(json);matches.add(item);
                    assertEquals("91",item.at("/listingRef/sourceId").textValue());
                    assertEquals("listing-v5",item.path("listingVersion").textValue());
                    assertTrue(item.path("matchReason").textValue().contains("不超过预算上限"));
                    assertFalse(item.has("matchScore"));
                    if(call==3)result.remove("matchRecordId");
                    if(call==4)((ObjectNode)item.path("summary")).put("askingPriceYuan","1000001");
                    if(call==5)item.put("regionRef","440105");
                    if(call==6)item.putObject("layoutFacts").put("bedrooms",2).put("livingRooms",2);
                }else{
                    assertEquals(3,prepared.candidates().size());
                    prepared.ranked().forEach(r->matches.add(r.item(json)));
                    assertEquals("91",matches.get(0).at("/listingRef/sourceId").textValue());
                    assertEquals("EXACT_PREFERENCES",matches.get(0).path("matchTier").textValue());
                    assertEquals("RELAXED_PREFERENCES",matches.get(1).path("matchTier").textValue());
                    assertEquals("80",matches.get(1).at("/preferenceDifferences/0/actual").textValue());
                    assertTrue(matches.get(2).at("/preferenceDifferences/0/actual").isNull());
                    if(call==9){
                        // 受控错误完成者为放宽候选塞高分、完全候选塞低分并倒置，原动作必须拒绝。
                        ((ObjectNode)matches.get(0)).put("matchScore",50);
                        ((ObjectNode)matches.get(1)).put("matchScore",99);
                        var exact=matches.remove(0);matches.insert(1,exact);
                    }
                    if(call==10){var lie=(ObjectNode)matches.get(2);lie.put("matchTier","EXACT_PREFERENCES");lie.putArray("preferenceDifferences");}
                }
                result.set("effectiveCriteria",criteria);return result;
            });
            var completed=send(official,authority,agent,request("1",true),"customer.match.own");
            assertEquals("SUCCEEDED",completed.path("status").textValue());
            assertEquals("NO_MATCH",completed.at("/payload/outcome").textValue());
            mode.set("CANDIDATES");
            var matched=send(official,authority,agent,request("1",true),"customer.match.own");
            assertEquals("SUCCEEDED",matched.path("status").textValue());
            assertEquals("MATCHED",matched.at("/payload/outcome").textValue());
            assertEquals("91",matched.at("/payload/matches/0/listingRef/sourceId").textValue());
            var malformed=send(official,authority,agent,request("1",true),"customer.match.own");
            assertEquals("FAILED",malformed.path("status").textValue());
            assertEquals("DEPENDENCY_UNAVAILABLE",malformed.at("/payload/code").textValue());
            assertFalse(malformed.path("payload").has("matches"));
            for(int i=4;i<=6;i++){
                var hard=request("1",true);
                if(i==6)((ObjectNode)hard.at("/payload/criteria")).putObject("exactLayout").put("bedrooms",3);
                var rejected=send(official,authority,agent,hard,"customer.match.own");
                assertEquals("FAILED",rejected.path("status").textValue());
                assertFalse(rejected.path("payload").has("matches"));
            }
            var explicitArchive=request("1",false);
            ((ObjectNode)explicitArchive.path("payload")).putObject("useArchive").put("region",true).put("exactLayout",true).put("budgetUnit","WAN_YUAN");
            var actualArchive=send(official,authority,agent,explicitArchive,"customer.match.own");
            assertEquals("SUCCEEDED",actualArchive.path("status").textValue());
            assertEquals("3000000",actualArchive.at("/payload/effectiveCriteria/budgetUpperYuan").textValue());
            assertTrue(actualArchive.at("/payload/effectiveCriteria/provenanceRefs/0").textValue().startsWith("archive:1:3:"));
            mode.set("RANKING");
            for(int i=8;i<=10;i++){
                var rank=request("1",true);
                var criteria=(ObjectNode)rank.at("/payload/criteria");
                criteria.put("preferredLayout","三房两厅").putObject("preferredArea").put("minimumSquareMetres","90").put("maximumSquareMetres","110");
                var answer=send(official,authority,agent,rank,"customer.match.own");
                if(i==8){
                    assertEquals("SUCCEEDED",answer.path("status").textValue());
                    assertEquals("91",answer.at("/payload/matches/0/listingRef/sourceId").textValue());
                    assertEquals("RELAXED_PREFERENCES",answer.at("/payload/matches/1/matchTier").textValue());
                    assertEquals("80",answer.at("/payload/matches/1/preferenceDifferences/0/actual").textValue());
                    assertTrue(answer.at("/payload/matches/2/preferenceDifferences/0/actual").isNull());
                    assertFalse(answer.at("/payload/matches/0").has("matchScore"));
                }else{
                    assertEquals("FAILED",answer.path("status").textValue());
                    assertFalse(answer.path("payload").has("matches"));
                }
            }
            assertEquals(10,count.get());
            assertEquals(25,jdbc.queryForObject("SELECT COUNT(*) FROM a2a_task_owner",Integer.class));
            verifyNoInteractions(listings);
            assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile_role",Integer.class));
            System.out.println("CUSTOMER24_REAL_SDK_ACTUAL_CANDIDATE_RANK_EXACT_FIRST_UNKNOWN_DIFFERENCE_AND_FALSE_SCORE_DENIED_OK");
            // 下列是同官方入口的真实权威H2持久账，不再用受控成功记录生成器。
            container.destroySingleton("controlledCompletedFacts");
            var records=new CustomerMatchRecordService(jdbc,json,management,client);
            org.springframework.test.util.ReflectionTestUtils.setField(records,"demands",baseline);
            var txProxy=new org.springframework.transaction.interceptor.TransactionProxyFactoryBean();
            txProxy.setTarget(records);txProxy.setProxyTargetClass(true);
            txProxy.setTransactionManager(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
            var attributes=new java.util.Properties();attributes.setProperty("completeOriginal","PROPAGATION_REQUIRED,-java.lang.Exception");
            txProxy.setTransactionAttributes(attributes);txProxy.afterPropertiesSet();
            container.registerSingleton("actualRecords",txProxy.getObject());
            var recordCheckMode=new java.util.concurrent.atomic.AtomicReference<String>("CURRENT");
            when(bridge.buyerMatchRecordCheck(any(),any(),any())).thenAnswer(call->{
                com.bkanent.common.rag.RagAuthorizedBuyerMatchRecordCheck r=call.getArgument(0);
                com.bkanent.common.rag.RagAuthEnvelope a=call.getArgument(1);
                AuthzResponse auth=call.getArgument(2);
                assertEquals(AuthzCanonicalHash.signedResponseHash(auth),r.authorizationEvidenceHash());
                com.bkanent.common.rag.RagRequestSigner.verify(a,com.bkanent.common.rag.RagCanonicalHash.requestHash(r),"listing-master-service",
                    com.bkanent.common.rag.RagOperation.READ,r.requestId(),null,new com.bkanent.common.rag.RagSigningKey(
                        "customer-read-current","customer-service",null,Set.of(com.bkanent.common.rag.RagOperation.READ),READ_SECRET.getBytes(StandardCharsets.UTF_8)),Instant.now());
                assertTrue(r.query().check());
                var items=new java.util.ArrayList<com.bkanent.common.listing.ListingSnapshotBatchReadItem>();
                for(var e:r.query().refs()){
                    var status=com.bkanent.common.listing.ListingSourceStatus.valueOf(recordCheckMode.get());
                    var snapshot=status==com.bkanent.common.listing.ListingSourceStatus.CURRENT?controlledSnapshot(e.listingRef().sourceId(),r.query()):null;
                    items.add(new com.bkanent.common.listing.ListingSnapshotBatchReadItem(e.listingRef(),status,snapshot));
                }
                var reply=new com.bkanent.common.listing.ListingBuyerMatchRead.Reply(r.requestId(),items,null);
                var proof=com.bkanent.common.rag.RagRequestSigner.sign(new com.bkanent.common.rag.RagAuthEnvelope(1,"customer-read-current","customer-service",
                    "listing-master-service",com.bkanent.common.rag.RagOperation.READ,r.requestId(),
                    com.bkanent.common.rag.RagCanonicalHash.buyerMatchReplyHash(a.requestHash(),reply),com.bkanent.common.rag.RagActorMode.USER,
                    a.actorId(),Instant.now().getEpochSecond(),a.expiresAtEpochSecond(),null,null),READ_SECRET.getBytes(StandardCharsets.UTF_8));
                return new com.bkanent.common.listing.ListingBuyerMatchRead.Reply(r.requestId(),items,null,proof);
            });
            mode.set("CANDIDATES");
            var newRequest=request("1",true).put("workflowId","original-record-match");
            var real=send(official,authority,agent,newRequest,"customer.match.own");
            assertEquals("SUCCEEDED",real.path("status").asText());assertEquals("MATCHED",real.at("/payload/outcome").asText());
            assertEquals(1,real.at("/payload/matches").size());
            String recordId=real.at("/payload/matchRecordId").asText();
            assertEquals(recordId,jdbc.queryForObject("SELECT record_id FROM customer_match_record WHERE run_id='original-record-match'",String.class));
            assertEquals(real.path("payload"),json.readTree(jdbc.queryForObject("SELECT result_json FROM customer_match_record WHERE record_id=?",String.class,recordId)));
            // 仅用本次真实 SDK 已核的原执行租约测试原方法精确重放，不生成第二份记录。
            String originalTask=jdbc.queryForObject("SELECT task_id FROM customer_match_record WHERE record_id=?",String.class,recordId);
            var invocation=new CustomerMatchingWorkflowHandler.Invocation(originalTask,newRequest.path("messageId").asText(),newRequest.path("idempotencyKey").asText(),CustomerMatchingWorkflowHandler.requestFingerprint(newRequest.path("payload")));
            try(var scope=A2aCredentialContext.open(originalLease.get())){
                assertEquals(real.path("payload"),records.replay(1,3,real.at("/payload/effectiveCriteria"),invocation));
            }
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record",Integer.class));
            // 不同原调用不能借同一run覆盖已提交事实。
            var conflict=send(official,authority,agent,request("1",true).put("workflowId","original-record-match"),"customer.match.own");
            assertEquals("FAILED",conflict.path("status").asText());assertEquals("CONTEXT_CONFLICT",conflict.at("/payload/code").asText());
            mode.set("EMPTY");
            var zero=send(official,authority,agent,request("1",true).put("workflowId","original-record-zero"),"customer.match.own");
            assertEquals("SUCCEEDED",zero.path("status").asText());assertEquals("NO_MATCH",zero.at("/payload/outcome").asText());
            assertTrue(zero.at("/payload/matches").isEmpty());assertTrue(zero.at("/payload/reason").isTextual());
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record",Integer.class));
            mode.set("CANDIDATES");
            // 两个真实独立 SDK 原调用同时争同一工作：仅一个业务记录成功，另一个不能覆盖。
            var workers=java.util.concurrent.Executors.newFixedThreadPool(2);
            try{
                var ready=new java.util.concurrent.CountDownLatch(2);
                java.util.concurrent.Callable<JsonNode> race=()->{ready.countDown();assertTrue(ready.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    return send(official,authority,agent,request("1",true).put("workflowId","original-record-race"),"customer.match.own");};
                var one=workers.submit(race);var two=workers.submit(race);
                var receipts=List.of(one.get(30,java.util.concurrent.TimeUnit.SECONDS),two.get(30,java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(1,receipts.stream().filter(value->"SUCCEEDED".equals(value.path("status").asText())).count());
                assertEquals(1,receipts.stream().filter(value->"FAILED".equals(value.path("status").asText())).count());
                assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record WHERE run_id='original-record-race'",Integer.class));
            }finally{workers.shutdownNow();}
            assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record",Integer.class));
            var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new com.bkanent.customer.controller.CustomerMatchRecordController(records)).build();
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/matching-records/original-record-match").param("sessionId",SESSION)).andReturn().getResponse();
                assertEquals(200,response.getStatus());assertEquals("no-store",response.getHeader("Cache-Control"));
                assertEquals(real.path("payload"),json.readTree(response.getContentAsByteArray()).path("data"));
                assertEquals(zero.path("payload"),records.readCurrent("original-record-zero",SESSION));
                recordCheckMode.set("STALE");
                var stale=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/matching-records/original-record-match").param("sessionId",SESSION)).andReturn().getResponse();
                assertEquals(409,stale.getStatus());assertTrue(json.readTree(stale.getContentAsByteArray()).path("data").isNull());
                recordCheckMode.set("NOT_ACCESSIBLE");
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-match",SESSION));
                recordCheckMode.set("CURRENT");
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-match","other-session"));
            }
            try(var scope=recordReadScope(authority,"124",42L,50L,List.of("customer.match.all","listing.read"))){
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-match",SESSION));
            }
            try(var scope=recordReadScope(authority,"123",41L,51L,List.of("customer.match.own","listing.read"))){
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-match",SESSION));
            }
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own"))){
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-match",SESSION));
            }
            // 4.1：同一官方 SDK 原客户及会话，真实 H2 正式初始版本、运行态和原匹配记录。
            // 原档读取由既有受控域接口绑定实际 H2 行，候选来源仍是受控签名 Listing。
            when(domain.getById(1L)).thenAnswer(i->jdbc.queryForObject("SELECT * FROM customer_profile WHERE id=1",(rs,n)->{
                var e=new CustomerEntity();e.setId(1L);e.setProfileType("CUSTOMER");e.setBrokerId(rs.getLong("broker_id"));e.setOwnerUserId(rs.getLong("owner_user_id"));
                e.setName("合成买方");e.setMobile("00000000000");e.setIntention(rs.getString("intention"));
                e.setPreferredArea(rs.getString("preferred_area"));e.setPreferredLayout(rs.getString("preferred_layout"));
                e.setBudgetMin(rs.getBigDecimal("budget_min"));e.setBudgetMax(rs.getBigDecimal("budget_max"));
                e.setPreferredAreaMin(rs.getBigDecimal("preferred_area_min"));e.setPreferredAreaMax(rs.getBigDecimal("preferred_area_max"));return e;
            }));
            records.bindRuntime(runtimeProxy);
            String runtimeSession="runtime-original-session";
            mode.set("CANDIDATES");
            var firstRuntime=runtimeRequest("runtime-first",0,null);
            firstRuntime.withObject("/payload").putObject("useArchive").put("region",true).put("budgetUnit","WAN_YUAN").put("exactLayout",true);
            var firstResult=sendOriginal(official,authority,agent,firstRuntime,"customer.match.own",true,runtimeSession,"runtime-task-first");
            assertEquals("SUCCEEDED",firstResult.path("status").asText());
            var firstCriteria=firstResult.at("/payload/effectiveCriteria");
            assertEquals("3000000",firstCriteria.path("budgetUpperYuan").asText());
            assertEquals("440106",firstCriteria.at("/regionRefs/0").asText());
            assertEquals(3,firstCriteria.at("/exactLayout/bedrooms").asInt());
            var firstRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(firstCriteria);
            assertEquals(1,firstRef.baseline());assertEquals(3,firstRef.role());assertEquals(1,firstRef.revision());
            String initialSnapshot=jdbc.queryForObject("SELECT snapshot_json FROM customer_demand_revision WHERE customer_id=1 AND demand_version=1",String.class);
            assertTrue(json.readTree(initialSnapshot).path("budgetUpperYuan").isNull());
            assertEquals("三房两厅",json.readTree(initialSnapshot).path("preferredLayout").asText());
            assertTrue(json.readTree(initialSnapshot).path("exactLayout").isNull());
            assertEquals("UNKNOWN",json.readTree(jdbc.queryForObject("SELECT compatibility_json FROM customer_demand_revision WHERE customer_id=1 AND demand_version=1",String.class)).path("budgetUnit").asText());
            var originalRuntimeLease=originalLease.get();
            JsonNode previousCriteria=firstCriteria;
            int runtimeMatches=1;
            for(String budget:List.of("3500000","3300000","3000000")){
                var next=runtimeRequest("runtime-"+(++runtimeMatches),runtimeMatches-1,previousCriteria);
                if("3000000".equals(budget))next.withObject("/payload").putObject("useArchive").put("budgetUnit","WAN_YUAN");
                else {
                    // 即使同时明示采用原档，当前精确结构输入仍不得被原档旧值覆盖。
                    next.withObject("/payload").putObject("useArchive").put("budgetUnit","WAN_YUAN");
                    next.withObject("/payload").putObject("criteria").put("budgetUpperYuan",budget);
                }
                var result=sendOriginal(official,authority,agent,next,"customer.match.own",true,runtimeSession,"runtime-task-"+runtimeMatches);
                assertEquals("SUCCEEDED",result.path("status").asText());
                previousCriteria=result.at("/payload/effectiveCriteria");
                assertEquals(budget,previousCriteria.path("budgetUpperYuan").asText());
                assertEquals("440106",previousCriteria.at("/regionRefs/0").asText());
                assertEquals(3,previousCriteria.at("/exactLayout/bedrooms").asInt());assertEquals(2,previousCriteria.at("/exactLayout/livingRooms").asInt());
                assertEquals(runtimeMatches,com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(previousCriteria).revision());
            }
            assertEquals("3000000",previousCriteria.path("budgetUpperYuan").asText());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_revision WHERE customer_id=1",Integer.class));
            assertEquals(1L,jdbc.queryForObject("SELECT demand_version FROM customer_demand_current WHERE customer_id=1",Long.class));
            assertEquals(initialSnapshot,jdbc.queryForObject("SELECT snapshot_json FROM customer_demand_revision WHERE customer_id=1",String.class));
            assertEquals(new java.math.BigDecimal("300.00"),jdbc.queryForObject("SELECT budget_max FROM customer_profile WHERE id=1",java.math.BigDecimal.class));
            assertEquals(firstCriteria,json.readTree(jdbc.queryForObject("SELECT criteria_json FROM customer_demand_runtime_revision WHERE run_id='runtime-first'",String.class)));
            // 同原租约原调用精确回放，不覆盖目前修订。
            var runtimeInvocation=new CustomerMatchingWorkflowHandler.Invocation("runtime-task-first",firstRuntime.path("messageId").asText(),
                    firstRuntime.path("idempotencyKey").asText(),CustomerMatchingWorkflowHandler.requestFingerprint(firstRuntime.path("payload")));
            try(var scope=A2aCredentialContext.open(originalRuntimeLease)){
                var replayed=runtimeProxy.record(1,management.workflowMatchProfile(1L),firstRuntime.path("payload"),
                        (ObjectNode)firstCriteria.deepCopy(),runtimeInvocation);
                assertEquals(firstCriteria,replayed);
            }
            assertEquals(4L,jdbc.queryForObject("SELECT current_revision FROM customer_demand_runtime WHERE session_id=?",Long.class,runtimeSession));
            var clear=runtimeRequest("runtime-clear",4,previousCriteria);
            clear.withObject("/payload/runtime").putArray("clearFields").add("exactLayout");
            var cleared=sendOriginal(official,authority,agent,clear,"customer.match.own",true,runtimeSession,"runtime-task-clear");
            assertEquals("SUCCEEDED",cleared.path("status").asText());runtimeMatches++;
            previousCriteria=cleared.at("/payload/effectiveCriteria");
            assertFalse(previousCriteria.has("exactLayout"));
            var unresolvedRuntime=runtimeRequest("runtime-unresolved",5,previousCriteria);
            unresolvedRuntime.withObject("/payload/runtime").putArray("unresolvedFields").add("regionRefs");
            unresolvedRuntime.withObject("/payload").putArray("regionMentions").add("天河区");
            var waitingRuntime=sendOriginal(official,authority,agent,unresolvedRuntime,"customer.match.own",true,runtimeSession,"runtime-task-unresolved");
            assertEquals("WAITING_HUMAN",waitingRuntime.path("status").asText());
            var waitingCriteria=waitingRuntime.at("/payload/view/confirmedCriteria");
            assertFalse(waitingCriteria.has("regionRefs"));assertEquals("3000000",waitingCriteria.path("budgetUpperYuan").asText());
            assertTrue(json.readTree(jdbc.queryForObject("SELECT patch_json FROM customer_demand_runtime_revision WHERE run_id='runtime-unresolved'",String.class)).at("/runtime/unresolvedFields/0").asText().equals("regionRefs"));
            var restoredRuntime=transactional(new CustomerDemandRuntimeService(jdbc,json,management,baseline),jdbc,"readCurrent");
            var runtimeMvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new com.bkanent.customer.controller.CustomerDemandRuntimeController(restoredRuntime)).build();
            String runtimePath="/customers/matching-runtime/runtime-unresolved";
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                var response=runtimeMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(runtimePath)
                        .param("sessionId",runtimeSession)).andReturn().getResponse();
                assertEquals(200,response.getStatus());assertEquals("no-store",response.getHeader("Cache-Control"));
                var current=json.readTree(response.getContentAsByteArray()).path("data");
                assertEquals(waitingCriteria,current.path("criteria"));
                assertEquals("runtime-unresolved",current.path("runId").asText());assertEquals(runtimeSession,current.path("sessionId").asText());
                assertEquals("1",current.path("customerId").asText());assertEquals("1",current.path("baselineDemandVersion").asText());
                assertEquals("3",current.path("roleVersion").asText());assertEquals("6",current.path("runtimeRevision").asText());
                assertEquals("regionRefs",current.at("/missingFields/0").asText());
                assertThrows(AuthzException.class,()->restoredRuntime.readCurrent("runtime-first",runtimeSession));
                assertThrows(AuthzException.class,()->restoredRuntime.readCurrent("runtime-unresolved","other-session"));
            }
            try(var scope=recordReadScope(authority,"124",42L,50L,List.of("customer.match.all","listing.read"))){
                assertThrows(AuthzException.class,()->restoredRuntime.readCurrent("runtime-unresolved",runtimeSession));
            }
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own"))){
                assertThrows(AuthzException.class,()->restoredRuntime.readCurrent("runtime-unresolved",runtimeSession));
            }
            System.out.println("CUSTOMER41_REAL_HTTP_CURRENT_RUNTIME_COLD_SERVICE_READBACK_NO_OTHER_SCOPE_OK");
            // 合法同公司不同档也不可替换原会话的绑定；不同会话不可接续原快照。
            var repair=runtimeRequest("runtime-repair",6,waitingCriteria);
            repair.withObject("/payload").putObject("criteria").putArray("regionRefs").add("440106");
            var wrong=repair.deepCopy();wrong.withObject("/payload").put("customerId","2");
            assertEquals("CONTEXT_CONFLICT",sendOriginal(official,authority,agent,wrong,"customer.match.all",true,runtimeSession,"runtime-task-other-buyer").at("/payload/code").asText());
            assertEquals("CONTEXT_CONFLICT",sendOriginal(official,authority,agent,repair,"customer.match.own",true,"other-runtime-session","runtime-task-other-session").at("/payload/code").asText());
            var noPermission=sendOriginal(official,authority,agent,repair,"customer.match.own",false,runtimeSession,"runtime-task-no-listing-read");
            assertEquals("PERMISSION_DENIED",noPermission.at("/payload/code").asText());
            // 两次真实当前原修订并发，只能接受一个后继。
            var racePool=java.util.concurrent.Executors.newFixedThreadPool(2);
            var latch=new java.util.concurrent.CountDownLatch(2);
            try{
                java.util.concurrent.Callable<JsonNode> race=()->{latch.countDown();assertTrue(latch.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    String suffix=UUID.randomUUID().toString();var next=runtimeRequest("runtime-"+suffix,6,waitingCriteria);
                    next.withObject("/payload").putObject("criteria").putArray("regionRefs").add("440106");
                    return sendOriginal(official,authority,agent,next,"customer.match.own",true,runtimeSession,"runtime-task-"+suffix);};
                var one=racePool.submit(race);var two=racePool.submit(race);
                var a=one.get(15,java.util.concurrent.TimeUnit.SECONDS);var b=two.get(15,java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(1,List.of(a,b).stream().filter(r->"SUCCEEDED".equals(r.path("status").asText())).count());
                assertEquals(1,List.of(a,b).stream().filter(r->"CONTEXT_CONFLICT".equals(r.at("/payload/code").asText())).count());
                previousCriteria=("SUCCEEDED".equals(a.path("status").asText())?a:b).at("/payload/effectiveCriteria");runtimeMatches++;
            }finally{racePool.shutdownNow();}
            assertEquals(7L,jdbc.queryForObject("SELECT current_revision FROM customer_demand_runtime WHERE session_id=?",Long.class,runtimeSession));
            assertEquals(7,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_runtime_revision WHERE session_id=?",Integer.class,runtimeSession));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_revision WHERE customer_id=1",Integer.class));
            // 3.2 独立原WAIT：真正同原 logical run/session、不同SDK传输Task，完整共用挑战确认。
            String resumeSession="first-wait-resume-session",resumeRun="first-wait-resume-run";
            var waitRequest=runtimeRequest(resumeRun,0,null);
            waitRequest.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3000000");
            var originalWait=sendOriginal(official,authority,agent,waitRequest,"customer.match.own",true,resumeSession,"first-wait-sdk-task");
            assertEquals("WAITING_HUMAN",originalWait.path("status").asText());
            assertEquals(originalWait,json.readTree(jdbc.queryForObject("SELECT response_json FROM customer_demand_runtime_revision WHERE session_id=?",String.class,resumeSession)));
            var resumeRequest=resumeRequest(waitRequest,originalWait);
            var wrongChallenge=resumeRequest.deepCopy().put("messageId","wrong-challenge-"+UUID.randomUUID());
            wrongChallenge.withObject("/payload").put("challengeId","unrelated-challenge");
            var rejectedChallenge=sendOriginal(official,authority,agent,wrongChallenge,"customer.match.own",true,resumeSession,"wrong-challenge-sdk-task");
            assertEquals("CONTEXT_CONFLICT",rejectedChallenge.at("/payload/code").asText());
            assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM customer_demand_runtime WHERE session_id=?",Long.class,resumeSession));
            var resumed=sendOriginal(official,authority,agent,resumeRequest,"customer.match.own",true,resumeSession,"resume-fresh-sdk-task");
            assertEquals("SUCCEEDED",resumed.path("status").asText());runtimeMatches++;
            assertEquals(resumeRun,resumed.path("workflowId").asText());
            assertEquals(resumeRequest.path("messageId").asText(),resumed.path("inReplyTo").asText());
            assertEquals("3000000",resumed.at("/payload/effectiveCriteria/budgetUpperYuan").asText());
            assertEquals("440106",resumed.at("/payload/effectiveCriteria/regionRefs/0").asText());
            assertEquals(2L,jdbc.queryForObject("SELECT current_revision FROM customer_demand_runtime WHERE session_id=?",Long.class,resumeSession));
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_runtime_revision WHERE session_id=? AND run_id=?",Integer.class,resumeSession,resumeRun));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record WHERE run_id=? AND session_id=?",Integer.class,resumeRun,resumeSession));
            assertEquals(resumeRequest.path("messageId").asText(),jdbc.queryForObject("SELECT next_resume_message_id FROM customer_demand_runtime_revision WHERE session_id=? AND runtime_revision=1",String.class,resumeSession));
            assertEquals(originalWait,json.readTree(jdbc.queryForObject("SELECT response_json FROM customer_demand_runtime_revision WHERE session_id=? AND runtime_revision=1",String.class,resumeSession)));
            var secondDecision=resumeRequest(waitRequest,originalWait);
            assertEquals("CONTEXT_CONFLICT",sendOriginal(official,authority,agent,secondDecision,"customer.match.own",true,resumeSession,"second-decision-sdk-task").at("/payload/code").asText());
            assertEquals(2L,jdbc.queryForObject("SELECT current_revision FROM customer_demand_runtime WHERE session_id=?",Long.class,resumeSession));
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                var current=runtimeProxy.readCurrent(resumeRun,resumeSession);
                assertEquals("2",current.path("runtimeRevision").asText());assertEquals(resumed.at("/payload/effectiveCriteria"),current.path("criteria"));
            }
            System.out.println("CUSTOMER32_REAL_SDK_ORIGINAL_WAIT_SAME_LOGICAL_RUN_NEW_TRANSPORT_ONE_DECISION_HOP_AND_RESULT_OK");
            // 3.2 已完成后同会话新逻辑运行，仅当前增量+原实际业务引用，旧条件本域合并。
            var originalRecord=jdbc.queryForObject("SELECT result_json FROM customer_match_record WHERE run_id=? AND session_id=?",String.class,resumeRun,resumeSession);
            var originalCriteria=resumed.at("/payload/effectiveCriteria");
            var ref=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(originalCriteria);
            var noCurrentListingRead=runtimeRequest("same-session-current-read-withdrawn",2,null);
            noCurrentListingRead.withObject("/payload/runtime").put("previousRunId",resumeRun).put("previousRuntimeRef",ref.value());
            noCurrentListingRead.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3500000");
            assertEquals("PERMISSION_DENIED",sendOriginal(official,authority,agent,noCurrentListingRead,"customer.match.own",false,resumeSession,"same-session-current-read-withdrawn-sdk").at("/payload/code").asText());
            assertEquals(2L,jdbc.queryForObject("SELECT current_revision FROM customer_demand_runtime WHERE session_id=?",Long.class,resumeSession));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record WHERE session_id=?",Integer.class,resumeSession));
            var revised=runtimeRequest("same-session-revised",2,null);
            revised.withObject("/payload/runtime").put("previousRunId",resumeRun).put("previousRuntimeRef",ref.value());
            revised.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3500000");
            assertFalse(revised.at("/payload/runtime").has("previousCriteria"));
            new com.bkanent.common.a2a.workflow.WorkflowContractRegistry().validateRequest("customer-agent",ACTION,"1.0",revised);
            var changed=sendOriginal(official,authority,agent,revised,"customer.match.own",true,resumeSession,"same-session-revised-sdk");
            assertEquals("SUCCEEDED",changed.path("status").asText());runtimeMatches++;
            assertEquals("3500000",changed.at("/payload/effectiveCriteria/budgetUpperYuan").asText());
            assertEquals("440106",changed.at("/payload/effectiveCriteria/regionRefs/0").asText());
            assertNotEquals(resumed.at("/payload/matchRecordId"),changed.at("/payload/matchRecordId"));
            assertNotEquals(resumed.at("/payload/demandHash"),changed.at("/payload/demandHash"));
            assertEquals(originalRecord,jdbc.queryForObject("SELECT result_json FROM customer_match_record WHERE run_id=? AND session_id=?",String.class,resumeRun,resumeSession));
            assertEquals(3L,jdbc.queryForObject("SELECT current_revision FROM customer_demand_runtime WHERE session_id=?",Long.class,resumeSession));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_revision WHERE customer_id=1",Integer.class));
            // 当前头变化后，同原已用前版不能产生另一业务记录。
            var staleReference=runtimeRequest("same-session-stale-reference",2,null);
            staleReference.withObject("/payload/runtime").put("previousRunId",resumeRun).put("previousRuntimeRef",ref.value());
            staleReference.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3400000");
            assertEquals("CONTEXT_CONFLICT",sendOriginal(official,authority,agent,staleReference,"customer.match.own",true,resumeSession,"same-session-stale-sdk").at("/payload/code").asText());
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record WHERE session_id=?",Integer.class,resumeSession));
            System.out.println("CUSTOMER32_REAL_SDK_NEW_RUN_CURRENT_REFERENCE_DELTA_AND_OLD_RECORD_IMMUTABLE_OK");
            var failedRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(changed.at("/payload/effectiveCriteria"));
            var failedNext=runtimeRequest("same-session-source-failure",3,null);
            failedNext.withObject("/payload/runtime").put("previousRunId","same-session-revised").put("previousRuntimeRef",failedRef.value());
            failedNext.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3600000");
            mode.set("UNAVAILABLE");
            var failedResult=sendOriginal(official,authority,agent,failedNext,"customer.match.own",true,resumeSession,"same-session-source-failure-sdk");
            assertEquals("FAILED",failedResult.path("status").asText());
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record WHERE session_id=?",Integer.class,resumeSession));
            assertEquals(originalRecord,jdbc.queryForObject("SELECT result_json FROM customer_match_record WHERE run_id=? AND session_id=?",String.class,resumeRun,resumeSession));
            mode.set("CANDIDATES");
            System.out.println("CUSTOMER32_REAL_SDK_NEW_RUN_SOURCE_FAILURE_NO_FAKE_RECORD_OK");
            // 原人工档案编辑仍是原方法真实业务写；同事务附加正式版本，随后旧会话因基线改变拒绝新修订。
            management.bindDemandRevisions(baseline);
            doAnswer(i->{CustomerEntity e=i.getArgument(0);return jdbc.update("UPDATE customer_profile SET budget_min=?,budget_max=?,preferred_layout=?,preferred_area=?,intention=?,preferred_area_min=?,preferred_area_max=? WHERE id=?",e.getBudgetMin(),e.getBudgetMax(),e.getPreferredLayout(),e.getPreferredArea(),e.getIntention(),e.getPreferredAreaMin(),e.getPreferredAreaMax(),e.getId())==1;}).when(domain).updateById(any(CustomerEntity.class));
            var managed=transactional(management,jdbc,"updateProfile");
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.update.own"))){
                var edited=new com.bkanent.customer.model.CustomerUpsertRequest("CUSTOMER","合成买方","00000000000",null,null,
                        "购房","440106","三房两厅",java.math.BigDecimal.ZERO,new java.math.BigDecimal("330"),new java.math.BigDecimal("90"),new java.math.BigDecimal("120"),41L,null,null);
                managed.updateProfile(1L,edited);
                managed.updateProfile(1L,edited);
            }
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_revision WHERE customer_id=1",Integer.class));
            assertEquals(2L,jdbc.queryForObject("SELECT demand_version FROM customer_demand_current WHERE customer_id=1",Long.class));
            assertEquals(initialSnapshot,jdbc.queryForObject("SELECT snapshot_json FROM customer_demand_revision WHERE customer_id=1 AND demand_version=1",String.class));
            var staleRuntime=runtimeRequest("runtime-stale-baseline",7,previousCriteria);
            assertEquals("CONTEXT_CONFLICT",sendOriginal(official,authority,agent,staleRuntime,"customer.match.own",true,runtimeSession,"runtime-task-stale").at("/payload/code").asText());
            System.out.println("CUSTOMER41_REAL_SDK_H2_BOUND_RUNTIME_CORRECTIONS_RESTORE_BASELINE_HISTORY_AND_MANUAL_EDIT_CONFLICT_OK");
            // 当前同原真实完成运行的正式版本冲突差异；旧运行、其他原作者或没有当前写范围均不能取数据。
            String conflictRun=jdbc.queryForObject("SELECT run_id FROM customer_demand_runtime_revision WHERE session_id=? AND runtime_revision=7",String.class,runtimeSession);
            when(domain.getOne(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenAnswer(i->domain.getById(1L));
            var closureMvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new com.bkanent.customer.controller.CustomerDemandRuntimeController(runtimeProxy)).build();
            var previewPath="/customers/matching-runtime/"+conflictRun+"/closure-preview";
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read","customer.update.own"))){
                var response=closureMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(previewPath)
                        .param("sessionId",runtimeSession)).andReturn().getResponse();
                assertEquals(200,response.getStatus());assertEquals("no-store",response.getHeader("Cache-Control"));
                var view=json.readTree(response.getContentAsByteArray()).path("data");
                assertEquals(conflictRun,view.path("runId").asText());assertTrue(view.path("conflict").asBoolean());
                assertEquals("1",view.path("baselineDemandVersion").asText());assertEquals("2",view.path("currentDemandVersion").asText());
                assertEquals("3",view.path("roleVersion").asText());
                assertEquals(com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(previousCriteria).value(),view.path("runtimeRef").asText());
                assertTrue(java.util.stream.StreamSupport.stream(view.path("differences").spliterator(),false)
                        .anyMatch(x->x.path("field").asText().equals("budgetUpperYuan")&&x.path("runtimeConfirmed").asBoolean()&&x.path("currentValue").isNull()));
                assertThrows(AuthzException.class,()->runtimeProxy.closurePreview("runtime-first",runtimeSession));
            }
            try(var scope=recordReadScope(authority,"124",42L,50L,List.of("customer.match.all","listing.read","customer.update.all"))){
                assertThrows(AuthzException.class,()->runtimeProxy.closurePreview(conflictRun,runtimeSession));
            }
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                assertThrows(AuthzException.class,()->runtimeProxy.closurePreview(conflictRun,runtimeSession));
            }
            // 合成受控上游给本轮明确当前版本选择；Customer仍独立核实际旧原运行、当前正式版本和真实房源。
            var oldReference=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(previousCriteria);
            var rebase=runtimeRequest("runtime-explicit-rebase",7,null);
            rebase.withObject("/payload/runtime").put("previousRunId",conflictRun).put("previousRuntimeRef",oldReference.value());
            var newCriteria=rebase.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3300000.01");
            newCriteria.putArray("regionRefs").add("440106").add("440105");
            newCriteria.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
            newCriteria.put("preferredLayout","南北通透");
            newCriteria.putArray("provenanceRefs").add("demand-rebase:fb9e0bc2-1f2b-4f7b-8a8f-777777777777:2");
            var wrongVersion=rebase.deepCopy().put("workflowId","runtime-explicit-rebase-invalid");
            wrongVersion.withObject("/payload/criteria").putArray("provenanceRefs").add("demand-rebase:fb9e0bc2-1f2b-4f7b-8a8f-777777777777:3");
            assertEquals("CONTEXT_CONFLICT",sendOriginal(official,authority,agent,wrongVersion,"customer.match.own",true,runtimeSession,"runtime-sdk-rebase-invalid").at("/payload/code").asText());
            var rebaseResult=sendOriginal(official,authority,agent,rebase,"customer.match.own",true,runtimeSession,"runtime-sdk-rebase");
            assertEquals("SUCCEEDED",rebaseResult.path("status").asText(),rebaseResult.toString());
            var rebased=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(rebaseResult.at("/payload/effectiveCriteria"));
            assertEquals(2,rebased.baseline());assertEquals(3,rebased.role());assertEquals(8,rebased.revision());
            assertEquals("3300000.01",rebaseResult.at("/payload/effectiveCriteria/budgetUpperYuan").asText());
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_revision WHERE customer_id=1",Integer.class));
            assertEquals(previousCriteria,json.readTree(jdbc.queryForObject("SELECT criteria_json FROM customer_demand_runtime_revision WHERE session_id=? AND runtime_revision=7",String.class,runtimeSession)));
            runtimeMatches++;
            System.out.println("CUSTOMER42_REAL_CURRENT_CONFLICT_DIFF_SCOPE_AND_EXPLICIT_CURRENT_BASELINE_SDK_OK");

            // 独立组合测试仅增加测试运行 classpath，不引入服务间生产 Maven 依赖。
            int expectedRows=3+runtimeMatches;
            // 中途插入回执失败：正式版本/指针和旧列必须全部回滚，再用原键重试。
            when(domain.getOne(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenAnswer(i->domain.getById(1L));
            String endId=UUID.randomUUID().toString();
            var end=endRequest("runtime-explicit-rebase",endId,rebased);
            jdbc.execute("ALTER TABLE customer_demand_commit_receipt ADD CONSTRAINT test_failure CHECK (accepted_message_sequence<>101)");
            var fail=sendOriginal(official,authority,agent,end,"customer.update.own",false,runtimeSession,"sdk-end-rollback");
            assertEquals("FAILED",fail.path("status").asText(),fail.toString());
            assertEquals(2L,jdbc.queryForObject("SELECT demand_version FROM customer_demand_current WHERE customer_id=1",Long.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_commit_receipt",Integer.class));
            jdbc.execute("ALTER TABLE customer_demand_commit_receipt DROP CONSTRAINT test_failure");
            var endResult=sendOriginal(official,authority,agent,end,"customer.update.own",false,runtimeSession,"sdk-end-after-repair");
            assertEquals("UPDATED",endResult.at("/payload/outcome").asText(),endResult.toString());
            assertEquals(3,endResult.at("/payload/demandVersion").asLong());
            var actual=baseline.published(1L);assertEquals("3300000.01",actual.snapshot().path("budgetUpperYuan").asText());
            assertEquals(2,actual.snapshot().path("regionRefs").size());assertEquals(3,actual.snapshot().at("/exactLayout/bedrooms").asInt());
            assertEquals("南北通透",actual.snapshot().path("preferredLayout").asText());
            assertNull(jdbc.queryForObject("SELECT budget_max FROM customer_profile WHERE id=1",java.math.BigDecimal.class));
            assertNull(jdbc.queryForObject("SELECT preferred_area FROM customer_profile WHERE id=1",String.class));
            // 已核实正式预算以元计，读取旧标签不重复乘一万；多区域和独立硬户型不退化为旧文本。
            var use=request("1",false);use.withObject("/payload").putObject("useArchive")
                .put("budgetUnit","WAN_YUAN").put("region",true).put("exactLayout",true);
            var adopted=sendOriginal(official,authority,agent,use,"customer.match.own",true,"new-session-archive","sdk-archive");
            assertEquals("SUCCEEDED",adopted.path("status").asText(),adopted.toString());
            assertEquals("3300000.01",adopted.at("/payload/effectiveCriteria/budgetUpperYuan").asText());
            assertEquals(2,adopted.at("/payload/effectiveCriteria/regionRefs").size());expectedRows++;
            var repeat=sendOriginal(official,authority,agent,end,"customer.update.own",false,runtimeSession,"sdk-end-original-again");
            assertEquals(endResult.path("payload").toString(),repeat.path("payload").toString());
            var again=runtimeRequest("runtime-close-reopen",8,null);
            var prev=again.withObject("/payload/runtime");prev.put("previousRunId","runtime-explicit-rebase").put("previousRuntimeRef",rebased.value());
            again.withObject("/payload").putObject("criteria").putArray("provenanceRefs").add("closure-reopen:"+endId+":3");
            var againResult=sendOriginal(official,authority,agent,again,"customer.match.own",true,runtimeSession,"sdk-reopen");
            assertEquals("SUCCEEDED",againResult.path("status").asText(),againResult.toString());
            expectedRows++;
            var reopenedRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(againResult.at("/payload/effectiveCriteria"));
            var endAgain=endRequest("runtime-close-reopen",UUID.randomUUID().toString(),reopenedRef);
            var unchanged=sendOriginal(official,authority,agent,endAgain,"customer.update.own",false,runtimeSession,"sdk-end-unchanged");
            assertEquals("UNCHANGED",unchanged.at("/payload/outcome").asText(),unchanged.toString());
            assertEquals(3,unchanged.at("/payload/demandVersion").asLong());
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_commit_receipt",Integer.class));
            System.out.println("CUSTOMER42_REAL_SIGNED_SDK_H2_FINAL_ATOMIC_ROLLBACK_REPLAY_REOPEN_UNCHANGED_OK");
            // 由两个现有工作台 HTTP 入口读取同一份正式七字段；不依赖旧表单如何显示金额和户型。
            var people=mock(com.bkanent.customer.service.CustomerPersonStore.class);
            var identities=mock(com.bkanent.customer.service.CustomerIdentityAttestationService.class);
            String personId=UUID.randomUUID().toString();management.bindPersonStore(people);
            when(people.visibleRoleSource(1L,"CUSTOMER")).thenReturn(Optional.of(
                    new com.bkanent.customer.service.CustomerPersonStore.ReadSource(personId,"CUSTOMER")));
            when(domain.searchProfiles(any(),eq(123L),eq(41L))).thenAnswer(i->List.of(domain.getById(1L)));
            doAnswer(i->{roles.requireRead(i.getArgument(0),i.getArgument(1),i.getArgument(2));return null;})
                .when(domain).requireCurrentProfileRoleRead(any(CustomerEntity.class),anyString(),nullable(String.class));
            var archiveMvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.bkanent.customer.controller.CustomerController(managed,null),
                new com.bkanent.customer.controller.CustomerPersonRoleController(
                    new com.bkanent.customer.service.CustomerPersonRoleProjectionService(managed,people,identities))).build();
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.read"))){
                var list=archiveMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/persons")
                        .param("roleCode","CUSTOMER")).andReturn().getResponse();
                var detail=archiveMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/1")
                        .param("profileType","CUSTOMER")).andReturn().getResponse();
                assertEquals(200,list.getStatus());assertEquals(200,detail.getStatus());
                var listed=json.readTree(list.getContentAsByteArray()).at("/data/0/sources/0/buyer");
                var detailed=json.readTree(detail.getContentAsByteArray()).at("/data/profile");
                assertEquals("3",listed.path("demandVersion").textValue());assertEquals("3",detailed.path("demandVersion").textValue());
                assertEquals(actual.snapshot(),listed.path("formalDemand"));assertEquals(listed.path("formalDemand"),detailed.path("formalDemand"));
            }
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.update.own"))){
                var correct=new com.bkanent.customer.model.CustomerUpsertRequest("CUSTOMER","合成买方","00000000000",null,null,
                    "改善",null,"南北通透",java.math.BigDecimal.ZERO,null,new java.math.BigDecimal("90"),new java.math.BigDecimal("120"),41L,null,null,"3");
                var body=(ObjectNode)json.valueToTree(correct);
                var noVersion=body.deepCopy();noVersion.remove("expectedDemandVersion");
                for(var invalid:List.of(noVersion,body.deepCopy().put("expectedDemandVersion","2"),
                        body.deepCopy().put("preferredArea","440105"),body.deepCopy().put("budgetMax","330"))){
                    var refused=assertThrows(jakarta.servlet.ServletException.class,()->archiveMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/customers/1")
                        .contentType("application/json").content(invalid.toString())));
                    assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertInstanceOf(AuthzException.class,refused.getCause()).code());
                    assertEquals(3,baseline.published(1L).version());assertEquals(actual.snapshot(),baseline.published(1L).snapshot());
                }
                // 以真实旧入口提交可无损字段，验证其余正式字段仍在；测试外层事务回滚以分离后续场景。
                new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()))
                    .executeWithoutResult(tx->{try{
                        var ok=archiveMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/customers/1")
                            .contentType("application/json").content(body.toString())).andReturn().getResponse();
                        assertEquals(200,ok.getStatus());var current=baseline.published(1L);
                        var expected=actual.snapshot().deepCopy().put("intention","改善");
                        assertEquals(4,current.version());assertEquals(expected,current.snapshot());
                    }catch(Exception e){throw new AssertionError(e);}finally{tx.setRollbackOnly();}});
            }
            System.out.println("CUSTOMER42_REAL_PROFILE_LIST_DETAIL_STALE_AND_LOSSY_WRITE_DENIED_COMPATIBLE_EDIT_PRESERVED_OK");
            if(Boolean.getBoolean("customer43.composed")){
                java.util.function.Function<Map<String,Object>,JsonNode> actualSdk=call->{
                    try{
                        String scenario=(String)call.get("scenario");
                        if("history-publish".equals(scenario)){
                            publishHistory((ObjectNode)call.get("request"),(String)call.get("sessionId"),(String)call.get("taskId"));
                            return json.createObjectNode().put("status","SUCCEEDED");
                        }
                        mode.set(switch(scenario){case "zero"->"EMPTY";case "failure"->"UNAVAILABLE";default->"CANDIDATES";});
                        boolean finalize="finalize".equals(scenario);
                        return sendOriginal(official,authority,agent,(ObjectNode)call.get("request"),finalize?"customer.update.own":"customer.match.own",!finalize,
                                (String)call.get("sessionId"),(String)call.get("taskId"));
                    }catch(Exception failure){throw new IllegalStateException(failure);}
                };
                java.util.function.BiFunction<String,String,JsonNode> actualDetail=(run,sessionId)->{
                    recordCheckMode.set("CURRENT");
                    try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                        var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/matching-records/"+run)
                                .param("sessionId",sessionId)).andReturn().getResponse();
                        assertEquals(200,response.getStatus());return json.readTree(response.getContentAsByteArray()).path("data");
                    }catch(Exception failure){throw new IllegalStateException(failure);}
                };
                java.util.function.BiFunction<String,String,JsonNode> runtimeDetail=(run,sessionId)->{
                    try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                        var response=runtimeMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/matching-runtime/"+run)
                                .param("sessionId",sessionId)).andReturn().getResponse();
                        assertEquals(200,response.getStatus());return json.readTree(response.getContentAsByteArray()).path("data");
                    }catch(Exception failure){throw new IllegalStateException(failure);}
                };
                java.util.function.BiFunction<String,String,JsonNode> historicalDetail=(run,sessionId)->{
                    try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                        recordCheckMode.set("STALE");
                        var resp=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/matching-records/"+run+"/history")
                            .param("sessionId",sessionId)).andReturn().getResponse();
                        assertEquals(200,resp.getStatus());return json.readTree(resp.getContentAsByteArray()).path("data");
                    }catch(Exception failure){throw new IllegalStateException(failure);}
                };
                Class.forName("com.bkanent.agent.orchestration.SupervisorToolLoopGraphTest")
                        .getMethod("verifyCustomer43Composition",java.util.function.Function.class,java.util.function.BiFunction.class,java.util.function.BiFunction.class,java.util.function.BiFunction.class)
                        .invoke(null,actualSdk,actualDetail,runtimeDetail,historicalDetail);
                expectedRows+=5;
                assertEquals(expectedRows,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record",Integer.class));
            }
            mode.set("CANDIDATES");
            String historicalSession="historic-session", historicalRun="historic-match-original";
            var historical=runtimeRequest(historicalRun,0,null);
            historical.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3000000").putArray("regionRefs").add("440106");
            var historicalResult=sendOriginal(official,authority,agent,historical,"customer.match.own",true,historicalSession,"historic-sdk");
            assertEquals("SUCCEEDED",historicalResult.path("status").asText());expectedRows++;
            var previousRecord=historicalResult.path("payload");assertEquals("MATCHED",previousRecord.path("outcome").asText());
            var historicalRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(previousRecord.path("effectiveCriteria"));
            String differentSession="historic-later-formal",differentRun="historic-later-confirmed";
            var newer=runtimeRequest(differentRun,0,null);
            newer.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3600000").putArray("regionRefs").add("440106");
            var newerMatch=sendOriginal(official,authority,agent,newer,"customer.match.own",true,differentSession,"newer-sdk");
            assertEquals("SUCCEEDED",newerMatch.path("status").asText());expectedRows++;
            var newerRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(newerMatch.at("/payload/effectiveCriteria"));
            var laterEnd=sendOriginal(official,authority,agent,endRequest(differentRun,UUID.randomUUID().toString(),newerRef),"customer.update.own",false,differentSession,"newer-end");
            assertEquals("UPDATED",laterEnd.at("/payload/outcome").asText());long currentVersion=laterEnd.at("/payload/demandVersion").asLong();
            String oldMatchId=previousRecord.path("matchRecordId").asText(),url="/customers/matching-records/"+historicalRun+"/history";
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                recordCheckMode.set("STALE");
                var read=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url).param("sessionId",historicalSession).param("recordId",oldMatchId)).andReturn().getResponse();
                assertEquals(200,read.getStatus(),read.getContentAsString());assertEquals("no-store",read.getHeader("Cache-Control"));
                var history=json.readTree(read.getContentAsByteArray()).path("data");
                assertEquals(previousRecord.toString(),history.path("record").toString());
                assertEquals("STALE",history.at("/candidateAvailability/0/status").asText());
                assertEquals(Long.toString(historicalRef.baseline()),history.path("baselineDemandVersion").asText());
                assertEquals(Long.toString(currentVersion),history.path("currentDemandVersion").asText());
                assertEquals("3600000",history.at("/currentDemand/budgetUpperYuan").asText());
                assertTrue(java.util.stream.StreamSupport.stream(history.path("demandDifferences").spliterator(),false)
                    .anyMatch(d->"budgetUpperYuan".equals(d.path("field").asText())&&"3000000".equals(d.path("previous").asText())&&"3600000".equals(d.path("current").asText())));
                assertEquals(oldMatchId,history.at("/selection/recordId").asText());
                assertEquals(historicalRef.value(),history.at("/selection/runtimeRef").asText());
                recordCheckMode.set("NOT_ACCESSIBLE");
                var denied=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url).param("sessionId",historicalSession)).andReturn().getResponse();
                assertEquals(403,denied.getStatus());assertTrue(json.readTree(denied.getContentAsByteArray()).path("data").isNull());
                recordCheckMode.set("CURRENT");
                assertThrows(AuthzException.class,()->records.readHistory(historicalRun,"other-session",oldMatchId));
                assertThrows(AuthzException.class,()->records.readHistory(historicalRun,historicalSession,"other-record"));
                var zeroHistory=records.readHistory("original-record-zero",SESSION,null);
                assertEquals("NO_MATCH",zeroHistory.at("/record/outcome").asText());assertTrue(zeroHistory.at("/record/reason").isTextual());
            }
            try(var scope=recordReadScope(authority,"124",42L,50L,List.of("customer.match.all","listing.read"))){
                assertThrows(AuthzException.class,()->records.readHistory(historicalRun,historicalSession,oldMatchId));
            }
            try(var scope=recordReadScope(authority,"123",41L,51L,List.of("customer.match.own","listing.read"))){
                assertThrows(AuthzException.class,()->records.readHistory(historicalRun,historicalSession,oldMatchId));
            }
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own"))){
                assertThrows(AuthzException.class,()->records.readHistory(historicalRun,historicalSession,oldMatchId));
            }
            assertEquals(currentVersion,baseline.published(1L).version()); // 回看不追加版本。
            var chose=runtimeRequest("historic-new-selection",historicalRef.revision(),null);
            chose.withObject("/payload/runtime").put("previousRunId",historicalRun).put("previousRuntimeRef",historicalRef.value());
            String marker="history-demand:"+oldMatchId.substring(6)+":"+currentVersion;
            var wrongVersionSelection=chose.deepCopy().put("workflowId","history-stale-selected-version");
            wrongVersionSelection.withObject("/payload").putObject("criteria").putArray("provenanceRefs").add("history-demand:"+oldMatchId.substring(6)+":"+(currentVersion-1));
            assertEquals("FAILED",sendOriginal(official,authority,agent,wrongVersionSelection,"customer.match.own",true,historicalSession,"history-stale-choice").path("status").asText());
            var wrongRecord=chose.deepCopy().put("workflowId","history-wrong-record");
            wrongRecord.withObject("/payload").putObject("criteria").putArray("provenanceRefs").add("history-demand:"+UUID.randomUUID()+":"+currentVersion);
            assertEquals("FAILED",sendOriginal(official,authority,agent,wrongRecord,"customer.match.own",true,historicalSession,"history-wrong-choice").path("status").asText());
            chose.withObject("/payload").putObject("criteria").putArray("provenanceRefs").add(marker);
            mode.set("EMPTY");
            var granted=Boolean.getBoolean("customer44.composed")?publishHistory(chose,historicalSession,"history-selected"):null;
            var selected=sendOriginal(official,authority,agent,chose,"customer.match.own",true,historicalSession,"history-selected");
            if(Boolean.getBoolean("customer44.composed")){
                assertEquals("SUCCEEDED",selected.path("status").asText(),selected.toString());expectedRows++;
                assertEquals("NO_MATCH",selected.at("/payload/outcome").asText());
                assertEquals("3600000",selected.at("/payload/effectiveCriteria/budgetUpperYuan").asText());
                assertEquals(currentVersion,com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(selected.at("/payload/effectiveCriteria")).baseline());
                var actors=grantActors.get(granted.exportId());var grant=granted.grant();
                // 已存在的导出也必须在读取时复核真源角色；模拟合成交接版本变化，原事务资料不改。
                jdbc.update("UPDATE customer_profile_role SET role_version=4 WHERE profile_id=1");
                try{assertThrows(com.bkanent.common.memory.MemoryException.class,()->actors.target().getGrant(granted.recipient(),
                    granted.ref(),grant.scope(),grant.matterId(),grant.purpose()));}
                finally{jdbc.update("UPDATE customer_profile_role SET role_version=3 WHERE profile_id=1");}
                System.out.println("CUSTOMER44_REAL_MEMORY_SOURCE_ROLE_CHANGED_AND_PRIVATE_PREFERENCE_FORBIDDEN_OK");
                // 同一实际来源短时许可到期后，当前有效签名也不能读取；原持久许可撤回后同键不能恢复。
                String expId="expiry-"+UUID.randomUUID();var until=Instant.now().plusSeconds(3).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
                var expiring=new com.bkanent.common.memory.MemoryShareGrant(new com.bkanent.common.memory.MemoryGrantRef(expId,1),
                    grant.sourceContext(),grant.scope(),grant.matterId(),grant.purpose(),grant.recipients(),grant.projections(),grant.sources(),
                    until.minusSeconds(5),until,com.bkanent.common.memory.MemoryShareGrant.State.ACTIVE);
                actors.source().createShareGrant(expiring.sourceContext(),expiring);
                var pending=actors.source().submitSharedExport(expiring.sourceContext(),expId,expId,granted.association(),
                    expiring.grant(),expiring.purpose(),null,granted.payload(),granted.dependencies());
                var exp=actors.source().commitSharedExport(expiring.sourceContext(),pending);
                assertNotNull(exp.committedRef());
                try{Thread.sleep(Math.max(1,java.time.Duration.between(Instant.now(),until).toMillis()+100));}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new AssertionError(interrupted);}
                assertThrows(com.bkanent.common.memory.MemoryException.class,()->actors.target().getGrant(granted.recipient(),
                    exp.committedRef(),grant.scope(),grant.matterId(),grant.purpose()));
                actors.source().revokeGrant(grant.sourceContext(),grant.grant());
                assertThrows(com.bkanent.common.memory.MemoryException.class,()->actors.target().getGrant(granted.recipient(),
                    granted.ref(),grant.scope(),grant.matterId(),grant.purpose()));
                assertThrows(com.bkanent.common.memory.MemoryException.class,()->actors.source().createShareGrant(grant.sourceContext(),grant));
                var rejected=sendOriginal(official,authority,agent,chose,"customer.match.own",true,historicalSession,"history-after-revoke");
                assertEquals("FAILED",rejected.path("status").asText());
                System.out.println("CUSTOMER44_REAL_MEMORY_EXPIRED_REVOKED_NO_REGRANT_AND_SDK_NO_NEW_EFFECT_OK");
            }else assertEquals("AUTHORIZATION_UNAVAILABLE",selected.at("/payload/code").asText());
            assertEquals(previousRecord.toString(),jdbc.queryForObject("SELECT result_json FROM customer_match_record WHERE record_id=?",String.class,oldMatchId));
            assertEquals(currentVersion,baseline.published(1L).version());
            System.out.println("CUSTOMER43_REAL_HISTORIC_SNAPSHOT_CURRENT_DIFF_EXPLICIT_VALID_VERSION_REVOKED_AND_REQUERY_OK");
            mode.set("CANDIDATES");
            var freshRoleRequest=runtimeRequest("runtime-fresh-role",0,null);
            freshRoleRequest.withObject("/payload").putObject("criteria").put("budgetUpperYuan","2000000").putArray("regionRefs").add("440106");
            var freshRole=sendOriginal(official,authority,agent,freshRoleRequest,"customer.match.own",true,"runtime-role-session","runtime-task-role");
            assertEquals("SUCCEEDED",freshRole.path("status").asText());expectedRows++;
            // 交接改版先持有关系行；结束请求虽已按旧关系初核，等锁后必须重核，不能入账。
            var checked=new java.util.concurrent.CountDownLatch(1);
            doAnswer(i->{long v=roles.requireWorkflowDemandWrite(i.getArgument(0));checked.countDown();return v;})
                .when(domain).requireWorkflowDemandWriteRole(any(CustomerEntity.class));
            int receiptsBefore=jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_commit_receipt",Integer.class);
            long versionBefore=baseline.published(1L).version();
            var freshRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(freshRole.at("/payload/effectiveCriteria"));
            var waitingEnd=endRequest("runtime-fresh-role",UUID.randomUUID().toString(),freshRef);
            var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
            try{
                var tx=new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
                var pendingEnd=tx.execute(status->{
                    jdbc.update("UPDATE customer_profile_role SET role_version=4 WHERE profile_id=1");
                    var pending=executor.submit(()->sendOriginal(official,authority,agent,waitingEnd,"customer.update.own",false,"runtime-role-session","sdk-handoff-race"));
                    try{assertTrue(checked.await(5,java.util.concurrent.TimeUnit.SECONDS));}
                    catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new AssertionError(interrupted);}
                    return pending;
                });
                assertEquals("CONTEXT_CONFLICT",pendingEnd.get(10,java.util.concurrent.TimeUnit.SECONDS).at("/payload/code").asText());
            }finally{executor.shutdownNow();}
            var revokedReplay=sendOriginal(official,authority,agent,end,"customer.update.own",false,runtimeSession,"sdk-replay-role-changed");
            assertEquals("CONTEXT_CONFLICT",revokedReplay.at("/payload/code").asText());
            assertEquals(receiptsBefore,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_commit_receipt",Integer.class));
            assertEquals(versionBefore,baseline.published(1L).version());
            System.out.println("CUSTOMER42_REAL_SIGNED_SDK_H2_HANDOFF_RACE_OLD_SCOPE_AND_RECEIPT_FAIL_CLOSED_OK");
            var invalidRole=runtimeRequest("runtime-revoked-role",1,freshRole.at("/payload/effectiveCriteria"));
            assertEquals("CONTEXT_CONFLICT",sendOriginal(official,authority,agent,invalidRole,"customer.match.own",true,"runtime-role-session","runtime-task-revoked-role").at("/payload/code").asText());
            var invalidReference=runtimeRequest("runtime-revoked-reference",1,null);
            invalidReference.withObject("/payload/runtime").put("previousRunId","runtime-fresh-role")
                    .put("previousRuntimeRef",com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(freshRole.at("/payload/effectiveCriteria")).value());
            invalidReference.withObject("/payload").putObject("criteria").put("budgetUpperYuan","3500000");
            assertEquals("CONTEXT_CONFLICT",sendOriginal(official,authority,agent,invalidReference,"customer.match.own",true,"runtime-role-session","runtime-task-revoked-reference").at("/payload/code").asText());
            assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM customer_demand_runtime WHERE session_id='runtime-role-session'",Long.class));
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                assertThrows(AuthzException.class,()->runtimeProxy.readCurrent("runtime-fresh-role","runtime-role-session"));
            }
            System.out.println("CUSTOMER41_REAL_SDK_RUNTIME_CURRENT_ROLE_AND_SESSION_BINDING_FAIL_CLOSED_OK");
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-match",SESSION));
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-zero",SESSION));
            }
            assertEquals(expectedRows,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record",Integer.class));
            System.out.println("CUSTOMER43_REAL_SDK_H2_ORIGINAL_DURABLE_MATCH_AND_ZERO_CURRENT_EXACT_SCOPE_READBACK_OK");
            System.out.println("CUSTOMER43_REAL_SDK_ORIGINAL_REPLAY_AND_CONCURRENT_SINGLE_DURABLE_RESULT_OK");

            // 4.5：沿原SDK实际生成的业务记录做两次正式交接，仅核真实完成链并在新账号下阅读。
            var transfer=new com.bkanent.customer.service.CustomerTransferredHistoryFixture(jdbc);
            var relations=transfer.projects();
            if(Boolean.getBoolean("recommendation13.composed")){
                // 本次要核真实物理项目键；不把原前版合成占位哈希当实际Listing项目。
                var key=com.bkanent.common.rpc.ListingProjectEvidence.fromCanonicalAddress("440106","合成甲","一号路");
                jdbc.update("UPDATE customer_buyer_project_relationship SET project_key=?,address_guard_key=? WHERE first_inquiry_id=100",key.projectKey(),key.addressGuardKey());
                jdbc.update("UPDATE customer_buyer_project_inquiry SET project_key=?,address_guard_key=? WHERE inquiry_id=100",key.projectKey(),key.addressGuardKey());
            }
            var holder=new DefaultListableBeanFactory();holder.registerSingleton("projectFence",transfer.fence);
            var projectScope=new com.bkanent.customer.service.CustomerProjectMatchScope(jdbc,holder.getBeanProvider(com.bkanent.customer.service.CustomerHrCaseBusinessFence.class));
            for(var component:List.of(records,handler,closure))org.springframework.test.util.ReflectionTestUtils.setField(component,"projects",projectScope);
            var viewScope=List.of("customer.read","customer.match.own","listing.read");
            var transferOps=List.of("customer.read.all",com.bkanent.common.authz.CustomerBuyerProjectTransferTarget.TRANSFER);
            String projectSession="original-explicit-project",projectRun="project-match-first";ObjectNode explicit=request("1",true).put("workflowId",projectRun);
            explicit.withObject("/payload").putObject("runtime").put("expectedRevision",0);
            if((Boolean.getBoolean("recommendation12.composed")||Boolean.getBoolean("recommendation13.composed"))){
                var conditions=explicit.withObject("/payload/criteria");
                conditions.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
                conditions.put("preferredLayout","南北通透");
            }
            String binding;
            try(var scope=recordReadScope(authority,"123",41,50,viewScope)){binding=relations.get(100).bindingRef();}
            // 原 Customer 项目详情和 V3 的签名最小来源从同一实际关系读取，不用伪造 relationId、版本或绑定。
            var refAuth=new com.bkanent.customer.config.CustomerAuthorizationProperties();
            refAuth.setEnabled(true);
            refAuth.setAuthorityPublicKeys(Map.of("fixture-auth",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
            var refSecret=UUID.randomUUID().toString()+UUID.randomUUID();
            var refTarget=new com.bkanent.customer.rpc.CustomerStudioReferenceRpcServiceImpl(management,relations,refAuth,true,
                    com.bkanent.common.customer.StudioCustomerRef.DEFAULT_KEY_ID,refSecret);
            var refProxy=new org.springframework.aop.framework.ProxyFactory(refTarget);
            refProxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
                    new org.springframework.jdbc.support.JdbcTransactionManager(jdbc.getDataSource()),
                    new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
            var refRpc=(com.bkanent.common.rpc.CustomerStudioReferenceRpcService)refProxy.getProxy();
            java.util.function.Supplier<AuthzResponse> refCurrent=()->recordReadResponse(authority,"123",41,50,
                    List.of("customer.read","customer.match.own","listing.read","agent.chat.use","agent.workflow.read","agent.workflow.artifact.read"),"agent-service");
            var readAuth=refCurrent.get();
            var readRef=new com.bkanent.common.customer.StudioCustomerRef.Request(UUID.randomUUID().toString(),
                    com.bkanent.common.customer.StudioCustomerRef.BUYER_PROJECT_RELATION,100,1L,AuthzCanonicalHash.signedResponseHash(readAuth));
            long readAt=Instant.now().getEpochSecond();
            var refEnvelope=com.bkanent.common.rag.RagRequestSigner.sign(new com.bkanent.common.rag.RagAuthEnvelope(
                    1,com.bkanent.common.customer.StudioCustomerRef.DEFAULT_KEY_ID,"customer-service","agent-service",
                    com.bkanent.common.rag.RagOperation.READ,readRef.requestId(),readRef.digest(),com.bkanent.common.rag.RagActorMode.USER,"123",
                    readAt,Math.min(readAt+12,readAuth.freshness().notAfterEpochSecond()),null,null),refSecret.getBytes(StandardCharsets.UTF_8));
            var refResult=refRpc.readStudioCustomerRef(readRef,refEnvelope,readAuth);
            com.bkanent.common.rag.RagRequestSigner.verify(refResult.proof(),
                    com.bkanent.common.customer.StudioCustomerRef.responseDigest(readRef,refResult.fact()),"agent-service",
                    com.bkanent.common.rag.RagOperation.READ,readRef.requestId(),null,new com.bkanent.common.rag.RagSigningKey(
                    com.bkanent.common.customer.StudioCustomerRef.DEFAULT_KEY_ID,"customer-service",null,
                    Set.of(com.bkanent.common.rag.RagOperation.READ),refSecret.getBytes(StandardCharsets.UTF_8)),Instant.now());
            assertEquals(binding,refResult.fact().bindingRef());assertEquals(1L,refResult.fact().sourceProfileId());
            assertNull(refResult.fact().demandVersion()); // 本轮原项目条件不能借整档版本。
            explicit.withObject("/payload").putObject("projectRelation").put("relationId","100").put("expectedVersion","1").put("bindingRef",binding);
            JsonNode selectedProject;
            var latestProject=new java.util.concurrent.atomic.AtomicReference<JsonNode>();
            var latestReceipt=new java.util.concurrent.atomic.AtomicReference<JsonNode>();
            var nativeClosureRequest=new java.util.concurrent.atomic.AtomicReference<ObjectNode>();
            if(Boolean.getBoolean("studioCustomerMatch.loopback")||Boolean.getBoolean("studioCustomerRef.composed")||Boolean.getBoolean("customer43.composed")||(Boolean.getBoolean("recommendation12.composed")||Boolean.getBoolean("recommendation13.composed"))){
                var captured=new java.util.concurrent.atomic.AtomicReference<JsonNode>();
                var runAndSession=new String[2];
                java.util.function.Function<Map<String,Object>,JsonNode> actualProjectSdk=call->{
                    try{
                        var req=(ObjectNode)call.get("request");runAndSession[0]=req.path("workflowId").textValue();runAndSession[1]=(String)call.get("sessionId");
                        assertEquals(explicit.at("/payload/projectRelation"),req.at("/payload/projectRelation"));
                        assertEquals(explicit.at("/payload/criteria"),req.at("/payload/criteria"));
                        var result=sendOriginal(official,authority,agent,req,"customer.match.own",true,runAndSession[1],(String)call.get("taskId"));
                        captured.set(result);return result;
                    }catch(Exception e){throw new IllegalStateException(e);}
                };
                if(Boolean.getBoolean("studioCustomerMatch.loopback")&&Boolean.getBoolean("studioCustomerClosure.loopback")){
                    // 原 SDK 真实落档使用匹配原 run/session；测试 HTTP 网关仅签发隔离测试身份。
                    java.util.function.Function<Map<String,Object>,JsonNode> finalizeSdk=call->{
                        try{
                            var req=(ObjectNode)call.get("request");
                            assertEquals(runAndSession[0],req.path("workflowId").textValue());assertEquals(runAndSession[1],call.get("sessionId"));
                            var result=sendOriginal(official,authority,agent,req,"customer.update.own",false,runAndSession[1],(String)call.get("taskId"));
                            if("SUCCEEDED".equals(result.path("status").asText()))nativeClosureRequest.compareAndSet(null,req.deepCopy());
                            return result;
                        }catch(Exception failure){throw new IllegalStateException(failure);}
                    };
                    Class.forName("com.bkanent.agent.studio.NativeCustomerProjectMatchMain").getMethod("verify",
                        com.bkanent.common.rpc.CustomerStudioReferenceRpcService.class,java.util.function.Supplier.class,
                        KeyPair.class,KeyPair.class,java.util.function.Function.class,String.class,
                        com.bkanent.customer.service.CustomerBuyerProjectRelationService.class,
                        com.bkanent.customer.a2a.CustomerMatchRecordService.class,JdbcTemplate.class,
                        CustomerDemandRuntimeService.class,java.util.function.Function.class)
                        .invoke(null,refRpc,refCurrent,authority,agent,actualProjectSdk,refSecret,relations,records,jdbc,runtimeProxy,finalizeSdk);
                }else if(Boolean.getBoolean("studioCustomerMatch.loopback")){
                    Class.forName("com.bkanent.agent.studio.NativeCustomerProjectMatchMain").getMethod("verify",
                        com.bkanent.common.rpc.CustomerStudioReferenceRpcService.class,java.util.function.Supplier.class,
                        KeyPair.class,KeyPair.class,java.util.function.Function.class,String.class,
                        com.bkanent.customer.service.CustomerBuyerProjectRelationService.class,
                        com.bkanent.customer.a2a.CustomerMatchRecordService.class,JdbcTemplate.class)
                        .invoke(null,refRpc,refCurrent,authority,agent,actualProjectSdk,refSecret,relations,records,jdbc);
                }else if(Boolean.getBoolean("studioCustomerRef.composed")){
                    Class.forName("com.bkanent.agent.studio.StudioCustomerV3ComposedTest").getMethod("verify",
                        com.bkanent.common.rpc.CustomerStudioReferenceRpcService.class,java.util.function.Supplier.class,
                        KeyPair.class,KeyPair.class,java.util.function.Function.class,String.class)
                        .invoke(null,refRpc,refCurrent,authority,agent,actualProjectSdk,refSecret);
                }else if(Boolean.getBoolean("recommendation13.composed")){
                    var pairKeys=new A2aAuthorizationProperties();pairKeys.setEnabled(true);
                    pairKeys.setAuthorityPublicKeys(Map.of("fixture-auth",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
                    pairKeys.setTrustedCallerPublicKeys(Map.of("fixture-agent",ServiceIdentityCrypto.encodePublicKey(agent.getPublic())));
                    var rpc=new com.bkanent.customer.rpc.CustomerRecommendationSourceRpcServiceImpl(records,pairKeys);
                    var roleOps=List.of("customer.read","customer.match.own","listing.read","compare.report.create","compare.report.read.own","agent.workflow.artifact.read","agent.workflow.read");
                    java.util.function.Supplier<AuthzResponse> signed=()->recordReadResponse(authority,"123",41,50,roleOps,"agent-service");
                    if(Boolean.getBoolean("recommendation31.composed")){
                        Runnable prepareLatest=()->{
                            try{
                                // 同一精确关系新的真实运行+正式结束；旧原报仍引用最初运行条件。
                                var latestRequest=explicit.deepCopy().put("workflowId","project-latest-formal-31")
                                    .put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
                                latestRequest.withObject("/payload/criteria").put("budgetUpperYuan","1200000");
                                var latestSelected=sendOriginal(official,authority,agent,latestRequest,"customer.match.own",true,"project-latest-session-31","project-latest-sdk-31");
                                assertEquals("SUCCEEDED",latestSelected.path("status").asText(),latestSelected.toString());
                                var latestRuntimeRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(latestSelected.at("/payload/effectiveCriteria"));
                                var endLatest=endRequest("project-latest-formal-31",UUID.randomUUID().toString(),latestRuntimeRef);
                                var ended=sendOriginal(official,authority,agent,endLatest,"customer.update.own",false,"project-latest-session-31","project-latest-end-sdk-31");
                                assertEquals("UPDATED",ended.at("/payload/outcome").asText(),ended.toString());
                                latestProject.set(latestSelected);latestReceipt.set(ended);
                            }catch(Exception e){throw new IllegalStateException(e);}
                        };
                        Class.forName("com.bkanent.agent.orchestration.SupervisorToolLoopGraphTest").getMethod(
                            "verifyRecommendation31PairComposition",java.util.function.Function.class,String.class,
                            com.bkanent.common.rpc.CustomerRecommendationSourceRpcService.class,java.util.function.Supplier.class,KeyPair.class,KeyPair.class,Runnable.class)
                            .invoke(null,actualProjectSdk,binding,rpc,signed,authority,agent,prepareLatest);
                    }else Class.forName("com.bkanent.agent.orchestration.SupervisorToolLoopGraphTest").getMethod(
                        "verifyRecommendation13PairComposition",java.util.function.Function.class,String.class,
                        com.bkanent.common.rpc.CustomerRecommendationSourceRpcService.class,java.util.function.Supplier.class,KeyPair.class,KeyPair.class)
                        .invoke(null,actualProjectSdk,binding,rpc,signed,authority,agent);
                }else Class.forName("com.bkanent.agent.orchestration.SupervisorToolLoopGraphTest").getMethod(
                    "verifyCustomer45ProjectComposition",java.util.function.Function.class,String.class).invoke(null,actualProjectSdk,binding);
                projectRun=runAndSession[0];projectSession=runAndSession[1];selectedProject=java.util.Objects.requireNonNull(captured.get());
            }else selectedProject=sendOriginal(official,authority,agent,explicit,"customer.match.own",true,projectSession,"project-first-sdk");
            final String storedProjectRun=projectRun,storedProjectSession=projectSession;
            assertEquals("SUCCEEDED",selectedProject.path("status").asText(),selectedProject.toString());
            if(Boolean.getBoolean("studioCustomerMatch.loopback")){
                // 独立浏览器本轮只完成原匹配，未要求后续正式结束或改变关系。
                try(var owner=recordReadScope(authority,"123",41,50,viewScope)){
                    var recorded=records.readCurrent(storedProjectRun,storedProjectSession);
                    assertEquals(selectedProject.path("payload"),recorded);
                }
                assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record WHERE run_id=? AND session_id=?",
                    Integer.class,storedProjectRun,storedProjectSession));
                if(Boolean.getBoolean("studioCustomerClosure.loopback")){
                    assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_commit_receipt WHERE source_run_id=? AND session_id=?",
                        Integer.class,storedProjectRun,storedProjectSession));
                    var originalClosure=java.util.Objects.requireNonNull(nativeClosureRequest.get());
                    // 网关受控撤权之外，实际项目转交后让原SDK用本人原档更新权限重放旧结束，仍须由原 Customer 关系拒绝。
                    com.bkanent.customer.service.CustomerBuyerProjectRelationService.View otherBefore;
                    try(var current=recordReadScope(authority,"123",41,50,viewScope)){otherBefore=relations.get(101);}
                    try(var delegate=recordReadScope(authority,"199",99,50,transferOps)){
                        var current=relations.get(100);relations.transfer(100,new com.bkanent.customer.service.CustomerBuyerProjectRelationService.Command(
                            "native-closure-project-transfer",Long.parseLong(current.relationVersion()),current.bindingRef(),124));
                    }
                    var deniedClosure=sendOriginal(official,authority,agent,originalClosure,"customer.update.own",false,storedProjectSession,"native-closure-replay-after-transfer");
                    assertEquals("FAILED",deniedClosure.path("status").asText());assertEquals("PERMISSION_DENIED",deniedClosure.at("/payload/code").asText());
                    try(var own=recordReadScope(authority,"123",41,50,viewScope)){assertEquals(otherBefore,relations.get(101));}
                    assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM customer_demand_commit_receipt WHERE source_run_id=? AND session_id=?",
                        Integer.class,storedProjectRun,storedProjectSession));
                    var evidence=Path.of(System.getProperty("studioCustomerMatch.fixture"),"evidence.json");
                    if(Files.isRegularFile(evidence)){
                        var witness=(ObjectNode)json.readTree(Files.readString(evidence));witness.put("projectTransferReplay","PERMISSION_DENIED");witness.put("otherProjectUnchanged",true);
                        Files.writeString(evidence,witness.toString());
                    }
                }
                return;
            }
            if((Boolean.getBoolean("recommendation12.composed")||Boolean.getBoolean("recommendation13.composed"))){
                try(var owner=recordReadScope(authority,"123",41,50,viewScope)){
                    var current=records.readCurrent(storedProjectRun,storedProjectSession);
                    assertEquals(selectedProject.path("payload"),current);
                    assertEquals("RELAXED_PREFERENCES",current.at("/matches/0/matchTier").asText());
                    assertTrue(current.at("/matches/0/matchReason").asText().contains("放宽软偏好"));
                    Files.writeString(Path.of("target/recommendation12-customer-record.json"),current.toString());
                    System.out.println("COMPARISON12_CUSTOMER_CURRENT_PROJECT_REAL_RECORD_OK");
                }
            }
            if(Boolean.getBoolean("recommendation21.composed")){
                var historyKeys=new A2aAuthorizationProperties();historyKeys.setEnabled(true);
                historyKeys.setAuthorityPublicKeys(Map.of("fixture-auth",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
                historyKeys.setTrustedCallerPublicKeys(Map.of("fixture-agent",ServiceIdentityCrypto.encodePublicKey(agent.getPublic())));
                var rpc=new com.bkanent.customer.rpc.CustomerRecommendationSourceRpcServiceImpl(records,historyKeys);
                var readOnly=recordReadResponse(authority,"123",41,50,List.of("customer.read","customer.match.own","listing.read","compare.report.read.own"),"agent-service");
                var query=new com.bkanent.common.listing.RecommendationSelectionSource.CustomerQuery(storedProjectRun,storedProjectSession,
                    selectedProject.at("/payload/matchRecordId").asText(),"1",100,1,binding,selectedProject.at("/payload/demandHash").asText(),readOnly);
                var proof=com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_HISTORY,
                    query.digest(),"fixture-agent",agent.getPrivate());
                assertTrue(rpc.history(query,proof));
                var wrongOperation=com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",AuthzRpcOperation.CHECK_CUSTOMER_RECOMMENDATION_SOURCE,
                    query.digest(),"fixture-agent",agent.getPrivate());
                assertThrows(AuthzException.class,()->rpc.criteria(query,wrongOperation));
                assertThrows(AuthzException.class,()->rpc.history(query,wrongOperation));
                System.out.println("COMPARISON21_REAL_FORMAL_HISTORY_WITHOUT_CREATE_PERMISSION_OK");
            }
            if(Boolean.getBoolean("recommendation31.composed")){
                assertNotNull(latestReceipt.get());assertNotNull(latestProject.get());
                var keyProps=new A2aAuthorizationProperties();keyProps.setEnabled(true);
                keyProps.setAuthorityPublicKeys(Map.of("fixture-auth",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
                keyProps.setTrustedCallerPublicKeys(Map.of("fixture-agent",ServiceIdentityCrypto.encodePublicKey(agent.getPublic())));
                var formalProvider=new com.bkanent.customer.rpc.CustomerRecommendationSourceRpcServiceImpl(records,keyProps);
                var ops=List.of("customer.read","customer.match.own","listing.read","compare.report.create","compare.report.read.own");
                java.util.function.Supplier<com.bkanent.common.listing.RecommendationSelectionSource.CustomerQuery> sourceQuery=()->
                    new com.bkanent.common.listing.RecommendationSelectionSource.CustomerQuery(storedProjectRun,storedProjectSession,
                        selectedProject.at("/payload/matchRecordId").asText(),"1",100,1,binding,selectedProject.at("/payload/demandHash").asText(),
                        recordReadResponse(authority,"123",41,50,ops,"agent-service"));
                var query=sourceQuery.get();
                var latest=formalProvider.regenerationCriteria(query,com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",
                    AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_REGENERATION,query.digest(),"fixture-agent",agent.getPrivate()));
                var current=json.readTree(latest.criteriaJson());
                assertEquals("1200000",current.path("budgetUpperYuan").asText());
                assertEquals("1000000",selectedProject.at("/payload/effectiveCriteria/budgetUpperYuan").asText());
                assertTrue(current.at("/provenanceRefs/0").asText().startsWith("formal-demand:"+latestReceipt.get().at("/payload/demandVersion").asLong()+":"));
                Files.writeString(Path.of("target/recommendation31-formal-authoritative-criteria.json"),current.toString());
                // 同客户另一楼盘新的正式版本不能借给原楼盘；当前原报历史用权不受另项目正式更新影响。
                String otherBinding;try(var actor=recordReadScope(authority,"123",41,50,viewScope)){otherBinding=relations.get(101).bindingRef();}
                var other=explicit.deepCopy().put("workflowId","project-other-formal-31")
                    .put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
                other.withObject("/payload/criteria").put("budgetUpperYuan","1500000");
                other.withObject("/payload/projectRelation").put("relationId","101").put("bindingRef",otherBinding);
                mode.set("EMPTY");
                var otherResult=sendOriginal(official,authority,agent,other,"customer.match.own",true,"project-other-formal-session-31","project-other-formal-sdk");
                assertEquals("NO_MATCH",otherResult.at("/payload/outcome").asText(),otherResult.toString());mode.set("CANDIDATES");
                var otherRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(otherResult.at("/payload/effectiveCriteria"));
                var otherEnd=sendOriginal(official,authority,agent,endRequest("project-other-formal-31",UUID.randomUUID().toString(),otherRef),
                    "customer.update.own",false,"project-other-formal-session-31","project-other-formal-end-sdk");
                assertEquals("UPDATED",otherEnd.at("/payload/outcome").asText(),otherEnd.toString());
                var changedFormalQuery=sourceQuery.get();
                assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->formalProvider.regenerationCriteria(changedFormalQuery,com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",
                    AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_REGENERATION,changedFormalQuery.digest(),"fixture-agent",agent.getPrivate()))).code());
                assertTrue(formalProvider.history(changedFormalQuery,com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",
                    AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_HISTORY,changedFormalQuery.digest(),"fixture-agent",agent.getPrivate())));
                try(var delegate=recordReadScope(authority,"199",99,50,transferOps)){
                    var present=relations.get(100);relations.transfer(100,new com.bkanent.customer.service.CustomerBuyerProjectRelationService.Command(
                        "regeneration-31-transfer",Long.parseLong(present.relationVersion()),present.bindingRef(),124));
                }
                var revoked=sourceQuery.get();
                assertThrows(AuthzException.class,()->formalProvider.regenerationCriteria(revoked,com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",
                    AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_REGENERATION,revoked.digest(),"fixture-agent",agent.getPrivate())));
                assertThrows(AuthzException.class,()->formalProvider.history(revoked,com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",
                    AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_HISTORY,revoked.digest(),"fixture-agent",agent.getPrivate())));
                System.out.println("COMPARISON31_REAL_CUSTOMER_LATEST_FORMAL_SAME_PROJECT_BUDGET_OTHER_PROJECT_DENIED_TRANSFER_REVOKE_OK");
                // 原4.5既有用例在未开启3.1的正常Maven测试中原样运行。
                return;
            }
            var projectRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(selectedProject.at("/payload/effectiveCriteria"));
            var projectClose=endRequest(projectRun,UUID.randomUUID().toString(),projectRef);
            var savedProject=sendOriginal(official,authority,agent,projectClose,"customer.update.own",false,projectSession,"project-close-sdk");
            assertEquals("UPDATED",savedProject.at("/payload/outcome").asText(),savedProject.toString());
            // 同一原档另一楼盘的真实零候选仍只属于它；不能按同一区码或买方原档推给本次接手人。
            String otherBinding;try(var actor=recordReadScope(authority,"123",41,50,viewScope)){otherBinding=relations.get(101).bindingRef();}
            var otherProject=explicit.deepCopy().put("workflowId","project-other-zero").put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
            otherProject.withObject("/payload/projectRelation").put("relationId","101").put("bindingRef",otherBinding);
            mode.set("EMPTY");
            var otherZero=sendOriginal(official,authority,agent,otherProject,"customer.match.own",true,"project-other-session","project-other-sdk");
            assertEquals("NO_MATCH",otherZero.at("/payload/outcome").asText(),otherZero.toString());mode.set("CANDIDATES");
            var mixedBinding=otherProject.deepCopy().put("workflowId","project-wrong-binding").put("messageId",UUID.randomUUID().toString())
                .put("idempotencyKey",UUID.randomUUID().toString());
            mixedBinding.withObject("/payload/projectRelation").put("bindingRef",binding);
            assertEquals("FAILED",sendOriginal(official,authority,agent,mixedBinding,"customer.match.own",true,"project-wrong-binding","project-wrong-binding-sdk").path("status").asText());
            var projectMvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.bkanent.customer.controller.CustomerTransferredBusinessHistoryController(null,records)).build();
            String projectUrl="/customers/buyer-project-relations/100/business-history";
            for(long receiver:new long[]{124,125}){
                if(receiver==124){
                    try(var delegate=recordReadScope(authority,"199",99,50,transferOps)){
                        var current=relations.get(100);relations.transfer(100,new com.bkanent.customer.service.CustomerBuyerProjectRelationService.Command(
                            "independent-to-"+receiver,Long.parseLong(current.relationVersion()),current.bindingRef(),receiver));
                    }
                    if(Boolean.getBoolean("recommendation13.composed")){
                        // 原作者仍有一般客户匹配角色，但独立楼盘现已转交：原精确推荐不可继续拿来新建两套报告。
                        var pairKeys=new A2aAuthorizationProperties();pairKeys.setEnabled(true);
                        pairKeys.setAuthorityPublicKeys(Map.of("fixture-auth",ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
                        pairKeys.setTrustedCallerPublicKeys(Map.of("fixture-agent",ServiceIdentityCrypto.encodePublicKey(agent.getPublic())));
                        var rpc=new com.bkanent.customer.rpc.CustomerRecommendationSourceRpcServiceImpl(records,pairKeys);
                        var signed=recordReadResponse(authority,"123",41,50,List.of("customer.read","customer.match.own","listing.read","compare.report.create","compare.report.read.own"),"agent-service");
                        var query=new com.bkanent.common.listing.RecommendationSelectionSource.CustomerQuery(storedProjectRun,storedProjectSession,
                            selectedProject.at("/payload/matchRecordId").asText(),"1",100,1,binding,selectedProject.at("/payload/demandHash").asText(),signed);
                        var proof=com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",AuthzRpcOperation.CHECK_CUSTOMER_RECOMMENDATION_SOURCE,
                            query.digest(),"fixture-agent",agent.getPrivate());
                        assertThrows(AuthzException.class,()->rpc.criteria(query,proof));
                        if(Boolean.getBoolean("recommendation21.composed")){
                            var oldRead=com.bkanent.common.listing.RecommendationSelectionSource.sign("customer-service",AuthzRpcOperation.CHECK_CUSTOMER_COMPARISON_HISTORY,
                                query.digest(),"fixture-agent",agent.getPrivate());
                            assertThrows(AuthzException.class,()->rpc.history(query,oldRead));
                            System.out.println("COMPARISON21_REAL_CUSTOMER_PROJECT_TRANSFER_REVOKES_HISTORICAL_SOURCE_OK");
                        }
                        System.out.println("COMPARISON13_REAL_CUSTOMER_PROJECT_TRANSFER_REVOKES_ORIGINAL_SELECTION_SOURCE_OK");
                    }
                }else{
                    // B 离店，复用正式 HR 的 PROJECT 责任 CAS，不另造“二次转交”流程。
                    transfer.handoffReceivedProject();
                    try(var pending=recordReadScope(authority,"125",43,50,viewScope)){
                        assertThrows(AuthzException.class,()->records.readProjectHistory(100,null,10));
                    }
                    transfer.centrallyComplete();
                }
                try(var newOwner=recordReadScope(authority,Long.toString(receiver),receiver-82,50,viewScope)){
                    var response=projectMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(projectUrl)).andReturn().getResponse();
                    assertEquals(200,response.getStatus(),response.getContentAsString());var items=json.readTree(response.getContentAsByteArray()).at("/data/items");
                    assertEquals(1,items.size());var item=items.get(0);
                    if(receiver==124){
                        assertEquals("legacy-local",item.at("/matches/0/listingRef/sourceSystem").asText());
                        assertEquals("legacy-local",item.at("/candidateAvailability/0/listingRef/sourceSystem").asText());
                        System.out.println("CUSTOMER45_SYNTHETIC_HTTP_ITEM="+item);
                    }
                    assertEquals(selectedProject.at("/payload/matchRecordId"),item.get("recordId"));assertEquals("123",item.path("originalActor").asText());
                    assertEquals((Boolean.getBoolean("recommendation12.composed")||Boolean.getBoolean("recommendation13.composed"))?4:2,item.path("formalDemand").size());assertEquals(item.path("effectiveCriteria"),item.path("formalDemand"));
                    assertFalse(item.has("sourceSessionId"));assertFalse(item.has("sourceRunId"));
                    assertFalse(item.has("provenanceRefs"));assertFalse(item.path("formalDemand").has("intention"));
                    assertThrows(AuthzException.class,()->records.readProjectHistory(101,null,10));
                    assertThrows(AuthzException.class,()->records.readHistory(storedProjectRun,storedProjectSession,null));
                }
                try(var prior=recordReadScope(authority,Long.toString(receiver-1),receiver-83,50,viewScope)){
                    assertThrows(AuthzException.class,()->records.readProjectHistory(100,null,10));
                }
                try(var revoked=recordReadScope(authority,Long.toString(receiver),receiver-82,50,List.of("customer.read"))){
                    assertThrows(AuthzException.class,()->records.readProjectHistory(100,null,10));
                }
            }
            try(var original=recordReadScope(authority,"123",41,50,viewScope)){
                var other=records.readProjectHistory(101,null,10).path("items");assertEquals(1,other.size());
                assertEquals("NO_MATCH",other.get(0).path("outcome").asText());assertTrue(other.get(0).path("demandVersion").isNull());
                assertFalse(other.get(0).has("formalDemand"));assertEquals(otherZero.at("/payload/matchRecordId"),other.get(0).get("recordId"));
            }
            var wrongProject=explicit.deepCopy().put("workflowId","project-revoked");
            assertEquals("FAILED",sendOriginal(official,authority,agent,wrongProject,"customer.match.own",true,"wrong-project","wrong-project-sdk").path("status").asText());
            assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM customer_project_match_binding",Integer.class));
            System.out.println("CUSTOMER45_REAL_SDK_EXPLICIT_RELATION_FORMAL_PROJECTION_A_B_C_NO_OTHER_PROJECT_OR_UNKNOWN_HISTORY_OK");
            var originalMatchRows=jdbc.queryForList("SELECT * FROM customer_match_record ORDER BY record_id");
            var originalDemandRows=jdbc.queryForList("SELECT * FROM customer_demand_revision ORDER BY customer_id,demand_version");
            org.springframework.test.util.ReflectionTestUtils.setField(records,"transferredAccess",transfer.access);
            var transferredDemands=new com.bkanent.customer.service.CustomerTransferredDemandHistoryService(jdbc,json,baseline,transfer.access);
            var historyMvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.bkanent.customer.controller.CustomerTransferredBusinessHistoryController(transferredDemands,records)).build();
            String fullHistory="/customers/1/transferred-business-history/";
            var demandOp=List.of("customer.read");var matchOp=List.of("customer.match.own","listing.read");
            var fullOp=List.of("customer.read","customer.match.own","listing.read");
            // 原档未交接、仅本地已写、无目标业务权限均不能冒称合法空历史。
            try(var scope=recordReadScope(authority,"123",41,50,fullOp)){
                assertEquals(403,historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"demands")).andReturn().getResponse().getStatus());
            }
            transfer.transfer(123,41,124,42);
            assertEquals(124L,domain.getById(1L).getOwnerUserId());
            try(var scope=recordReadScope(authority,"124",42,50,fullOp)){
                assertEquals(409,historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"demands")).andReturn().getResponse().getStatus());
            }
            transfer.centrallyComplete();
            try(var scope=recordReadScope(authority,"124",42,50,demandOp)){
                var response=historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"demands").param("limit","1")).andReturn().getResponse();
                assertEquals(200,response.getStatus(),response.getContentAsString());
                var page=json.readTree(response.getContentAsString()).path("data");
                assertEquals("5",page.path("roleVersion").textValue());
                assertEquals(1,page.path("items").size());assertTrue(page.path("items").get(0).has("formalDemand"));
                var seen=new java.util.HashSet<String>();
                while(true){
                    for(var item:page.path("items")){
                        assertTrue(seen.add(item.path("demandVersion").textValue()));assertEquals(7,item.path("formalDemand").size());
                        assertFalse(item.has("compatibility"));assertFalse(item.has("sourceRefs"));
                        if("CONVERSATION_FINALIZE".equals(item.path("sourceKind").textValue())){
                            assertEquals("123",item.path("originalActor").textValue());assertTrue(item.path("sourceSessionId").isTextual());
                        }
                    }
                    if(page.path("nextCursor").isNull())break;
                    page=transferredDemands.read(1,page.path("nextCursor").textValue(),1);
                }
                assertEquals(baseline.published(1).version(),seen.size());
                assertEquals(403,historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"matches")).andReturn().getResponse().getStatus());
                assertEquals(403,historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/2/transferred-business-history/demands")).andReturn().getResponse().getStatus());
            }
            recordCheckMode.set("STALE");
            try(var scope=recordReadScope(authority,"124",42,50,matchOp)){
                var response=historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"matches").param("limit","1")).andReturn().getResponse();
                assertEquals(200,response.getStatus(),response.getContentAsString());
                var page=json.readTree(response.getContentAsString()).path("data");var seen=new java.util.HashSet<String>();boolean staleCandidate=false;
                while(true){
                    for(var item:page.path("items")){
                        assertTrue(seen.add(item.path("recordId").textValue()));
                        assertEquals("123",item.path("originalActor").textValue());assertTrue(item.path("sourceSessionId").isTextual());
                        assertFalse(item.path("effectiveCriteria").has("provenanceRefs"));assertFalse(item.has("selection"));
                        for(var candidate:item.path("candidateAvailability")){assertEquals("STALE",candidate.path("status").textValue());staleCandidate=true;}
                    }
                    if(page.path("nextCursor").isNull())break;
                    page=records.readTransferredMatches(1,page.path("nextCursor").textValue(),1);
                }
                assertTrue(staleCandidate);
                assertEquals(jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record r WHERE customer_id=1 AND company_id=50 AND NOT EXISTS(SELECT 1 FROM customer_project_match_binding b WHERE b.record_id=r.record_id)",Integer.class),seen.size());
                assertFalse(seen.contains(selectedProject.at("/payload/matchRecordId").asText()));
                assertThrows(AuthzException.class,()->records.readHistory("original-record-match",SESSION,null));
                assertEquals(403,historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"demands")).andReturn().getResponse().getStatus());
            }
            try(var scope=recordReadScope(authority,"123",41,50,fullOp)){
                assertEquals(403,historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"demands")).andReturn().getResponse().getStatus());
            }
            try(var scope=recordReadScope(authority,"124",42,51,fullOp)){
                assertEquals(403,historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"demands")).andReturn().getResponse().getStatus());
            }
            transfer.transfer(124,42,125,43);assertEquals(125L,domain.getById(1L).getOwnerUserId());
            transfer.centrallyComplete();
            try(var scope=recordReadScope(authority,"125",43,50,fullOp)){
                var page=transferredDemands.read(1,null,50);
                assertEquals("6",page.path("roleVersion").textValue());assertTrue(page.path("items").size()>1);
                assertTrue(records.readTransferredMatches(1,null,10).path("items").size()>0);
                transfer.withholdLatest();
                assertThrows(AuthzException.class,()->transferredDemands.read(1,null,50));
                transfer.centrallyComplete();
            }
            try(var scope=recordReadScope(authority,"124",42,50,fullOp)){
                assertEquals(403,historyMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(fullHistory+"demands")).andReturn().getResponse().getStatus());
            }
            assertEquals(originalMatchRows,jdbc.queryForList("SELECT * FROM customer_match_record ORDER BY record_id"));
            assertEquals(originalDemandRows,jdbc.queryForList("SELECT * FROM customer_demand_revision ORDER BY customer_id,demand_version"));
            System.out.println("CUSTOMER45_REAL_SDK_ORIGINAL_RECORDS_FORMAL_HR_A_B_C_DEMAND_MATCH_PAGES_REVOKE_PRIVATE_BOUNDARIES_OK");

        });
    }

    private ObjectNode endRequest(String run,String id,com.bkanent.common.a2a.workflow.MatchingDemandRuntime.Reference ref){
        var r=request("1",false).put("workflowId",run).put("action","customer.demand.finalize")
                .put("idempotencyKey",id).put("messageId",id);
        r.putObject("payload").put("customerId","1").put("closureId",id).put("endEventRef","closure:"+id)
                .put("sourceRunId",run).put("acceptedMessageSequence",101).put("runtimeRevision",ref.revision())
                .put("baseDemandVersion",ref.baseline()).put("expectedRoleVersion",ref.role()).put("runtimeRef",ref.value());
        return r;
    }

    private ObjectNode resumeRequest(JsonNode initial,JsonNode wait){
        String message=UUID.randomUUID().toString();
        var request=json.createObjectNode().put("schemaVersion","1.0").put("kind","RESUME_HUMAN").put("messageId",message)
                .put("workflowId",initial.path("workflowId").asText()).put("sourceAgent","supervisor").put("targetAgent","customer-agent")
                .put("action",ACTION).put("contractVersion","1.0").put("sentAt",Instant.now().toString())
                .put("inReplyTo",wait.path("messageId").asText());
        var actual=wait.path("payload");
        var payload=request.putObject("payload").put("agentTaskId",initial.path("messageId").asText())
                .put("challengeId",actual.path("challengeId").asText()).put("approvalId",UUID.randomUUID().toString())
                .put("decisionId",message).put("humanAction",actual.path("humanAction").asText()).put("decision","CONFIRM");
        payload.set("subject",actual.path("subject").deepCopy());
        payload.putObject("answers").putObject("criteria").put("budgetUpperYuan","3000000").putArray("regionRefs").add("440106");
        return request;
    }

    private ObjectNode runtimeRequest(String run,long revision,JsonNode previous){
        var request=request("1",false).put("workflowId",run);
        var runtime=request.withObject("/payload").putObject("runtime").put("expectedRevision",revision);
        if(previous!=null)runtime.set("previousCriteria",previous.deepCopy());
        return request;
    }
    @SuppressWarnings("unchecked")
    private <T>T transactional(T target,JdbcTemplate jdbc,String... methods){
        var proxy=new org.springframework.transaction.interceptor.TransactionProxyFactoryBean();
        proxy.setTarget(target);proxy.setProxyTargetClass(true);
        proxy.setTransactionManager(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        var attributes=new java.util.Properties();
        for(String method:methods)attributes.setProperty(method,"PROPAGATION_REQUIRED,-java.lang.Exception");
        proxy.setTransactionAttributes(attributes);proxy.afterPropertiesSet();
        return (T)proxy.getObject();
    }

    private AuthzRequestScope.Scope recordReadScope(KeyPair authority,String actor,long broker,long company,List<String> operations){
        return AuthzRequestScope.verifyAndOpenForwarded(recordReadResponse(authority,actor,broker,company,operations,"customer-service"),"customer-service",
                Map.of("fixture-auth",authority.getPublic()),Instant.now());
    }
    private AuthzResponse recordReadResponse(KeyPair authority,String actor,long broker,long company,List<String> operations,String audience){
        long now=Instant.now().getEpochSecond();String nonce=nonce();
        var identities=Map.of("BROKER",broker,AuthzContract.COMPANY_IDENTITY,company);
        var permissions=operations.stream().toList();
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(actor,1,1,false,permissions,null,identities,
                "Ed25519","fixture-auth",null),authority.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext(actor,1,0,hash,operations,audience,"record-http",
                null,null,HASH,HASH,nonce,now,now+60,now+60,identities,"Ed25519","fixture-auth",null),authority.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(actor,1,0,AuthorizationStatus.ACTIVE,hash,now,now+20,nonce,
                "Ed25519","fixture-auth",null),authority.getPrivate());
        return new AuthzResponse(snapshot,context,freshness);
    }
    private static final String READ_SECRET="synthetic-customer-match-read-secret-012345678901";
    private com.bkanent.common.listing.ListingBuyerMatchRead.Reply controlledSource(
            com.bkanent.common.rag.RagContextAuthorizedBuyerMatchReadRequest r,com.bkanent.common.rag.RagAuthEnvelope a,
            String mode,java.util.concurrent.atomic.AtomicReference<com.bkanent.common.listing.ListingBuyerMatchRead.Reply> last){
        var key=new com.bkanent.common.rag.RagSigningKey("customer-read-current","customer-service",null,Set.of(com.bkanent.common.rag.RagOperation.READ),READ_SECRET.getBytes(StandardCharsets.UTF_8));
        com.bkanent.common.rag.RagRequestSigner.verify(a,com.bkanent.common.rag.RagCanonicalHash.requestHash(r),"listing-master-service",
                com.bkanent.common.rag.RagOperation.READ,r.requestId(),null,key,Instant.now());
        assertEquals(1L,r.customerId());assertEquals("customer.match.own",r.matchOperation());
        assertTrue(r.authorizationContext().allowedOperations().contains("listing.read"));
        if("OLD_REPLY".equals(mode))return last.get();
        var q=r.query();
        var items=new java.util.ArrayList<com.bkanent.common.listing.ListingSnapshotBatchReadItem>();
        String next=null;
        if(!"EMPTY".equals(mode)&&!"440105".equals(q.districtCode())){
            if(q.check()){
                for(var expected:q.refs()){
                    String id=expected.listingRef().sourceId();
                    if("UNAVAILABLE".equals(mode)){items.add(new com.bkanent.common.listing.ListingSnapshotBatchReadItem(expected.listingRef(),com.bkanent.common.listing.ListingSourceStatus.UNAVAILABLE,null));continue;}
                    if(!"91".equals(id)&&!("RANKING".equals(mode)&&List.of("94","95").contains(id))){
                        items.add(new com.bkanent.common.listing.ListingSnapshotBatchReadItem(expected.listingRef(),
                                "92".equals(id)?com.bkanent.common.listing.ListingSourceStatus.NOT_ACCESSIBLE:com.bkanent.common.listing.ListingSourceStatus.STALE,null));continue;
                    }
                    var actual=controlledSnapshot(id,q);
                    assertEquals(expected.revision(),actual.revision());assertEquals(expected.contentHash(),actual.contentHash());
                    items.add(new com.bkanent.common.listing.ListingSnapshotBatchReadItem(actual.listingRef(),com.bkanent.common.listing.ListingSourceStatus.CURRENT,actual));
                }
            }else{
                List<String> ids;
                if("RANKING".equals(mode))ids=q.cursor()==null?List.of("94","95"):List.of("91","92","93");
                else ids=q.cursor()==null?List.of("91"):List.of("92","93");
                if(q.cursor()==null)next="controlled-next";
                for(String id:ids){
                    var actual=controlledSnapshot(id,q);
                    items.add(new com.bkanent.common.listing.ListingSnapshotBatchReadItem(actual.listingRef(),com.bkanent.common.listing.ListingSourceStatus.CURRENT,actual));
                }
            }
        }
        var reply=new com.bkanent.common.listing.ListingBuyerMatchRead.Reply(r.requestId(),items,next);
        long now=Instant.now().getEpochSecond();
        var proof=com.bkanent.common.rag.RagRequestSigner.sign(new com.bkanent.common.rag.RagAuthEnvelope(1,"customer-read-current","customer-service",
                "listing-master-service",com.bkanent.common.rag.RagOperation.READ,r.requestId(),com.bkanent.common.rag.RagCanonicalHash.buyerMatchReplyHash(a.requestHash(),reply),
                com.bkanent.common.rag.RagActorMode.USER,a.actorId(),now,a.expiresAtEpochSecond(),null,null),READ_SECRET.getBytes(StandardCharsets.UTF_8));
        var signed=new com.bkanent.common.listing.ListingBuyerMatchRead.Reply(r.requestId(),items,next,proof);last.set(signed);return signed;
    }
    private com.bkanent.common.listing.ListingSourceSnapshot controlledSnapshot(String id,com.bkanent.common.listing.ListingBuyerMatchRead.Query query){
        var ref=new com.bkanent.common.listing.ListingRef("legacy-local",id);
        String price="3000000".equals(query.budgetUpperYuan())?"3000000":"900000";
        String area="94".equals(id)?"80":"95".equals(id)?null:"100";
        var facts=new com.bkanent.common.listing.ListingSnapshotFacts("合成房源",area,new com.bkanent.common.listing.ListingMoney(price,"CNY",com.bkanent.common.listing.ListingMoney.Unit.YUAN),
                Map.of("districtCode",query.districtCode(),"layout","三房两厅","status","ON_SALE","address","合成地址"),List.of());
        return com.bkanent.common.listing.ListingSnapshotFactory.create(ref,"listing-v5",Instant.now(),
                com.bkanent.common.listing.ListingDataMode.UNKNOWN,"legacy-local",facts);
    }

    private ObjectNode request(String id,boolean criteria){
        String key=UUID.randomUUID().toString();
        var request=json.createObjectNode().put("schemaVersion","1.0").put("kind","REQUEST").put("messageId",key)
                .put("workflowId",RUN).put("sourceAgent","supervisor").put("targetAgent","customer-agent")
                .put("action",ACTION).put("contractVersion","1.0").put("sentAt",Instant.now().toString()).put("idempotencyKey",key);
        ObjectNode payload=request.putObject("payload").put("customerId",id);
        if(criteria)payload.putObject("criteria").put("budgetUpperYuan","1000000").putArray("regionRefs").add("440106");
        return request;
    }
    private JsonNode send(JsonRpcA2aRequestHandler official,KeyPair authority,KeyPair agent,ObjectNode request,String operation)throws Exception{
        return send(official,authority,agent,request,operation,true);
    }
    private JsonNode send(JsonRpcA2aRequestHandler official,KeyPair authority,KeyPair agent,
                          ObjectNode request,String operation,boolean listingRead)throws Exception{
        return sendOriginal(official,authority,agent,request,operation,listingRead,SESSION,UUID.randomUUID().toString());
    }
    private JsonNode sendOriginal(JsonRpcA2aRequestHandler official,KeyPair authority,KeyPair agent,
                          ObjectNode request,String operation,boolean listingRead,String sessionId,String taskId)throws Exception{
        var rpc=UUID.randomUUID().toString();
        String runId=request.path("workflowId").textValue();
        var message=new Message(Message.Role.USER,List.of(new DataPart(json.convertValue(request,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}))),
                request.path("messageId").textValue(),sessionId,taskId,List.of(),Map.of());
        String wire=Utils.OBJECT_MAPPER.writeValueAsString(new SendMessageRequest(rpc,
                new MessageSendParams(message,new MessageSendConfiguration(List.of("application/json"),0,null,true),Map.of())));
        long now=Instant.now().getEpochSecond();String nonce=nonce(),freshNonce=nonce();
        var marker=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reopenReference(request.path("payload"));
        boolean history=marker!=null&&marker.value().startsWith("history-demand:");
        var operations=history?List.of(operation,"listing.read","agent.chat.use"):listingRead?List.of(operation,"listing.read"):List.of(operation);
        long deadline=history?historyDeadline(runId):now+120;
        var context=AuthzSignature.sign(new AuthorizationContext("123",1,0,HASH,operations,"agent-service","fixture-original",
                runId,sessionId,HASH,HASH,nonce,now,Math.min(now+120,deadline),deadline,Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,50L),
                "Ed25519","fixture-auth",null),authority.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness("123",1,0,AuthorizationStatus.ACTIVE,HASH,now,now+20,nonce,
                "Ed25519","fixture-auth",null),authority.getPrivate());
        var binding=new DelegationBinding("agent-service","customer-service","123",List.of(operation),runId,taskId,rpc,
                AuthzCanonicalHash.bodyHash(wire.getBytes(StandardCharsets.UTF_8)),context.policyDigest(),freshNonce,now,now+14);
        var proof=AuthzSignature.sign(new CallerProof("agent-service","customer-service",AuthzRpcOperation.VALIDATE_DELEGATION,rpc,
                AuthzCanonicalHash.delegationRequestHash(context,binding),freshNonce,now,now+14,"Ed25519","fixture-agent",null),agent.getPrivate());
        var headers=mock(ServerRequest.Headers.class);
        when(headers.header(BeaconA2aHttpClient.AUTHORIZATION_HEADER)).thenReturn(List.of(AuthzWireCodec.encodeDelegatedAuthorizationRequest(
                new DelegatedAuthorizationRequest(context,freshness,binding,proof))));
        var answer=official.onHandler(wire,headers);
        var response=assertInstanceOf(SendMessageResponse.class,answer);
        var task=assertInstanceOf(Task.class,response.getResult());
        assertEquals(taskId,task.getId());assertEquals(sessionId,task.getContextId());
        assertNotNull(task.getArtifacts(),"真实SDK终态："+task.getStatus().state());
        assertEquals(1,task.getArtifacts().size());
        Artifact artifact=task.getArtifacts().get(0);
        var result=json.valueToTree(assertInstanceOf(DataPart.class,artifact.parts().get(0)).getData());
        TaskState expected=switch(result.path("status").asText()){
            case "WAITING_HUMAN"->TaskState.INPUT_REQUIRED;
            case "FAILED"->TaskState.FAILED;
            case "SUCCEEDED"->TaskState.COMPLETED;
            default->throw new AssertionError("Unexpected status");
        };
        assertEquals(expected,task.getStatus().state());
        assertEquals(expected.isFinal()?"result":"business-wait",artifact.name());
        assertEquals(Map.of("terminal",expected.isFinal()),artifact.metadata());
        new WorkflowContractRegistry().validateResponse("customer-agent",request.path("action").asText(),"1.0",request,result);
        return result;
    }
    private String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));}
}
