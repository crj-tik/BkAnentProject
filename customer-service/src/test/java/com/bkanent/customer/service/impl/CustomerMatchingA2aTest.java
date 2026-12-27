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
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var authority=keys.generateKeyPair();var agent=keys.generateKeyPair();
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
            // 独立组合测试仅增加测试运行 classpath，不引入服务间生产 Maven 依赖。
            int expectedRows=3;
            if(Boolean.getBoolean("customer43.composed")){
                java.util.function.Function<Map<String,Object>,JsonNode> actualSdk=call->{
                    try{
                        String scenario=(String)call.get("scenario");
                        mode.set(switch(scenario){case "zero"->"EMPTY";case "failure"->"UNAVAILABLE";default->"CANDIDATES";});
                        return sendOriginal(official,authority,agent,(ObjectNode)call.get("request"),"customer.match.own",true,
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
                Class.forName("com.bkanent.agent.orchestration.SupervisorToolLoopGraphTest")
                        .getMethod("verifyCustomer43Composition",java.util.function.Function.class,java.util.function.BiFunction.class)
                        .invoke(null,actualSdk,actualDetail);
                expectedRows+=2;
                assertEquals(expectedRows,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record",Integer.class));
            }
            jdbc.update("UPDATE customer_profile_role SET role_version=4 WHERE profile_id=1");
            try(var scope=recordReadScope(authority,"123",41L,50L,List.of("customer.match.own","listing.read"))){
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-match",SESSION));
                assertThrows(AuthzException.class,()->records.readCurrent("original-record-zero",SESSION));
            }
            assertEquals(expectedRows,jdbc.queryForObject("SELECT COUNT(*) FROM customer_match_record",Integer.class));
            System.out.println("CUSTOMER43_REAL_SDK_H2_ORIGINAL_DURABLE_MATCH_AND_ZERO_CURRENT_EXACT_SCOPE_READBACK_OK");
            System.out.println("CUSTOMER43_REAL_SDK_ORIGINAL_REPLAY_AND_CONCURRENT_SINGLE_DURABLE_RESULT_OK");

        });
    }

    private AuthzRequestScope.Scope recordReadScope(KeyPair authority,String actor,long broker,long company,List<String> operations){
        long now=Instant.now().getEpochSecond();String nonce=nonce();
        var identities=Map.of("BROKER",broker,AuthzContract.COMPANY_IDENTITY,company);
        var permissions=operations.stream().filter(code->!AuthzOperationPolicy.isBaseline(code)).toList();
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(actor,1,1,false,permissions,null,identities,
                "Ed25519","fixture-auth",null),authority.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext(actor,1,0,hash,operations,"customer-service","record-http",
                null,null,HASH,HASH,nonce,now,now+60,now+60,identities,"Ed25519","fixture-auth",null),authority.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(actor,1,0,AuthorizationStatus.ACTIVE,hash,now,now+20,nonce,
                "Ed25519","fixture-auth",null),authority.getPrivate());
        return AuthzRequestScope.verifyAndOpenForwarded(new AuthzResponse(snapshot,context,freshness),"customer-service",
                Map.of("fixture-auth",authority.getPublic()),Instant.now());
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
        if(!"EMPTY".equals(mode)){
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
        var context=AuthzSignature.sign(new AuthorizationContext("123",1,0,HASH,listingRead?List.of(operation,"listing.read"):List.of(operation),"agent-service","fixture-original",
                runId,sessionId,HASH,HASH,nonce,now,now+120,now+120,Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,50L),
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
        new WorkflowContractRegistry().validateResponse("customer-agent",ACTION,"1.0",request,result);
        return result;
    }
    private String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));}
}
