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

        var domain=mock(CustomerDomainService.class);
        var roles=new CustomerProfileRoleStore(jdbc);
        doAnswer(i->roles.requireWorkflowMatch(i.getArgument(0))).when(domain).requireWorkflowMatchRole(any(CustomerEntity.class));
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
        var handler=new CustomerMatchingWorkflowHandler(management,json,container.getBeanProvider(CustomerMatchingWorkflowHandler.CompletedMatchingFacts.class));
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
            assertEquals("MATCHING_FACTS_NOT_READY",notReady.at("/payload/code").textValue());
            var absent=send(official,authority,agent,request("1",true),"customer.match.own");
            assertEquals("MATCHING_FACTS_NOT_READY",absent.at("/payload/code").textValue());
            assertEquals("PERMISSION_DENIED",send(official,authority,agent,request("2",false),"customer.match.own").at("/payload/code").textValue());
            assertEquals("PERMISSION_DENIED",send(official,authority,agent,request("3",false),"customer.match.all").at("/payload/code").textValue());
            assertEquals("PERMISSION_DENIED",send(official,authority,agent,request("4",false),"customer.match.all").at("/payload/code").textValue());
            assertEquals("PERMISSION_DENIED",send(official,authority,agent,request("1",false),"customer.read.all").at("/payload/code").textValue());
            assertEquals("WAITING_HUMAN",send(official,authority,agent,request("2",false),"customer.match.all").path("status").textValue());
            var count=new java.util.concurrent.atomic.AtomicInteger();
            container.registerSingleton("controlledCompletedFacts",(CustomerMatchingWorkflowHandler.CompletedMatchingFacts)(id,revision,criteria)->{
                assertEquals(1L,id);assertEquals(3L,revision);int call=count.incrementAndGet();
                ObjectNode result=json.createObjectNode().put("customerId",Long.toString(id)).put("demandHash",HASH)
                        .put("observedAt",Instant.now().toString()).put("outcome",call==1?"NO_MATCH":"MATCHED")
                        .put("matchRecordId","controlled-fixture-record-"+call);
                var matches=result.putArray("matches");
                if(call==1)result.put("reason","受控成功零候选");
                else{
                    var item=matches.addObject().put("listingVersion","controlled-version").put("observedAt",Instant.now().toString())
                            .put("listingStatus","ON_SALE").put("matchReason","受控匹配理由")
                            .put("regionRef","synthetic-region").put("matchTier","EXACT_PREFERENCES");
                    item.putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId","91");
                    item.putObject("summary").put("title","合成房源").putNull("address").putNull("layout")
                            .putNull("areaSquareMetres").put("askingPriceYuan","900000");
                    item.putArray("preferenceDifferences");
                    // 第三次故意缺原业务记录，真实入口必须拒而不是成功。
                    if(call==3)result.remove("matchRecordId");
                    if(call==4)((ObjectNode)item.path("summary")).put("askingPriceYuan","1000001");
                    if(call==5)item.put("regionRef","different-region");
                    if(call==6)item.putObject("layoutFacts").put("bedrooms",2).put("livingRooms",2);
                    if(call==7){item.put("regionRef","440106");item.putObject("layoutFacts").put("bedrooms",3).put("livingRooms",2);
                        ((ObjectNode)item.path("summary")).put("askingPriceYuan","3000000");}

                }
                result.set("effectiveCriteria",criteria);return result;
            });
            var completed=send(official,authority,agent,request("1",true),"customer.match.own");
            assertEquals("SUCCEEDED",completed.path("status").textValue());
            assertEquals("NO_MATCH",completed.at("/payload/outcome").textValue());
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
            assertEquals(7,count.get());
            assertEquals(18,jdbc.queryForObject("SELECT COUNT(*) FROM a2a_task_owner",Integer.class));
            verifyNoInteractions(listings);
            assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile_role",Integer.class));
            System.out.println("CUSTOMER22_REAL_SIGNED_SDK_PARTIAL_WAIT_ARCHIVE_EXPLICIT_UNIT_HARD_CONDITIONS_AND_OLD_ROLE_SCOPE_OK");
        });
    }

    private ObjectNode request(String id,boolean criteria){
        String key=UUID.randomUUID().toString();
        var request=json.createObjectNode().put("schemaVersion","1.0").put("kind","REQUEST").put("messageId",key)
                .put("workflowId",RUN).put("sourceAgent","supervisor").put("targetAgent","customer-agent")
                .put("action",ACTION).put("contractVersion","1.0").put("sentAt",Instant.now().toString()).put("idempotencyKey",key);
        ObjectNode payload=request.putObject("payload").put("customerId",id);
        if(criteria)payload.putObject("criteria").put("budgetUpperYuan","1000000").putArray("regionRefs").add("synthetic-region");
        return request;
    }
    private JsonNode send(JsonRpcA2aRequestHandler official,KeyPair authority,KeyPair agent,
                          ObjectNode request,String operation)throws Exception{
        var taskId=UUID.randomUUID().toString();var rpc=UUID.randomUUID().toString();
        var message=new Message(Message.Role.USER,List.of(new DataPart(json.convertValue(request,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}))),
                request.path("messageId").textValue(),SESSION,taskId,List.of(),Map.of());
        String wire=Utils.OBJECT_MAPPER.writeValueAsString(new SendMessageRequest(rpc,
                new MessageSendParams(message,new MessageSendConfiguration(List.of("application/json"),0,null,true),Map.of())));
        long now=Instant.now().getEpochSecond();String nonce=nonce(),freshNonce=nonce();
        var context=AuthzSignature.sign(new AuthorizationContext("123",1,0,HASH,List.of(operation),"agent-service","fixture-original",
                RUN,SESSION,HASH,HASH,nonce,now,now+120,now+120,Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,50L),
                "Ed25519","fixture-auth",null),authority.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness("123",1,0,AuthorizationStatus.ACTIVE,HASH,now,now+20,nonce,
                "Ed25519","fixture-auth",null),authority.getPrivate());
        var binding=new DelegationBinding("agent-service","customer-service","123",List.of(operation),RUN,taskId,rpc,
                AuthzCanonicalHash.bodyHash(wire.getBytes(StandardCharsets.UTF_8)),context.policyDigest(),freshNonce,now,now+14);
        var proof=AuthzSignature.sign(new CallerProof("agent-service","customer-service",AuthzRpcOperation.VALIDATE_DELEGATION,rpc,
                AuthzCanonicalHash.delegationRequestHash(context,binding),freshNonce,now,now+14,"Ed25519","fixture-agent",null),agent.getPrivate());
        var headers=mock(ServerRequest.Headers.class);
        when(headers.header(BeaconA2aHttpClient.AUTHORIZATION_HEADER)).thenReturn(List.of(AuthzWireCodec.encodeDelegatedAuthorizationRequest(
                new DelegatedAuthorizationRequest(context,freshness,binding,proof))));
        var answer=official.onHandler(wire,headers);
        var response=assertInstanceOf(SendMessageResponse.class,answer);
        var task=assertInstanceOf(Task.class,response.getResult());
        assertEquals(taskId,task.getId());assertEquals(SESSION,task.getContextId());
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
