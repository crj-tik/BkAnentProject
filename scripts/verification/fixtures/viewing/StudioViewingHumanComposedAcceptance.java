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
import com.bkanent.common.rag.RagAuthEnvelope;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.viewing.StudioViewingHuman.*;
import com.bkanent.customer.service.StudioViewingHumanDomainFixture;
import com.bkanent.listing.config.*;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.bkanent.listing.rpc.*;
import com.bkanent.listing.service.ListingActualViewingEligibility;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import com.bkanent.listing.controller.ListingAppointmentLifecycleController;
import com.bkanent.listing.rag.ListingAuthorizationIngressFilter;
import com.bkanent.common.viewing.StudioViewingAppointment;
import com.fasterxml.jackson.databind.*;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.beans.factory.support.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Path;
import java.security.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static com.bkanent.agent.studio.StudioViewingComposedAcceptance.*;

/** 真 Auth/Agent 原运行/Customer 原人HTTP/Listing 原事实时点校验均实际执行；只控制模型分类与传输。 */
public final class StudioViewingHumanComposedAcceptance {
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final Clock CLOCK=Clock.systemUTC();
    private static final long OWNER=123L,OTHER=124L;
    private static void listingTables(JdbcTemplate j){
        j.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY,owner_user_id BIGINT,broker_id BIGINT,version BIGINT,status VARCHAR(24),deleted INT)");
        j.update("INSERT INTO listing_info VALUES(77,123,41,5,'ON_SALE',0),(88,123,41,6,'ON_SALE',0)");
        // 空原批准/完成/作废账表示合成房源尚未批准签约；真实 Listing 时点 SQL 判定，无强制返回假资格。
        j.execute("CREATE TABLE listing_signing_approval(signing_id VARCHAR(36),approval_id VARCHAR(36),approved_ms BIGINT,listing_version BIGINT,revision_after BIGINT,hold_id VARCHAR(36),listing_id BIGINT)");
        j.execute("CREATE TABLE listing_signing_registration(signing_id VARCHAR(36),initial_hold_id VARCHAR(36),status VARCHAR(24),registration_revision BIGINT,draft_id VARCHAR(36),actor_user_id BIGINT)");
        j.execute("CREATE TABLE listing_signing_draft(draft_id VARCHAR(36),listing_id BIGINT,actor_user_id BIGINT)");
        j.execute("CREATE TABLE listing_signing_primary_hold(listing_id BIGINT,signing_id VARCHAR(36),hold_id VARCHAR(36))");
        j.execute("CREATE TABLE listing_transfer_termination(listing_id BIGINT,approval_id VARCHAR(36),signing_id VARCHAR(36),released_hold_id VARCHAR(36),revision_before BIGINT,revision_after BIGINT,terminated_ms BIGINT,termination_id VARCHAR(36))");
        j.execute("CREATE TABLE listing_transfer_completion(listing_id BIGINT,signing_id VARCHAR(36),approval_id VARCHAR(36),hold_id VARCHAR(36),signing_revision BIGINT,confirmed_ms BIGINT,completion_id VARCHAR(36))");
        j.execute("CREATE TABLE listing_transfer_void_effect(listing_id BIGINT,approval_id VARCHAR(36),signing_id VARCHAR(36),released_hold_id VARCHAR(36),completion_id VARCHAR(36),revision_before BIGINT,revision_after BIGINT,listing_version_after BIGINT,listing_version_before BIGINT,effected_ms BIGINT,confirmation_id VARCHAR(36),status_record_id BIGINT)");
        j.execute("CREATE TABLE listing_transfer_void_confirmation(confirmation_id VARCHAR(36),completion_id VARCHAR(36),proposer_user_id BIGINT,reviewer_user_id BIGINT,confirmed_ms BIGINT)");
        j.execute("CREATE TABLE listing_status_record(id BIGINT,listing_id BIGINT,action VARCHAR(64),to_status VARCHAR(24),from_status VARCHAR(24),request_id VARCHAR(128),operator_user_id BIGINT)");
    }
    public static void main(String[] args)throws Exception{
        var keysGen=KeyPairGenerator.getInstance("Ed25519");var gateway=keysGen.generateKeyPair();var agent=keysGen.generateKeyPair();
        var operations=List.of("agent.workflow.read","agent.chat.use","listing.read","customer.viewing.read.own","customer.viewing.write.own",
                "customer.viewing.feedback.confirm.own","customer.viewing.feedback.confirm.temporary.own","customer.temporary-buyer.read.own","customer.inquiry.read.own",ListingAppointmentLifecycleService.READ,ListingAppointmentLifecycleService.CANCEL);
        var fx=new SalesReportAuthFixture(gateway,keysGen.generateKeyPair(),keysGen.generateKeyPair(),agent,keysGen.generateKeyPair(),
                List.of(new Actor(OWNER,41L,100,900,1900,operations),new Actor(OTHER,42L,100,900,1900,operations)));
        fx.allowOriginalAgentIngress(Set.copyOf(operations));fx.allowCustomerViewingFixtureIngress();
        var auth=fx.provider;var identity=fx.identity();var pins=Map.of("sales32-auth",fx.authority.getPublic());
        var encoded=Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(fx.authority.getPublic()));
        String listingKey="listing-customer-human-test",listingSecret=UUID.randomUUID().toString()+UUID.randomUUID();
        var lds=new DriverManagerDataSource("jdbc:h2:mem:human-viewing-listing-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var lj=new JdbcTemplate(lds);listingTables(lj);var lm=new DataSourceTransactionManager(lds);
        var props=new ListingAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(encoded);
        var transport=new ListingRagProperties();var caller=new ListingRagProperties.TrustedCaller();caller.setCallerService("customer-service");caller.setSecret(listingSecret);
        String appointmentKey="viewing-studio-test",appointmentSecret=UUID.randomUUID().toString()+UUID.randomUUID();
        var appointmentCaller=new ListingRagProperties.TrustedCaller();appointmentCaller.setCallerService("agent-service");appointmentCaller.setSecret(appointmentSecret);
        transport.setTrustedCallers(Map.of(listingKey,caller,appointmentKey,appointmentCaller));
        var li=new ListingRagIdentity(transport,new StaticListableBeanFactory().getBeanProvider(RagPrincipalRpcService.class));var eligibility=new ListingActualViewingEligibility(lj);
        var formal=new ListingActualViewingRpcServiceImpl(li,props,eligibility,lj,lm);
        var direct=new ListingDirectActualViewingRpcServiceImpl(li,props,eligibility,lj,lm);
        ddl(lj,"20261209_listing_viewing_appointment.sql");ddl(lj,"20261209_listing_temporary_appointment.sql");ddl(lj,"20261209_listing_appointment_cancellation.sql");
        lj.execute("CREATE TABLE listing_signing_appointment_cancellation(source_type VARCHAR(16),appointment_id VARCHAR(36),listing_id BIGINT,appointment_actor_user_id BIGINT,broker_id BIGINT,cancelled_ms BIGINT)");
        String appointmentId=appointment(lj,StudioViewingAppointment.Source.FORMAL,77,5,OWNER,41,1);
        var lifecycle=new ListingAppointmentLifecycleService(lj,lm);
        var appointments=new StudioViewingAppointmentRead(lifecycle,transport,props);
        // 版本读取沿原 Listing 管理服务，使用同一原行，仍逐次验本人权限。
        var listingRows=mock(com.bkanent.listing.service.ListingDomainService.class);
        when(listingRows.getById(any())).thenAnswer(i->lj.query("SELECT * FROM listing_info WHERE id=? AND deleted=0",(r,n)->{
            var x=new com.bkanent.listing.entity.ListingEntity();x.setId(r.getLong("id"));x.setOwnerUserId(r.getLong("owner_user_id"));x.setBrokerId(r.getLong("broker_id"));x.setVersion(r.getLong("version"));x.setStatus(r.getString("status"));x.setDeleted(r.getInt("deleted"));return x;
        },i.getArgument(0,Long.class)).stream().findFirst().orElse(null));
        var listingManagement=new com.bkanent.listing.service.impl.ListingManagementServiceImpl(listingRows,null,null,null,null,li,null,null,null,null,null,null,lm,null);
        var listingHttp=new Http(MockMvcBuilders.standaloneSetup(new com.bkanent.listing.controller.ListingController(listingManagement),new ListingAppointmentLifecycleController(lifecycle))
            .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(JSON))
            .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(props)).build(),fx,gateway,"listing-master-service");
        String studioKey="viewing-human-studio",studioSecret=UUID.randomUUID().toString()+UUID.randomUUID();
        var customer=new StudioViewingHumanDomainFixture(encoded,listingKey,listingSecret,
            (q,p,a)->wire(formal.check(wire(q,com.bkanent.common.rag.ListingActualViewingCheckRequest.class),wire(p,RagAuthEnvelope.class),wire(a,AuthzResponse.class)),ListingActualViewingRpcService.Result.class),
            (q,p,a)->wire(direct.check(wire(q,com.bkanent.common.rag.ListingDirectActualViewingCheckRequest.class),wire(p,RagAuthEnvelope.class),wire(a,AuthzResponse.class)),ListingActualViewingRpcService.Result.class),
            studioKey,studioSecret);
        var chttp=new Http(customer.http,fx,gateway,"customer-service");
        var ds=new DriverManagerDataSource("jdbc:h2:mem:human-viewing-agent-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;INIT=CREATE SCHEMA IF NOT EXISTS bk_agent\\;SET SCHEMA bk_agent","sa","");
        var sj=new JdbcTemplate(ds);
        sj.execute("CREATE TABLE agent_event_audit(id BIGINT AUTO_INCREMENT PRIMARY KEY,event_id VARCHAR(64),session_id VARCHAR(64))");
        for(String migration:List.of("20261015_studio_workspace.sql","20261230_studio_v3_conversations.sql","20261230_studio_v3_ingress.sql","20261230_studio_v3_notices.sql","20261230_studio_v3_anchors.sql","20261004_supervisor_orchestration.sql"))
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.FileSystemResource(Path.of("../sql/migrations/"+migration))).execute(ds);
        var db=new StudioRepository(sj,new DataSourceTransactionManager(ds));var json=new StudioJson(JSON);var original=new OrchestrationStore(sj,JSON);
        var async=mock(SupervisorAsyncWorkflowService.class);var queries=mock(SupervisorWorkflowQueryService.class);when(queries.findWorkflow(anyString(),anyString())).thenReturn(Optional.empty());
        var works=new StudioWorkspaceService(db,json,async,queries,original,null);var conversations=new StudioConversationService(db,json);
        var ap=new AgentAuthorizationProperties(){@Override public PrivateKey signingKey(){return agent.getPrivate();}};ap.setEnabled(true);ap.setKeyId("review-scoped-agent");ap.setAuthorityPublicKeys(encoded);
        var consumer=new AgentAuthorizationConsumer(ap,new AuthorizationCache(24,1_000_000,Duration.ofMinutes(5),8),new AuthorizationVersionMonitor(users->Map.of(),pins,CLOCK),CLOCK,auth);
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("auth",auth);beans.registerSingleton("consumer",consumer);beans.registerSingleton("identity",identity);
        var rpc=mock(CustomerStudioReferenceRpcService.class);
        when(rpc.readStudioViewingHuman(any(),any(),any())).thenAnswer(i->wire(customer.reads.read(wire(i.getArgument(0),Request.class),wire(i.getArgument(1),RagAuthEnvelope.class),wire(i.getArgument(2),AuthzResponse.class)),Reply.class));
        beans.registerSingleton("human-rpc",rpc);
        var appointmentRpc=mock(ListingBusinessSourceRpcService.class);
        when(appointmentRpc.readStudioViewingAppointment(any(),any(),any())).thenAnswer(i->wire(appointments.read(wire(i.getArgument(0),StudioViewingAppointment.Request.class),wire(i.getArgument(1),RagAuthEnvelope.class),wire(i.getArgument(2),AuthzResponse.class)),StudioViewingAppointment.Reply.class));
        beans.registerSingleton("appointment-rpc",appointmentRpc);
        var appointmentTransport=new AgentRagConsumerProperties();appointmentTransport.setKeyId(appointmentKey);appointmentTransport.setSigningSecret(appointmentSecret);
        var appointmentGoal=new StudioViewingGoalSource(db,json,appointmentTransport,beans.getBeanProvider(ListingBusinessSourceRpcService.class));
        var binder=new AgentExecutionBindingCoordinator(ap,beans.getBeanProvider(AuthAuthorizationRpcService.class),beans.getBeanProvider(AgentAuthorizationConsumer.class),original,CLOCK,agent.getPrivate());
        var memory=mock(com.bkanent.agent.memory.MemoryStoreClient.class);var sessions=new HashMap<String,com.bkanent.common.agent.SessionMemoryResponse>();
        when(memory.getSessionMemory(anyString())).thenAnswer(i->Optional.ofNullable(sessions.get(i.getArgument(0,String.class))));
        doAnswer(i->{com.bkanent.common.agent.SessionMemoryUpsertRequest req=i.getArgument(0);sessions.putIfAbsent(req.sessionId(),new com.bkanent.common.agent.SessionMemoryResponse(req.sessionId(),req.userId(),Map.of(),null,null,1));return null;}).when(memory).upsertSessionMemory(any());
        var governance=mock(SupervisorGovernanceService.class);when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
        var runner=mock(SupervisorToolLoopRunner.class);doAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);AgentAuthorizationScope.current().requireActor(req.userId());return null;}).when(runner).assertRequestIdentity(any());
        works.setRunAdmission(runner,new SupervisorSessionOwnershipService(memory),governance,binder);
        when(async.submitWorkflow(any())).thenAnswer(i->{SupervisorTaskRequest req=i.getArgument(0);var e=AgentAuthorizationScope.current();e.requireRunAssociation();
            assertEquals(req.requestId(),e.session().context().runId());assertEquals(req.requestId(),original.originalRequest(req.requestId()).requestId());
            assertFalse(req.context().toString().contains("customer-viewing-human"));
            return new SupervisorAsyncWorkflowCreateResponse(req.sessionId(),req.requestId(),UUID.randomUUID().toString(),"ACCEPTED",req.traceId());});
        var goal=new StudioViewingHumanGoalSource(db,json,studioKey,studioSecret,beans.getBeanProvider(CustomerStudioReferenceRpcService.class));
        var model=mock(SupervisorModelTurn.class);var decision=new java.util.concurrent.atomic.AtomicReference<>(StudioViewingHumanGoalSource.GOAL_ACTUAL);
        when(model.call(anyList(),anyList())).thenAnswer(i->new AssistantMessage("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"交由本人原表单\",\"reference\":null,\"goalEvidence\":\""+decision.get()+"\"}"));
        var ingress=new StudioConversationIngress(db,json,conversations,works,new StudioConversationIntentGraph(model,JSON),List.of(goal,appointmentGoal));ingress.bindViewingHumanGoal(goal);ingress.bindViewingGoal(appointmentGoal);
        var id=new StudioViewingComposedAcceptance.Identity(identity,ap);var notices=new StudioConversationEvents(db,json,conversations,queries,List.of(goal,appointmentGoal));
        var filter=new AgentRagCredentialFilter(new AgentRagCredentialLeaseStore(new AgentRagConsumerProperties(),beans.getBeanProvider(AuthPermissionRpcService.class),CLOCK),ap,
            beans.getBeanProvider(AgentAuthorizationConsumer.class),beans.getBeanProvider(AuthAuthorizationRpcService.class),CLOCK);
        var registry=mock(com.bkanent.agent.registry.AgentRegistry.class);
        var descriptors=new ArrayList<com.bkanent.agent.registry.RegisteredAgentDescriptor>();
        for(String domain:List.of("listing","customer")){
            String service=domain.equals("listing")?"listing-master-service":"customer-service",name=domain+"-agent";
            var card=new com.bkanent.common.agent.AgentCard(name,domain,domain+" isolated original domain","1.0.0",List.of(),List.of(domain),true,true,"http://"+service+"/a2a",List.of("text"),List.of("text"));
            descriptors.add(new com.bkanent.agent.registry.RegisteredAgentDescriptor(name,"http://"+service,"/.well-known/agent.json","/a2a",com.bkanent.agent.registry.AgentRuntimeType.ALIBABA_A2A,com.bkanent.agent.registry.AgentDescriptorSource.STATIC_CONFIG,card,Map.of()));
        }
        when(registry.listDescriptors()).thenReturn(descriptors);
        var artifacts=new StudioArtifactsService(db,json,queries,works,null);
        var studio=new Http(MockMvcBuilders.standaloneSetup(new StudioController(id,works,artifacts,new StudioCapabilityService(registry),new StudioCommandService(db,json,works,artifacts,null)),new StudioConversationController(id,conversations),new StudioConversationCommandController(id,ingress),
            new StudioConversationEventController(id,notices),new StudioViewingHumanSelectionController(id,goal),new StudioViewingSelectionController(id,appointmentGoal)).setControllerAdvice(new StudioExceptionHandler(),new AuthzRestExceptionHandler())
            .addFilters(filter).build(),fx,gateway,"agent-service");
        String ready=System.getProperty("viewing.human.ready");
        if(ready!=null){StudioViewingBrowserGateway.serve(Path.of(ready),studio,chttp,listingHttp,decision,appointmentId,customer.temporaryBuyer);return;}
        String cid=studio.post(OWNER,"/agent/studio/v3/conversations",Map.of("requestId","actual-viewing-conv","title","实看及反馈")).path("conversationId").asText();
        String msg="/agent/studio/v3/conversations/"+cid+"/messages",ev="/agent/studio/v3/conversations/"+cid+"/events";
        Instant occurred=Instant.now().minusSeconds(180).truncatedTo(ChronoUnit.MILLIS);
        for(Source source:Source.values()){
            decision.set(StudioViewingHumanGoalSource.GOAL_ACTUAL);boolean temporary=source==Source.TEMPORARY;
            String buyer=temporary?customer.temporaryBuyer:"9";long listing=temporary?88L:77L;
            var ref=new Ref(Mode.ACTUAL,source,buyer,temporary?"88":"111",temporary?88L:0);
            var explicit=new LinkedHashMap<String,Object>();explicit.put("type",StudioViewingHumanGoalSource.ACTUAL_TYPE);explicit.put("id",ref.id());if(temporary)explicit.put("version",6L);
            var accepted=studio.post(OWNER,msg,Map.of("requestId","register-"+source,"content","请登记选中的实际带看","businessRefs",List.of(explicit)));
            String work=accepted.path("workId").asText();assertFalse(work.isBlank());
            String selectionPath="/agent/studio/v1/works/"+work+"/actual-viewing-selection";var selected=studio.get(OWNER,selectionPath);
            assertEquals(ref.path(),selected.path("path").asText());assertEquals(!temporary,selected.path("sourceVerified").asBoolean());assertFalse(selected.has("occurredAt"));
            assertFalse(event(studio.get(OWNER,ev),work,"ACTUAL_VIEWING_TRIP"));studio.call(OTHER,"GET",selectionPath,null,404);
            var item=new LinkedHashMap<String,Object>();if(temporary){item.put("listingId",listing);item.put("expectedListingVersion",6L);}else item.put("inquiryId",111L);
            item.put("occurredAt",occurred.toString());
            var command=Map.of("requestId",selected.path("requestId").asText(),"items",List.of(item));
            var registered=chttp.post(OWNER,ref.path(),command);String trip=registered.path("tripId").asText();assertFalse(trip.isBlank());
            assertEquals(registered,chttp.post(OWNER,ref.path(),command));
            assertEquals(trip,studio.get(OWNER,selectionPath).path("receiptId").asText());assertTrue(event(studio.get(OWNER,ev),work,"ACTUAL_VIEWING_TRIP"));
            assertEquals(registered.path("tripId"),chttp.get(OWNER,ref.path()+"/"+trip).path("tripId"));
            var fref=new Ref(Mode.FEEDBACK,source,buyer,trip,listing);decision.set(StudioViewingHumanGoalSource.GOAL_FEEDBACK);
            var fb=studio.post(OWNER,msg,Map.of("requestId","feedback-"+source,"content","请确认选中的实看反馈","businessRefs",List.of(Map.of("type",StudioViewingHumanGoalSource.FEEDBACK_TYPE,"id",fref.id(),"version",0))));
            String fw=fb.path("workId").asText(),fpath="/agent/studio/v1/works/"+fw+"/actual-viewing-selection";var fp=studio.get(OWNER,fpath);
            assertEquals(fref.path(),fp.path("path").asText());assertEquals(occurred,Instant.parse(fp.path("occurredAt").asText()));
            assertFalse(event(studio.get(OWNER,ev),fw,"VIEWING_FEEDBACK_REVISION"));
            var body=Map.of("requestId",fp.path("requestId").asText(),"expectedVersion",0,"confirmed",true,"rating",4);
            chttp.call(OWNER,"POST",fref.path(),Map.of("requestId",fp.path("requestId").asText(),"expectedVersion",0,"confirmed",false,"rating",4),400);
            assertFalse(event(studio.get(OWNER,ev),fw,"VIEWING_FEEDBACK_REVISION"));
            var actual=chttp.post(OWNER,fref.path(),body);String revision=actual.path("revisionId").asText();assertFalse(revision.isBlank());
            assertEquals(actual.path("revisionId"),chttp.post(OWNER,fref.path(),body).path("revisionId"));
            assertEquals(revision,studio.get(OWNER,fpath).path("receiptId").asText());assertTrue(event(studio.get(OWNER,ev),fw,"VIEWING_FEEDBACK_REVISION"));
            assertEquals(4,chttp.get(OWNER,fref.path()).at("/values/rating").asInt());
        }
        studio.call(OTHER,"GET",ev,null,404);fx.revoke(OWNER,"customer.viewing.read.own");
        assertTrue(studio.get(OWNER,ev).path("items").isEmpty());
        System.out.println("VIEWING_HUMAN_V3_REAL_HTTP_REGISTRATION_AND_FEEDBACK_BOTH_SOURCES_REAL_LISTING_TIME_AUTH_SAME_KEY_NO_FAKE_COMPLETION_OK");
    }
}
