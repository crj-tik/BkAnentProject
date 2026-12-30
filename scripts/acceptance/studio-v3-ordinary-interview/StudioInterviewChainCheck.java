package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.interview.StudioInterview;
import com.bkanent.common.rpc.StudioInterviewRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.service.StudioInterviewDomainContractTest;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import static com.bkanent.common.interview.StudioInterview.*;
import static org.mockito.Mockito.*;

/** 测试组合：真实 Agent 会话入账/运行签证/原工具回调 → 真正 Interview Provider/H2 → 原 HTTP MANAGE 人工选择/开始 → 同一 Work 原通知。 */
public final class StudioInterviewChainCheck {
    static final String ACTOR="123",TOKEN="synthetic-combined-interview-login";
    final StudioInterviewDomainContractTest domain;
    final StudioV3IngressFixture f;
    final OrchestrationStore runs;
    final AgentAuthorizationConsumer consumer;
    final StudioConversationIngress ingress;
    final StudioInterviewTransport transport;
    final StudioInterviewExecution exec;
    final StudioConversationEvents events;
    final List<String> operations=List.of("agent.chat.use","agent.workflow.read",INITIATE,READ);
    final String cid;final boolean integratedIngress;
    StudioInterviewChainCheck(Path root,Path secretDir)throws Exception{
        domain=new StudioInterviewDomainContractTest();domain.setup();
        f=new StudioV3IngressFixture();
        for(String name:List.of("20261230_studio_v3_interview_goals.sql","20261004_supervisor_orchestration.sql"))
            new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations").resolve(name))).execute(f.ds);
        runs=new OrchestrationStore(f.jdbc,f.mapper);
        doAnswer(i->{
            SupervisorTaskRequest req=i.getArgument(0);String id=req.requestId();
            runs.register(id,req);return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),id,"async-"+f.issued.incrementAndGet(),"ACCEPTED",req.traceId());
        }).when(f.workflows).submitWorkflow(any());
        var p=new AgentAuthorizationProperties();p.setEnabled(true);p.setKeyId(StudioInterviewDomainContractTest.AGENT_KEY);
        p.setPublicKey(ServiceIdentityCrypto.encodePublicKey(domain.agent.getPublic()));
        p.setAuthorityPublicKeys(Map.of(StudioInterviewDomainContractTest.AUTH,ServiceIdentityCrypto.encodePublicKey(domain.authority.getPublic())));
        Path pem=Files.createFile(secretDir.resolve("ephemeral-agent.pem"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(pem,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(domain.agent.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
        p.setPrivateKeyPath(pem.toString());
        var monitor=new AuthorizationVersionMonitor(users->Map.of(),p.authorityKeys(),Clock.systemUTC());
        consumer=new AgentAuthorizationConsumer(p,new AuthorizationCache(16,128*1024,Duration.ofMinutes(3),8),monitor,Clock.systemUTC());
        var beans=new DefaultListableBeanFactory();
        // 原受理机制要求真绑定。这里平台账号/签发受控，但原 Coordinator、CallerProof、Consumer、持久运行哈希均真实。
        var authRpc=mock(AuthAuthorizationRpcService.class);
        when(authRpc.bindExecution(any(),any(),any())).thenAnswer(i->issuer(i.getArgument(0),i.getArgument(1),i.getArgument(2)));
        beans.registerSingleton("controlledAuthority",authRpc);beans.registerSingleton("agentConsumer",consumer);
        var coordinator=new AgentExecutionBindingCoordinator(p,beans.getBeanProvider(AuthAuthorizationRpcService.class),
                beans.getBeanProvider(AgentAuthorizationConsumer.class),runs,Clock.systemUTC(),domain.agent.getPrivate());
        var sessions=new java.util.concurrent.ConcurrentHashMap<String,com.bkanent.common.agent.SessionMemoryResponse>();
        var memory=mock(com.bkanent.agent.memory.MemoryStoreClient.class);
        when(memory.getSessionMemory(anyString())).thenAnswer(i->Optional.ofNullable(sessions.get(i.getArgument(0,String.class))));
        doAnswer(i->{com.bkanent.common.agent.SessionMemoryUpsertRequest q=i.getArgument(0);
            sessions.putIfAbsent(q.sessionId(),new com.bkanent.common.agent.SessionMemoryResponse(q.sessionId(),q.userId(),Map.of(),null,null,1));return null;
        }).when(memory).upsertSessionMemory(any());
        var gov=mock(com.bkanent.agent.service.SupervisorGovernanceService.class);when(gov.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
        var runner=mock(SupervisorToolLoopRunner.class);
        doAnswer(i->{SupervisorTaskRequest q=i.getArgument(0);AgentAuthorizationScope.current().requireActor(q.userId());return null;}).when(runner).assertRequestIdentity(any());
        f.workspaces.setRunAdmission(runner,new com.bkanent.agent.service.SupervisorSessionOwnershipService(memory),gov,coordinator);
        // 按项目真实 Dubbo constructor codec 完整复制来件/回执；仍是同 JVM，不声称 TCP。
        beans.registerSingleton("studioInterviewRpcBridge",new StudioInterviewRpcService(){
            public SelectionReply resolve(Selection q,AuthzResponse a,Proof p){
                return wire(domain.rpc.resolve(wire(q,Selection.class),wire(a,AuthzResponse.class),wire(p,Proof.class)),SelectionReply.class);
            }
            public FactReply apply(Command q,AuthzResponse a,Proof p){
                return wire(domain.rpc.apply(wire(q,Command.class),wire(a,AuthzResponse.class),wire(p,Proof.class)),FactReply.class);
            }
            public FactReply receipt(Lookup q,AuthzResponse a,Proof p){
                return wire(domain.rpc.receipt(wire(q,Lookup.class),wire(a,AuthzResponse.class),wire(p,Proof.class)),FactReply.class);
            }
        });
        transport=new StudioInterviewTransport(p,beans.getBeanProvider(StudioInterviewRpcService.class),runs,f.json,
                StudioInterviewDomainContractTest.SOURCE,ServiceIdentityCrypto.encodePublicKey(domain.source.getPublic()));
        exec=new StudioInterviewExecution(f.db,f.json,transport);
        ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(transport));
        boolean integrated=false;
        try{
            var bind=StudioConversationIngress.class.getDeclaredMethod("bindInterview",StudioInterviewExecution.class);
            bind.setAccessible(true);bind.invoke(ingress,exec);integrated=true;
        }catch(NoSuchMethodException standalone){/* 独立适配分支尚未合入共享挂点，明确以分层方式运行。 */}
        integratedIngress=integrated;
        if("1".equals(System.getenv("BK_V3_EXPECT_INTEGRATED"))&&!integratedIngress)throw new IllegalStateException("缺少候选原 Ingress 挂点");
        events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(exec));
        cid=(String)f.conversations.create(ACTOR,Map.of("requestId","chain-c")).get("conversationId");
    }
    static <T> T wire(T obj,Class<T> type){
        try{
            var codec=new com.bkanent.common.serialize.Fastjson2ConstructorSerialization();var output=new java.io.ByteArrayOutputStream();
            var writer=codec.serialize(null,output);writer.writeObject(obj);writer.flushBuffer();
            return codec.deserialize(null,new java.io.ByteArrayInputStream(output.toByteArray())).readObject(type);
        }catch(Exception invalid){throw new IllegalStateException("原 RPC 编解码失败",invalid);}
    }
    AgentAuthorizationScope.Entry authenticate(String method,String path,byte[] bytes,List<String> ops,String actor){
        long now=Instant.now().getEpochSecond();String nonce=StudioInterviewDomainContractTest.nonce(),digest=AuthzCanonicalHash.bodyHash(bytes);
        var req=new RequestBinding("gateway",AGENT,method,path,path,List.of(),UUID.randomUUID().toString(),null,null,digest,digest,nonce,now,now+25);
        var ids=Map.of("COMPANY",101L,"BROKER",41L);String key=StudioInterviewDomainContractTest.AUTH;
        long revision=ops.contains(INITIATE)?3L:4L;
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(actor,revision,1,false,ops,null,ids,AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
        String ph=AuthzCanonicalHash.snapshotHash(snapshot);
        var ctx=AuthzSignature.sign(new AuthorizationContext(actor,revision,1,ph,ops,AGENT,req.requestId(),null,null,digest,
            AuthzCanonicalHash.resolveRequestHash(TOKEN,req),nonce,now,now+25,now+25,ids,AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(actor,revision,1,AuthorizationStatus.ACTIVE,ph,now,now+25,nonce,AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
        return consumer.verify(new AuthzResponse(snapshot,ctx,fresh),req,TOKEN,method,path,null,bytes);
    }
    AuthzResponse issuer(AuthzResponse initial,ExecutionBinding b,CallerProof proof){
        var p=initial.context();long now=Instant.now().getEpochSecond();long expires=b.expiresAtEpochSecond();
        var keys=Map.of(StudioInterviewDomainContractTest.AUTH,domain.authority.getPublic());
        AuthzSignature.verifyExecutionBinding(initial,b,keys,Instant.now());
        String key=StudioInterviewDomainContractTest.AUTH;String requestHash=AuthzCanonicalHash.executionBindingRequestHash(initial,b);
        AuthzSignature.verifyCallerProof(proof,AGENT,"auth-service",AuthzRpcOperation.BIND_EXECUTION,b.requestId(),requestHash,b.nonce(),
            Set.of(AuthzRpcOperation.BIND_EXECUTION),Map.of(StudioInterviewDomainContractTest.AGENT_KEY,domain.agent.getPublic()),Instant.now());
        var context=AuthzSignature.sign(new AuthorizationContext(p.actorId(),p.permissionRevision(),p.credentialEpoch(),p.permissionHash(),b.operations(),
            AGENT,b.requestId(),b.runId(),b.sessionId(),p.policyDigest(),requestHash,b.nonce(),now,expires,p.runHardDeadlineEpochSecond(),p.businessIdentities(),
            AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
        var f=AuthzSignature.sign(new AuthzFreshness(p.actorId(),p.permissionRevision(),p.credentialEpoch(),AuthorizationStatus.ACTIVE,
            p.permissionHash(),now,Math.min(expires,now+25),b.nonce(),AuthzContract.ALGORITHM,key,null),domain.authority.getPrivate());
        return new AuthzResponse(initial.snapshot(),context,f);
    }
    void bind(AgentAuthorizationScope.Entry entry,SupervisorTaskRequest request){
        entry.requireRunAssociation();
        check(entry.executionBinding()!=null&&request.requestId().equals(entry.session().context().runId())
            &&runs.executionHash(request).equals(entry.executionBinding().executionHash()),"original run admission signature");
    }
    List<Map<String,Object>> notices()throws Exception{
        var entry=authenticate("GET","/agent/studio/v3/conversations/"+cid+"/events",new byte[0],operations,ACTOR);
        try(var scope=AgentAuthorizationScope.open(entry)){return f.json.objects(events.read(ACTOR,cid,null,40).get("items"));}
        finally{consumer.releaseIngress(entry);}
    }
    static void check(boolean b,String detail){if(!b)throw new AssertionError(detail);}
    static String text(Object value){return String.valueOf(value);}
    void run()throws Exception{
        String phrase="请发起访谈：门店经营｜店长｜复盘本月带看；社区专家｜社区专家｜核对供需";
        var body=Map.<String,Object>of("requestId","initiate-same","content",phrase);
        var entry=authenticate("POST","/agent/studio/v3/conversations/"+cid+"/messages",f.mapper.writeValueAsBytes(body),operations,ACTOR);
        Map<String,Object> accepted;
        try(var scope=AgentAuthorizationScope.open(entry)){
            // 测试层精确调用原受理+独立 goal register 挂点。正式 Ingress/Graph 由整合候选回归，模型和异步调度均受控。
            if(integratedIngress)f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"INTERVIEW_INITIATE\"}");
            else f.choose("NEW_WORK",null);
            transport.requireAllowed(ACTOR);
            accepted=ingress.submit(ACTOR,cid,body,()->{entry.requireActor(ACTOR);});
            if(!integratedIngress)f.db.transaction(()->{exec.register(ACTOR,cid,"initiate-same",accepted,StudioInterviewExecution.INITIATE,phrase,List.of());return null;});
            var req=runs.originalRequest(text(accepted.get("runId")));bind(entry,req);
            var s=new ToolLoopState();s.userId=ACTOR;s.runId=req.requestId();s.sessionId=req.sessionId();s.request=req;
            check(exec.completion(s)==null,"model solo cannot complete");
            var args=f.json.write(Map.of("drafts",List.of(
                Map.of("target",1,"questions",List.of(Map.of("content","实际情况如何？","focusLabel","事实","core",true),Map.of("content","困难是什么？","focusLabel","复盘","core",true))),
                Map.of("target",2,"questions",List.of(Map.of("content","供需如何变化？","focusLabel","观察","core",true),Map.of("content","什么因素导致差异？","focusLabel","原因","core",true))))));
            var cb=exec.capability(s).callback();var c=new ToolContext(Map.of("userId",ACTOR,"runId",s.runId,"sessionId",s.sessionId));
            check(cb.call(args,c).contains("awaitingOriginalConfirmation"),"original preparation not witnessed");
            cb.call(args,c);check(exec.completion(s)==null,"drafts not actual initiation");
        }finally{consumer.releaseIngress(entry);}
        var initial=notices().get(0);check("PARTIAL".equals(initial.get("status")),"both pending");
        var outcomes=f.json.objects(initial.get("objectOutcomes"));
        check(outcomes.size()==2,"expected both original targets");
        var ids=outcomes.stream().map(o->Long.parseLong(text(f.json.object(o.get("receiptRef")).get("id")))).sorted().toList();
        check(domain.count("interview_case")==2&&domain.count("interview_question")==4,"duplicate original writes");
        var firstTicket=domain.confirmHuman(ids.get(0));
        check(domain.http("POST","/interviews/"+ids.get(0)+"/start",null,ACTOR,domain.operations,firstTicket).path("success").asBoolean(),"manual start");
        var partial=notices().get(0);check("PARTIAL".equals(partial.get("status")),"one start not both");
        check(f.json.objects(partial.get("objectOutcomes")).stream().filter(o->"SUCCEEDED".equals(o.get("status"))).count()==1,"exact one started");
        var secondTicket=domain.confirmHuman(ids.get(1));
        check(domain.http("POST","/interviews/"+ids.get(1)+"/start",null,ACTOR,domain.operations,secondTicket).path("success").asBoolean(),"second start");
        var done=notices().get(0);check("SUCCEEDED".equals(done.get("status"))&&initial.get("eventId").equals(done.get("eventId"))
            &&accepted.get("workId").equals(done.get("workId")),"same original work now complete");
        check(f.json.objects(done.get("objectOutcomes")).stream().allMatch(o->"SUCCEEDED".equals(o.get("status"))&&f.json.number(f.json.object(o.get("receiptRef")).get("version"))==2),"original start version");
        var retry=authenticate("POST","/agent/studio/v3/conversations/"+cid+"/messages",f.mapper.writeValueAsBytes(body),operations,ACTOR);
        try(var scope=AgentAuthorizationScope.open(retry)){check(accepted.equals(ingress.submit(ACTOR,cid,body,()->{retry.requireActor(ACTOR);})),"same ingress receipt");}
        finally{consumer.releaseIngress(retry);}
        check(domain.count("interview_case")==2&&domain.count("interview_session")==2&&domain.count("interview_question")==4&&domain.count("interview_studio_v3_receipt")==2,"same business counts");
        System.out.println("PASS ordinary interview same Work: 2 original cases / 2 original sessions / 4 candidates / 2 signed receipts; both independently confirmed and started; same-key recovery.");
        existingWorkbenchStart();
        var revoked=authenticate("POST","/agent/studio/v3/conversations/"+cid+"/messages",new byte[0],List.of(READ),ACTOR);
        try(var scope=AgentAuthorizationScope.open(revoked)){
            boolean blocked=false;try{transport.requireAllowed(ACTOR);}catch(StudioException denied){blocked=denied.status().value()==403;}
            check(blocked,"revoked initiate must stop");
        }finally{consumer.releaseIngress(revoked);}
        check(domain.count("interview_case")==3&&domain.count("interview_session")==3&&domain.count("interview_studio_v3_receipt")==3,"revoked write not permitted");
        System.out.println("PASS role permission revision 4 removes initiate, no new original writes.");
        System.out.println("Agent original ingress registration: "+(integratedIngress?"INTEGRATED":"LAYERED"));
    }
    void existingWorkbenchStart()throws Exception{
        var opened=domain.http("POST","/interviews",Map.of("scene","STORE_MANAGER","respondentRole","店长","objective","真实工作台独立原访谈","caseStatus","active","referenceMinutes",30),
                ACTOR,domain.operations,null);
        check(opened.path("success").asBoolean(),"manual original open");
        long id=opened.path("data").path("sessionId").asLong();String path="/interviews/"+id;
        check(id>0,"original manual id");
        String ticket=domain.http("POST",path+"/credentials",Map.of("purpose","MANAGE"),ACTOR,domain.operations,null).path("data").path("credential").asText();
        check(domain.http("POST",path+"/questions",Map.of("questions",List.of(Map.of("content","原来发生了什么？","focusLabel","事实","core",true),
            Map.of("content","需要改善什么？","focusLabel","建议","core",true))),ACTOR,domain.operations,ticket).path("success").asBoolean(),"manual candidate generation");
        domain.confirmHuman(id);
        var listing=domain.http("GET","/interviews",null,ACTOR,domain.operations,null).path("data");
        var version=new java.util.concurrent.atomic.AtomicInteger(-1);listing.forEach(row->{if(row.path("sessionId").asLong()==id)version.set(row.path("version").asInt(-1));});
        check(version.get()==1,"original selected session version");
        String phrase="请启动这场访谈";var refs=List.of(Map.<String,Object>of("type","INTERVIEW_SESSION","id",Long.toString(id),"version",version.get()));
        var body=Map.<String,Object>of("requestId","selected-start","content",phrase,"businessRefs",refs);
        var entry=authenticate("POST","/agent/studio/v3/conversations/"+cid+"/messages",f.mapper.writeValueAsBytes(body),operations,ACTOR);
        Map<String,Object> accepted;
        try(var scope=AgentAuthorizationScope.open(entry)){
            if(integratedIngress)f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"INTERVIEW_SESSION_START\"}");
            else f.choose("NEW_WORK",null);
            accepted=ingress.submit(ACTOR,cid,body,()->entry.requireActor(ACTOR));
            if(!integratedIngress){var resolved=transport.resolve(ACTOR,"INTERVIEW_SESSION",Long.toString(id),(long)version.get());
                f.db.transaction(()->{exec.register(ACTOR,cid,"selected-start",accepted,StudioInterviewExecution.START,phrase,List.of(resolved));return null;});}
            var req=runs.originalRequest(text(accepted.get("runId")));bind(entry,req);
            var s=new ToolLoopState();s.userId=ACTOR;s.runId=req.requestId();s.sessionId=req.sessionId();s.request=req;
            check(exec.completion(s)==null,"selected original not started");
            var cb=exec.capability(s).callback();var c=new ToolContext(Map.of("userId",ACTOR,"runId",s.runId,"sessionId",s.sessionId));
            cb.call("{}",c);check(exec.completion(s)!=null,"actual original start not witnessed");
            cb.call("{}",c);
        }finally{consumer.releaseIngress(entry);}
        check("IN_PROGRESS".equals(domain.sessions.selectById(id).getStatus())&&domain.sessions.selectById(id).getVersion()==2,"original actual start state");
        var notice=notices().stream().filter(n->accepted.get("workId").equals(n.get("workId"))).findFirst().orElseThrow();
        var outcome=f.json.objects(notice.get("objectOutcomes")).get(0);
        check("SUCCEEDED".equals(notice.get("status"))&&Long.toString(id).equals(f.json.object(outcome.get("receiptRef")).get("id")),"same manual original receipt");
        check(domain.count("interview_case")==3&&domain.count("interview_session")==3&&domain.count("interview_studio_v3_receipt")==3,"no duplicate original manual session");
        System.out.println("PASS prior FORM interview selected by its real current version -> signed Agent actual start -> original same session receipt.");
    }
    public static void main(String[] args)throws Exception{
        System.setProperty("maven.multiModuleProjectDirectory",args[0]);new StudioInterviewChainCheck(Path.of(args[0]),Path.of(args[1])).run();
    }
}
