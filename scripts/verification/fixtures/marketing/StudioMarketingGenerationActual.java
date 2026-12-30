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

/** 真实 Auth 角色/原 Listing 源/原 Marketing skill 的签名 SDK HTTP/原 Work 工件。
 * LLM 返回确定性合成文本，Memory 服务的物理回读受控；不启动任何发布或外部渠道。 */
public final class StudioMarketingGenerationActual {
    static final List<String> BASE=List.of("agent.workflow.read","agent.workflow.artifact.read","listing.read","agent.chat.use");
    static final String WRITE="marketing.draft.write.own",OWNER="123";
    static final String INSTRUCTION="为选中的房源生成小红书营销文案";
    static final String BODY="本次合成房源文案，仅供经纪人核对。";
    static final Clock CLOCK=Clock.systemUTC();
    static String nonce(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
    static List<String> plus(String op){var x=new ArrayList<>(BASE);x.add(op);return x;}
    static AuthorizationSession session(AuthzResponse r,Map<String,PublicKey> keys){
        var c=r.context();
        return AuthorizationSession.fromEntry(r,c.audience(),new AuthorizationSession.ResponseCorrelation(c.requestId(),c.requestHash(),c.nonce()),
            new AuthorizationCache(4,1024*1024,Duration.ofMinutes(1),2),keys,CLOCK);
    }
    static AutoCloseable scope(SalesReportAuthFixture auth,KeyPair gateway,KeyPair caller,long actor,StudioMarketingDraftDomainIT.Work w)throws Exception{
        long now=CLOCK.instant().getEpochSecond();
        var keys=Map.of("sales32-auth",auth.authority.getPublic());String token=auth.token(actor);
        String path="/agent/studio/v3/conversations/"+w.cid()+"/messages",policy="c".repeat(64);
        byte[] raw=new byte[0];
        var b=new RequestBinding("gateway","agent-service","POST",path,path,List.of(),UUID.randomUUID().toString(),null,null,
              AuthzCanonicalHash.bodyHash(raw),policy,nonce(),now,now+25);
        var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,b.requestId(),
              AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),now,now+25,AuthzContract.ALGORITHM,"sales32-gateway",null),gateway.getPrivate());
        var signed=auth.provider.resolveRequestAuthorization(token,b,proof);
        AuthzWireCodec.verifyIngress(signed,b,token,"agent-service","POST",path,List.of(),raw,keys,CLOCK.instant());
        var initial=session(signed,keys);
        var ctor=AgentAuthorizationScope.Entry.class.getDeclaredConstructor(AuthzResponse.class,RequestBinding.class,AuthorizationSession.class);ctor.setAccessible(true);
        var entry=ctor.newInstance(signed,b,initial);
        var binding=new ExecutionBinding("agent-service",String.valueOf(actor),w.run(),w.session(),signed.context().allowedOperations(),
              signed.context().requestHash(),"a".repeat(64),policy,UUID.randomUUID().toString(),nonce(),now,now+20,AuthzContract.ALGORITHM);
        var bindProof=AuthzSignature.sign(new CallerProof("agent-service","auth-service",AuthzRpcOperation.BIND_EXECUTION,binding.requestId(),
              AuthzCanonicalHash.executionBindingRequestHash(signed,binding),binding.nonce(),now,now+20,AuthzContract.ALGORITHM,"review-scoped-agent",null),caller.getPrivate());
        var bound=auth.provider.bindExecution(signed,binding,bindProof);
        AuthzSignature.verifyExecutionBindingResponse(signed,binding,bound,keys,CLOCK.instant());
        var install=AgentAuthorizationScope.Entry.class.getDeclaredMethod("installBoundSession",AuthorizationSession.class,ExecutionBinding.class,String.class);
        install.setAccessible(true);install.invoke(entry,session(bound,keys),binding,AuthzCanonicalHash.executionBindingTupleHash(signed,binding));
        return AgentAuthorizationScope.open(entry);
    }
    public static void main(String[] args)throws Exception{
        var gen=KeyPairGenerator.getInstance("Ed25519");var gateway=gen.generateKeyPair();var caller=gen.generateKeyPair();
        var auth=new SalesReportAuthFixture(gateway,gen.generateKeyPair(),gen.generateKeyPair(),caller,gen.generateKeyPair(),
            List.of(new SalesReportAuthFixture.Actor(123,41L,50,881,1881,java.util.stream.Stream.concat(plus(OPERATION).stream(),java.util.stream.Stream.of("listing.read.all")).toList()),
                    new SalesReportAuthFixture.Actor(124,42L,50,881,1881,plus(WRITE))));
        var allowed=new HashSet<>(BASE);allowed.add(OPERATION);allowed.add(WRITE);allowed.add("listing.read.all");auth.allowOriginalAgentIngress(allowed);
        var f=new StudioMarketingDraftDomainIT();String cid=f.conversation("pure-generation");var work=f.work(cid,INSTRUCTION);
        try(var listing=new PairProbe(auth.authority,caller,work.run(),work.session());var marketing=new StudioProbe()){
            f.listingProbe=listing;listing.prepareLegacyStudio();
            assertEquals("AVAILABLE",listing.exchange(f.listingRequest(work.run()),"listing.read").at("/payload/status").asText());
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
                        var registry=mock(AgentRegistry.class);when(registry.getByAgentId("marketing-agent")).thenReturn(Optional.of(descriptor));
                        var props=new AgentAuthorizationProperties(){@Override public PrivateKey signingKey(){return caller.getPrivate();}};
                        props.setEnabled(true);props.setKeyId("review-scoped-agent");props.setAuthorityPublicKeys(Map.of("sales32-auth",encoded));
                        var credentials=mock(AgentRagCredentialLeaseStore.class);when(credentials.snapshot()).thenAnswer(c->AgentAuthorizationScope.capture());
                        var client=new OfficialA2aAgentClient(new OfficialA2aResponseNormalizer(f.f.mapper),credentials,null,props);client.setStudioMarketingGeneration(admission);
                        var service=new A2aExecutionService(client,mock(SessionStreamService.class),mock(AgentPermissionService.class),new DistributedAgentProperties());service.setCredentials(credentials);
                        var artifacts=new StudioArtifactsService(f.f.db,f.f.json,f.queries,f.f.workspaces,f.listing);
                        var execution=new StudioMarketingGenerationExecution(admission,f.f.db,f.f.json,f.f.mapper,registry,service,f.queries,f.memory,artifacts);
                        var state=new ToolLoopState();state.userId=OWNER;state.runId=work.run();state.sessionId=work.session();state.traceId="synthetic-trace";
                        state.request=new SupervisorTaskRequest(work.session(),OWNER,"request",state.traceId,INSTRUCTION,Map.of("workId",work.work()),"studio",false);
                        try(var s=scope(auth,gateway,caller,124,work)){
                            assertThrows(AuthzException.class,()->execution.requireAllowed("124"));
                        }
                        try(var s=scope(auth,gateway,caller,123,work)){
                            assertThrows(AuthzException.class,()->AgentAuthorizationScope.current().session().requirePermission(WRITE));
                            var oldCommand=f.f.mapper.createObjectNode().put("type","SAVE").put("sessionId",work.session()).put("requestId","independent-role-must-deny")
                                    .put("body","未经另有写权限不应保存").put("title","合成原稿");
                            oldCommand.putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId",f.selectedListing);
                            var oldScope=AgentAuthorizationScope.current();
                            var oldResult=f.http.perform(post("/agent/supervisor/marketing-draft-runs/"+work.run()+"/commands")
                                  .contentType(MediaType.APPLICATION_JSON).content(f.f.mapper.writeValueAsBytes(oldCommand))
                                  .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,oldScope)
                                  .requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,oldScope.response())
                                  .requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,oldScope.binding())).andReturn().getResponse();
                            assertEquals(403,oldResult.getStatus(),oldResult.getContentAsString());
                            var selected=managed.resolve(OWNER,"LISTING",f.selectedListing,version);
                            assertNotNull(managed.resolve(OWNER,"LISTING","22",version)); // 原全读行为保持
                            assertThrows(StudioException.class,()->managed.resolveOwn(OWNER,"22",version));
                            var own=managed.resolveOwn(OWNER,f.selectedListing,version);
                            var exact=(ListingSourceSnapshot)own.get("generationSource");
                            assertEquals("listing-v"+version,exact.revision());assertEquals(ListingDataMode.UNKNOWN,exact.dataMode());
                            assertEquals("3202500.17",exact.facts().totalPrice().amount());
                            assertEquals(exact.contentHash(),ListingSnapshotFactory.contentHash(exact.listingRef(),exact.dataMode(),exact.datasetId(),exact.facts()));
                            execution.register(OWNER,cid,f.accepted(work),INSTRUCTION,selected);
                            assertNull(execution.actualCompletion(state));assertTrue(execution.read(OWNER,new StudioConversationEvents.Run(work.work(),work.run(),work.session())).isEmpty());
                            var capability=execution.capability(state);assertNotNull(capability);
                            String payload=capability.callback().call("{}",new ToolContext(Map.of("userId",OWNER,"runId",work.run(),"sessionId",work.session(),"traceId",state.traceId,"callId","one-call")));
                            var response=f.f.mapper.readValue(payload,AgentTaskInvokeResponse.class);
                            assertEquals(BODY,response.structuredOutput().get("draftText"));assertEquals(1,calls.get());
                            assertNull(execution.actualCompletion(state));
                            var records=new ArrayList<ArtifactQueryResponse>();
                            var persist=new PersistArtifactsNode((task,session,agent,type,v,content,metadata,trace)->{
                                String id="actual-"+(records.size()+1);
                                records.add(new ArtifactQueryResponse(new ArtifactMeta(id,task,session,agent,type,v,metadata,trace,null),content));return id;
                            },mock(SessionStreamService.class));
                            var ids=persist.persistSingle(work.run(),work.session(),"marketing-agent",OWNER,state.traceId,response);state.artifactIds.addAll(ids);
                            f.checkpoints.save(new SupervisorWorkflowState(work.session(),work.run(),state.traceId,OWNER,INSTRUCTION,
                                WorkflowStatus.COMPLETED,"marketing-agent",Map.of(),List.of(),ids,response,null,null,null));
                            when(f.memory.listArtifactsByTask(work.run(),work.session())).thenReturn(records);
                            when(f.memory.getSessionMemory(work.session())).thenReturn(Optional.of(new SessionMemoryResponse(work.session(),OWNER,Map.of(),null,null,1)));
                            for(var raw:records)when(f.memory.findTaskArtifact(work.run(),work.session(),raw.meta().artifactId())).thenReturn(Optional.of(raw));
                            assertNotNull(execution.actualCompletion(state));
                            var list=execution.list(OWNER,cid,work.work(),work.run());var item=(Map<?,?>)((List<?>)list.get("items")).get(0);
                            assertEquals(1,execution.read(OWNER,new StudioConversationEvents.Run(work.work(),work.run(),work.session())).size());
                            assertEquals(item,execution.detail(OWNER,cid,work.work(),work.run(),item.get("seriesId").toString(),1,item.get("revisionId").toString()));
                            assertThrows(StudioException.class,()->capability.callback().call("{}",new ToolContext(Map.of("userId",OWNER,"runId",work.run(),"sessionId",work.session(),"traceId",state.traceId,"callId","duplicate"))));
                            assertEquals(1,calls.get());
                        }
                        auth.revoke(123,OPERATION);
                        try(var s=scope(auth,gateway,caller,123,work)){
                            assertThrows(AuthzException.class,()->execution.requireAllowed(OWNER));
                            assertTrue(execution.read(OWNER,new StudioConversationEvents.Run(work.work(),work.run(),work.session())).isEmpty());
                        }
                        assertEquals(0,marketing.revisions());assertEquals(0,marketing.approvals());assertEquals(0,marketing.applications());assertEquals(0,marketing.deliveries());
                        verifyNoInteractions(tools);
                        System.out.println("STUDIO_MARKETING_GENERATION_ACTUAL_OK role/grant/revoke, real SDK and exact artifact, 0 draft/approval/application/delivery");
                    }finally{server.stop(0);executor.shutdown();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));}
                });
        }
    }
}
