package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.security.*;
import com.bkanent.agent.service.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.rag.*;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.*;
import com.sun.net.httpserver.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.context.annotation.*;
import org.springframework.web.context.annotation.RequestScope;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.*;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.bkanent.common.listing.StudioTradeCurrentRef.*;
import static org.mockito.Mockito.*;

/** 私有回环原生联验：种子由原正式签约与独立审批/材料流程创建；对外只开原 current GET 和 V3 会话读。 */
public final class NativeTradeCurrentMain {
    static final String AUTH_KEY="studio-trade-native-auth",AGENT_KEY="studio-trade-native-agent",OWNER="123",SIGN_REVIEWER="775",TRANSFER_REVIEWER="774",OTHER="456";
    static final List<String> BASE=List.of("agent.chat.use","agent.workflow.read","listing.read");
    static final List<String> OWN_OPS=List.of("agent.chat.use","agent.workflow.read","listing.read",SIGNING_OWN,TRANSFER_OWN);
    static KeyPair authority,agent;static StudioTradeCurrentRehearsal real;static StudioV3IngressFixture f;
    static StudioTradeCurrentGoalSource source;static StudioConversationIngress ingress;static AgentAuthorizationProperties policy;
    static AgentRagCredentialLeaseStore leases;static AuthPermissionRpcService account;static AuthorizationVersionMonitor monitor;
    static org.springframework.beans.factory.ObjectProvider<AgentAuthorizationConsumer> consumerProvider;
    static ListingSigningCurrentVersionController signingController;static ListingTransferEvidenceController transferController;
    static ListingTransferCompletionController reviewController;static ListingAuthorizationProperties listingAuth;static Gateway gateway;
    static Map<String,Long> before;static Map<String,Object> seed;
    @EnableWebMvc @Configuration(proxyBeanMethods=false)
    @Import(org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration.class)
    static class Routes {
        @Bean org.springframework.web.servlet.config.annotation.WebMvcConfigurer bootJson(com.fasterxml.jackson.databind.ObjectMapper bootMapper){
            return new org.springframework.web.servlet.config.annotation.WebMvcConfigurer(){
                public void extendMessageConverters(List<org.springframework.http.converter.HttpMessageConverter<?>> all){
                    for(var c:all)if(c instanceof org.springframework.http.converter.json.MappingJackson2HttpMessageConverter json)json.setObjectMapper(bootMapper);
                }
            };
        }
        @Bean @RequestScope StudioIdentity identity(HttpServletRequest req){return new StudioIdentity(new AgentPrincipalContext(req,account,policy),account,req);}
        @Bean StudioConversationController conversations(StudioIdentity id){return new StudioConversationController(id,f.conversations);}
        @Bean StudioConversationCommandController messages(StudioIdentity id){return new StudioConversationCommandController(id,ingress);}
        @Bean StudioConversationEventController events(StudioIdentity id){return new StudioConversationEventController(id,new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(source)));}
        @Bean StudioExceptionHandler studioErrors(){return new StudioExceptionHandler();}
        @Bean AuthzRestExceptionHandler authErrors(){return new AuthzRestExceptionHandler();}
        @Bean ListingRagExceptionHandler listingErrors(){return new ListingRagExceptionHandler();}
        @Bean ListingSigningCurrentVersionController originalSigning(){return signingController;}
        @Bean ListingTransferEvidenceController originalTransfer(){return transferController;}
        @Bean ListingTransferCompletionController originalReview(){return reviewController;}
    }
    static String nonce(){return Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));}
    static <T> T wire(T obj,Class<T> type){
        try{var codec=new com.bkanent.common.serialize.Fastjson2ConstructorSerialization();var output=new ByteArrayOutputStream();
            var writer=codec.serialize(null,output);writer.writeObject(obj);writer.flushBuffer();return codec.deserialize(null,new ByteArrayInputStream(output.toByteArray())).readObject(type);
        }catch(Exception invalid){throw new IllegalStateException("原RPC编解码失败",invalid);}
    }
    static AuthzResponse bound(AuthzResponse initial,ExecutionBinding b,CallerProof proof){
        var p=initial.context();long now=Instant.now().getEpochSecond(),expires=b.expiresAtEpochSecond();
        AuthzSignature.verifyExecutionBinding(initial,b,Map.of(AUTH_KEY,authority.getPublic()),Instant.now());
        String hash=AuthzCanonicalHash.executionBindingRequestHash(initial,b);
        AuthzSignature.verifyCallerProof(proof,AGENT,"auth-service",AuthzRpcOperation.BIND_EXECUTION,b.requestId(),hash,b.nonce(),
            Set.of(AuthzRpcOperation.BIND_EXECUTION),Map.of(AGENT_KEY,agent.getPublic()),Instant.now());
        var c=AuthzSignature.sign(new AuthorizationContext(p.actorId(),p.permissionRevision(),p.credentialEpoch(),p.permissionHash(),b.operations(),AGENT,
            b.requestId(),b.runId(),b.sessionId(),p.policyDigest(),hash,b.nonce(),now,expires,p.runHardDeadlineEpochSecond(),p.businessIdentities(),AuthzContract.ALGORITHM,AUTH_KEY,null),authority.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(p.actorId(),p.permissionRevision(),p.credentialEpoch(),AuthorizationStatus.ACTIVE,p.permissionHash(),
            now,Math.min(expires,now+25),b.nonce(),AuthzContract.ALGORITHM,AUTH_KEY,null),authority.getPrivate());
        return new AuthzResponse(initial.snapshot(),c,fresh);
    }
    static void configure(Path repo,Path keyFile)throws Exception{
        var gen=KeyPairGenerator.getInstance("Ed25519");authority=gen.generateKeyPair();agent=gen.generateKeyPair();String transportSecret=nonce()+nonce();
        real=StudioTradeCurrentRehearsal.open(repo,AUTH_KEY,authority.getPublic(),AGENT_KEY,transportSecret);
        real.approve();if(!"none".equals(System.getenv("BK_V3_TRADE_SEED")))real.submitMaterial();
        var originalSigning=real.originalSigning();var originalTransfer=real.originalTransfer();
        String originalSubmission=real.submissionId()==null?NO_SUBMISSION:real.submissionId();
        long revision=originalSigning.path("registrationRevision").asLong(-1),transferVersion=originalTransfer.path("evidenceRevision").asLong(-1);
        var sref=new Ref(SIGNING,real.listingId(),real.signingId(),null);var tref=new Ref(TRANSFER,real.listingId(),real.signingId(),originalSubmission);
        seed=Map.of("listingId",Long.toString(real.listingId()),"signingId",real.signingId(),"submissionId",originalSubmission,
            "registrationRevision",revision,"evidenceRevision",transferVersion,"signingRefId",sref.id(),"transferRefId",tref.id(),"transferStatus",originalTransfer.path("status").asText());
        before=real.witness();
        var context=real.originalHttp().getDispatcherServlet().getWebApplicationContext();
        signingController=context.getBean(ListingSigningCurrentVersionController.class);
        transferController=context.getBean(ListingTransferEvidenceController.class);
        reviewController=context.getBean(ListingTransferCompletionController.class);
        listingAuth=new ListingAuthorizationProperties();listingAuth.setEnabled(true);
        listingAuth.setAuthorityPublicKeys(Map.of(AUTH_KEY,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        f=new StudioV3IngressFixture();
        new ResourceDatabasePopulator(new FileSystemResource(repo.resolve("sql/migrations/20261004_supervisor_orchestration.sql"))).execute(f.ds);
        var runs=new OrchestrationStore(f.jdbc,f.mapper);
        policy=new AgentAuthorizationProperties();policy.setEnabled(true);policy.setKeyId(AGENT_KEY);
        policy.setPublicKey(ServiceIdentityCrypto.encodePublicKey(agent.getPublic()));
        policy.setAuthorityPublicKeys(listingAuth.getAuthorityPublicKeys());
        policy.setPrivateKeyPath(keyFile.toString());Files.writeString(keyFile,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(agent.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
        monitor=new AuthorizationVersionMonitor(users->Map.of(),policy.authorityKeys(),Clock.systemUTC());
        var consumer=new AgentAuthorizationConsumer(policy,new AuthorizationCache(64,1024*1024,Duration.ofMinutes(3),8),monitor,Clock.systemUTC());
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("authConsumer",consumer);
        var authRpc=mock(AuthAuthorizationRpcService.class);
        when(authRpc.bindExecution(any(),any(),any())).thenAnswer(i->bound(i.getArgument(0),i.getArgument(1),i.getArgument(2)));
        beans.registerSingleton("controlledAuth",authRpc);gateway=new Gateway();account=mock(AuthPermissionRpcService.class);
        when(account.resolvePrincipal(anyString())).thenAnswer(i->{String actor=gateway.actor(i.getArgument(0));return actor==null?null:new AuthenticatedPrincipal(Long.parseLong(actor));});
        when(account.hasPermission(anyLong(),anyString())).thenAnswer(i->gateway.ops(Long.toString(i.getArgument(0,Long.class))).contains(i.getArgument(1,String.class)));
        beans.registerSingleton("controlledAccount",account);
        var rag=new AgentRagConsumerProperties();rag.setVersionedAuthorizationRequired(true);rag.setKeyId(AGENT_KEY);rag.setSigningSecret(transportSecret);
        leases=new AgentRagCredentialLeaseStore(rag,beans.getBeanProvider(AuthPermissionRpcService.class));
        var port=mock(ListingBusinessSourceRpcService.class);
        when(port.readStudioTradeCurrent(any(),any(),any())).thenAnswer(i->wire(real.rpc().readStudioTradeCurrent(wire(i.getArgument(0),Request.class),
                wire(i.getArgument(1),RagAuthEnvelope.class),wire(i.getArgument(2),AuthzResponse.class)),Reply.class));
        beans.registerSingleton("tradeSource",port);source=new StudioTradeCurrentGoalSource(f.db,f.json,rag,beans.getBeanProvider(ListingBusinessSourceRpcService.class));
        var coordinator=new AgentExecutionBindingCoordinator(policy,beans.getBeanProvider(AuthAuthorizationRpcService.class),beans.getBeanProvider(AgentAuthorizationConsumer.class),
                runs,Clock.systemUTC(),agent.getPrivate());
        var memorySessions=new ConcurrentHashMap<String,com.bkanent.common.agent.SessionMemoryResponse>();var memory=mock(com.bkanent.agent.memory.MemoryStoreClient.class);
        when(memory.getSessionMemory(anyString())).thenAnswer(i->Optional.ofNullable(memorySessions.get(i.getArgument(0,String.class))));
        doAnswer(i->{com.bkanent.common.agent.SessionMemoryUpsertRequest q=i.getArgument(0);memorySessions.putIfAbsent(q.sessionId(),new com.bkanent.common.agent.SessionMemoryResponse(q.sessionId(),q.userId(),Map.of(),null,null,1));return null;}).when(memory).upsertSessionMemory(any());
        var gov=mock(SupervisorGovernanceService.class);when(gov.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));var runner=mock(SupervisorToolLoopRunner.class);
        doAnswer(i->{SupervisorTaskRequest q=i.getArgument(0);AgentAuthorizationScope.current().requireActor(q.userId());return null;}).when(runner).assertRequestIdentity(any());
        f.workspaces.setRunAdmission(runner,new SupervisorSessionOwnershipService(memory),gov,coordinator);
        var model=new StudioConversationIntentGraph(f.model,f.mapper);
        doAnswer(i->{List<Message> m=i.getArgument(0);String text=f.mapper.readTree(m.get(1).getText()).path("instruction").asText();
            String goal=List.of(StudioTradeCurrentGoalSource.SIGNING_GOAL,StudioTradeCurrentGoalSource.TRANSFER_GOAL,StudioTradeCurrentGoalSource.BATCH_GOAL)
                .stream().filter(g->StudioTradeCurrentGoalSource.affirmative(g,text)).findFirst().orElse(null);
            var decision=new LinkedHashMap<String,Object>();decision.put("intent",goal==null?"CLARIFY":"NEW_WORK");decision.put("selection",null);decision.put("reply",goal==null?"请选择确切原当前单及版本。":"");decision.put("goalEvidence",goal);
            return new AssistantMessage(f.mapper.writeValueAsString(decision));
        }).when(f.model).call(anyList(),anyList());
        ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,model,List.of(source));
        var bind=StudioConversationIngress.class.getDeclaredMethod("bindTradeCurrent",StudioTradeCurrentGoalSource.class);bind.setAccessible(true);bind.invoke(ingress,source);
        doAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);var e=AgentAuthorizationScope.current();e.requireRunAssociation();
            if(!req.requestId().equals(e.session().context().runId())||!runs.executionHash(req).equals(e.executionBinding().executionHash()))throw new IllegalStateException("原读工作签证无效");
            return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),req.requestId(),"async-"+f.issued.incrementAndGet(),"ACCEPTED",req.traceId());
        }).when(f.workflows).submitWorkflow(any());
        consumerProvider=beans.getBeanProvider(AgentAuthorizationConsumer.class);
    }
    static void filter(org.apache.catalina.Context ctx,Filter filter,String name,String path){
        var def=new FilterDef();def.setFilterName(name);def.setFilter(filter);ctx.addFilterDef(def);
        var mapping=new FilterMap();mapping.setFilterName(name);mapping.addURLPattern(path);ctx.addFilterMap(mapping);
    }
    static class Gateway implements AutoCloseable {
        final String token=nonce(),signReviewer=nonce(),transferReviewer=nonce(),other=nonce(),revoked=nonce();
        final AtomicBoolean reduced=new AtomicBoolean();final HttpServer server;final ExecutorService pool=Executors.newFixedThreadPool(4);
        final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(new ProxySelector(){public List<Proxy> select(URI u){return List.of(Proxy.NO_PROXY);}public void connectFailed(URI u,SocketAddress a,IOException e){}}).build();
        Gateway()throws Exception{server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);}
        String actor(String t){return token.equals(t)||revoked.equals(t)?OWNER:signReviewer.equals(t)?SIGN_REVIEWER:transferReviewer.equals(t)?TRANSFER_REVIEWER:other.equals(t)?OTHER:null;}
        List<String> ops(String actor){return switch(actor){case OWNER->reduced.get()?BASE:OWN_OPS;
            case SIGN_REVIEWER->List.of("agent.chat.use","agent.workflow.read",SIGNING_REVIEW);
            case TRANSFER_REVIEWER->List.of("agent.chat.use","agent.workflow.read",TRANSFER_REVIEW);
            case OTHER->OWN_OPS;default->List.of();};}
        Map<String,Long> identities(String actor){return OWNER.equals(actor)?Map.of("BROKER",41L,"COMPANY",101L):OTHER.equals(actor)?Map.of("BROKER",42L,"COMPANY",102L):Map.of("COMPANY",101L);}
        String origin(){return "http://127.0.0.1:"+server.getAddress().getPort();}
        void start(String target){server.createContext("/",x->{try{route(x,target);}catch(Exception denied){System.err.println("隔离原交易网关未核实："+(denied instanceof AuthzException a?a.code().name():denied.getClass().getSimpleName()));
            try{x.sendResponseHeaders(denied instanceof AuthzException a?a.code().httpStatus():502,-1);}catch(Exception ignored){}}
            finally{x.close();}});server.setExecutor(pool);server.start();}
        void route(HttpExchange x,String target)throws Exception{
            var uri=x.getRequestURI();String path=AuthzWireCodec.validatePath(uri.getRawPath()),method=x.getRequestMethod();
            boolean isAgent=path.equals("/agent/studio/v3/conversations")||path.startsWith("/agent/studio/v3/conversations/");
            boolean listing=method.equals("GET")&&(path.matches("/listings/[1-9][0-9]{0,18}/signing/registrations/[a-f0-9-]{36}(?:/transfer-submissions/current|/transfer-review/current)?")
                ||path.equals("/listings/signing-review/queue")||path.equals("/listings/transfer-review/queue"));
            if((!isAgent&&!listing)||!Set.of("GET","POST","DELETE").contains(method)){x.sendResponseHeaders(404,-1);return;}
            var headers=x.getRequestHeaders().get("Authorization");if(headers==null||headers.size()!=1||!headers.get(0).startsWith("Bearer ")){x.sendResponseHeaders(401,-1);return;}
            String token=headers.get(0).substring(7),actor=actor(token);if(actor==null){x.sendResponseHeaders(401,-1);return;}
            if(revoked.equals(token)&&reduced.compareAndSet(false,true))monitor.onNotification(OWNER,2,1);
            byte[] body=x.getRequestBody().readNBytes(1024*1024+1);if(body.length>1024*1024){x.sendResponseHeaders(413,-1);return;}
            long now=Instant.now().getEpochSecond(),rev=OWNER.equals(actor)&&reduced.get()?2:1;String aud=isAgent?AGENT:LISTING,hash=AuthzCanonicalHash.bodyHash(body),nonce=nonce();
            var binding=new RequestBinding("gateway",aud,method,path,path,AuthzWireCodec.parseQuery(uri.getRawQuery()),UUID.randomUUID().toString(),null,null,hash,hash,nonce,now,now+25);
            var ops=ops(actor);var ids=identities(actor);
            var snap=AuthzSignature.sign(new AuthorizationSnapshot(actor,rev,1,false,ops,null,ids,AuthzContract.ALGORITHM,AUTH_KEY,null),authority.getPrivate());
            String ph=AuthzCanonicalHash.snapshotHash(snap);
            var c=AuthzSignature.sign(new AuthorizationContext(actor,rev,1,ph,ops,aud,binding.requestId(),null,null,hash,AuthzCanonicalHash.resolveRequestHash(token,binding),
                nonce,now,now+25,now+25,ids,AuthzContract.ALGORITHM,AUTH_KEY,null),authority.getPrivate());
            var fresh=AuthzSignature.sign(new AuthzFreshness(actor,rev,1,AuthorizationStatus.ACTIVE,ph,now,now+25,nonce,AuthzContract.ALGORITHM,AUTH_KEY,null),authority.getPrivate());
            var req=HttpRequest.newBuilder(URI.create(target+uri.toASCIIString())).timeout(Duration.ofSeconds(25)).method(method,HttpRequest.BodyPublishers.ofByteArray(body))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(binding)).header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(snap,c,fresh)));
            var res=client.send(req.build(),HttpResponse.BodyHandlers.ofByteArray());
            for(String n:List.of("Content-Type","Cache-Control"))res.headers().firstValue(n).ifPresent(v->x.getResponseHeaders().set(n,v));
            x.sendResponseHeaders(res.statusCode(),res.body().length);x.getResponseBody().write(res.body());
        }
        public void close(){server.stop(0);pool.shutdownNow();}
    }
    public static void main(String[] args)throws Exception{
        Path out=Path.of(args[0]).toAbsolutePath(),repo=Path.of(args[1]).toAbsolutePath();
        if(Files.isSymbolicLink(out)||!Files.getPosixFilePermissions(out).equals(PosixFilePermissions.fromString("rwx------")))throw new IllegalArgumentException("本次私有0700目录");
        System.setProperty("maven.multiModuleProjectDirectory",repo.toString());System.setProperty("agent.studio.v3.enabled","true");
        Path pem=Files.createTempFile(out,"ephemeral-agent-",".pem",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Path ready=out.resolve("ready.json");Tomcat cat=null;AnnotationConfigWebApplicationContext web=null;
        try{configure(repo,pem);cat=new Tomcat();cat.setBaseDir(out.resolve("container").toString());cat.setPort(0);
            var conn=cat.getConnector();conn.setProperty("address","127.0.0.1");var ctx=cat.addContext("",out.toString());
            filter(ctx,new AgentRagCredentialFilter(leases,policy,consumerProvider),"agent-auth","/agent/*");
            filter(ctx,new ListingAuthorizationIngressFilter(listingAuth),"listing-auth","/listings/*");
            web=new AnnotationConfigWebApplicationContext();web.register(Routes.class);var servlet=Tomcat.addServlet(ctx,"mvc",new DispatcherServlet(web));
            servlet.setLoadOnStartup(1);ctx.addServletMappingDecoded("/","mvc");cat.start();gateway.start("http://127.0.0.1:"+conn.getLocalPort());
            var cfg=new LinkedHashMap<String,Object>(seed);cfg.putAll(Map.of("origin",gateway.origin(),"token",gateway.token,"signingReviewerToken",gateway.signReviewer,
                "transferReviewerToken",gateway.transferReviewer,"reviewerToken",gateway.transferReviewer,"otherToken",gateway.other,"revokedToken",gateway.revoked,
                "brokerUserId",123,"signingReviewerUserId",775,"transferReviewerUserId",774));
            Path s=Files.createTempFile(out,"ready-new-",".json",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(s,f.mapper.writeValueAsString(cfg));Files.move(s,ready,StandardCopyOption.ATOMIC_MOVE);
            long until=System.nanoTime()+Duration.ofMinutes(15).toNanos();while(Files.exists(ready)&&System.nanoTime()<until)Thread.sleep(250);
        }finally{
            Files.deleteIfExists(ready);if(gateway!=null)gateway.close();Files.deleteIfExists(pem);
            if(real!=null&&before!=null){var after=real.witness();var evidence=Map.of("before",before,"after",after,"unchanged",before.equals(after),
                "revoked",gateway!=null&&gateway.reduced.get(),"readOnly",true,"originalSigningId",real.signingId());
                Path result=Files.createFile(out.resolve("evidence.json"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                Files.writeString(result,new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(evidence));}
            if(cat!=null){cat.stop();cat.destroy();}if(web!=null)web.close();if(real!=null)real.close();
        }
    }
}
