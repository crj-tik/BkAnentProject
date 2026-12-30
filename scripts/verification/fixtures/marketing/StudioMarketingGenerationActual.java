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
        return scope(auth,gateway,caller,actor,auth.token(actor),"POST","/agent/studio/v3/conversations/"+w.cid()+"/messages",new byte[0],w,true);
    }
    static AutoCloseable scope(SalesReportAuthFixture auth,KeyPair gateway,KeyPair caller,long actor,String token,String method,String target,byte[] raw,StudioMarketingDraftDomainIT.Work w,boolean bind)throws Exception{
        long now=CLOCK.instant().getEpochSecond();
        var keys=Map.of("sales32-auth",auth.authority.getPublic());
        var url=java.net.URI.create(target);String path=url.getPath(),policy="c".repeat(64);var query=AuthzWireCodec.parseQuery(url.getRawQuery());
        var b=new RequestBinding("gateway","agent-service",method,path,path,query,UUID.randomUUID().toString(),null,null,
              AuthzCanonicalHash.bodyHash(raw),policy,nonce(),now,now+25);
        var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,b.requestId(),
              AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),now,now+25,AuthzContract.ALGORITHM,"sales32-gateway",null),gateway.getPrivate());
        var signed=auth.provider.resolveRequestAuthorization(token,b,proof);
        AuthzWireCodec.verifyIngress(signed,b,token,"agent-service",method,path,query,raw,keys,CLOCK.instant());
        var initial=session(signed,keys);
        var ctor=AgentAuthorizationScope.Entry.class.getDeclaredConstructor(AuthzResponse.class,RequestBinding.class,AuthorizationSession.class);ctor.setAccessible(true);
        var entry=ctor.newInstance(signed,b,initial);
        if(!bind)return AgentAuthorizationScope.open(entry);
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
    static void send(com.sun.net.httpserver.HttpExchange exchange,int code,byte[] body)throws java.io.IOException{
        exchange.getResponseHeaders().set("Content-Type","application/json");exchange.getResponseHeaders().set("Cache-Control","no-store");
        exchange.sendResponseHeaders(code,body.length);exchange.getResponseBody().write(body);
    }
    static void serveBrowser(java.nio.file.Path ready,com.sun.net.httpserver.HttpServer server,String base,SalesReportAuthFixture auth,KeyPair gateway,
            KeyPair caller,StudioMarketingDraftDomainIT f,StudioMarketingDraftDomainIT.Work work,StudioMarketingGenerationExecution execution,
            StudioProbe marketing,AgentAuthorizationProperties props,Map<?,?> item,long listingVersion)throws Exception{
        var identityRpc=auth.identity();
        var identity=new StudioIdentity(null,null,null){
            StudioIdentity currentIdentity(){
                var req=((org.springframework.web.context.request.ServletRequestAttributes)org.springframework.web.context.request.RequestContextHolder.currentRequestAttributes()).getRequest();
                return new StudioIdentity(new com.bkanent.agent.security.AgentPrincipalContext(req,identityRpc,props),identityRpc,req);
            }
            @Override public String owner(){return currentIdentity().owner();}
            @Override public void requireVersionedEntry(){currentIdentity().requireVersionedEntry();}
            @Override public boolean can(String code){return currentIdentity().can(code);}
            @Override public com.bkanent.common.rpc.AuthenticatedPrincipal authenticated(){return currentIdentity().authenticated();}
        };
        var events=new StudioConversationEvents(f.f.db,f.f.json,f.f.conversations,f.queries,List.of(execution));
        var mvc=MockMvcBuilders.standaloneSetup(new StudioConversationController(identity,f.f.conversations),
            new StudioConversationEventController(identity,events),new StudioMarketingGenerationController(identity,execution))
            .setControllerAdvice(new StudioExceptionHandler()).build();
        String token=auth.token(123);
        server.createContext("/agent/",exchange->{
            try{
                if(!("Bearer "+token).equals(exchange.getRequestHeaders().getFirst("Authorization"))||!"GET".equals(exchange.getRequestMethod())){
                    send(exchange,401,f.f.mapper.writeValueAsBytes(Map.of("success",false,"code","AUTH_401")));return;
                }
                String path=exchange.getRequestURI().toString();
                try(var signed=scope(auth,gateway,caller,123,token,"GET",path,new byte[0],work,false)){
                    var e=AgentAuthorizationScope.current();
                    var req=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(exchange.getRequestURI()).header("Authorization","Bearer "+token)
                        .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,e).requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,e.response())
                        .requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,e.binding());
                    var response=mvc.perform(req).andReturn().getResponse();
                    send(exchange,response.getStatus(),response.getContentAsByteArray());
                }
            }catch(Exception failed){send(exchange,503,f.f.mapper.writeValueAsBytes(Map.of("success",false,"code","FIXTURE_SOURCE_UNAVAILABLE")));}finally{exchange.close();}
        });
        server.createContext("/fixture/business-evidence",exchange->{
            try{
                if(!("Bearer "+token).equals(exchange.getRequestHeaders().getFirst("Authorization"))||!"GET".equals(exchange.getRequestMethod())){
                    send(exchange,401,f.f.mapper.writeValueAsBytes(Map.of("success",false,"code","AUTH_401")));return;
                }
                send(exchange,200,f.f.mapper.writeValueAsBytes(Map.of("revisions",marketing.revisions(),"approvals",marketing.approvals(),
                    "applications",marketing.applications(),"deliveries",marketing.deliveries())));
            }finally{exchange.close();}
        });
        var values=new LinkedHashMap<String,Object>();
        values.putAll(Map.of("origin",base,"token",token,"userId",OWNER,"listingId",f.selectedListing,"listingVersion",listingVersion,
            "conversationId",work.cid(),"workId",work.work(),"runId",work.run(),"seriesId",item.get("seriesId"),"revisionId",item.get("revisionId")));
        values.put("version",item.get("version"));
        // 只写入本次用户授权的合成夹具私有 ready 文件；浏览器删除后立即结束。
        var staged=java.nio.file.Files.createTempFile(ready.getParent(),"generation-ready-",null,
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        java.nio.file.Files.writeString(staged,f.f.mapper.writeValueAsString(values));
        java.nio.file.Files.move(staged,ready,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        long end=System.currentTimeMillis()+180_000;
        while(java.nio.file.Files.exists(ready)&&System.currentTimeMillis()<end)Thread.sleep(250);
        java.nio.file.Files.deleteIfExists(ready);
    }
    private static com.fasterxml.jackson.databind.JsonNode postDraft(org.springframework.test.web.servlet.MockMvc mvc,SalesReportAuthFixture auth,
            KeyPair gateway,KeyPair caller,StudioMarketingDraftDomainIT f,StudioMarketingDraftDomainIT.Work w,
            com.fasterxml.jackson.databind.node.ObjectNode body,int status)throws Exception{
        String path="/agent/supervisor/marketing-draft-runs/"+w.run()+"/commands";
        byte[] raw=f.f.mapper.writeValueAsBytes(body);String token=auth.token(123);
        try(var signed=scope(auth,gateway,caller,123,token,"POST",path,raw,w,false)){
            var e=AgentAuthorizationScope.current();
            var r=mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(raw)
                    .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,e).requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,e.response())
                    .requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,e.binding())).andReturn().getResponse();
            assertEquals(status,r.getStatus(),r.getContentAsString());
            return f.f.mapper.readTree(r.getContentAsByteArray()).path("data");
        }
    }
    private record Saved(StudioMarketingDraftDomainIT.Work work,String key,com.fasterxml.jackson.databind.JsonNode receipt){}
    private static Saved verifyOriginalSave(SalesReportAuthFixture auth,KeyPair gateway,KeyPair caller,StudioMarketingDraftDomainIT f,
            StudioMarketingDraftDomainIT.Work generation,StudioProbe marketing,PairProbe listing,StudioManagedListingAdapter managed,
            AgentAuthorizationProperties props,String series,long listingVersion)throws Exception{
        // 经同一真实 Auth 角色仓增授独立原保存角色；并非让新生成权隐含写权。
        var repo=(com.bkanent.auth.authorization.AuthorizationRepository)ReflectionTestUtils.getField(auth,"repository");
        repo.mutateUsers(List.of(123L),"STUDIO_MARKETING_OWN_DRAFT_ROLE_TEST",false,j->j.update(
            "INSERT INTO auth_user_role(user_id,role_id,active) SELECT ?,role_id,1 FROM auth_role_permission WHERE permission_code=?",123L,WRITE));
        when(f.managed.resolve(anyString(),anyString(),anyString(),any())).thenAnswer(i->managed.resolve(i.getArgument(0),i.getArgument(1),i.getArgument(2),i.getArgument(3)));
        when(f.transport.configured()).thenReturn(true);
        when(f.transport.exchange(anyString(),anyString(),anyString(),anyString(),any())).thenAnswer(i->{
            String target=i.getArgument(0),operation=i.getArgument(1),session=i.getArgument(3);com.fasterxml.jackson.databind.JsonNode request=i.getArgument(4);
            return "listing-agent".equals(target)?listing.exchange(request,operation):marketing.exchange(request,operation,session);
        });
        var be=new org.springframework.beans.factory.support.StaticListableBeanFactory();
        be.addBean("auth",auth.provider);
        var cache=new AuthorizationCache(20,1_000_000,Duration.ofMinutes(1),2);
        var monitor=new AuthorizationVersionMonitor(users->Map.of(),Map.of("sales32-auth",auth.authority.getPublic()),CLOCK);
        var consumer=new AgentAuthorizationConsumer(props,cache,monitor,CLOCK,auth.provider);be.addBean("consumer",consumer);
        var binder=new AgentExecutionBindingCoordinator(props,be.getBeanProvider(AuthAuthorizationRpcService.class),be.getBeanProvider(AgentAuthorizationConsumer.class),
            f.canonical,CLOCK,caller.getPrivate());
        var controller=new com.bkanent.agent.controller.SupervisedDraftController(f.drafts,binder,new SupervisorSessionOwnershipService(f.memory),
            mock(SupervisorGovernanceService.class),f.f.mapper,f.queries);
        ReflectionTestUtils.setField(controller,"studioMarketing",f.studio);ReflectionTestUtils.setField(controller,"v2Application",true);
        var mvc=MockMvcBuilders.standaloneSetup(controller).build();
        var save=f.work(generation.cid(),"原纯生成本人明确保存");
        var wrong=f.work(generation.cid(),"不应将纯生成正文另房保存");
        String request;com.fasterxml.jackson.databind.node.ObjectNode draft;
        try(var s=scope(auth,gateway,caller,123,auth.token(123),"POST","/agent/studio/v3/conversations/"+generation.cid()+"/messages",new byte[0],save,false)){
            var gen=f.studio.resolve(OWNER,StudioMarketingDraftService.GENERATED_TYPE,series,1L);
            var exact=managed.resolve(OWNER,"LISTING",f.selectedListing,listingVersion);
            // 即使当前另房普通全读，V3 明确两项引用也不能拼接。
            var other=managed.resolve(OWNER,"LISTING","22",listingVersion);
            assertThrows(StudioException.class,()->f.studio.register(OWNER,generation.cid(),f.accepted(wrong),StudioMarketingDraftService.SAVE,List.of(other,gen)));
            f.studio.register(OWNER,generation.cid(),f.accepted(save),StudioMarketingDraftService.SAVE,List.of(exact,gen));
            var view=f.studio.view(OWNER,save.cid(),save.work(),save.run());
            request=view.get("requestId").toString();
            draft=f.f.mapper.createObjectNode().put("type","SAVE").put("title","实际同房已生成的合成原文案")
                .put("sessionId",view.get("sessionId").toString()).put("requestId",request);
            draft.putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId",f.selectedListing);
            draft.set("generatedDraft",f.f.mapper.valueToTree(view.get("generatedSource")));
        }
        // 原直连命令同样不可借已生成正文另房；数据库还没有任何营销稿。
        var wrongDraft=draft.deepCopy().put("requestId","wrong-original-direct");
        ((com.fasterxml.jackson.databind.node.ObjectNode)wrongDraft.path("listingRef")).put("sourceId","22");
        postDraft(mvc,auth,gateway,caller,f,wrong,wrongDraft,404);assertEquals(0,marketing.revisions());
        var listingFixture=ReflectionTestUtils.getField(listing,"fixture");
        ReflectionTestUtils.setField(listingFixture,"signedRun",save.run());
        ReflectionTestUtils.setField(listingFixture,"signedSession",generation.session());
        var first=postDraft(mvc,auth,gateway,caller,f,save,draft,200);
        assertEquals("SAVED",first.path("status").asText());assertEquals(1,marketing.revisions());
        var replay=postDraft(mvc,auth,gateway,caller,f,save,draft,200);
        assertEquals(first,replay);assertEquals(1,marketing.revisions());
        return new Saved(save,request,first);
    }
    private static SupervisorAsyncWorkflowService asyncReadFixture(StudioMarketingDraftDomainIT f,StudioMarketingGenerationReadGuard guard,StudioMarketingDraftDomainIT.Work w){
        var entity=new com.bkanent.agent.entity.AgentAsyncWorkflowEntity();
        entity.setTaskId(w.run());entity.setSessionId(w.session());entity.setUserId(OWNER);entity.setAsyncWorkflowId("async-cached");
        entity.setStatus("COMPLETED");entity.setTraceId("synthetic-trace");
        entity.setResultJson(f.f.json.write(new com.bkanent.agent.model.distributed.SupervisorTaskResponse(w.session(),w.run(),"COMPLETED",BODY,List.of("original"),"synthetic-trace","marketing-agent",Map.of())));
        var mapper=mock(com.bkanent.agent.mapper.AgentAsyncWorkflowMapper.class);when(mapper.selectOne(any())).thenReturn(entity);
        var service=new SupervisorAsyncWorkflowService(null,mock(SessionStreamService.class),null,null,mock(AgentPermissionService.class),mapper,
            f.f.mapper,new DistributedAgentProperties(),null);
        ReflectionTestUtils.setField(service,"marketingGenerationGuard",guard);return service;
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
            beans.addBean("generationAdmission",admission);beans.addBean("realCurrentRole",auth.identity());
            var guard=new StudioMarketingGenerationReadGuard(f.f.db,f.f.json,beans.getBeanProvider(StudioMarketingGenerationAdmission.class),f.checkpoints,f.memory);
            ReflectionTestUtils.setField(guard,"streamAuth",beans.getBeanProvider(com.bkanent.common.rpc.AuthPermissionRpcService.class));
            ReflectionTestUtils.setField(f.queries,"marketingGenerationGuard",guard);
            ReflectionTestUtils.setField(f.f.workspaces,"queries",f.queries);
            ReflectionTestUtils.setField(f.f.conversations,"marketingGenerationGuard",guard);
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
                        ReflectionTestUtils.setField(artifacts,"marketingGenerationGuard",guard);
                        var actualId=new java.util.concurrent.atomic.AtomicReference<String>();var seriesId=new java.util.concurrent.atomic.AtomicReference<String>();
                        var asyncRead=asyncReadFixture(f,guard,work);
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
                            String oldPath="/agent/supervisor/marketing-draft-runs/"+work.run()+"/commands";
                            byte[] oldBytes=f.f.mapper.writeValueAsBytes(oldCommand);
                            try(var oldSigned=scope(auth,gateway,caller,123,auth.token(123),"POST",oldPath,oldBytes,work,false)){
                                var oldScope=AgentAuthorizationScope.current();
                                var oldResult=f.http.perform(post(oldPath).contentType(MediaType.APPLICATION_JSON).content(oldBytes)
                                      .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,oldScope)
                                      .requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,oldScope.response())
                                      .requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,oldScope.binding())).andReturn().getResponse();
                                assertEquals(403,oldResult.getStatus(),oldResult.getContentAsString());
                            }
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
                            var realMemory=StudioMarketingMemoryArtifactFixture.open(f.f.ds,f.f.mapper);
                            when(f.memory.createArtifact(any())).thenAnswer(i->realMemory.create(i.getArgument(0)));
                            when(f.memory.listArtifactsByTask(anyString(),anyString())).thenAnswer(i->realMemory.listByTaskId(i.getArgument(0),i.getArgument(1)));
                            when(f.memory.findTaskArtifact(anyString(),anyString(),anyString())).thenAnswer(i->Optional.ofNullable(realMemory.getByArtifactId(i.getArgument(2),i.getArgument(0),i.getArgument(1))));
                            var persist=new PersistArtifactsNode(new com.bkanent.agent.workflow.RemoteTaskArtifactStore(f.memory),mock(SessionStreamService.class));
                            var ids=persist.persistSingle(work.run(),work.session(),"marketing-agent",OWNER,state.traceId,response);state.artifactIds.addAll(ids);
                            f.checkpoints.save(new SupervisorWorkflowState(work.session(),work.run(),state.traceId,OWNER,INSTRUCTION,
                                WorkflowStatus.COMPLETED,"marketing-agent",Map.of(),List.of(),ids,response,null,null,BODY));
                            when(f.memory.getSessionMemory(work.session())).thenReturn(Optional.of(new SessionMemoryResponse(work.session(),OWNER,Map.of(),null,null,1)));
                            var primary=realMemory.listByTaskId(work.run(),work.session()).stream().filter(a->"copy_draft".equals(a.meta().artifactType())).findFirst().orElseThrow();
                            String artifactId=primary.meta().artifactId();actualId.set(artifactId);
                            // 真实旧历史缓存由原Work snapshot读取实际 finalAnswer 而产生，不自行编造历史。
                            f.f.jdbc.execute("CREATE TABLE IF NOT EXISTS agent_event_audit(id BIGINT PRIMARY KEY,event_id VARCHAR(128),session_id VARCHAR(128))");
                            f.f.workspaces.snapshot(OWNER,work.work());
                            assertEquals(1L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM task_artifact_memory WHERE artifact_id=? AND task_id=? AND session_id=? AND version_no=1",
                                Long.class,artifactId,work.run(),work.session()));
                            assertEquals(BODY,f.queries.savedMarketingCopy(OWNER,work.session(),work.run(),artifactId,1).orElseThrow());
                            assertTrue(f.queries.savedMarketingCopy("124",work.session(),work.run(),artifactId,1).isEmpty());
                            assertTrue(f.queries.savedMarketingCopy(OWNER,"wrong-session",work.run(),artifactId,1).isEmpty());
                            assertTrue(f.queries.savedMarketingCopy(OWNER,work.session(),"wrong-run",artifactId,1).isEmpty());
                            assertTrue(f.queries.savedMarketingCopy(OWNER,work.session(),work.run(),artifactId,2).isEmpty());
                            assertNotNull(execution.actualCompletion(state));
                            var list=execution.list(OWNER,cid,work.work(),work.run());var item=(Map<?,?>)((List<?>)list.get("items")).get(0);
                            seriesId.set(item.get("seriesId").toString());
                            assertEquals(BODY,f.queries.findWorkflow(work.run(),OWNER).orElseThrow().finalAnswer());
                            assertEquals(BODY,asyncRead.queryStatus("async-cached",OWNER).result().finalAnswer());
                            assertTrue(f.f.json.write(f.f.workspaces.messages(OWNER,work.work(),null,20)).contains(BODY));
                            assertTrue(f.f.json.write(f.f.conversations.messages(OWNER,cid,null,20)).contains(BODY));
                            assertEquals(BODY,artifacts.get(OWNER,seriesId.get(),1L).get("content") instanceof Map<?,?> body?body.get("body"):null);
                            assertFalse(((List<?>)artifacts.list(OWNER,work.work(),null,20).get("items")).isEmpty());
                            assertEquals(2,f.queries.listArtifacts(work.run(),OWNER).size());
                            // 模拟生成开关关闭/校验器没装配：可信账仍在，旧接口不能误认普通旧稿。
                            var noAdmission=new org.springframework.beans.factory.support.StaticListableBeanFactory();
                            var disabled=new StudioMarketingGenerationReadGuard(f.f.db,f.f.json,noAdmission.getBeanProvider(StudioMarketingGenerationAdmission.class),f.checkpoints,f.memory);
                            ReflectionTestUtils.setField(f.queries,"marketingGenerationGuard",disabled);
                            ReflectionTestUtils.setField(artifacts,"marketingGenerationGuard",disabled);
                            ReflectionTestUtils.setField(asyncRead,"marketingGenerationGuard",disabled);
                            try{
                                assertTrue(f.queries.listArtifacts(work.run(),OWNER).isEmpty());
                                assertTrue(f.queries.savedMarketingCopy(OWNER,work.session(),work.run(),artifactId,1).isEmpty());
                                assertTrue(f.queries.savedMarketingCopyForListing(OWNER,work.session(),work.run(),artifactId,1,"legacy-local",f.selectedListing).isEmpty());
                                assertThrows(StudioException.class,()->artifacts.get(OWNER,seriesId.get(),1L));
                                assertTrue(((List<?>)artifacts.list(OWNER,work.work(),null,20).get("items")).isEmpty());
                                assertNull(asyncRead.queryStatus("async-cached",OWNER).result());
                            }finally{
                                ReflectionTestUtils.setField(f.queries,"marketingGenerationGuard",guard);
                                ReflectionTestUtils.setField(artifacts,"marketingGenerationGuard",guard);
                                ReflectionTestUtils.setField(asyncRead,"marketingGenerationGuard",guard);
                            }
                            assertEquals(1,execution.read(OWNER,new StudioConversationEvents.Run(work.work(),work.run(),work.session())).size());
                            assertEquals(item,execution.detail(OWNER,cid,work.work(),work.run(),item.get("seriesId").toString(),1,item.get("revisionId").toString()));
                            assertThrows(StudioException.class,()->capability.callback().call("{}",new ToolContext(Map.of("userId",OWNER,"runId",work.run(),"sessionId",work.session(),"traceId",state.traceId,"callId","duplicate"))));
                            assertEquals(1,calls.get());
                            // 原结果事件来自真实 GoalSource/原 Work/Run，不合成 WORK_RESULT。
                            var actualEvents=new StudioConversationEvents(f.f.db,f.f.json,f.f.conversations,f.queries,List.of(execution));
                            assertEquals(1,((List<?>)actualEvents.read(OWNER,cid,null,20).get("items")).size());
                            if(args.length==1)serveBrowser(java.nio.file.Path.of(args[0]),server,base,auth,gateway,caller,f,work,execution,marketing,props,item,version);
                        }
                        // 无 ready 参数的集中测试另验实际写作角色的显式同房保存；浏览器纯生成读回模式保持0业务稿。
                        assertEquals(0,marketing.revisions());
                        Saved saved=args.length==0?verifyOriginalSave(auth,gateway,caller,f,work,marketing,listing,managed,props,seriesId.get(),version):null;
                        // 已订阅连接验过真实当前角色；撤权后同一仍处短票有效窗的连接不再交付下一段。
                        try(var live=scope(auth,gateway,caller,123,auth.token(123),"GET","/agent/supervisor/stream",new byte[0],work,false)){
                            var originalEntry=AgentAuthorizationScope.current();
                            var stream=com.bkanent.agent.stream.StudioMarketingGenerationStreamProbe.open(guard,work.session(),work.run(),false);
                            stream.send(1);assertEquals(1,stream.sent());
                            auth.revoke(123,OPERATION);
                            assertEquals(AuthorizationLocalState.VALID,originalEntry.session().state());
                            stream.send(2);assertEquals(1,stream.sent());stream.close();
                        }
                        try(var s=scope(auth,gateway,caller,123,work)){
                            assertThrows(AuthzException.class,()->execution.requireAllowed(OWNER));
                            assertTrue(execution.read(OWNER,new StudioConversationEvents.Run(work.work(),work.run(),work.session())).isEmpty());
                            assertTrue(f.queries.listArtifacts(work.run(),OWNER).isEmpty());
                            assertNull(asyncRead.queryStatus("async-cached",OWNER).result());
                            var replay=com.bkanent.agent.stream.StudioMarketingGenerationStreamProbe.open(guard,work.session(),work.run(),true);
                            assertEquals(0,replay.sent());replay.close();
                            assertTrue(f.queries.savedMarketingCopy(OWNER,work.session(),work.run(),actualId.get(),1).isEmpty());
                            var historical=f.queries.findWorkflow(work.run(),OWNER).orElseThrow();
                            assertNull(historical.finalAnswer());assertNull(historical.latestAgentResponse());assertTrue(historical.artifactIds().isEmpty());
                            assertThrows(StudioException.class,()->artifacts.get(OWNER,seriesId.get(),1L));
                            assertTrue(((List<?>)artifacts.list(OWNER,work.work(),null,20).get("items")).isEmpty());
                            assertThrows(StudioException.class,()->artifacts.revisions(OWNER,seriesId.get(),null,20));
                            assertFalse(f.f.json.write(f.f.workspaces.messages(OWNER,work.work(),null,20)).contains(BODY));
                            assertFalse(f.f.json.write(f.f.conversations.messages(OWNER,cid,null,20)).contains(BODY));
                            var removed=assertThrows(StudioException.class,()->f.f.workspaces.submit(OWNER,work.work(),Map.of(
                                    "requestId","revoked-old-source-copy","expectedContextRevision",f.f.db.work(OWNER,work.work(),false).get("context_revision"),
                                    "mode","NEW","message","尝试使用已撤权的旧正文","baseArtifactRefs",List.of(Map.of("seriesId",seriesId.get(),"version",1)))));
                            assertEquals("WORK_NOT_FOUND",removed.code());
                            assertEquals(BODY,f.checkpoints.load(work.run()).orElseThrow().finalAnswer());
                            assertEquals(1L,f.f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_message WHERE work_id=? AND role='assistant' AND content=?",Long.class,work.work(),BODY));
                        }
                        if(saved!=null){
                            try(var s=scope(auth,gateway,caller,123,auth.token(123),"GET","/agent/studio/v3/conversations/"+cid,new byte[0],saved.work(),false)){
                                var original=f.studio.receipt(OWNER,saved.work().cid(),saved.work().work(),saved.work().run(),saved.key());
                                assertEquals("RECORDED",original.get("state")); // 已办理真实业务稿不因生成角色撤回失效。
                            }
                            var legacy=f.work(cid,"旧原营销工作");
                            try(var s=scope(auth,gateway,caller,123,legacy)){
                                var oldResponse=new AgentTaskInvokeResponse(legacy.session(),legacy.run(),"marketing-agent","COMPLETED",
                                   Map.of("contentType","copy_draft","draftText","历史未带纯生成标记原稿","platform","WECHAT"),List.of(),List.of(),"旧工作","old-trace");
                                var oldIds=new PersistArtifactsNode(new com.bkanent.agent.workflow.RemoteTaskArtifactStore(f.memory),mock(SessionStreamService.class))
                                   .persistSingle(legacy.run(),legacy.session(),"marketing-agent",OWNER,"old-trace",oldResponse);
                                f.checkpoints.save(new SupervisorWorkflowState(legacy.session(),legacy.run(),"old-trace",OWNER,"历史",WorkflowStatus.COMPLETED,
                                   "marketing-agent",Map.of(),List.of(),oldIds,oldResponse,null,null,"旧工作"));
                                assertTrue(f.queries.savedMarketingCopy(OWNER,legacy.session(),legacy.run(),oldIds.get(0),1).isPresent());
                                assertFalse(f.queries.listArtifacts(legacy.run(),OWNER).isEmpty());
                                assertNotNull(asyncReadFixture(f,guard,legacy).queryStatus("async-cached",OWNER).result());
                                var oldStream=com.bkanent.agent.stream.StudioMarketingGenerationStreamProbe.open(guard,legacy.session(),legacy.run(),true);
                                assertEquals(1,oldStream.sent());oldStream.send(2);assertEquals(2,oldStream.sent());oldStream.close();
                                assertFalse(((List<?>)artifacts.list(OWNER,legacy.work(),null,20).get("items")).isEmpty());
                                var noAdmission=new org.springframework.beans.factory.support.StaticListableBeanFactory();
                                var disabled=new StudioMarketingGenerationReadGuard(f.f.db,f.f.json,noAdmission.getBeanProvider(StudioMarketingGenerationAdmission.class),f.checkpoints,f.memory);
                                ReflectionTestUtils.setField(f.queries,"marketingGenerationGuard",disabled);
                                try{assertTrue(f.queries.savedMarketingCopyForListing(OWNER,legacy.session(),legacy.run(),oldIds.get(0),1,"legacy-local","22").isPresent());}
                                finally{ReflectionTestUtils.setField(f.queries,"marketingGenerationGuard",guard);}
                            }
                        }
                        assertEquals(saved==null?0:1,marketing.revisions());assertEquals(0,marketing.approvals());assertEquals(0,marketing.applications());assertEquals(0,marketing.deliveries());
                        verifyNoInteractions(tools);
                        System.out.println("STUDIO_MARKETING_GENERATION_ACTUAL_OK role/grant/revoke, real SDK and exact artifact; "+(saved==null?"0 draft":"one explicit original same-listing SAVE, exact replay; legacy compatible, revoked raw/old projection hidden")+", 0 approval/application/delivery");
                    }finally{server.stop(0);executor.shutdown();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));}
                });
        }
    }
}
