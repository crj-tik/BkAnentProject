package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.config.*;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.security.*;
import com.bkanent.agent.service.*;
import com.bkanent.auth.authorization.SalesReportAuthFixture;
import com.bkanent.auth.authorization.SalesReportAuthFixture.Actor;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.viewing.StudioViewingAppointment.*;
import com.bkanent.listing.config.*;
import com.bkanent.listing.controller.ListingAppointmentLifecycleController;
import com.bkanent.listing.rag.ListingAuthorizationIngressFilter;
import com.bkanent.listing.rpc.StudioViewingAppointmentRead;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import com.fasterxml.jackson.databind.*;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.*;
import java.nio.file.*;
import java.time.*;
import java.net.URI;
import java.security.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** 真 Auth 角色、真实原会话入口/运行和 Listing H2 预约 HTTP；仅分类、异步运送和跨域传输进程内受控。 */
public final class StudioViewingComposedAcceptance {
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final Clock CLOCK=Clock.systemUTC();
    private static final long BROKER=123L,OTHER=124L;
    private static final String AGENT="agent-service",LISTING="listing-master-service";
    static String nonce(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
    static <T>T wire(T x,Class<T> type){
        try{
            var serializer=new com.bkanent.common.serialize.Fastjson2ConstructorSerialization();
            var bytes=new java.io.ByteArrayOutputStream();var out=serializer.serialize(null,bytes);out.writeObject(x);out.flushBuffer();
            return serializer.deserialize(null,new java.io.ByteArrayInputStream(bytes.toByteArray())).readObject(type);
        }catch(Exception e){throw new IllegalStateException(e);}
    }
    static final class Http {
        final MockMvc mvc;final SalesReportAuthFixture fx;final KeyPair gateway;final String audience;
        Http(MockMvc mvc,SalesReportAuthFixture fx,KeyPair gateway,String audience){this.mvc=mvc;this.fx=fx;this.gateway=gateway;this.audience=audience;}
        JsonNode call(long actor,String method,String path,Object body,int status)throws Exception{
            byte[] raw=body==null?new byte[0]:JSON.writeValueAsBytes(body);
            var r=raw(fx.token(actor),method,path,raw);assertEquals(status,r.getStatus(),r.getContentAsString());
            var result=JSON.readTree(r.getContentAsString());return status==200?result.path("data"):result;
        }
        org.springframework.mock.web.MockHttpServletResponse raw(String token,String method,String path,byte[] raw)throws Exception{
            var u=URI.create(path);long now=CLOCK.instant().getEpochSecond();
            var b=new RequestBinding("gateway",audience,method,u.getPath(),u.getPath(),AuthzWireCodec.parseQuery(u.getRawQuery()),UUID.randomUUID().toString(),
                null,null,AuthzCanonicalHash.bodyHash(raw),"c".repeat(64),nonce(),now,now+30);
            var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,
                b.requestId(),AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),now,now+30,AuthzContract.ALGORITHM,"sales32-gateway",null),gateway.getPrivate());
            var signed=fx.provider.resolveRequestAuthorization(token,b,proof);
            var http=request(HttpMethod.valueOf(method),u).header("Authorization","Bearer "+token)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b))
                .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(signed));
            if(raw.length!=0)http.contentType(MediaType.APPLICATION_JSON).content(raw);
            return mvc.perform(http).andReturn().getResponse();
        }
        JsonNode get(long user,String path)throws Exception{return call(user,"GET",path,null,200);}
        JsonNode post(long user,String path,Object body)throws Exception{return call(user,"POST",path,body,200);}
    }
    static final class Identity extends StudioIdentity {
        final AuthPermissionRpcService rpc;final AgentAuthorizationProperties p;
        Identity(AuthPermissionRpcService rpc,AgentAuthorizationProperties p){super(null,null,null);this.rpc=rpc;this.p=p;}
        private StudioIdentity actual(){var req=((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest();
            return new StudioIdentity(new AgentPrincipalContext(req,rpc,p),rpc,req);}
        @Override public String owner(){return actual().owner();}
        @Override public AuthenticatedPrincipal authenticated(){return actual().authenticated();}
        @Override public boolean can(String c){return actual().can(c);}
        @Override public void requireVersionedEntry(){actual().requireVersionedEntry();}
        @Override public void require(String c){actual().require(c);}
    }
    static void ddl(JdbcTemplate j,String file)throws Exception{
        var text=Files.readString(Path.of("../sql/migrations/"+file)).replaceAll("(?m)^--[^\\r\\n]*","").replace(" CHARACTER SET ascii COLLATE ascii_bin","")
            .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","")
            .replaceAll("(?m)^\\s*UNIQUE KEY \\w+","    UNIQUE");
        for(String sql:text.split(";"))if(!sql.isBlank())j.execute(sql);
    }
    static String appointment(JdbcTemplate j,Source source,long listing,long version,long actor,long broker,int seq){
        String id=UUID.randomUUID().toString();long now=Instant.now().toEpochMilli();
        String table=source==Source.FORMAL?"listing_viewing_appointment":"listing_temporary_viewing_appointment";
        if(source==Source.FORMAL)j.update("INSERT INTO "+table+"(appointment_id,listing_id,listing_version,inquiry_id,buyer_id,actor_user_id,broker_id,request_id,request_hash,planned_ms,created_ms,status) VALUES(?,?,?,?,?,?,?,?,?,?,?,'SCHEDULED')",
            id,listing,version,19L,901L,actor,broker,"seed-plan-"+seq,new byte[32],now+3600000,now-1000);
        else j.update("INSERT INTO "+table+"(appointment_id,listing_id,listing_version,temporary_buyer_ref,actor_user_id,broker_id,request_id,request_hash,planned_ms,created_ms,status) VALUES(?,?,?,?,?,?,?,?,?,?,'SCHEDULED')",
            id,listing,version,UUID.randomUUID().toString(),actor,broker,"seed-plan-"+seq,new byte[32],now+3600000,now-1000);
        return id;
    }
    static boolean event(JsonNode page,String work,String type){
        for(var e:page.path("items"))if(work.equals(e.path("workId").asText())&&"SUCCEEDED".equals(e.path("status").asText())
                &&type.equals(e.at("/objectOutcomes/0/receiptRef/type").asText()))return true;
        return false;
    }
    public static void main(String[] ignored)throws Exception{
        var generator=KeyPairGenerator.getInstance("Ed25519");var gateway=generator.generateKeyPair();var agent=generator.generateKeyPair();
        var permissions=List.of("agent.workflow.read","agent.chat.use","listing.read",ListingAppointmentLifecycleService.READ,ListingAppointmentLifecycleService.CANCEL);
        var fixture=new SalesReportAuthFixture(gateway,generator.generateKeyPair(),generator.generateKeyPair(),agent,generator.generateKeyPair(),
            List.of(new Actor(BROKER,41L,100,900,1900,permissions),new Actor(OTHER,42L,100,900,1900,permissions)));
        fixture.allowOriginalAgentIngress(Set.copyOf(permissions));
        var auth=fixture.provider;var identityRpc=fixture.identity();var keys=Map.of("sales32-auth",fixture.authority.getPublic());
        var encoded=Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(fixture.authority.getPublic()));
        var lds=new DriverManagerDataSource("jdbc:h2:mem:viewing-listing-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var j=new JdbcTemplate(lds);
        j.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,version BIGINT,status VARCHAR(20),deleted INT)");
        j.update("INSERT INTO listing_info VALUES (11,123,41,9,'ON_SALE',0),(12,124,42,5,'ON_SALE',0)");
        ddl(j,"20261209_listing_viewing_appointment.sql");ddl(j,"20261209_listing_temporary_appointment.sql");ddl(j,"20261209_listing_appointment_cancellation.sql");
        j.execute("CREATE TABLE listing_signing_appointment_cancellation(source_type VARCHAR(16),appointment_id VARCHAR(36),listing_id BIGINT,appointment_actor_user_id BIGINT,broker_id BIGINT,cancelled_ms BIGINT)");
        String real=appointment(j,Source.FORMAL,11,5,BROKER,41,1),unrelated=appointment(j,Source.TEMPORARY,11,6,BROKER,41,2),
                outside=appointment(j,Source.FORMAL,12,5,OTHER,42,3);
        var lifecycle=new ListingAppointmentLifecycleService(j,new DataSourceTransactionManager(lds));
        var lprops=new ListingAuthorizationProperties();lprops.setEnabled(true);lprops.setAuthorityPublicKeys(encoded);
        String secret=UUID.randomUUID().toString()+UUID.randomUUID();var trusted=new ListingRagProperties.TrustedCaller();
        trusted.setCallerService(AGENT);trusted.setSecret(secret);var lr=new ListingRagProperties();lr.setTrustedCallers(Map.of("viewing-local",trusted));
        var source=new StudioViewingAppointmentRead(lifecycle,lr,lprops);
        var listing=new Http(MockMvcBuilders.standaloneSetup(new ListingAppointmentLifecycleController(lifecycle))
            .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(lprops)).build(),fixture,gateway,LISTING);
        var sds=new DriverManagerDataSource("jdbc:h2:mem:viewing-agent-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;INIT=CREATE SCHEMA IF NOT EXISTS bk_agent\\;SET SCHEMA bk_agent","sa","");
        var sj=new JdbcTemplate(sds);
        for(String migration:List.of("20261015_studio_workspace.sql","20261230_studio_v3_conversations.sql","20261230_studio_v3_ingress.sql","20261230_studio_v3_notices.sql","20261230_studio_v3_anchors.sql","20261004_supervisor_orchestration.sql"))
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.FileSystemResource(Path.of("../sql/migrations/"+migration))).execute(sds);
        var db=new StudioRepository(sj,new DataSourceTransactionManager(sds));var json=new StudioJson(JSON);var original=new OrchestrationStore(sj,JSON);
        var async=mock(SupervisorAsyncWorkflowService.class);var queries=mock(SupervisorWorkflowQueryService.class);
        when(queries.findWorkflow(anyString(),anyString())).thenReturn(Optional.empty());
        var works=new StudioWorkspaceService(db,json,async,queries,original,null);var conversations=new StudioConversationService(db,json);
        var ap=new AgentAuthorizationProperties(){@Override public PrivateKey signingKey(){return agent.getPrivate();}};
        ap.setEnabled(true);ap.setKeyId("review-scoped-agent");ap.setAuthorityPublicKeys(encoded);
        var consumer=new AgentAuthorizationConsumer(ap,new AuthorizationCache(25,1_000_000,Duration.ofMinutes(5),8),new AuthorizationVersionMonitor(users->Map.of(),keys,CLOCK),CLOCK,auth);
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("auth-rpc",auth);beans.registerSingleton("consumer-rpc",consumer);beans.registerSingleton("identity-rpc",identityRpc);
        var rpc=mock(ListingBusinessSourceRpcService.class);
        when(rpc.readStudioViewingAppointment(any(),any(),any())).thenAnswer(i->wire(source.read(wire(i.getArgument(0),Request.class),wire(i.getArgument(1),RagAuthEnvelope.class),
            wire(i.getArgument(2),AuthzResponse.class)),Reply.class));beans.registerSingleton("listing-rpc",rpc);
        var transport=new AgentRagConsumerProperties();transport.setKeyId("viewing-local");transport.setSigningSecret(secret);
        var binder=new AgentExecutionBindingCoordinator(ap,beans.getBeanProvider(AuthAuthorizationRpcService.class),
            beans.getBeanProvider(AgentAuthorizationConsumer.class),original,CLOCK,agent.getPrivate());
        var memory=mock(com.bkanent.agent.memory.MemoryStoreClient.class);var sessions=new HashMap<String,com.bkanent.common.agent.SessionMemoryResponse>();
        when(memory.getSessionMemory(anyString())).thenAnswer(i->Optional.ofNullable(sessions.get(i.getArgument(0,String.class))));
        doAnswer(i->{com.bkanent.common.agent.SessionMemoryUpsertRequest r=i.getArgument(0);sessions.putIfAbsent(r.sessionId(),new com.bkanent.common.agent.SessionMemoryResponse(r.sessionId(),r.userId(),Map.of(),null,null,1));return null;}).when(memory).upsertSessionMemory(any());
        var governance=mock(SupervisorGovernanceService.class);when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
        var runner=mock(SupervisorToolLoopRunner.class);doAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);AgentAuthorizationScope.current().requireActor(req.userId());return null;}).when(runner).assertRequestIdentity(any());
        works.setRunAdmission(runner,new SupervisorSessionOwnershipService(memory),governance,binder);
        when(async.submitWorkflow(any())).thenAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);var e=AgentAuthorizationScope.current();
            e.requireRunAssociation();assertEquals(req.requestId(),e.session().context().runId());assertEquals(req.requestId(),original.originalRequest(req.requestId()).requestId());
            return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),req.requestId(),UUID.randomUUID().toString(),"ACCEPTED",req.traceId());});
        var goal=new StudioViewingGoalSource(db,json,transport,beans.getBeanProvider(ListingBusinessSourceRpcService.class));
        var model=mock(SupervisorModelTurn.class);var chosen=new java.util.concurrent.atomic.AtomicReference<>(StudioViewingGoalSource.GOAL_READ);
        when(model.call(anyList(),anyList())).thenAnswer(i->new AssistantMessage("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"核对原预约\",\"reference\":null,\"goalEvidence\":\""+chosen.get()+"\"}"));
        var ingress=new StudioConversationIngress(db,json,conversations,works,new StudioConversationIntentGraph(model,JSON),List.of(goal));
        // 中央入口只负责分类后的目标挂接，不在测试中手工插入任何选择或完成记录。
        ingress.bindViewingGoal(goal);
        var id=new Identity(identityRpc,ap);var notices=new StudioConversationEvents(db,json,conversations,queries,List.of(goal));
        var filter=new AgentRagCredentialFilter(new AgentRagCredentialLeaseStore(transport,beans.getBeanProvider(AuthPermissionRpcService.class),CLOCK),ap,
            beans.getBeanProvider(AgentAuthorizationConsumer.class),beans.getBeanProvider(AuthAuthorizationRpcService.class),CLOCK);
        var studio=new Http(MockMvcBuilders.standaloneSetup(new StudioConversationController(id,conversations),
            new StudioConversationCommandController(id,ingress),new StudioConversationEventController(id,notices),new StudioViewingSelectionController(id,goal))
            .setControllerAdvice(new StudioExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(filter).build(),fixture,gateway,AGENT);
        String cid=studio.post(BROKER,"/agent/studio/v3/conversations",Map.of("requestId","viewing-t1","title","带看工作")).path("conversationId").asText();
        String msg="/agent/studio/v3/conversations/"+cid+"/messages",ev="/agent/studio/v3/conversations/"+cid+"/events";
        var ref=new Ref(Source.FORMAL,11,real);
        var read=studio.post(BROKER,msg,Map.of("requestId","read-original","content","请查看选中的预约详情","businessRefs",List.of(Map.of("type",StudioViewingGoalSource.TYPE,"id",ref.id()))));
        String rw=read.path("workId").asText();assertFalse(rw.isBlank());
        var projection=studio.get(BROKER,"/agent/studio/v1/works/"+rw+"/viewing-selection");
        assertEquals(5,projection.path("version").asLong());assertEquals("SCHEDULED",projection.path("status").asText());
        var planned=listing.get(BROKER,ref.path()).path("plannedAt");
        long plannedMs=planned.isNumber()?planned.decimalValue().movePointRight(3).longValueExact():Instant.parse(planned.asText()).toEpochMilli();
        assertEquals(plannedMs,Instant.parse(projection.path("plannedAt").asText()).toEpochMilli());
        assertTrue(event(studio.get(BROKER,ev),rw,"VIEWING_APPOINTMENT_READ"));
        studio.call(BROKER,"POST",msg,Map.of("requestId","stale-version","content","请查看选中的预约详情","businessRefs",List.of(Map.of("type",StudioViewingGoalSource.TYPE,"id",ref.id(),"version",9))),409);
        studio.call(BROKER,"POST",msg,Map.of("requestId","other-object","content","请查看选中的预约详情","businessRefs",List.of(Map.of("type",StudioViewingGoalSource.TYPE,"id",new Ref(Source.FORMAL,12,outside).id()))),404);
        studio.call(OTHER,"GET",ev,null,404);
        chosen.set(StudioViewingGoalSource.GOAL_CANCEL);
        var cancelBody=Map.of("requestId","cancel-original","content","请取消选中的预约","businessRefs",List.of(Map.of("type",StudioViewingGoalSource.TYPE,"id",ref.id(),"version",5)));
        var c=studio.post(BROKER,msg,cancelBody);String cw=c.path("workId").asText();assertEquals(c,studio.post(BROKER,msg,cancelBody));
        assertFalse(event(studio.get(BROKER,ev),cw,"VIEWING_APPOINTMENT_CANCELLATION"));
        var selected=studio.get(BROKER,"/agent/studio/v1/works/"+cw+"/viewing-selection");
        assertEquals(ref.path(),selected.path("path").asText());assertEquals("CANCEL",selected.path("operation").asText());
        studio.call(OTHER,"GET","/agent/studio/v1/works/"+cw+"/viewing-selection",null,404);
        var cancel=Map.of("requestId",selected.path("requestId").asText(),"reason","本人确认行程取消");
        var actual=listing.post(BROKER,ref.path()+"/cancel",cancel);
        assertEquals(actual,listing.post(BROKER,ref.path()+"/cancel",cancel));
        assertEquals("CANCELLED",listing.get(BROKER,ref.path()).path("status").asText());
        var events=studio.get(BROKER,ev);assertTrue(event(events,cw,"VIEWING_APPOINTMENT_CANCELLATION"));
        assertFalse(event(events,rw,"VIEWING_APPOINTMENT_READ")); // 原当前态改变，不复用旧读通知。
        assertEquals(actual.path("cancellationId"),studio.get(BROKER,"/agent/studio/v1/works/"+cw+"/viewing-selection").path("cancellationId"));
        var temporary=new Ref(Source.TEMPORARY,11,unrelated);
        var other=studio.post(BROKER,msg,Map.of("requestId","temporary-cancel","content","请取消选中的预约","businessRefs",List.of(Map.of("type",StudioViewingGoalSource.TYPE,"id",temporary.id()))));
        String tw=other.path("workId").asText();listing.post(BROKER,temporary.path()+"/cancel",Map.of("requestId","outside-original-work","reason","其他原入口取消"));
        assertFalse(event(studio.get(BROKER,ev),tw,"VIEWING_APPOINTMENT_CANCELLATION"));
        assertEquals(2,j.queryForObject("SELECT COUNT(*) FROM listing_viewing_appointment_cancellation",Integer.class));
        fixture.revoke(BROKER,ListingAppointmentLifecycleService.READ);
        assertFalse(event(studio.get(BROKER,ev),cw,"VIEWING_APPOINTMENT_CANCELLATION"));
        System.out.println("VIEWING_V3_REAL_HTTP_READ_BOOKED_VERSION_ORIGINAL_WORK_CANCEL_RECEIPT_OTHER_KEY_REVOKE_OK");
    }
}
