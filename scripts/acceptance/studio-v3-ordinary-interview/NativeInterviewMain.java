package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.security.*;
import com.bkanent.agent.service.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.interview.StudioInterview;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.service.StudioInterviewDomainContractTest;
import com.bkanent.interview.runtime.InterviewController;
import com.bkanent.interview.security.InterviewAuthorizationFilter;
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
import java.util.concurrent.atomic.*;
import static com.bkanent.common.interview.StudioInterview.*;
import static org.mockito.Mockito.*;

/** 仅本机浏览器联验：原 V3、原普通访谈 HTTP controller/filter + 两域 H2，模型/平台签发/异步调度受控。 */
public final class NativeInterviewMain {
    static StudioInterviewDomainContractTest domain;
    static StudioV3IngressFixture f;
    static StudioInterviewExecution execution;
    static StudioInterviewTransport transport;
    static StudioConversationIngress ingress;
    static OrchestrationStore runs;
    static AgentAuthorizationProperties policy;
    static AgentRagCredentialLeaseStore leases;
    static AuthPermissionRpcService account;
    static AuthorizationVersionMonitor monitor;
    static Gateway gateway;
    static InterviewController originalInterview;
    static final ExecutorService workers=Executors.newFixedThreadPool(2);
    static final AtomicInteger callbacks=new AtomicInteger(),failedCallbacks=new AtomicInteger();
    static final String USER="123",OTHER="456";
    static final List<String> NORMAL=List.of("agent.chat.use","agent.workflow.read",INITIATE,READ);
    static final List<String> REDUCED=List.of("agent.chat.use","agent.workflow.read",READ);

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
        @Bean @RequestScope StudioIdentity identity(HttpServletRequest req){
            return new StudioIdentity(new AgentPrincipalContext(req,account,policy),account,req);
        }
        @Bean StudioConversationController conversations(StudioIdentity id){return new StudioConversationController(id,f.conversations);}
        @Bean StudioConversationCommandController messages(StudioIdentity id){return new StudioConversationCommandController(id,ingress);}
        @Bean StudioConversationEventController events(StudioIdentity id){
            return new StudioConversationEventController(id,new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(execution)));
        }
        @Bean StudioExceptionHandler studioErrors(){return new StudioExceptionHandler();}
        @Bean AuthzRestExceptionHandler authErrors(){return new AuthzRestExceptionHandler();}
        @Bean InterviewController originalInterview(){return originalInterview;}
    }
    static <T> T wire(T obj,Class<T> type){
        try{var codec=new com.bkanent.common.serialize.Fastjson2ConstructorSerialization();var output=new ByteArrayOutputStream();
            var writer=codec.serialize(null,output);writer.writeObject(obj);writer.flushBuffer();
            return codec.deserialize(null,new ByteArrayInputStream(output.toByteArray())).readObject(type);
        }catch(Exception invalid){throw new IllegalStateException("原RPC编解码失败",invalid);}
    }
    static AuthzResponse issueBound(AuthzResponse initial,ExecutionBinding b,CallerProof proof){
        var p=initial.context();long now=Instant.now().getEpochSecond(),expires=b.expiresAtEpochSecond();
        String key=StudioInterviewDomainContractTest.AUTH;
        AuthzSignature.verifyExecutionBinding(initial,b,Map.of(key,domain.authority.getPublic()),Instant.now());
        String hash=AuthzCanonicalHash.executionBindingRequestHash(initial,b);
        AuthzSignature.verifyCallerProof(proof,AGENT,"auth-service",AuthzRpcOperation.BIND_EXECUTION,b.requestId(),hash,b.nonce(),
            Set.of(AuthzRpcOperation.BIND_EXECUTION),Map.of(StudioInterviewDomainContractTest.AGENT_KEY,domain.agent.getPublic()),Instant.now());
        var c=AuthzSignature.sign(new AuthorizationContext(p.actorId(),p.permissionRevision(),p.credentialEpoch(),p.permissionHash(),b.operations(),AGENT,
            b.requestId(),b.runId(),b.sessionId(),p.policyDigest(),hash,b.nonce(),now,expires,p.runHardDeadlineEpochSecond(),p.businessIdentities(),AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(p.actorId(),p.permissionRevision(),p.credentialEpoch(),AuthorizationStatus.ACTIVE,p.permissionHash(),
            now,Math.min(expires,now+25),b.nonce(),AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
        return new AuthzResponse(initial.snapshot(),c,fresh);
    }
    static void configure(Path repo,Path keyFile)throws Exception{
        domain=new StudioInterviewDomainContractTest();domain.setup();
        originalInterview=domain.mvc.getDispatcherServlet().getWebApplicationContext().getBean(InterviewController.class);
        f=new StudioV3IngressFixture();
        for(String name:List.of("20261230_studio_v3_interview_goals.sql","20261004_supervisor_orchestration.sql"))
            new ResourceDatabasePopulator(new FileSystemResource(repo.resolve("sql/migrations").resolve(name))).execute(f.ds);
        runs=new OrchestrationStore(f.jdbc,f.mapper);
        policy=new AgentAuthorizationProperties();policy.setEnabled(true);policy.setKeyId(StudioInterviewDomainContractTest.AGENT_KEY);
        policy.setPublicKey(ServiceIdentityCrypto.encodePublicKey(domain.agent.getPublic()));
        policy.setAuthorityPublicKeys(Map.of(StudioInterviewDomainContractTest.AUTH,ServiceIdentityCrypto.encodePublicKey(domain.authority.getPublic())));
        policy.setPrivateKeyPath(keyFile.toString());Files.writeString(keyFile,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(domain.agent.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
        monitor=new AuthorizationVersionMonitor(users->Map.of(),policy.authorityKeys(),Clock.systemUTC());
        var consumer=new AgentAuthorizationConsumer(policy,new AuthorizationCache(64,1024*1024,Duration.ofMinutes(3),8),monitor,Clock.systemUTC());
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("authConsumer",consumer);
        var authRpc=mock(AuthAuthorizationRpcService.class);
        when(authRpc.bindExecution(any(),any(),any())).thenAnswer(i->issueBound(i.getArgument(0),i.getArgument(1),i.getArgument(2)));
        beans.registerSingleton("controlledAuth",authRpc);
        gateway=new Gateway();
        account=mock(AuthPermissionRpcService.class);
        when(account.resolvePrincipal(anyString())).thenAnswer(i->{String token=i.getArgument(0),actor=gateway.actor(token);return actor==null?null:new AuthenticatedPrincipal(Long.parseLong(actor));});
        when(account.hasPermission(anyLong(),anyString())).thenAnswer(i->gateway.operations(Long.toString(i.getArgument(0,Long.class))).contains(i.getArgument(1,String.class)));
        beans.registerSingleton("controlledAccount",account);
        var rag=new AgentRagConsumerProperties();rag.setVersionedAuthorizationRequired(true);
        leases=new AgentRagCredentialLeaseStore(rag,beans.getBeanProvider(AuthPermissionRpcService.class));
        beans.registerSingleton("interviewRpc",new StudioInterviewRpcService(){
            public SelectionReply resolve(Selection q,AuthzResponse a,Proof p){return wire(domain.rpc.resolve(wire(q,Selection.class),wire(a,AuthzResponse.class),wire(p,Proof.class)),SelectionReply.class);}
            public FactReply apply(Command q,AuthzResponse a,Proof p){return wire(domain.rpc.apply(wire(q,Command.class),wire(a,AuthzResponse.class),wire(p,Proof.class)),FactReply.class);}
            public FactReply receipt(Lookup q,AuthzResponse a,Proof p){return wire(domain.rpc.receipt(wire(q,Lookup.class),wire(a,AuthzResponse.class),wire(p,Proof.class)),FactReply.class);}
        });
        transport=new StudioInterviewTransport(policy,beans.getBeanProvider(StudioInterviewRpcService.class),runs,f.json,StudioInterviewDomainContractTest.SOURCE,
                ServiceIdentityCrypto.encodePublicKey(domain.source.getPublic()));
        execution=new StudioInterviewExecution(f.db,f.json,transport);
        var coordinator=new AgentExecutionBindingCoordinator(policy,beans.getBeanProvider(AuthAuthorizationRpcService.class),beans.getBeanProvider(AgentAuthorizationConsumer.class),
                runs,Clock.systemUTC(),domain.agent.getPrivate());
        var memorySessions=new ConcurrentHashMap<String,com.bkanent.common.agent.SessionMemoryResponse>();
        var memory=mock(com.bkanent.agent.memory.MemoryStoreClient.class);
        when(memory.getSessionMemory(anyString())).thenAnswer(i->Optional.ofNullable(memorySessions.get(i.getArgument(0,String.class))));
        doAnswer(i->{com.bkanent.common.agent.SessionMemoryUpsertRequest q=i.getArgument(0);memorySessions.putIfAbsent(q.sessionId(),new com.bkanent.common.agent.SessionMemoryResponse(q.sessionId(),q.userId(),Map.of(),null,null,1));return null;}).when(memory).upsertSessionMemory(any());
        var governance=mock(SupervisorGovernanceService.class);when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
        var runner=mock(SupervisorToolLoopRunner.class);
        doAnswer(i->{SupervisorTaskRequest q=i.getArgument(0);AgentAuthorizationScope.current().requireActor(q.userId());return null;}).when(runner).assertRequestIdentity(any());
        f.workspaces.setRunAdmission(runner,new SupervisorSessionOwnershipService(memory),governance,coordinator);
        var model=new StudioConversationIntentGraph(f.model,f.mapper);
        doAnswer(i->{List<Message> m=i.getArgument(0);String text=f.mapper.readTree(m.get(1).getText()).path("instruction").asText();
            String goal=!StudioInterviewExecution.preparations(text).isEmpty()?(StudioInterviewExecution.initiateInstruction(text)?StudioInterviewExecution.INITIATE:StudioInterviewExecution.PREPARE)
                    :StudioInterviewExecution.startInstruction(text)?StudioInterviewExecution.START:null;
            if(goal!=null){var decision=new LinkedHashMap<String,Object>();decision.put("intent","NEW_WORK");decision.put("selection",null);decision.put("reply","");decision.put("goalEvidence",goal);
                return new AssistantMessage(f.mapper.writeValueAsString(decision));}
            return new AssistantMessage("{\"intent\":\"CLARIFY\",\"selection\":null,\"reply\":\"请选择明确普通访谈场景、角色和目标。\"}");
        }).when(f.model).call(anyList(),anyList());
        ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,model,List.of(transport));
        // 浏览器只跑真正已整合入口，不默默降级到手工注册目标。
        var bind=StudioConversationIngress.class.getDeclaredMethod("bindInterview",StudioInterviewExecution.class);
        bind.setAccessible(true);bind.invoke(ingress,execution);
        doAnswer(i->{
            SupervisorTaskRequest req=i.getArgument(0);String id=req.requestId();
            AgentAuthorizationScope.current().requireRunAssociation();leases.capture(id,req.userId());
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){
                public void afterCommit(){workers.execute(()->{
                    try(var scope=leases.openLease(id,req.userId())){
                        var s=new ToolLoopState();s.request=runs.originalRequest(id);s.userId=req.userId();s.sessionId=req.sessionId();s.runId=id;
                        var cap=execution.capability(s);if(cap==null)throw new IllegalStateException("原目标未落账");
                        String args="{}";
                        var openings=StudioInterviewExecution.preparations(req.userMessage());
                        if(!openings.isEmpty()){
                            var drafts=new ArrayList<Map<String,Object>>();
                            for(int n=0;n<openings.size();n++)drafts.add(Map.of("target",n+1,"questions",List.of(
                                Map.of("content","已观察到的实际情况是什么？","focusLabel","事实核对","core",true),
                                Map.of("content","还有哪些未解决的具体问题？","focusLabel","原因与复盘","core",true))));
                            args=f.json.write(Map.of("drafts",drafts));
                        }
                        cap.callback().call(args,new org.springframework.ai.chat.model.ToolContext(Map.of("userId",s.userId,"runId",s.runId,"sessionId",s.sessionId)));
                        callbacks.incrementAndGet();
                    }catch(Exception failed){
                        failedCallbacks.incrementAndGet();String code=failed instanceof AuthzException a?a.code().name():failed instanceof StudioException e?e.code():failed.getClass().getSimpleName();
                        System.err.println("受控原执行未核实："+code);
                    }finally{leases.discard(id);}
                });}
            });
            return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),id,"async-"+f.issued.incrementAndGet(),"ACCEPTED",req.traceId());
        }).when(f.workflows).submitWorkflow(any());
        filterProvider=beans.getBeanProvider(AgentAuthorizationConsumer.class);
    }
    static org.springframework.beans.factory.ObjectProvider<AgentAuthorizationConsumer> filterProvider;
    static void filter(org.apache.catalina.Context ctx,Filter filter,String name,String path){
        var def=new FilterDef();def.setFilterName(name);def.setFilter(filter);ctx.addFilterDef(def);
        var mapping=new FilterMap();mapping.setFilterName(name);mapping.addURLPattern(path);ctx.addFilterMap(mapping);
    }
    static final class Gateway implements AutoCloseable {
        final String token=StudioInterviewDomainContractTest.nonce(),other=StudioInterviewDomainContractTest.nonce(),revoked=StudioInterviewDomainContractTest.nonce();
        final AtomicBoolean reduced=new AtomicBoolean();
        final HttpServer proxy;final ExecutorService pool=Executors.newFixedThreadPool(4);
        final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER)
            .proxy(new ProxySelector(){public List<Proxy> select(URI uri){return List.of(Proxy.NO_PROXY);}public void connectFailed(URI uri,SocketAddress address,IOException failed){}}).build();
        Gateway()throws Exception{proxy=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);}
        String actor(String value){return token.equals(value)||revoked.equals(value)?USER:other.equals(value)?OTHER:null;}
        List<String> operations(String actor){return USER.equals(actor)?(reduced.get()?REDUCED:NORMAL):OTHER.equals(actor)?NORMAL:List.of();}
        String origin(){return "http://127.0.0.1:"+proxy.getAddress().getPort();}
        void start(String root){proxy.createContext("/",x->{try{route(x,root);}catch(Exception bad){String code=bad instanceof AuthzException a?a.code().name():bad.getClass().getSimpleName();
            System.err.println("隔离网关请求未核实："+code);try{x.sendResponseHeaders(bad instanceof AuthzException a?a.code().httpStatus():502,-1);}catch(Exception ignored){}}
            finally{x.close();}});proxy.setExecutor(pool);proxy.start();}
        void route(HttpExchange x,String root)throws Exception{
            var uri=x.getRequestURI();String path=AuthzWireCodec.validatePath(uri.getRawPath());boolean isAgent=path.equals("/agent/studio/v3/conversations")||path.startsWith("/agent/studio/v3/conversations/");
            boolean isInterview=path.equals("/interviews")||path.startsWith("/interviews/")&&!path.startsWith("/interviews/external/");
            if((!isAgent&&!isInterview)||!Set.of("GET","POST","DELETE").contains(x.getRequestMethod())){x.sendResponseHeaders(404,-1);return;}
            var headers=x.getRequestHeaders();List<String> auth=headers.get("Authorization");if(auth==null||auth.size()!=1||!auth.get(0).startsWith("Bearer ")){x.sendResponseHeaders(401,-1);return;}
            String token=auth.get(0).substring(7),actor=actor(token);if(actor==null){x.sendResponseHeaders(401,-1);return;}
            if(revoked.equals(token)&&reduced.compareAndSet(false,true))monitor.onNotification(USER,4,1);
            var ticket=headers.get("X-Ticket");if(ticket!=null&&(ticket.size()!=1||ticket.get(0).length()>4096)){x.sendResponseHeaders(400,-1);return;}
            byte[] body=x.getRequestBody().readNBytes(1024*1024+1);if(body.length>1024*1024){x.sendResponseHeaders(413,-1);return;}
            long now=Instant.now().getEpochSecond(),rev=USER.equals(actor)&&reduced.get()?4L:3L;
            String aud=isAgent?AGENT:INTERVIEW,hash=AuthzCanonicalHash.bodyHash(body),nonce=StudioInterviewDomainContractTest.nonce();
            var req=new RequestBinding("gateway",aud,x.getRequestMethod(),path,path,AuthzWireCodec.parseQuery(uri.getRawQuery()),UUID.randomUUID().toString(),null,null,hash,hash,nonce,now,now+25);
            var ops=operations(actor);String key=StudioInterviewDomainContractTest.AUTH;
            var ids=Map.of("COMPANY",101L,"BROKER",USER.equals(actor)?41L:42L);
            var snap=AuthzSignature.sign(new AuthorizationSnapshot(actor,rev,1,false,ops,null,ids,AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
            String ph=AuthzCanonicalHash.snapshotHash(snap);
            var c=AuthzSignature.sign(new AuthorizationContext(actor,rev,1,ph,ops,aud,req.requestId(),null,null,hash,
                    AuthzCanonicalHash.resolveRequestHash(token,req),nonce,now,now+25,now+25,ids,AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
            var fresh=AuthzSignature.sign(new AuthzFreshness(actor,rev,1,AuthorizationStatus.ACTIVE,ph,now,now+25,nonce,AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
            var target=HttpRequest.newBuilder(URI.create(root+uri.toASCIIString())).timeout(Duration.ofSeconds(25)).method(x.getRequestMethod(),HttpRequest.BodyPublishers.ofByteArray(body))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json").header("Accept","application/json")
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(req)).header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(snap,c,fresh)));
            if(ticket!=null)target.header("X-Ticket",ticket.get(0));
            var reply=http.send(target.build(),HttpResponse.BodyHandlers.ofByteArray());
            for(String name:List.of("Content-Type","Cache-Control","Pragma","Referrer-Policy"))reply.headers().firstValue(name).ifPresent(value->x.getResponseHeaders().set(name,value));
            x.sendResponseHeaders(reply.statusCode(),reply.body().length);x.getResponseBody().write(reply.body());
        }
        public void close(){proxy.stop(0);pool.shutdownNow();}
    }
    static Map<String,Object> evidence(){
        var rows=domain.jdbc.queryForList("SELECT id,case_id,status,version,entry_source,created_by_user_id FROM interview_session WHERE deleted=0 ORDER BY id");
        return Map.ofEntries(Map.entry("caseCount",domain.count("interview_case")),Map.entry("sessionCount",domain.count("interview_session")),
            Map.entry("candidateCount",domain.count("interview_question")),Map.entry("confirmedCount",domain.jdbc.queryForObject("SELECT COUNT(*) FROM interview_question WHERE confirmed=1 AND deleted=0",Integer.class)),
            Map.entry("originalReceiptCount",domain.count("interview_studio_v3_receipt")),Map.entry("startedCount",domain.jdbc.queryForObject("SELECT COUNT(*) FROM interview_session WHERE started_at IS NOT NULL AND deleted=0",Integer.class)),
            Map.entry("sessions",rows),Map.entry("callbacks",callbacks.get()),Map.entry("failedCallbacks",failedCallbacks.get()),Map.entry("revoked",gateway.reduced.get()));
    }
    public static void main(String[] args)throws Exception{
        Path dir=Path.of(args[0]).toAbsolutePath(),repo=Path.of(args[1]).toAbsolutePath();
        if(Files.isSymbolicLink(dir)||!Files.getPosixFilePermissions(dir).equals(PosixFilePermissions.fromString("rwx------")))throw new IllegalArgumentException("必须是本次私有0700目录");
        System.setProperty("maven.multiModuleProjectDirectory",repo.toString());System.setProperty("agent.studio.v3.enabled","true");
        Path pem=Files.createTempFile(dir,"ephemeral-agent-",".pem",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Path ready=dir.resolve("ready.json");Tomcat tomcat=null;AnnotationConfigWebApplicationContext web=null;
        try{
            configure(repo,pem);tomcat=new Tomcat();tomcat.setBaseDir(dir.resolve("container").toString());tomcat.setPort(0);
            var conn=tomcat.getConnector();conn.setProperty("address","127.0.0.1");var ctx=tomcat.addContext("",dir.toString());
            filter(ctx,new AgentRagCredentialFilter(leases,policy,filterProvider),"agent-auth","/agent/*");
            filter(ctx,new InterviewAuthorizationFilter(domain.properties),"interview-auth","/interviews/*");
            web=new AnnotationConfigWebApplicationContext();web.register(Routes.class);
            var servlet=Tomcat.addServlet(ctx,"mvc",new DispatcherServlet(web));servlet.setLoadOnStartup(1);ctx.addServletMappingDecoded("/","mvc");
            tomcat.start();gateway.start("http://127.0.0.1:"+conn.getLocalPort());
            Path staging=Files.createTempFile(dir,"ready-new-",".json",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(staging,f.mapper.writeValueAsString(Map.of("origin",gateway.origin(),"token",gateway.token,"otherToken",gateway.other,"reviewerToken",gateway.other,
                    "revokedToken",gateway.revoked,"brokerUserId",123,"reviewerUserId",456,"authMode","controlled-versioned","interviewSourceMode","native")));
            Files.move(staging,ready,StandardCopyOption.ATOMIC_MOVE);
            long until=System.nanoTime()+Duration.ofMinutes(15).toNanos();while(Files.exists(ready)&&System.nanoTime()<until)Thread.sleep(250);
        }finally{
            Files.deleteIfExists(ready);if(gateway!=null)gateway.close();workers.shutdownNow();workers.awaitTermination(5,TimeUnit.SECONDS);Files.deleteIfExists(pem);
            if(domain!=null&&f!=null&&gateway!=null){Path output=Files.createFile(dir.resolve("evidence.json"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));Files.writeString(output,f.mapper.writeValueAsString(evidence()));}
            if(tomcat!=null){tomcat.stop();tomcat.destroy();}if(web!=null)web.close();
        }
    }
}
