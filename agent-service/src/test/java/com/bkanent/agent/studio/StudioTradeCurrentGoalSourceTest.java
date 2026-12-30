package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.LocalDraftBoundAuthorization;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.listing.StudioTradeCurrentRef.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** V3 原工作目标、同请求账和事件真源消费；真实 Listing 的原当前态另有独立 H2 原服务验收。 */
class StudioTradeCurrentGoalSourceTest {
    StudioV3IngressFixture f;StudioTradeCurrentGoalSource source;StudioConversationEvents events;ListingBusinessSourceRpcService rpc;
    KeyPair authority;
    final String actor="42",signing=UUID.randomUUID().toString(),submission=UUID.randomUUID().toString();
    final String phrase="请核对选中的签约和过户状态",secret="synthetic-trade-source-signing-0123456789",keyId="studio-trade-fixture-agent";
    final byte[] key=secret.getBytes(StandardCharsets.UTF_8);
    final Map<String,Long> ids=Map.of("BROKER",41L,"COMPANY",101L);
    final List<String> ops=List.of(SIGNING_OWN,TRANSFER_OWN);
    final Map<String,Fact> original=new HashMap<>();
    boolean corrupt=false;
    String cid;
    @BeforeEach void setup()throws Exception{
        f=new StudioV3IngressFixture();authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        rpc=mock(ListingBusinessSourceRpcService.class);
        var properties=new AgentRagConsumerProperties();properties.setKeyId(keyId);properties.setSigningSecret(secret);
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("listing",rpc);
        source=new StudioTradeCurrentGoalSource(f.db,f.json,properties,beans.getBeanProvider(ListingBusinessSourceRpcService.class));
        events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(source));
        cid=(String)f.conversations.create(actor,Map.of("requestId","c")).get("conversationId");
        var s=new Ref(SIGNING,11,signing,null);var t=new Ref(TRANSFER,11,signing,submission);
        original.put(s.id(),new Fact(s,2,2,"APPROVED",OriginalView.SIGNING_CURRENT));
        original.put(t.id(),new Fact(t,1,2,"SUBMITTED",OriginalView.TRANSFER_OWN_CURRENT));
        when(rpc.readStudioTradeCurrent(any(),any(),any())).thenAnswer(i->{
            Request q=i.getArgument(0);RagAuthEnvelope p=i.getArgument(1);AuthzResponse auth=i.getArgument(2);
            var c=auth.context();AuthzSignature.verifyResponse(auth,AGENT,c.requestId(),c.requestHash(),c.nonce(),
                Map.of(LocalDraftBoundAuthorization.AUTH_KEY_ID,authority.getPublic()),Instant.now());
            assertEquals(actor,c.actorId());assertEquals(AuthzCanonicalHash.signedResponseHash(auth),q.authHash());
            RagRequestSigner.verify(p,q.digest(),LISTING,RagOperation.READ,q.requestId(),null,new RagSigningKey(keyId,AGENT,null,Set.of(RagOperation.READ),key),Instant.now());
            var fact=original.get(q.ref().id());
            if(fact==null)throw new RagException(RagErrorCode.FORBIDDEN);
            if(q.expectedVersion()!=fact.sourceVersion())throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
            long n=Instant.now().getEpochSecond();
            return new Reply(fact,RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,AGENT,LISTING,RagOperation.READ,q.requestId(),
                corrupt?"d".repeat(64):responseDigest(q,fact),RagActorMode.USER,actor,n,p.expiresAtEpochSecond(),null,null),key));
        });
    }
    AutoCloseable authority(List<String> permissions,String run,String session)throws Exception{
        var signed=new LocalDraftBoundAuthorization(authority,actor,session,permissions,ids);
        return signed.open(run,UUID.randomUUID().toString(),"a".repeat(64));
    }
    List<Map<String,Object>> select(){return List.of(Map.of("type",SIGNING,"id","11:"+signing,"version",2),
        Map.of("type",TRANSFER,"id","11:"+signing+":"+submission,"version",1));}
    List<Map<String,Object>> resolve(List<Map<String,Object>> refs){
        return refs.stream().map(r->source.resolve(actor,(String)r.get("type"),(String)r.get("id"),f.json.number(r.get("version")))).toList();
    }
    ToolLoopState state(Map<String,Object> receipt){
        var s=new ToolLoopState();s.userId=actor;s.runId=(String)receipt.get("runId");s.sessionId=(String)f.db.work(actor,(String)receipt.get("workId"),false).get("session_id");
        s.request=new SupervisorTaskRequest(s.sessionId,actor,s.runId,"trace",phrase,Map.of("workId",receipt.get("workId")),"studio",false);return s;
    }
    @Test void mixedExactCurrentGoalEmitsOnlyBothSignedFactsAndHidesChangedOrRevoked()throws Exception{
        f.choose("NEW_WORK",null);var body=Map.<String,Object>of("requestId","same","content",phrase);
        var receipt=f.ingress.submit(actor,cid,body,()->{});
        var state=state(receipt);
        try(var scope=authority(ops,state.runId,state.sessionId)){
            var refs=select();var resolved=resolve(refs);
            assertTrue(StudioTradeCurrentGoalSource.eligible(StudioTradeCurrentGoalSource.BATCH_GOAL,phrase,refs,resolved));
            assertFalse(source.admitted(state));f.db.transaction(()->{source.register(actor,cid,"same",receipt,StudioTradeCurrentGoalSource.BATCH_GOAL,resolved);return null;});
            assertTrue(source.admitted(state));assertTrue(source.actualCompletion(state).contains("2 份"));
            var event=f.json.objects(events.read(actor,cid,null,20).get("items")).get(0);
            assertEquals("SUCCEEDED",event.get("status"));var results=f.json.objects(event.get("objectOutcomes"));assertEquals(2,results.size());
            assertEquals(Set.of("SIGNING_STATUS_READ","TRANSFER_STATUS_READ"),new HashSet<>(results.stream().map(r->(String)f.json.object(r.get("receiptRef")).get("type")).toList()));
            assertFalse(f.json.write(event).contains("contentDigest"));
            assertEquals(event.get("eventId"),f.json.objects(events.read(actor,cid,null,20).get("items")).get(0).get("eventId"));
            assertEquals(receipt,f.ingress.receipt(actor,cid,"same"));
            assertEquals(1,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_command WHERE kind='TRADE_V3_CURRENT_READ'",Integer.class));
            Fact prior=original.get("11:"+signing+":"+submission);
            original.put(prior.ref().id(),new Fact(prior.ref(),1,2,"RETURNED",prior.originalView()));
            assertTrue(f.json.objects(events.read(actor,cid,null,20).get("items")).isEmpty(),"same version status changed");
            assertNull(source.actualCompletion(state));original.put(prior.ref().id(),prior);
        }
        try(var scope=authority(List.of(SIGNING_OWN),state.runId,state.sessionId)){
            assertTrue(f.json.objects(events.read(actor,cid,null,20).get("items")).isEmpty(),"revoked original transfer authority stops old event");
            assertNull(source.actualCompletion(state));
        }
    }
    @Test void realMessagesIngressUsesSameSelectedCurrentFactsAndNeverInterpretsAWritingCommandAsRead()throws Exception{
        var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(source));
        ingress.bindTradeCurrent(source);when(f.identity.owner()).thenReturn(actor);
        // 本测试只控制调度入口；真实执行绑定和原交易服务另由原生组合联验。
        var governance=mock(com.bkanent.agent.service.SupervisorGovernanceService.class);
        when(governance.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
        f.workspaces.setRunAdmission(mock(com.bkanent.agent.orchestration.SupervisorToolLoopRunner.class),
            mock(com.bkanent.agent.service.SupervisorSessionOwnershipService.class),governance,
            mock(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.class));
        var http=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new StudioConversationCommandController(f.identity,ingress))
            .setControllerAdvice(new StudioExceptionHandler()).build();
        var decision=new LinkedHashMap<String,Object>();decision.put("intent","NEW_WORK");decision.put("selection",null);decision.put("reply","");decision.put("goalEvidence",StudioTradeCurrentGoalSource.BATCH_GOAL);f.modelDecision.set(f.mapper.writeValueAsString(decision));
        try(var scope=authority(ops,"scoped-original","original-session")){
            var refs=select();String uri="/agent/studio/v3/conversations/"+cid+"/messages";
            var ok=Map.of("requestId","exact-trade","content",phrase,"businessRefs",refs);
            var req=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(uri).contentType("application/json").content(f.json.write(ok));
            var accepted=http.perform(req).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            var receipt=f.json.object(f.json.read(accepted).get("data"));assertEquals("NEW_WORK",receipt.get("intent"));assertTrue(source.admitted(state(receipt)));
            assertEquals(2,f.json.objects(f.json.objects(events.read(actor,cid,null,20).get("items")).get(0).get("objectOutcomes")).size());
            http.perform(req).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
            var denied=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(uri).contentType("application/json").content(f.json.write(Map.of("requestId","not-a-read","content","帮我办理过户，不要只查询状态","businessRefs",refs)));
            var response=http.perform(denied).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertEquals("CLARIFY",f.json.object(f.json.read(response).get("data")).get("intent"));assertEquals(1,f.issued.get());
        }
    }
    @Test void sourceProofExactVersionAndExplicitTargetCannotBeSubstitutedByText()throws Exception{
        try(var scope=authority(ops,"run-a","session-a")){
            var refs=select();var resolved=resolve(refs);
            assertFalse(StudioTradeCurrentGoalSource.eligible(StudioTradeCurrentGoalSource.SIGNING_GOAL,"请核对这份签约单的状态",refs,resolved));
            assertFalse(StudioTradeCurrentGoalSource.eligible(StudioTradeCurrentGoalSource.BATCH_GOAL,"不要核对选中的签约和过户状态",refs,resolved));
            assertFalse(StudioTradeCurrentGoalSource.eligible(StudioTradeCurrentGoalSource.BATCH_GOAL,"请提交签约并办理过户",refs,resolved));
            assertEquals(409,assertThrows(StudioException.class,()->source.resolve(actor,SIGNING,"11:"+signing,1L)).status().value());
            assertEquals(400,assertThrows(StudioException.class,()->source.resolve(actor,TRANSFER,"11:"+signing+":"+NO_SUBMISSION,1L)).status().value());
            assertEquals(400,assertThrows(StudioException.class,()->source.resolve(actor,SIGNING,"11:"+signing,null)).status().value());
            corrupt=true;assertThrows(StudioException.class,()->source.resolve(actor,SIGNING,"11:"+signing,2L));
        }
    }
}
