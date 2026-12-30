package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.SupervisorRecommendationService;
import com.bkanent.common.agent.AgentTaskInvokeResponse;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static com.bkanent.agent.studio.StudioConversationRecommendationService.*;

/**
 * 同一真实 V3 工作与独立 Listing 业务库。原 Listing签名SDK、候选及报告原存储实际运行；
 * 此装配只隔离真实模型、异步编排入账及签发边界，不把伪造领域成功当事实。
 */
public class StudioConversationRecommendationDomainIT {
    private static final String OWNER="123";
    private static final List<String> RIGHTS=List.of("agent.workflow.artifact.read","agent.workflow.read",
            "listing.read","compare.report.create","compare.report.read.own");
    private final StudioV3IngressFixture f;
    private final KeyPair authority,caller;
    private final SupervisedWorkflowTransport transport=mock(SupervisedWorkflowTransport.class);
    private final AgentExecutionBindingCoordinator binder=mock(AgentExecutionBindingCoordinator.class);
    private final StudioListingReader listings=mock(StudioListingReader.class);
    private final StudioArtifactsService artifacts;
    private final StudioCommandService commands;
    private final String work,cid,run,session,anotherCid,anotherWork,anotherRun;
    private final long context;
    StudioConversationRecommendationDomainIT() throws Exception{
        f=new StudioV3IngressFixture();
        authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        caller=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        when(f.identity.owner()).thenReturn(OWNER);
        when(f.identity.authenticated()).thenReturn(new AuthenticatedPrincipal(Long.valueOf(OWNER)));
        when(f.identity.can(anyString())).thenAnswer(i->{
            var scoped=AgentAuthorizationScope.current();
            return scoped!=null&&AuthzOperationPolicy.allows(i.getArgument(0),scoped.session().context().allowedOperations(),scoped.session().snapshot().permissions());
        });
        var first=create("first");
        cid=first.get("cid").toString();work=first.get("work").toString();run=first.get("run").toString();
        session=first.get("session").toString();context=((Number)first.get("context")).longValue();
        var other=create("other");anotherCid=other.get("cid").toString();anotherWork=other.get("work").toString();anotherRun=other.get("run").toString();
        artifacts=new StudioArtifactsService(f.db,f.json,f.queries,f.workspaces,listings);
        commands=new StudioCommandService(f.db,f.json,f.workspaces,artifacts,listings);
    }
    private Map<String,Object> create(String key){
        var c=f.conversations.create(OWNER,Map.of("requestId","conversation-"+key));
        String cid=c.get("conversationId").toString();
        var w=f.workspaces.create(OWNER,Map.of("requestId","work-"+key,"goal","广州三房推荐并比较"));
        String work=w.get("workId").toString();
        f.db.transaction(()->{f.conversations.linkCreatedWork(OWNER,cid,work);return null;});
        var accepted=f.workspaces.submitConversation(OWNER,work,Map.of("requestId","run-"+key,"message","按条件推荐",
                "expectedContextRevision",w.get("contextRevision"),"mode","NEW"),true);
        return Map.of("cid",cid,"work",work,"run",accepted.get("runId"),"session",w.get("sessionId"),"context",w.get("contextRevision"));
    }
    private StudioConversationRecommendationService connect(Object probe)throws Exception{
        var ports=new StaticListableBeanFactory();
        ports.addBean("listing",probe);
        var auth=mock(AgentAuthorizationProperties.class);
        when(auth.isEnabled()).thenReturn(true);when(auth.getKeyId()).thenReturn("fixture-agent");when(auth.signingKey()).thenReturn(caller.getPrivate());
        var source=new StudioRecommendationSourceReader(ports.getBeanProvider(CustomerRecommendationSourceRpcService.class),
                ports.getBeanProvider(ListingRecommendationSourceRpcService.class),auth,f.mapper);
        ReflectionTestUtils.setField(artifacts,"pairSourceReader",source);ReflectionTestUtils.setField(artifacts,"pairTransport",transport);
        ReflectionTestUtils.setField(commands,"pairs",new StudioRecommendationPairService(f.db,f.json,artifacts,f.workspaces,source,binder,transport,f.mapper));
        when(transport.recommendationConfigured()).thenReturn(true);
        when(transport.exchangeListingRecommendation(anyString(),eq(session),any())).thenAnswer(inv->exchange(probe,inv.getArgument(2),"listing.read"));
        when(transport.exchangeListingComparisonPair(anyString(),eq(session),any())).thenAnswer(inv->exchange(probe,inv.getArgument(2),"compare.report.create"));
        when(listings.recommendationVersionsCurrent(eq(OWNER),anyList())).thenAnswer(inv->
                probe.getClass().getMethod("check",AuthzResponse.class,List.class).invoke(probe,
                        AgentAuthorizationScope.current().response(),inv.getArgument(1)));
        return new StudioConversationRecommendationService(f.db,f.json,artifacts,commands,source);
    }
    private AutoCloseable probe()throws Exception{
        return (AutoCloseable)Class.forName("com.bkanent.listing.a2a.ListingSnapshotWorkflowHttpTest$PairProbe")
                .getConstructor(KeyPair.class,KeyPair.class,String.class,String.class).newInstance(authority,caller,run,session);
    }
    private static JsonNode exchange(Object probe,JsonNode request,String op)throws Exception{
        return (JsonNode)probe.getClass().getMethod("exchange",JsonNode.class,String.class).invoke(probe,request,op);
    }
    private AutoCloseable scope(List<String> rights,boolean bound)throws Exception{
        long n=Instant.now().getEpochSecond();String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var ids=Map.of("BROKER",41L,"COMPANY",50L);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(OWNER,1,1,false,rights,null,ids,AuthzContract.ALGORITHM,"fixture-auth",null),authority.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snap),body="a".repeat(64);
        var ctx=AuthzSignature.sign(new AuthorizationContext(OWNER,1,0,hash,rights,"agent-service","request",bound?run:null,bound?session:null,
                body,body,nonce,n,n+60,n+60,ids,AuthzContract.ALGORITHM,"fixture-auth",null),authority.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(OWNER,1,0,AuthorizationStatus.ACTIVE,hash,n,n+30,nonce,
                AuthzContract.ALGORITHM,"fixture-auth",null),authority.getPrivate());
        var response=new AuthzResponse(snap,ctx,fresh);
        var local=AuthorizationSession.fromEntry(response,ctx.audience(),new AuthorizationSession.ResponseCorrelation(
                ctx.requestId(),ctx.requestHash(),nonce),new AuthorizationCache(4,1024*1024,Duration.ofMinutes(1),2),Map.of(ctx.keyId(),authority.getPublic()),Clock.systemUTC());
        var ctor=AgentAuthorizationScope.Entry.class.getDeclaredConstructor(AuthzResponse.class,RequestBinding.class,AuthorizationSession.class);
        ctor.setAccessible(true);
        return AgentAuthorizationScope.open(ctor.newInstance(response,null,local));
    }
    private void prepareActualRecommendation(String budget) throws Exception{
        var recommendation=new SupervisorRecommendationService(transport,f.mapper);
        var method=SupervisorRecommendationService.class.getDeclaredMethod("temporary",JsonNode.class,String.class,String.class,String.class,String.class,String.class);
        method.setAccessible(true);
        var criteria=f.mapper.createObjectNode().put("budgetUpperYuan",budget);
        criteria.putArray("regionRefs").add("440106");criteria.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
        AgentTaskInvokeResponse real;
        try(var ignored=scope(RIGHTS,true)){
            real=(AgentTaskInvokeResponse)method.invoke(recommendation,criteria,run,session,"recommendation-call",OWNER,"trace");
        }
        // 由真实已核域回执构建原 Supervisor 持久工件读取边界；V3 不接受浏览器自报候选。
        String content=f.mapper.writeValueAsString(real.structuredOutput());
        var original=new TaskArtifactView("artifact-"+real.taskId(),run,session,real.agentId(),"listing.recommendation",1,content,
                "{\"verifiedRecommendation\":true}",LocalDateTime.now());
        when(f.queries.listArtifacts(run,OWNER)).thenReturn(List.of(original));
        when(f.queries.findWorkflow(run,OWNER)).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,"trace","COMPLETED",
                "listing-agent",List.of(),List.of(original.artifactId()),null,null,real,"")));
    }
    private MockMvc mvc(StudioConversationRecommendationService svc){
        var events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(svc));
        return MockMvcBuilders.standaloneSetup(new StudioConversationRecommendationController(f.identity,svc),new StudioConversationEventController(f.identity,events))
                .setControllerAdvice(new StudioExceptionHandler()).build();
    }
    private String path(String conversation,String work,String run){
        return "/agent/studio/v3/conversations/"+conversation+"/works/"+work+"/runs/"+run+"/recommendations";
    }
    private JsonNode response(org.springframework.test.web.servlet.MvcResult result,int expected)throws Exception{
        assertEquals(expected,result.getResponse().getStatus(),result.getResponse().getContentAsString());
        return f.mapper.readTree(result.getResponse().getContentAsByteArray()).path("data");
    }
    /** 仅本地浏览器组合：先以真 Listing 域生成推荐，后由浏览器提交实际原两套命令。 */
    public static void main(String[] args)throws Exception{
        var fixture=new StudioConversationRecommendationDomainIT();
        try(var probe=fixture.probe()){
            var svc=fixture.connect(probe);fixture.prepareActualRecommendation("1200000");
            fixture.f.jdbc.execute("CREATE TABLE IF NOT EXISTS agent_event_audit(id BIGINT PRIMARY KEY, event_id VARCHAR(128),session_id VARCHAR(128))");
            String token=UUID.randomUUID()+"-"+UUID.randomUUID();
            var events=new StudioConversationEvents(fixture.f.db,fixture.f.json,fixture.f.conversations,fixture.f.queries,List.of(svc));
            var registry=mock(com.bkanent.agent.registry.AgentRegistry.class);
            when(registry.listDescriptors()).thenReturn(List.of());
            var capability=new StudioCapabilityService(registry);
            var mvc=MockMvcBuilders.standaloneSetup(new StudioConversationRecommendationController(fixture.f.identity,svc),
                    new StudioConversationEventController(fixture.f.identity,events),new StudioConversationController(fixture.f.identity,fixture.f.conversations),
                    new StudioController(fixture.f.identity,fixture.f.workspaces,fixture.artifacts,capability,fixture.commands))
                    .setControllerAdvice(new StudioExceptionHandler()).build();
            Map<String,Object> ready;
            try(var scope=fixture.scope(RIGHTS,false)){
                svc.register(OWNER,fixture.cid,Map.of("intent","NEW_WORK","workId",fixture.work,"runId",fixture.run),COMPARE);
                var found=fixture.f.json.objects(svc.list(OWNER,fixture.cid,fixture.work,fixture.run).get("items")).get(0);
                ready=new LinkedHashMap<>(Map.of("token",token,"userId",OWNER,"conversationId",fixture.cid,"workId",fixture.work,
                    "runId",fixture.run,"seriesId",found.get("seriesId"),"revisionId",found.get("revisionId"),"version",found.get("version"),
                    "firstListingId",91,"secondListingId",93));
            }
            var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/",exchange->{
                try {
                    if(!("Bearer "+token).equals(exchange.getRequestHeaders().getFirst("Authorization"))){
                        byte[] denied="{\"success\":false,\"code\":\"AUTH_401\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(401,denied.length);exchange.getResponseBody().write(denied);return;
                    }
                    if("/fixture/business-evidence".equals(exchange.getRequestURI().getPath())){
                        byte[] actual=fixture.f.mapper.writeValueAsBytes(Map.of("reportCount",probe.getClass().getMethod("stored").invoke(probe),
                               "studioReports",fixture.f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_artifact_series WHERE artifact_type='listing.comparison'",Long.class)));
                        exchange.getResponseHeaders().set("Content-Type","application/json");exchange.getResponseHeaders().set("Cache-Control","no-store");
                        exchange.sendResponseHeaders(200,actual.length);exchange.getResponseBody().write(actual);return;
                    }
                    var request=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(
                            org.springframework.http.HttpMethod.valueOf(exchange.getRequestMethod()), exchange.getRequestURI());
                    exchange.getRequestHeaders().forEach((k,v)->request.header(k,v.toArray()));
                    request.content(exchange.getRequestBody().readAllBytes());
                    try(var scope=fixture.scope(RIGHTS,false)){
                        var result=mvc.perform(request).andReturn().getResponse();byte[] data=result.getContentAsByteArray();
                        exchange.getResponseHeaders().set("Content-Type",result.getContentType()==null?"application/json":result.getContentType());
                        exchange.getResponseHeaders().set("Cache-Control","no-store");
                        exchange.sendResponseHeaders(result.getStatus(),data.length);exchange.getResponseBody().write(data);
                    }
                }catch(Exception error){
                    byte[] unavailable="{\"success\":false,\"code\":\"FIXTURE_UNAVAILABLE\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503,unavailable.length);exchange.getResponseBody().write(unavailable);
                }finally{exchange.close();}
            });
            ready.put("origin","http://127.0.0.1:"+server.getAddress().getPort());
            var out=java.nio.file.Path.of(args[0]);
            java.nio.file.Files.createFile(out,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
            server.start();java.nio.file.Files.write(out,fixture.f.mapper.writeValueAsBytes(ready));
            System.out.println("STUDIO_RECOMMENDATION_LOOPBACK_READY");
            try{new java.util.concurrent.CountDownLatch(1).await();}finally{server.stop(0);}
        }
    }
    @Test void exactV3OriginalRecommendationThenExplicitPairAndScopedHistory() throws Exception{
        try(var probe=probe()){
            var service=connect(probe);prepareActualRecommendation("1200000");var mvc=mvc(service);
            String base=path(cid,work,run);
            try(var ignored=scope(RIGHTS,false)){
                service.register(OWNER,cid,Map.of("intent","NEW_WORK","workId",work,"runId",run),COMPARE);
                var original=response(mvc.perform(get(base)).andReturn(),200).path("items").get(0);
                assertEquals("listing.recommendation",original.path("type").asText());
                assertEquals(work,original.path("workId").asText());assertEquals(run,original.path("taskId").asText());
                String series=original.path("seriesId").asText(),revision=original.path("revisionId").asText(),artifact=base+"/"+series+"/1";
                assertEquals(0L,((Number)probe.getClass().getMethod("stored").invoke(probe)).longValue());
                assertTrue(service.read(OWNER,new StudioConversationEvents.Run(work,run,session)).isEmpty(),"只推荐不满足比较目标");
                response(mvc.perform(get(path(anotherCid,anotherWork,anotherRun)+"/"+series+"/1").param("revisionId",revision)).andReturn(),404);
                response(mvc.perform(get(path(cid,work,anotherRun)+"/"+series+"/1").param("revisionId",revision)).andReturn(),404);
                response(mvc.perform(get(artifact).param("revisionId","other")).andReturn(),404);
                var candidates=response(mvc.perform(get(artifact+"/candidates").param("revisionId",revision)).andReturn(),200);
                assertTrue(candidates.path("items").size()>=2);
                var body=f.mapper.createObjectNode().put("requestId","pair-choice").put("expectedContextRevision",context).put("revisionId",revision);
                var select=body.putArray("selection");
                for(String selectedId:List.of("91","93")){
                    JsonNode item=null;
                    for(var row:candidates.path("items"))if(selectedId.equals(row.at("/listingRef/sourceId").asText()))item=row;
                    assertNotNull(item);
                    var picked=select.addObject().put("expectedRevision",item.path("listingVersion").asText());
                    picked.set("listingRef",item.get("listingRef"));
                }
                var bad=body.deepCopy();bad.put("revisionId","different");
                response(mvc.perform(post(artifact+"/comparison").contentType("application/json").content(bad.toString())).andReturn(),404);
                response(mvc.perform(get(base+"/"+series+"/2").param("revisionId",revision)).andReturn(),404);
                var stale=body.deepCopy().put("requestId","stale-choice");
                ((com.fasterxml.jackson.databind.node.ObjectNode)stale.path("selection").get(0)).put("expectedRevision","listing-v999999");
                response(mvc.perform(post(artifact+"/comparison").contentType("application/json").content(stale.toString())).andReturn(),409);
                assertEquals(0L,((Number)probe.getClass().getMethod("stored").invoke(probe)).longValue());
                var result=response(mvc.perform(post(artifact+"/comparison").contentType("application/json").content(body.toString())).andReturn(),200);
                var ref=result.path("artifactRefs").get(0);
                assertEquals(result,response(mvc.perform(get(base+"/receipts/pair-choice")).andReturn(),200));
                assertEquals(result,response(mvc.perform(post(artifact+"/comparison").contentType("application/json").content(body.toString())).andReturn(),200));
                verify(binder,times(1)).bindRecommendationPair(eq(OWNER),eq(work),eq(run),eq(session),eq("pair-choice"),any());
                var modified=body.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode)modified.path("selection").get(0)).put("expectedRevision","listing-v999999");
                response(mvc.perform(post(artifact+"/comparison").contentType("application/json").content(modified.toString())).andReturn(),409);
                assertEquals(1L,((Number)probe.getClass().getMethod("stored").invoke(probe)).longValue());
                String reportPath=base+"/"+ref.path("seriesId").asText()+"/"+ref.path("version").asLong();
                var report=response(mvc.perform(get(reportPath).param("revisionId",ref.path("revisionId").asText())).andReturn(),200);
                assertTrue(report.path("historyReadAuthorized").asBoolean());
                assertEquals("PAIR",report.at("/content/comparisonMode").asText());
                var goals=service.read(OWNER,new StudioConversationEvents.Run(work,run,session));
                assertEquals(1,goals.size());assertEquals(2,goals.get(0).outcomes().size());
                assertEquals(ref.path("seriesId").asText(),goals.get(0).outcomes().get(0).receiptRef().id());
                probe.getClass().getMethod("changePriceForRegeneration").invoke(probe);
                var historic=response(mvc.perform(get(reportPath).param("revisionId",ref.path("revisionId").asText())).andReturn(),200);
                assertEquals(report.at("/content/reportId"),historic.at("/content/reportId"));
                assertEquals(report.at("/content/report/cards"),historic.at("/content/report/cards"));
                probe.getClass().getMethod("revokeSource").invoke(probe);
                // 原始报告授权撤回后，历史不可重显；数据库并未被抹除或伪成另一个报告。
                assertTrue(service.read(OWNER,new StudioConversationEvents.Run(work,run,session)).isEmpty());
                assertEquals(1L,((Number)probe.getClass().getMethod("stored").invoke(probe)).longValue());
            }
            try(var ignored=scope(List.of("agent.workflow.artifact.read","agent.workflow.read"),false)){
                assertTrue(service.read(OWNER,new StudioConversationEvents.Run(work,run,session)).isEmpty());
            }
        }
    }
    @Test void recommendationOnlyPublishesActualReceiptButModelPlainCompletionCannot()throws Exception{
        try(var probe=probe()){
            var service=connect(probe);
            try(var ignored=scope(RIGHTS,false)){
                service.register(OWNER,cid,Map.of("intent","NEW_WORK","workId",work,"runId",run),RECOMMEND);
                when(f.queries.findWorkflow(run,OWNER)).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,"trace","COMPLETED",
                        "listing-agent",List.of(),List.of(),null,null,null,"模型说全部已完成")));
                assertTrue(service.read(OWNER,new StudioConversationEvents.Run(work,run,session)).isEmpty());
            }
            prepareActualRecommendation("1");
            try(var ignored=scope(RIGHTS,false)){
                var result=service.list(OWNER,cid,work,run);
                var actual=f.json.objects(result.get("items")).get(0);
                assertEquals("NO_CANDIDATES",f.json.object(actual.get("content")).get("outcome"));
                var goals=service.read(OWNER,new StudioConversationEvents.Run(work,run,session));
                assertEquals(1,goals.size());assertEquals("ARTIFACT",goals.get(0).outcomes().get(0).receiptRef().type());
                assertEquals(0L,((Number)probe.getClass().getMethod("stored").invoke(probe)).longValue());
            }
            try(var ignored=scope(List.of("agent.workflow.read","listing.read"),false)){
                // 保留房源读并不等于拥有该工作的推荐成果读权。
                assertTrue(service.read(OWNER,new StudioConversationEvents.Run(work,run,session)).isEmpty());
            }
        }
    }
}
