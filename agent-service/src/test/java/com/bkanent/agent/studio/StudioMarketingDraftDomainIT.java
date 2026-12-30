package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.controller.SupervisedDraftController;
import com.bkanent.agent.graph.node.PersistArtifactsNode;
import com.bkanent.agent.memory.MemoryStoreClient;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.service.*;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.agent.workflow.*;
import com.bkanent.common.agent.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.lang.reflect.*;
import java.security.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 实际旧 HTTP/原命令账/真实双域签名业务；模型及跨域物理传输在夹具受控。 */
public class StudioMarketingDraftDomainIT {
    static final String OWNER="123",WRITE="marketing.draft.write.own",REVIEW="marketing.draft.review.own";
    static final List<String> RIGHTS=List.of("agent.workflow.read","agent.workflow.artifact.read","listing.read",WRITE,REVIEW);
    static final Map<String,Long> IDS=Map.of("COMPANY",50L,"ORG_STORE",881L,"BROKER",41L);
    final StudioV3IngressFixture f=new StudioV3IngressFixture();
    final KeyPair authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair(),caller=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    final OrchestrationStore canonical=new OrchestrationStore(f.jdbc,f.mapper);
    final StudioListingReader listing=mock(StudioListingReader.class);
    final StudioManagedListingAdapter managed=mock(StudioManagedListingAdapter.class);
    final MemoryStoreClient memory=mock(MemoryStoreClient.class);
    final InMemoryGraphCheckpointStore checkpoints=new InMemoryGraphCheckpointStore();
    final SupervisorWorkflowQueryService queries=new SupervisorWorkflowQueryService(checkpoints,memory,mock(AgentPermissionService.class),f.mapper);
    final SupervisedWorkflowTransport transport=mock(SupervisedWorkflowTransport.class);
    final AgentExecutionBindingCoordinator binder=mock(AgentExecutionBindingCoordinator.class);
    final SupervisedDraftCoordinator drafts;
    final StudioMarketingDraftService studio;
    final MockMvc http;
    Object listingProbe,marketingProbe;
    String selectedListing="21",listingVersion;
    record Work(String cid,String work,String run,String session){}
    StudioMarketingDraftDomainIT()throws Exception{
        new ResourceDatabasePopulator(new ClassPathResource("workflow/supervised-draft-fixture.sql")).execute(f.ds);
        Class<?> type=Class.forName("com.bkanent.agent.workflow.SupervisedDraftStore");
        var store=type.getDeclaredConstructors()[0];store.setAccessible(true);
        var ctor=SupervisedDraftCoordinator.class.getDeclaredConstructor(type,OrchestrationStore.class,
                com.fasterxml.jackson.databind.ObjectMapper.class,SupervisedWorkflowTransport.class,SessionStreamService.class);
        ctor.setAccessible(true);
        drafts=ctor.newInstance(store.newInstance(f.jdbc,f.mapper,new DataSourceTransactionManager(f.ds)),canonical,f.mapper,transport,mock(SessionStreamService.class));
        ReflectionTestUtils.setField(drafts,"publicationApplicationV2",true);
        studio=new StudioMarketingDraftService(f.db,f.json,f.mapper,drafts,listing,managed,queries);
        var controller=new SupervisedDraftController(drafts,binder,new SupervisorSessionOwnershipService(memory),
                mock(SupervisorGovernanceService.class),f.mapper,queries);
        ReflectionTestUtils.setField(controller,"studioMarketing",studio);ReflectionTestUtils.setField(controller,"v2Application",true);
        when(f.identity.owner()).thenReturn(OWNER);
        var events=new StudioConversationEvents(f.db,f.json,f.conversations,queries,List.of(studio));
        http=MockMvcBuilders.standaloneSetup(controller,new StudioMarketingDraftController(f.identity,studio),
                new StudioConversationEventController(f.identity,events)).build();
    }
    Work work(String cid,String key){
        var w=f.workspaces.create(OWNER,Map.of("requestId","work-"+key,"goal",key));String wid=w.get("workId").toString();
        f.db.transaction(()->{f.conversations.linkCreatedWork(OWNER,cid,wid);return null;});
        var r=f.workspaces.submitConversation(OWNER,wid,Map.of("requestId","run-"+key,"message",key,"expectedContextRevision",w.get("contextRevision"),"mode","NEW"),true);
        return new Work(cid,wid,r.get("runId").toString(),w.get("sessionId").toString());
    }
    String conversation(String key){return f.conversations.create(OWNER,Map.of("requestId",key)).get("conversationId").toString();}
    Map<String,Object> accepted(Work w){return Map.of("intent","NEW_WORK","workId",w.work(),"runId",w.run());}
    private AutoCloseable scope(String actor,List<String> rights)throws Exception{
        long now=Instant.now().getEpochSecond();String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(actor,1,1,false,rights,null,IDS,AuthzContract.ALGORITHM,"fixture-auth",null),authority.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext(actor,1,0,hash,rights,"agent-service","current-read",null,null,
                "a".repeat(64),"a".repeat(64),nonce,now,now+60,now+60,IDS,AuthzContract.ALGORITHM,"fixture-auth",null),authority.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(actor,1,0,AuthorizationStatus.ACTIVE,hash,now,now+30,nonce,AuthzContract.ALGORITHM,"fixture-auth",null),authority.getPrivate());
        var auth=new AuthzResponse(snapshot,context,fresh);
        var session=AuthorizationSession.fromEntry(auth,context.audience(),new AuthorizationSession.ResponseCorrelation(context.requestId(),context.requestHash(),nonce),
                new AuthorizationCache(4,1024*1024,Duration.ofMinutes(1),2),Map.of(context.keyId(),authority.getPublic()),Clock.systemUTC());
        var ctor=AgentAuthorizationScope.Entry.class.getDeclaredConstructor(AuthzResponse.class,RequestBinding.class,AuthorizationSession.class);ctor.setAccessible(true);
        return AgentAuthorizationScope.open(ctor.newInstance(auth,null,session));
    }
    private Object invoke(Object target,String method,Class<?>[] types,Object... args)throws Exception{
        try{return target.getClass().getMethod(method,types).invoke(target,args);}
        catch(InvocationTargetException x){if(x.getCause() instanceof Exception e)throw e;if(x.getCause() instanceof Error e)throw e;throw x;}
    }
    private JsonNode listingExchange(JsonNode request)throws Exception {
        return (JsonNode)invoke(listingProbe,"exchange",new Class[]{JsonNode.class,String.class},request,"listing.read");
    }
    ObjectNode listingRequest(String run){
        String id=UUID.randomUUID().toString();
        var request=f.mapper.createObjectNode().put("schemaVersion","1.0").put("kind","REQUEST").put("messageId",id)
                .put("workflowId",run).put("sourceAgent","supervisor").put("targetAgent","listing-agent")
                .put("action","listing.snapshot.read").put("contractVersion","1.0").put("sentAt",Instant.now().toString()).put("idempotencyKey",id);
        request.putObject("payload").put("purpose","MARKETING_DRAFT_CREATE").putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId",selectedListing);
        return request;
    }
    @SuppressWarnings("unchecked")
    List<ListingSourceSnapshot> current(List<ListingRef> refs)throws Exception{
        try{
            return (List<ListingSourceSnapshot>)invoke(listingProbe,"legacyRead",new Class[]{AuthzResponse.class,List.class,Map.class},
                AgentAuthorizationScope.current().response(),refs.stream().map(x->new ListingSourceVersionRef(x,null)).toList(),null);
        }catch(AssertionError inaccessible){throw StudioException.missing();}
    }
    private String generate(Work generation)throws Exception{
        String copy="实际原营销工件，仅供本次本人确认。";
        var records=new ArrayList<ArtifactQueryResponse>();
        TaskArtifactStore artifactStore=(task,session,agent,type,version,content,metadata,trace)->{
            String id="generated-"+(records.size()+1);
            records.add(new ArtifactQueryResponse(new ArtifactMeta(id,task,session,agent,type,version,metadata,trace,null),content));return id;
        };
        var persist=new PersistArtifactsNode(artifactStore,mock(SessionStreamService.class));
        var output=new AgentTaskInvokeResponse(generation.session(),generation.run(),"marketing-agent","COMPLETED",
                Map.of("contentType","copy_draft","draftText",copy,"listingId",999999L,"publishStatus","PUBLISHED"),List.of(),List.of(),"生成原文案","trace");
        var ids=persist.persistSingle(generation.run(),generation.session(),"marketing-agent",OWNER,"trace",output);
        checkpoints.save(new SupervisorWorkflowState(generation.session(),generation.run(),"trace",OWNER,"生成原文案",
                WorkflowStatus.COMPLETED,"marketing-agent",Map.of(),List.of(),ids,output,null,null,null));
        when(memory.listArtifactsByTask(generation.run(),generation.session())).thenReturn(records);
        when(memory.getSessionMemory(generation.session())).thenReturn(Optional.of(new SessionMemoryResponse(generation.session(),OWNER,Map.of(),null,null,1)));
        for(var raw:records)when(memory.findTaskArtifact(generation.run(),generation.session(),raw.meta().artifactId())).thenReturn(Optional.of(raw));
        new StudioArtifactsService(f.db,f.json,queries,f.workspaces,listing).syncLatest(OWNER,generation.work());
        return f.jdbc.queryForList("SELECT series_id FROM studio_artifact_series WHERE work_id=? AND artifact_type='marketing.draft' ORDER BY series_id",String.class,generation.work()).get(0);
    }
    private Map<String,Object> view(Work w){return studio.view(OWNER,w.cid(),w.work(),w.run());}
    private Map<String,Object> receipt(Work w,String request){return studio.receipt(OWNER,w.cid(),w.work(),w.run(),request);}
    private List<StudioConversationEvents.Goal> outcomes(Work w){return studio.read(OWNER,new StudioConversationEvents.Run(w.work(),w.run(),w.session()));}
    private JsonNode command(String run,String session,String request,ObjectNode input,ObjectNode normalized,int status)throws Exception{
        var body=input.deepCopy().put("sessionId",session).put("requestId",request);
        String hash=canonical.hash(canonical.json(Map.of("kind","supervised-marketing-draft-command-v1","actor",OWNER,
                "runId",run,"sessionId",session,"requestId",request,"command",normalized)));
        var signed=new LocalDraftBoundAuthorization(authority,OWNER,session,RIGHTS,IDS);
        byte[] content=f.mapper.writeValueAsBytes(body);
        try(var ignored=signed.openWithVerifiedIngress(run,request,hash,content)){
            var e=AgentAuthorizationScope.current();
            var response=http.perform(post("/agent/supervisor/marketing-draft-runs/"+run+"/commands")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(content)
                .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,e).requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,e.response())
                .requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,e.binding())).andReturn().getResponse();
            assertEquals(status,response.getStatus(),response.getContentAsString());
            return f.mapper.readTree(response.getContentAsByteArray()).path("data");
        }
    }
    private long count(String name)throws Exception{return (Long)invoke(marketingProbe,name,new Class[0]);}
    long rowVersion(){
        Object fixture=ReflectionTestUtils.getField(listingProbe,"fixture");
        Object db=ReflectionTestUtils.getField(fixture,"db");
        var jdbc=(org.springframework.jdbc.core.JdbcTemplate)ReflectionTestUtils.getField(db,"jdbc");
        return jdbc.queryForObject("SELECT version FROM listing_info WHERE id=?",Long.class,Long.parseLong(selectedListing));
    }
    private String route(Work w){return "/agent/studio/v3/conversations/"+w.cid()+"/works/"+w.work()+"/runs/"+w.run()+"/marketing-draft";}
    private JsonNode scopedGet(String url)throws Exception{
        var e=AgentAuthorizationScope.current();
        var response=http.perform(get(url).requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,e)
                .requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,e.response())).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString());
        if(url.contains("/marketing-draft"))assertEquals("no-store",response.getHeader("Cache-Control"));
        return f.mapper.readTree(response.getContentAsByteArray()).path("data");
    }
    private JsonNode notices(String cid)throws Exception{return scopedGet("/agent/studio/v3/conversations/"+cid+"/events").path("items");}
    /** 原页面短时回环：各进程独立保存/送审/申请；上游原事实走原本人命令，而非伪造回执。 */
    private Map<String,Long> businessEvidence()throws Exception{
        return Map.of("revisions",count("revisions"),"approvals",count("approvals"),"applications",count("applications"),"deliveries",count("deliveries"));
    }
    private String prepareExisting(Work target,String goal,String draftRun,JsonNode selected)throws Exception{
        try(var signed=scope(OWNER,RIGHTS)){
            long actualRevision=selected.path("revision").asLong(-1);
            assertTrue(actualRevision>0);
            var source=studio.resolve(OWNER,StudioMarketingDraftService.TYPE,draftRun,actualRevision);
            studio.register(OWNER,target.cid(),accepted(target),goal,List.of(source));
            var read=view(target);
            assertEquals("NOT_SUBMITTED",read.get("submissionState"));assertTrue(outcomes(target).isEmpty());
            assertEquals(selected,f.mapper.valueToTree(read.get("selectedDraft")));
            return read.get("requestId").toString();
        }
    }
    private JsonNode nativeSave(Map<String,Object> saveView)throws Exception{
        String run=saveView.get("runId").toString(),session=saveView.get("sessionId").toString();
        var input=f.mapper.createObjectNode().put("type","SAVE").put("title","原稿测试标题");
        input.putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId",selectedListing);
        input.set("generatedDraft",f.mapper.valueToTree(saveView.get("generatedSource")));
        ObjectNode normalized;
        try(var signed=scope(OWNER,RIGHTS)){
            var gen=input.path("generatedDraft");String copy=queries.savedMarketingCopy(OWNER,session,gen.path("taskId").asText(),gen.path("artifactId").asText(),gen.path("version").asInt()).orElseThrow();
            normalized=input.deepCopy().put("body",copy);
            String src=gen.path("taskId").asText()+"\\n"+gen.path("artifactId").asText()+"\\n"+gen.path("version").asInt();
            normalized.putObject("bodyProvenance").put("kind","AGENT_GENERATED").put("generationVersion",gen.path("version").asInt())
                .put("sourceSha256",AuthzCanonicalHash.bodyHash(src.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .put("bodySha256",AuthzCanonicalHash.bodyHash(copy.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        var saved=command(run,session,saveView.get("requestId").toString(),input,normalized,200);
        assertEquals("SAVED",saved.path("status").asText());assertEquals(1,count("revisions"));return saved;
    }
    private JsonNode nativeOriginalApproval(Work submit,String run,String session,JsonNode saved)throws Exception{
        var selected=saved.at("/draft/ref");String key=prepareExisting(submit,StudioMarketingDraftService.SUBMIT,run,selected);
        var input=f.mapper.createObjectNode().put("type","SUBMIT");input.set("draft",selected);input.putArray("selectedAssets");
        var pending=command(run,session,key,input,input,200);
        assertEquals("WAITING_HUMAN",pending.path("status").asText());assertEquals(0,count("approvals"));
        JsonNode approval;try(var signed=scope(OWNER,RIGHTS)){approval=drafts.approval(OWNER,pending.path("approvalId").asText());}
        var decision=f.mapper.createObjectNode().put("type","DECIDE").put("approvalId",approval.path("approvalId").asText()).put("decision","APPROVE");
        decision.set("subject",approval.path("subject"));decision.putObject("answers");
        // 与V3送审号独立的原本人审核命令，必须产生真正原审批后才准备申请；申请本身完全留给浏览器。
        var approved=command(run,session,"native-original-human-"+UUID.randomUUID(),decision,decision,200);
        assertEquals("APPROVED",approved.path("status").asText());assertEquals(1,count("approvals"));return approved;
    }
    public static void main(String[] args)throws Exception{
        if(args.length<1||args.length>2)throw new IllegalArgumentException("need private ready and optional SAVE/SUBMIT/APPLY");
        String mode=args.length==1?"SAVE":args[1];
        if(!Set.of("SAVE","SUBMIT","APPLY").contains(mode))throw new IllegalArgumentException("unknown stage");
        var ready=java.nio.file.Path.of(args[0]).toAbsolutePath();var dir=ready.getParent();
        if(java.nio.file.Files.exists(ready)||java.nio.file.Files.isSymbolicLink(dir)||!java.nio.file.Files.getPosixFilePermissions(dir).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")))
            throw new IllegalArgumentException("need fresh private 0700 ready directory");
        var x=new StudioMarketingDraftDomainIT();
        String cid=x.conversation("native-marketing");
        Work generation=x.work(cid,"原生成文案"),save=x.work(cid,"保存选中原营销产物");
        x.listingProbe=Class.forName("com.bkanent.listing.a2a.ListingSnapshotWorkflowHttpTest$PairProbe").getConstructor(
                KeyPair.class,KeyPair.class,String.class,String.class).newInstance(x.authority,x.caller,save.run(),generation.session());
        x.marketingProbe=Class.forName("com.bkanent.marketing.draft.MarketingDraftWorkflowTest$StudioProbe").getConstructor().newInstance();
        String token=UUID.randomUUID()+"-"+UUID.randomUUID();
        try(var l=(AutoCloseable)x.listingProbe;var m=(AutoCloseable)x.marketingProbe){
            x.invoke(x.listingProbe,"prepareLegacyStudio",new Class[0]);
            var raw=x.listingExchange(x.listingRequest(save.run()));
            assertEquals("AVAILABLE",raw.at("/payload/status").asText());
            x.listingVersion=raw.at("/payload/snapshot/listingVersion").asText();
            when(x.listing.readCurrent(eq(OWNER),anyList())).thenAnswer(c->x.current(c.getArgument(1)));
            long listingVersion=Long.parseLong(x.listingVersion.substring("listing-v".length()));
            when(x.managed.resolve(eq(OWNER),eq("LISTING"),eq(x.selectedListing),any())).thenAnswer(c->{
                var fact=x.current(List.of(new ListingRef("legacy-local",x.selectedListing))).get(0);
                assertEquals(new ListingRef("legacy-local",x.selectedListing),fact.listingRef());
                Long version=c.getArgument(3);if(version!=null&&version!=listingVersion)throw StudioException.missing();
                return Map.of("type","managedListing","id",x.selectedListing,"sourceSystem","listing-management",
                        "sourceRevision","row:"+listingVersion,"managedStatus","ON_SALE");
            });
            when(x.transport.configured()).thenReturn(true);
            when(x.transport.exchange(anyString(),anyString(),anyString(),anyString(),any())).thenAnswer(c->{
                String target=c.getArgument(0),op=c.getArgument(1),session=c.getArgument(3);JsonNode request=c.getArgument(4);
                return "listing-agent".equals(target)?x.listingExchange(request):x.invoke(x.marketingProbe,"exchange",new Class[]{JsonNode.class,String.class,String.class},request,op,session);
            });
            x.f.jdbc.execute("CREATE TABLE IF NOT EXISTS agent_event_audit(id BIGINT PRIMARY KEY,event_id VARCHAR(128),session_id VARCHAR(128))");
            Map<String,Object> data=new LinkedHashMap<>();String series;Map<String,Object> saveView;
            try(var auth=x.scope(OWNER,RIGHTS)){
                series=x.generate(generation);
                var ref=x.studio.resolve(OWNER,StudioMarketingDraftService.GENERATED_TYPE,series,1L);
                x.studio.register(OWNER,cid,x.accepted(save),StudioMarketingDraftService.SAVE,List.of(
                        x.managed.resolve(OWNER,"LISTING",x.selectedListing,listingVersion),ref));
                saveView=x.view(save);assertTrue(x.outcomes(save).isEmpty());assertEquals(0,x.count("revisions"));
            }
            Work selected=save;
            Map<String,Object> view=saveView;
            if(!"SAVE".equals(mode)){
                var saved=x.nativeSave(saveView);String draftRun=saveView.get("runId").toString(),draftSession=saveView.get("sessionId").toString();
                Work submit=x.work(cid,"提交原草稿审核");
                JsonNode selectedDraft=saved.at("/draft/ref");
                if("SUBMIT".equals(mode)){
                    selected=submit;x.prepareExisting(selected,StudioMarketingDraftService.SUBMIT,draftRun,selectedDraft);
                }else{
                    var approved=x.nativeOriginalApproval(submit,draftRun,draftSession,saved);selectedDraft=approved.at("/draft/ref");
                    selected=x.work(cid,"为原已审核工作稿申请发布");x.prepareExisting(selected,StudioMarketingDraftService.APPLY,draftRun,selectedDraft);
                    String target=x.invoke(x.marketingProbe,"target",new Class[0]).toString();
                    data.put("targetRef",target);data.put("publicationTargetRef",target);data.put("publicationChannel","XIAOHONGSHU");
                }
                try(var auth=x.scope(OWNER,RIGHTS)){view=x.view(selected);assertTrue(x.outcomes(selected).isEmpty());}
                data.put("selectedDraft",selectedDraft);
            }
            data.putAll(Map.of("userId",OWNER,"token",token,"conversationId",cid,"workId",selected.work(),"runId",selected.run(),
                        "generationWorkId",generation.work(),"generationRunId",generation.run(),"seriesId",series,"version",1,"listingId",x.selectedListing));
            data.put("mode",mode);data.put("revisionId",x.f.jdbc.queryForObject("SELECT revision_id FROM studio_artifact_revision WHERE series_id=? AND version_no=1",String.class,series));
            data.put("listingVersion",listingVersion);data.put("draftRunId",view.get("runId"));data.put("draftSessionId",view.get("sessionId"));
            data.put("requestId",view.get("requestId"));data.put("generatedSource",saveView.get("generatedSource"));
            assertEquals("NOT_SUBMITTED",view.get("submissionState"));
            Map<String,Long> baseline=x.businessEvidence();
            assertEquals(Map.of("revisions","SAVE".equals(mode)?0L:1L,"approvals","APPLY".equals(mode)?1L:0L,"applications",0L,"deliveries",0L),baseline);
            data.put("businessEvidenceBaseline",baseline);
            when(x.f.identity.authenticated()).thenReturn(new com.bkanent.common.rpc.AuthenticatedPrincipal(Long.valueOf(OWNER)));
            when(x.f.identity.can(anyString())).thenAnswer(c->RIGHTS.contains(c.getArgument(0)));
            var controller=new SupervisedDraftController(x.drafts,x.binder,new SupervisorSessionOwnershipService(x.memory),
                    mock(SupervisorGovernanceService.class),x.f.mapper,x.queries);
            ReflectionTestUtils.setField(controller,"studioMarketing",x.studio);ReflectionTestUtils.setField(controller,"v2Application",true);
            var registry=mock(com.bkanent.agent.registry.AgentRegistry.class);when(registry.listDescriptors()).thenReturn(List.of());
            var artifacts=new StudioArtifactsService(x.f.db,x.f.json,x.queries,x.f.workspaces,x.listing);
            var commands=new StudioCommandService(x.f.db,x.f.json,x.f.workspaces,artifacts,x.listing);
            var principal=mock(com.bkanent.agent.security.AgentPrincipalContext.class);
            when(principal.resolveUserId(any())).thenAnswer(c->{String requested=c.getArgument(0);if(requested!=null&&!OWNER.equals(requested))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);return OWNER;});
            when(principal.userId()).thenReturn(OWNER);
            var stream=new SessionStreamService(){
                @Override public org.springframework.web.servlet.mvc.method.annotation.SseEmitter subscribe(String session){return new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(2000L);}
                @Override public org.springframework.web.servlet.mvc.method.annotation.SseEmitter subscribe(String session,String task,String cursor,Long sequence){return subscribe(session);}
                @Override public void publish(SessionStreamEvent event){}
            };
            var original=new com.bkanent.agent.controller.AgentController(null,null,null,null,null,null,null,null,null,null,null,x.queries,
                    null,null,null,null,stream,mock(AgentPermissionService.class),null,null,principal,new SupervisorSessionOwnershipService(x.memory));
            var events=new StudioConversationEvents(x.f.db,x.f.json,x.f.conversations,x.queries,List.of(x.studio));
            var mvc=MockMvcBuilders.standaloneSetup(controller,new StudioMarketingDraftController(x.f.identity,x.studio),
                    new StudioConversationController(x.f.identity,x.f.conversations),new StudioConversationEventController(x.f.identity,events),
                    new StudioController(x.f.identity,x.f.workspaces,artifacts,new StudioCapabilityService(registry),commands),original)
                    .setControllerAdvice(new StudioExceptionHandler()).build();
            var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
            var executor=java.util.concurrent.Executors.newSingleThreadExecutor();server.setExecutor(executor);
            server.createContext("/",exchange->{
                try{
                    if(!("Bearer "+token).equals(exchange.getRequestHeaders().getFirst("Authorization"))){
                        reply(exchange,401,"{\"success\":false,\"code\":\"AUTH_401\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));return;
                    }
                    String path=exchange.getRequestURI().getPath(),method=exchange.getRequestMethod();
                    if("GET".equals(method)&&"/fixture/business-evidence".equals(path)){
                        reply(exchange,200,x.f.mapper.writeValueAsBytes(x.businessEvidence()));return;
                    }
                    byte[] body=exchange.getRequestBody().readAllBytes();
                    var req=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(method),exchange.getRequestURI());
                    exchange.getRequestHeaders().forEach((k,v)->req.header(k,v.toArray()));req.content(body);
                    AutoCloseable auth;
                    if("POST".equals(method)&&path.equals("/agent/supervisor/marketing-draft-runs/"+data.get("draftRunId")+"/commands")){
                        var command=(ObjectNode)x.f.mapper.readTree(body);
                        String request=command.path("requestId").asText(),session=command.path("sessionId").asText();
                        String action="APPLY".equals(mode)?"APPLY_PUBLICATION":mode;
                        if(!data.get("requestId").equals(request)||!data.get("draftSessionId").equals(session)||!Set.of(action,"RECOVER").contains(command.path("type").asText())){
                            reply(exchange,403,"{\"success\":false,\"code\":\"PERMISSION_DENIED\"}".getBytes());return;
                        }
                        var normalized=command.deepCopy();normalized.remove(List.of("requestId","sessionId"));
                        if("SAVE".equals(normalized.path("type").asText())){
                            var gen=normalized.path("generatedDraft");
                            String copy=x.queries.savedMarketingCopy(OWNER,session,gen.path("taskId").asText(),gen.path("artifactId").asText(),gen.path("version").asInt()).orElseThrow();
                            normalized.put("body",copy);
                            String src=gen.path("taskId").asText()+"\\n"+gen.path("artifactId").asText()+"\\n"+gen.path("version").asInt();
                            normalized.putObject("bodyProvenance").put("kind","AGENT_GENERATED").put("generationVersion",gen.path("version").asInt())
                               .put("sourceSha256",AuthzCanonicalHash.bodyHash(src.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                               .put("bodySha256",AuthzCanonicalHash.bodyHash(copy.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                        }
                        String hash=x.canonical.hash(x.canonical.json(Map.of("kind","supervised-marketing-draft-command-v1","actor",OWNER,
                          "runId",data.get("draftRunId"),"sessionId",session,"requestId",request,"command",normalized)));
                        auth=new LocalDraftBoundAuthorization(x.authority,OWNER,session,RIGHTS,IDS).openWithVerifiedIngress(data.get("draftRunId").toString(),request,hash,body);
                    }else{
                        if(!"GET".equals(method)&&!("POST".equals(method)&&path.matches("/agent/studio/v1/works/[^/]+/ui-state"))){
                            reply(exchange,403,"{\"success\":false,\"code\":\"PERMISSION_DENIED\"}".getBytes());return;
                        }
                        auth=x.scope(OWNER,RIGHTS);
                    }
                    try(auth){
                        var e=AgentAuthorizationScope.current();
                        req.requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE,e).requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE,e.response());
                        if(e.binding()!=null)req.requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE,e.binding());
                        var response=mvc.perform(req).andReturn().getResponse();reply(exchange,response.getStatus(),response.getContentAsByteArray());
                    }
                }catch(Exception error){reply(exchange,503,"{\"success\":false,\"code\":\"FIXTURE_UNAVAILABLE\"}".getBytes());}
                finally{exchange.close();}
            });
            data.put("origin","http://127.0.0.1:"+server.getAddress().getPort());
            var tmp=java.nio.file.Files.createTempFile(dir,"ready-",".json",java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
            try{
                server.start();java.nio.file.Files.write(tmp,x.f.mapper.writeValueAsBytes(data));
                java.nio.file.Files.move(tmp,ready,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                System.out.println("STUDIO_MARKETING_LOOPBACK_READY "+mode);
                // 删除本次票据文件是正常关闭请求。超时也收束，never retain access or external channels.
                long until=System.nanoTime()+Duration.ofMinutes(15).toNanos();
                while(java.nio.file.Files.exists(ready)&&System.nanoTime()<until)Thread.sleep(250);
            }finally{
                server.stop(0);executor.shutdownNow();java.nio.file.Files.deleteIfExists(ready);java.nio.file.Files.deleteIfExists(tmp);
                var witness=java.nio.file.Files.createFile(dir.resolve("evidence.json"),java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
                java.nio.file.Files.write(witness,x.f.mapper.writeValueAsBytes(Map.of("mode",mode,"before",baseline,"after",x.businessEvidence())));
            }
        }
    }
    private static void reply(com.sun.net.httpserver.HttpExchange ex,int status,byte[] bytes)throws java.io.IOException{
        ex.getResponseHeaders().set("Content-Type","application/json");ex.getResponseHeaders().set("Cache-Control","no-store");
        ex.sendResponseHeaders(status,bytes.length);ex.getResponseBody().write(bytes);
    }

    @Test void originalSameSessionSaveSubmitHumanApprovalAndApplication()throws Exception{
        String cid=conversation("one");
        Work generation=work(cid,"generate"),save=work(cid,"save"),submit=work(cid,"submit"),apply=work(cid,"apply"),
                other=work(conversation("other"),"other-work"),retrySave=work(cid,"retry-before-admit"),
                failureApply=work(cid,"real-return"),retryAfterFailure=work(cid,"new-edit-after-return"),
                failureSubmit=work(cid,"real-submit-failure"),retrySubmit=work(cid,"new-submit-after-failure");
        listingProbe=Class.forName("com.bkanent.listing.a2a.ListingSnapshotWorkflowHttpTest$PairProbe").getConstructor(
                KeyPair.class,KeyPair.class,String.class,String.class).newInstance(authority,caller,save.run(),generation.session());
        marketingProbe=Class.forName("com.bkanent.marketing.draft.MarketingDraftWorkflowTest$StudioProbe").getConstructor().newInstance();
        try(var l=(AutoCloseable)listingProbe;var m=(AutoCloseable)marketingProbe){
            invoke(listingProbe,"prepareLegacyStudio",new Class[0]);
            var raw=listingExchange(listingRequest(save.run()));
            assertEquals("AVAILABLE",raw.at("/payload/status").asText(),raw.toString());
            listingVersion=raw.at("/payload/snapshot/listingVersion").asText();
            when(listing.readCurrent(eq(OWNER),anyList())).thenAnswer(call->current(call.getArgument(1)));
            when(managed.resolve(eq(OWNER),eq("LISTING"),eq(selectedListing),any())).thenAnswer(call->{
                var snapshot=current(List.of(new ListingRef("legacy-local",selectedListing))).get(0);
                // 通用检索版本是规范摘要，工作稿来源另用真实原挂牌行版本，不能将两类版本比较。
                assertEquals(new ListingRef("legacy-local",selectedListing),snapshot.listingRef());
                long row=rowVersion();
                Long expected=call.getArgument(3);if(expected!=null&&expected!=row)throw StudioException.conflict("SOURCE_VERSION_CONFLICT","实际行版本已变");
                return Map.of("type","managedListing","id",selectedListing,"sourceSystem","listing-management","sourceRevision","row:"+row,
                        "managedStatus","ON_SALE");
            });
            when(transport.configured()).thenReturn(true);
            when(transport.exchange(anyString(),anyString(),anyString(),anyString(),any())).thenAnswer(call->{
                String target=call.getArgument(0),op=call.getArgument(1),session=call.getArgument(3);JsonNode request=call.getArgument(4);
                return "listing-agent".equals(target)?listingExchange(request):invoke(marketingProbe,"exchange",new Class[]{JsonNode.class,String.class,String.class},request,op,session);
            });
            String key,run,session,series;ObjectNode input,normalized;
            try(var auth=scope(OWNER,RIGHTS)){
                series=generate(generation);
                var artifact=studio.resolve(OWNER,StudioMarketingDraftService.GENERATED_TYPE,series,1L);
                long version=Long.parseLong(listingVersion.substring("listing-v".length()));
                var listingRef=managed.resolve(OWNER,"LISTING",selectedListing,version);
                assertFalse(StudioMarketingDraftService.eligible(StudioMarketingDraftService.SAVE,"为选中的房源生成并保存营销草稿",
                        List.of(Map.of("type","LISTING","id",selectedListing,"version",version)),List.of(listingRef)));

                assertThrows(StudioException.class,()->studio.register(OWNER,other.cid(),accepted(other),StudioMarketingDraftService.SAVE,List.of(listingRef,artifact)));
                studio.register(OWNER,cid,accepted(save),StudioMarketingDraftService.SAVE,List.of(listingRef,artifact));
                var scoped=view(save);run=scoped.get("runId").toString();session=scoped.get("sessionId").toString();key=scoped.get("requestId").toString();
                assertEquals(save.run(),run);assertEquals(generation.session(),session);assertEquals("NOT_SUBMITTED",scoped.get("submissionState"));
                assertTrue(outcomes(save).isEmpty());assertEquals(0,count("revisions"));
                assertEquals("NOT_SUBMITTED",scopedGet(route(save)+"/receipts/"+key).path("state").asText());
                assertEquals(0,notices(cid).size());
                input=f.mapper.createObjectNode().put("type","SAVE").put("title","原稿测试标题");
                input.putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId",selectedListing);
                input.set("generatedDraft",f.mapper.valueToTree(scoped.get("generatedSource")));
                var gen=input.path("generatedDraft");String copy=queries.savedMarketingCopy(OWNER,session,gen.path("taskId").asText(),gen.path("artifactId").asText(),gen.path("version").asInt()).orElseThrow();
                normalized=input.deepCopy().put("body",copy);
                var sourceHash=AuthzCanonicalHash.bodyHash((gen.path("taskId").asText()+"\\n"+gen.path("artifactId").asText()+"\\n"+gen.path("version").asInt()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                normalized.putObject("bodyProvenance").put("kind","AGENT_GENERATED").put("generationVersion",gen.path("version").asInt()).put("sourceSha256",sourceHash)
                  .put("bodySha256",AuthzCanonicalHash.bodyHash(copy.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
            var result=command(run,session,key,input,normalized,200);
            assertEquals("SAVED",result.path("status").asText(),result.toString());assertEquals(1,count("revisions"));
            // 即使上次客户端未取得成功应答，也只用原 scoped receipt 读回真实已提交数据。
            try(var auth=scope(OWNER,RIGHTS)){
                var recovered=scopedGet(route(save)+"/receipts/"+key);
                assertEquals("RECORDED",recovered.path("state").asText());assertEquals(result.path("draft"),recovered.at("/receipt/draft"));
                assertEquals(1,notices(cid).size());
            }
            assertEquals(result,command(run,session,key,input,normalized,200));assertEquals(1,count("revisions"));
            var changed=input.deepCopy().put("title","更换原键内容");var changedNorm=normalized.deepCopy().put("title","更换原键内容");
            command(run,session,key,changed,changedNorm,409);assertEquals(1,count("revisions"));

            String submitKey;
            try(var auth=scope(OWNER,RIGHTS)){
                assertEquals("RECORDED",receipt(save,key).get("state"));assertEquals(1,outcomes(save).size());
                var source=studio.resolve(OWNER,StudioMarketingDraftService.TYPE,run,1L);
                studio.register(OWNER,cid,accepted(submit),StudioMarketingDraftService.SUBMIT,List.of(source));
                submitKey=view(submit).get("requestId").toString();assertTrue(outcomes(submit).isEmpty());
            }
            var submitInput=f.mapper.createObjectNode().put("type","SUBMIT");submitInput.set("draft",result.at("/draft/ref"));submitInput.putArray("selectedAssets");
            var pending=command(run,session,submitKey,submitInput,submitInput,200);
            assertEquals("WAITING_HUMAN",pending.path("status").asText(),pending.toString());assertEquals(0,count("approvals"));
            try(var auth=scope(OWNER,RIGHTS)){assertEquals(1,outcomes(submit).size());assertEquals("WAITING_HUMAN",receipt(submit,submitKey).get("acceptedStatus"));}
            JsonNode approval;
            try(var auth=scope(OWNER,RIGHTS)){approval=drafts.approval(OWNER,pending.path("approvalId").asText());}
            var decision=f.mapper.createObjectNode().put("type","DECIDE").put("approvalId",approval.path("approvalId").asText()).put("decision","APPROVE");
            decision.set("subject",approval.path("subject"));decision.putObject("answers");
            command(run,session,submitKey,decision,decision,403); // V3 绝不能拿送审号代本人审核
            var approved=command(run,session,"original-human-decision",decision,decision,200);
            assertEquals("APPROVED",approved.path("status").asText(),approved.toString());assertEquals(1,count("approvals"));

            String applyKey;
            try(var auth=scope(OWNER,RIGHTS)){
                assertEquals("WAITING_HUMAN",receipt(submit,submitKey).get("acceptedStatus"));
                assertEquals(1,outcomes(submit).size());
                var source=studio.resolve(OWNER,StudioMarketingDraftService.TYPE,run,1L);
                studio.register(OWNER,cid,accepted(apply),StudioMarketingDraftService.APPLY,List.of(source));
                applyKey=view(apply).get("requestId").toString();assertTrue(outcomes(apply).isEmpty());
            }
            var target=invoke(marketingProbe,"target",new Class[0]).toString();
            var applyInput=f.mapper.createObjectNode().put("type","APPLY_PUBLICATION").put("channel","XIAOHONGSHU").put("targetRef",target);
            applyInput.set("draft",approved.at("/draft/ref"));
            var application=command(run,session,applyKey,applyInput,applyInput,200);
            assertEquals("ACCEPTED",application.at("/publicationApplication/state").asText(),application.toString());
            assertEquals(1,count("applications"));assertEquals(0,count("deliveries"));assertEquals(1,count("revisions"));
            assertEquals(application,command(run,session,applyKey,applyInput,applyInput,200));
            try(var auth=scope(OWNER,RIGHTS)){
                assertEquals(1,outcomes(apply).size());assertEquals("RECORDED",receipt(apply,applyKey).get("state"));
                var items=notices(cid);assertEquals(3,items.size(),items.toString());
                Set<String> originalKeys=new HashSet<>();for(var item:items){
                    assertEquals("WORK_RESULT",item.path("kind").asText());assertEquals("SUCCEEDED",item.path("status").asText());
                    var ref=item.at("/objectOutcomes/0/receiptRef");assertEquals("MARKETING_DRAFT_COMMAND",ref.path("type").asText());originalKeys.add(ref.path("id").asText());
                }
                assertEquals(Set.of(key,submitKey,applyKey),originalKeys);
                assertThrows(StudioException.class,()->receipt(submit,applyKey));
            }
            try(var auth=scope("999",RIGHTS)){assertTrue(studio.read("999",new StudioConversationEvents.Run(apply.work(),apply.run(),apply.session())).isEmpty());}
            try(var auth=scope(OWNER,List.of("agent.workflow.read","agent.workflow.artifact.read","listing.read"))){assertTrue(outcomes(apply).isEmpty());assertEquals(0,notices(cid).size());}
            String retryKey,retryRun;
            try(var auth=scope(OWNER,RIGHTS)){
                var ref=studio.resolve(OWNER,StudioMarketingDraftService.GENERATED_TYPE,series,1L);
                var selected=managed.resolve(OWNER,"LISTING",selectedListing,rowVersion());
                studio.register(OWNER,cid,accepted(retrySave),StudioMarketingDraftService.SAVE,List.of(selected,ref));
                var view=view(retrySave);retryKey=view.get("requestId").toString();retryRun=view.get("runId").toString();
            }
            // 本地摘要已记但真实旧 Auth 执行绑定故障：没有原命令入账。之后真实挂牌行变更，同键不可绕过版本。
            doThrow(new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE)).when(binder).bindSupervisedDraft(eq(OWNER),eq(retryRun),eq(session),eq(retryKey),any(),eq(WRITE));
            command(retryRun,session,retryKey,input,normalized,503);
            assertEquals(0L,f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_draft_command WHERE run_id=?",Long.class,retryRun));
            try(var auth=scope(OWNER,RIGHTS)){assertEquals("UNCONFIRMED",receipt(retrySave,retryKey).get("state"));}
            invoke(listingProbe,"changeLegacyStudio",new Class[0]);
            command(retryRun,session,retryKey,input,normalized,409);
            assertEquals(1,count("revisions"));assertEquals(0L,f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_supervised_draft_command WHERE run_id=?",Long.class,retryRun));
            // 另一份明确原申请：真实挂牌行变更后，原已批文案不能代替新的房源事实。原域产生业务退回的新编辑版本。
            String returnKey;
            try(var auth=scope(OWNER,RIGHTS)){
                studio.register(OWNER,cid,accepted(failureApply),StudioMarketingDraftService.APPLY,List.of(
                        studio.resolve(OWNER,StudioMarketingDraftService.TYPE,run,1L)));
                returnKey=view(failureApply).get("requestId").toString();
            }
            var returned=command(run,session,returnKey,applyInput,applyInput,200);
            assertEquals("RETURNED_TO_DRAFT",returned.at("/publicationApplication/state").asText(),returned.toString());
            assertEquals(2,returned.at("/draft/ref/revision").asLong());assertEquals(1,count("applications"));assertEquals(2,count("revisions"));
            try(var auth=scope(OWNER,RIGHTS)){
                var failed=outcomes(failureApply);assertEquals(1,failed.size());assertEquals("FAILED",failed.get(0).outcomes().get(0).status());
                assertEquals(returnKey,failed.get(0).outcomes().get(0).receiptRef().id());
                assertTrue(failed.get(0).summary().contains("退回"));
            }
            // 原退回后新 Work 选择真实编辑版，不能用旧申请号重办。原 SAVE 更新到真实新房源版本。
            String newSaveKey;
            try(var auth=scope(OWNER,RIGHTS)){
                studio.register(OWNER,cid,accepted(retryAfterFailure),StudioMarketingDraftService.SAVE,List.of(
                        studio.resolve(OWNER,StudioMarketingDraftService.TYPE,run,2L)));
                newSaveKey=view(retryAfterFailure).get("requestId").toString();
            }
            var edit=f.mapper.createObjectNode().put("type","SAVE").put("title",returned.at("/draft/title").asText())
                    .put("body",returned.at("/draft/body").asText());
            edit.set("expectedDraft",returned.at("/draft/ref"));edit.set("listingRef",returned.at("/draft/listingSnapshot/listingRef"));
            var newEdition=command(run,session,newSaveKey,edit,edit,200);
            assertEquals("SAVED",newEdition.path("status").asText(),newEdition.toString());assertEquals(3,newEdition.at("/draft/ref/revision").asLong());
            assertEquals(3,count("revisions"));
            // 显式但未实际授权选择的图片走真实领域拒绝，产生 FAILED 原回执，不是前端或通用工具自报。
            String failureSubmitKey;
            try(var auth=scope(OWNER,RIGHTS)){
                studio.register(OWNER,cid,accepted(failureSubmit),StudioMarketingDraftService.SUBMIT,List.of(
                        studio.resolve(OWNER,StudioMarketingDraftService.TYPE,run,3L)));
                failureSubmitKey=view(failureSubmit).get("requestId").toString();
            }
            var invalidImage=f.mapper.createObjectNode().put("type","SUBMIT_WITH_IMAGES");
            invalidImage.set("draft",newEdition.at("/draft/ref"));
            invalidImage.putArray("selectedAssets").addObject().put("assetId",UUID.randomUUID().toString()).put("version",1).put("contentHash","a".repeat(64));
            var failedSubmit=command(run,session,failureSubmitKey,invalidImage,invalidImage,200);
            assertEquals("FAILED",failedSubmit.path("status").asText(),failedSubmit.toString());assertEquals(1,count("approvals"));
            String newSubmitKey;
            try(var auth=scope(OWNER,RIGHTS)){
                var failed=outcomes(failureSubmit);assertEquals(1,failed.size());assertEquals("FAILED",failed.get(0).outcomes().get(0).status());
                assertEquals(failureSubmitKey,failed.get(0).outcomes().get(0).receiptRef().id());
                studio.register(OWNER,cid,accepted(retrySubmit),StudioMarketingDraftService.SUBMIT,List.of(
                        studio.resolve(OWNER,StudioMarketingDraftService.TYPE,run,3L)));
                newSubmitKey=view(retrySubmit).get("requestId").toString();
            }
            var newSubmit=f.mapper.createObjectNode().put("type","SUBMIT");
            newSubmit.set("draft",newEdition.at("/draft/ref"));newSubmit.putArray("selectedAssets");
            assertEquals("WAITING_HUMAN",command(run,session,newSubmitKey,newSubmit,newSubmit,200).path("status").asText());
            try(var auth=scope(OWNER,RIGHTS)){
                var items=notices(cid);assertEquals(7,items.size(),items.toString());
                var states=new HashMap<String,String>();for(var item:items)states.put(item.at("/objectOutcomes/0/receiptRef/id").asText(),item.path("status").asText());
                assertEquals("FAILED",states.get(returnKey));assertEquals("FAILED",states.get(failureSubmitKey));
                assertEquals("SUCCEEDED",states.get(newSaveKey));assertEquals("SUCCEEDED",states.get(newSubmitKey));
                assertFalse(states.containsKey(retryKey));assertEquals(1,count("approvals"));assertEquals(0,count("deliveries"));
            }
            invoke(listingProbe,"revokeLegacyStudio",new Class[0]);
            try(var auth=scope(OWNER,RIGHTS)){assertTrue(outcomes(apply).isEmpty());assertEquals(0,notices(cid).size());}
            System.out.println("STUDIO_V3_MARKETING_ORIGINAL_SIGNED_SAVE_SUBMIT_HUMAN_APPROVAL_APPLICATION_EXACT_RECEIPT_NO_DELIVERY_OK");
        }
    }
}
