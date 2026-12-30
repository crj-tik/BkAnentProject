package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StudioConversationIngressHttpTest {
    static final String BASE="/agent/studio/v3/conversations";
    StudioV3IngressFixture f;MockMvc mvc;String cid;
    @BeforeEach void start() throws Exception{
        f=new StudioV3IngressFixture();
        mvc=MockMvcBuilders.standaloneSetup(new StudioConversationController(f.identity,f.conversations),new StudioConversationCommandController(f.identity,f.ingress)).setControllerAdvice(new StudioExceptionHandler()).build();
        cid=payload(mvc.perform(post(BASE).contentType("application/json").content("{\"requestId\":\"create\"}"))).path("conversationId").asText();
    }
    ResultActions send(String c,Map<String,Object> body)throws Exception{return mvc.perform(post(BASE+"/"+c+"/messages").contentType("application/json").content(f.mapper.writeValueAsBytes(body)));}
    JsonNode payload(ResultActions r)throws Exception{return f.mapper.readTree(r.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");}
    Map<String,Object> req(String id,String text){return Map.of("requestId",id,"content",text);}
    int count(String table){return f.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    @Test void ordinaryChatAndAmbiguityHaveNoBusinessSideEffectsAndCanRecoverExactReceipt()throws Exception{
        var a=payload(send(cid,req("c","解释一下挂牌")));assertThat(a.path("workId").isNull()).isTrue();
        assertThat(payload(mvc.perform(get(BASE+"/"+cid+"/receipts/c")))).isEqualTo(a);
        assertThat(payload(send(cid,req("c","解释一下挂牌")))).isEqualTo(a);
        send(cid,req("c","不同指令")).andExpect(status().isConflict());
        f.choose("CONTINUE_WORK","W9");var b=payload(send(cid,req("amb","继续刚才的")));assertThat(b.path("intent").asText()).isEqualTo("CLARIFY");
        assertThat(count("studio_v3_message")).isEqualTo(4);assertThat(count("studio_work")).isZero();verify(f.workflows,never()).submitWorkflow(any());
    }
    @Test void independentGoalsCreateTwoRealWorksAndRunsAndExposeOriginalMessages()throws Exception{
        f.choose("NEW_WORK",null);var a=payload(send(cid,req("a","找房")));var b=payload(send(cid,req("b","发起访谈")));
        assertThat(a.path("workId")).isNotEqualTo(b.path("workId"));assertThat(a.path("runId")).isNotEqualTo(b.path("runId"));
        var conv=payload(mvc.perform(get(BASE+"/"+cid)));assertThat(conv.at("/latestWork/workId")).isEqualTo(b.get("workId"));
        assertThat(payload(mvc.perform(get(BASE+"/"+cid+"/messages"))).at("/items/0/messageId")).isEqualTo(a.path("messageId"));
        assertThat(payload(send(cid,req("a","找房")))).isEqualTo(a);
        var requests=org.mockito.ArgumentCaptor.forClass(SupervisorTaskRequest.class);
        verify(f.workflows,times(2)).submitWorkflow(requests.capture());assertThat(requests.getAllValues()).allSatisfy(r->assertThat(r.matterIntent().action()).isEqualTo(com.bkanent.common.memory.MemoryMatterIntent.Action.START));
        assertThat(requests.getAllValues().get(0).sessionId()).isNotEqualTo(requests.getAllValues().get(1).sessionId());
        assertThat(count("studio_work")).isEqualTo(2);assertThat(count("studio_run")).isEqualTo(2);assertThat(f.issued.get()).isEqualTo(2);
        f.choose("NEW_RUN","W1");send(cid,Map.of("requestId","c","content","继续访谈","targetWorkId",b.path("workId").asText())).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RUN_ACTIVE"));
        assertThat(count("studio_run")).isEqualTo(2);
    }
    @Test void failedModelOrReadRevocationAtCommitCannotWriteAndSameRequestCanRetry()throws Exception{
        f.modelDecision.set("not JSON");send(cid,req("r","你好")).andExpect(status().isServiceUnavailable());
        assertThat(count("studio_v3_message")).isZero();f.choose("CHAT",null);
        doNothing().doThrow(new StudioException(org.springframework.http.HttpStatus.FORBIDDEN,"FORBIDDEN","已撤权")).when(f.identity).require("agent.chat.use");
        send(cid,req("r","你好")).andExpect(status().isForbidden());assertThat(count("studio_v3_message")).isZero();
        doNothing().when(f.identity).require("agent.chat.use");assertThat(payload(send(cid,req("r","你好"))).path("intent").asText()).isEqualTo("CHAT");
    }
    @Test void forgedIdentityUnresolvedRefAndOtherConversationAreRefusedBeforeModel()throws Exception{
        send(cid,Map.of("requestId","r","content","你好","intent","NEW_WORK")).andExpect(status().isBadRequest());
        send(cid,Map.of("requestId","r1","content","引用草稿","businessRefs",List.of(Map.of("type","LISTING","id","1","version",1)))).andExpect(status().isServiceUnavailable());
        var other=payload(mvc.perform(post(BASE).contentType("application/json").content("{\"requestId\":\"private\"}"))).path("conversationId").asText();
        f.choose("NEW_WORK",null);var original=payload(send(other,req("personal","个人私密目标")));clearInvocations(f.model);
        send(cid,Map.of("requestId","r2","content","继续","targetWorkId",original.path("workId").asText())).andExpect(status().isNotFound());
        when(f.identity.owner()).thenReturn("isolated-b");send(cid,req("x","跨用户")).andExpect(status().isNotFound());
        verify(f.model,never()).call(anyList(),anyList());
    }
    @Test void onlyCurrentWaitingRunCanReceiveSupplementAndUnknownStateNeverStartsAgain()throws Exception{
        f.choose("NEW_WORK",null);var a=payload(send(cid,req("begin","查找匹配房源")));String work=a.path("workId").asText(),run=a.path("runId").asText();
        var workRow=f.db.work("isolated-a",work,false);String session=String.valueOf(workRow.get("session_id"));
        f.choose("NEW_RUN","W1");when(f.workflows.queryStatus(anyString(),anyString())).thenReturn(null);
        send(cid,Map.of("requestId","unknown","content","再找一次","targetWorkId",work)).andExpect(status().isServiceUnavailable());
        f.choose("WAIT_INPUT","W1");
        var wait=new SupervisorWorkflowView(session,run,"trace","WAITING_USER_INPUT",null,List.of(),List.of(),null,null,null,null);
        when(f.queries.findWorkflow(run,"isolated-a")).thenReturn(Optional.of(wait));
        when(f.orchestration.originalRequest(run)).thenReturn(new SupervisorTaskRequest(session,"isolated-a",run,"trace","原目标",Map.of("contextRevision",1,"workId",work),"studio",true));
        var b=payload(send(cid,Map.of("requestId","answer","content","预算三百万","targetWorkId",work)));
        assertThat(b.path("intent").asText()).isEqualTo("WAIT_INPUT");assertThat(b.path("workId").asText()).isEqualTo(work);assertThat(b.path("runId").asText()).isEqualTo(run);
        verify(f.workflows).submitWorkflow(argThat(r->run.equals(r.continueRunId())&&session.equals(r.sessionId())));
    }
    @Test void admissionDrainKeepsReplayAndOriginalWaitButStartsNoNewWorkOrRun()throws Exception{
        var deployment=new org.springframework.mock.env.MockEnvironment();f.ingress.setEnvironment(deployment);
        f.choose("NEW_WORK",null);var first=payload(send(cid,req("opening","找房")));
        String wid=first.path("workId").asText(),rid=first.path("runId").asText(),session=(String)f.db.work("isolated-a",wid,false).get("session_id");
        deployment.setProperty(StudioConversationIngress.ACCEPT_NEW_RUNS,"false");
        assertThat(payload(send(cid,req("opening","找房")))).isEqualTo(first);
        assertThat(payload(mvc.perform(get(BASE+"/"+cid+"/receipts/opening")))).isEqualTo(first);
        for(String intent:List.of("NEW_WORK","NEW_RUN","CONTINUE_WORK")){
            boolean create="NEW_WORK".equals(intent);f.choose(intent,create?null:"W1");
            var input=new LinkedHashMap<>(req("stopped-"+intent,"做新的工作"));if(!create)input.put("targetWorkId",wid);
            send(cid,input).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("V3_ADMISSION_PAUSED"));
        }
        assertThat(count("studio_work")).isOne();assertThat(count("studio_run")).isOne();assertThat(f.issued.get()).isOne();
        f.choose("WAIT_INPUT","W1");
        when(f.queries.findWorkflow(rid,"isolated-a")).thenReturn(Optional.of(new SupervisorWorkflowView(session,rid,"trace","WAITING_USER_INPUT",null,List.of(),List.of(),null,null,null,null)));
        when(f.orchestration.originalRequest(rid)).thenReturn(new SupervisorTaskRequest(session,"isolated-a",rid,"trace","原目标",Map.of("contextRevision",1,"workId",wid),"studio",true));
        var reply=payload(send(cid,Map.of("requestId","wait","content","预算三百万","targetWorkId",wid)));
        assertThat(reply.path("runId").asText()).isEqualTo(rid);assertThat(reply.path("workId").asText()).isEqualTo(wid);
        verify(f.workflows).submitWorkflow(argThat(v->rid.equals(v.continueRunId())));
        f.choose("CHAT",null);assertThat(payload(send(cid,req("info","解释一下"))).path("workId").isNull()).isTrue();
        f.choose("NEW_WORK",null);deployment.setProperty(StudioConversationIngress.ACCEPT_NEW_RUNS,"invalid");
        send(cid,req("stopped-NEW_WORK","做新的工作")).andExpect(status().isServiceUnavailable());
        deployment.setProperty(StudioConversationIngress.ACCEPT_NEW_RUNS,"true");
        var after=payload(send(cid,req("stopped-NEW_WORK","做新的工作")));assertThat(after.path("runId").asText()).isNotEqualTo(rid);
        assertThat(payload(send(cid,req("stopped-NEW_WORK","做新的工作")))).isEqualTo(after);
    }
    @Test void turningOffAdmissionWhileIntentIsInFlightDoesNotDispatchANewRun()throws Exception{
        var deployment=new org.springframework.mock.env.MockEnvironment();f.ingress.setEnvironment(deployment);
        f.choose("NEW_WORK",null);
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);
        when(f.model.call(anyList(),anyList())).thenAnswer(call->{started.countDown();
            if(!release.await(8,TimeUnit.SECONDS))throw new IllegalStateException("未收到测试放行");return new AssistantMessage(f.modelDecision.get());});
        var pool=Executors.newSingleThreadExecutor();
        try{
            var result=pool.submit(()->send(cid,req("in-flight","找房")));
            assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();deployment.setProperty(StudioConversationIngress.ACCEPT_NEW_RUNS,"false");release.countDown();
            result.get(8,TimeUnit.SECONDS).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("V3_ADMISSION_PAUSED"));
            assertThat(count("studio_work")).isZero();assertThat(count("studio_run")).isZero();verify(f.workflows,never()).submitWorkflow(any());
        }finally{release.countDown();pool.shutdownNow();}
    }
    @Test void noCredentialInIntentPromptAndSelectedWorkIsNotForked()throws Exception{
        f.choose("CHAT",null);payload(send(cid,req("s","Bearer nopriv.example 请解释")));
        var messages=org.mockito.ArgumentCaptor.<List<Message>>captor();verify(f.model).call(messages.capture(),anyList());
        assertThat(messages.getValue().get(1).getText()).doesNotContain("nopriv.example");
        f.choose("NEW_WORK",null);var a=payload(send(cid,req("new","找房")));
        assertThat(payload(send(cid,Map.of("requestId","other","content","可能是新目标","targetWorkId",a.path("workId").asText()))).path("intent").asText()).isEqualTo("CLARIFY");
        assertThat(count("studio_work")).isOne();
    }
    @Test void selectedAnchorIsSessionScopedUnambiguousAndReauthorizedWithoutSendingIdsToModel() throws Exception{
        var allowed=new java.util.concurrent.atomic.AtomicBoolean(true);var consent=new java.util.concurrent.atomic.AtomicInteger();
        var adapter=new StudioConversationIngress.RefAdapter(){
            public boolean accepts(String type){return "LISTING".equals(type);}
            public Map<String,Object> resolve(String owner,String type,String id,Long version){consent.incrementAndGet();if(!allowed.get())throw StudioException.missing();
                return Map.of("type","listing","id",id,"label","样例房源"+id,"sourceRevision",String.valueOf(version));}
        };
        var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(adapter));
        mvc=MockMvcBuilders.standaloneSetup(new StudioConversationCommandController(f.identity,ingress)).setControllerAdvice(new StudioExceptionHandler()).build();
        f.choose("CHAT",null);payload(send(cid,Map.of("requestId","selection1","content","我选择这套","businessRefs",List.of(Map.of("type","LISTING","id","14","version",7)))));
        var act="{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"reference\":\"刚才那套\"}";f.modelDecision.set(act);
        var other=(String)f.conversations.create("isolated-a",Map.of("requestId","other")).get("conversationId");
        assertThat(payload(send(other,req("none","给刚才那套写文案"))).path("intent").asText()).isEqualTo("CLARIFY");
        var valid=payload(send(cid,req("apply","给刚才那套写文案")));assertThat(valid.path("workId").isNull()).isFalse();
        assertThat(f.db.work("isolated-a",valid.get("workId").asText(),false).get("context_json").toString()).contains("\"id\":\"14\"").doesNotContain("selection1");
        allowed.set(false);send(cid,req("revoked","给刚才那套写文案")).andExpect(status().isNotFound());assertThat(count("studio_work")).isOne();
        allowed.set(true);f.choose("CHAT",null);payload(send(cid,Map.of("requestId","selection2","content","另一套","businessRefs",List.of(Map.of("type","LISTING","id","27","version",1)))));
        f.modelDecision.set(act);assertThat(payload(send(cid,req("ambiguous","预约刚才那套"))).get("intent").asText()).isEqualTo("CLARIFY");
        var cap=org.mockito.ArgumentCaptor.<List<Message>>captor();verify(f.model,atLeast(1)).call(cap.capture(),anyList());
        assertThat(cap.getAllValues()).allSatisfy(v->assertThat(v.get(1).getText()).doesNotContain("样例房源14","selection1"));
    }
    @Test void versionedControllerPreservesEachOriginalAuthorizationStatusWithoutReturningObjectDetail()throws Exception{
        var controller=new StudioConversationCommandController(f.identity,f.ingress);
        var http=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new StudioV3AuthorizationAdvice(),new StudioExceptionHandler()).build();
        for(var code:com.bkanent.common.authz.AuthzErrorCode.values()){
            org.mockito.Mockito.doThrow(new com.bkanent.common.authz.AuthzException(code)).when(f.identity).requireVersionedEntry();
            http.perform(get(BASE+"/"+cid+"/receipts/nonexistent")).andExpect(status().is(code.httpStatus()))
                .andExpect(jsonPath("$.code").value(code.name())).andExpect(jsonPath("$.data").doesNotExist());
        }
        assertThat(count("studio_work")).isZero();
    }
    @Test void onlyCurrentConversationOriginalMarketingArtifactMayBeSelectedEvenForChat()throws Exception{
        var original=new StudioConversationIngress.RefAdapter(){
            public boolean accepts(String t){return "MARKETING_GENERATED_ARTIFACT".equals(t);}
            public Map<String,Object> resolve(String owner,String t,String id,Long v){return Map.of("type","marketingGeneratedArtifact","id",id,"conversationId",cid,
                "sourceRevision","artifact:1","sourceSystem","agent-marketing-generated","label","原生成文案","sourceSession","private-source-session");}
        };
        var in=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(original));
        mvc=MockMvcBuilders.standaloneSetup(new StudioConversationCommandController(f.identity,in)).setControllerAdvice(new StudioExceptionHandler()).build();
        var other=(String)f.conversations.create("isolated-a",Map.of("requestId","other")).get("conversationId");
        var req=Map.<String,Object>of("requestId","choose-artifact","content","选择此文案","businessRefs",List.of(Map.of("type","MARKETING_GENERATED_ARTIFACT","id","series1","version",1)));
        send(other,req).andExpect(status().isNotFound());assertThat(count("studio_work")).isZero();
        assertThat(payload(send(cid,req)).path("intent").asText()).isEqualTo("CHAT");
    }
    @Test void pureCopyRequiresExactSourceAndAnInstalledIndependentRoleCapability()throws Exception{
        var listing=new StudioConversationIngress.RefAdapter(){
            public boolean accepts(String t){return "LISTING".equals(t);}
            public Map<String,Object> resolve(String owner,String type,String id,Long version){return Map.of("type","managedListing","id",id,
                    "sourceSystem","listing-management","sourceRevision","row:"+version,"managedStatus","ON_SALE","label","本人房源");}
        };
        var in=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(listing));
        mvc=MockMvcBuilders.standaloneSetup(new StudioConversationCommandController(f.identity,in)).setControllerAdvice(new StudioExceptionHandler()).build();
        f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"reply\":\"\",\"selection\":null,\"goalEvidence\":\"MARKETING_DRAFT_GENERATE\"}");
        var plain=Map.<String,Object>of("requestId","unspecified-source","content","为选中的房源生成小红书营销文案","businessRefs",List.of());
        assertThat(payload(send(cid,plain)).path("intent").asText()).isEqualTo("CLARIFY");
        var specified=Map.<String,Object>of("requestId","closed-capability","content","为选中的房源生成小红书营销文案",
            "businessRefs",List.of(Map.of("type","LISTING","id","73","version",2)));
        send(cid,specified).andExpect(status().isServiceUnavailable());assertThat(count("studio_work")).isZero();
    }
    @Test void marketingGenerationCannotBecomeGenericWriteOrTruncateSelectedVersions()throws Exception{
        var listing=new StudioConversationIngress.RefAdapter(){
            public boolean accepts(String t){return "LISTING".equals(t);}
            public Map<String,Object> resolve(String owner,String type,String id,Long v){return Map.of("type","managedListing","id",id,"sourceSystem","listing-management",
                    "sourceRevision","row:"+v,"managedStatus","ON_SALE","label","在售房源");}
        };
        var in=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(listing));
        mvc=MockMvcBuilders.standaloneSetup(new StudioConversationCommandController(f.identity,in)).setControllerAdvice(new StudioExceptionHandler()).build();
        f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"reply\":\"\",\"selection\":null,\"goalEvidence\":\"MARKETING_DRAFT_SAVE\"}");
        for(Object version:List.of(1.5,0.1,"1")){
            send(cid,Map.of("requestId","invalid-version","content","为选中的房源生成并保存营销草稿","businessRefs",List.of(Map.of("type","LISTING","id","34","version",version))))
                    .andExpect(status().isBadRequest());
        }
        var result=payload(send(cid,Map.of("requestId","clarify-generation","content","为选中的房源生成并保存营销草稿","businessRefs",List.of(Map.of("type","LISTING","id","34","version",1)))));
        assertThat(result.path("intent").asText()).isEqualTo("CLARIFY");assertThat(count("studio_work")).isZero();verify(f.workflows,never()).submitWorkflow(any());
    }
    @Test void originalMarketingWriteWithoutSelectedOriginalNeverFallsBackToGenericTools()throws Exception{
        f.choose("NEW_WORK",null);
        for(String text:List.of("将选中的原营销工作稿送审","为选中的原营销工作稿申请发布","为选中的房源生成并保存营销草稿")){
            var receipt=payload(send(cid,req("mkt-"+Integer.toUnsignedString(text.hashCode()),text)));
            assertThat(receipt.get("intent").asText()).isEqualTo("CLARIFY");
        }
        assertThat(count("studio_work")).isZero();verify(f.workflows,never()).submitWorkflow(any());
    }
    @Test void stalledModelDoesNotBlockDifferentGoalAndSameKeyIsNotExecutedTwice()throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        when(f.model.call(anyList(),anyList())).thenAnswer(i->{List<Message> msgs=i.getArgument(0);String input=msgs.get(1).getText();if(input.contains("请等待")){entered.countDown();if(!release.await(8,TimeUnit.SECONDS))throw new IllegalStateException();}return new AssistantMessage(f.modelDecision.get());});
        var pool=Executors.newSingleThreadExecutor();try{
            var waiting=pool.submit(()->payload(send(cid,req("slow","请等待"))));assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            send(cid,req("slow","请等待")).andExpect(status().isConflict());var quick=payload(send(cid,req("fast","快速问答")));assertThat(quick.path("requestId").asText()).isEqualTo("fast");
            release.countDown();assertThat(waiting.get(8,TimeUnit.SECONDS).path("requestId").asText()).isEqualTo("slow");
            assertThat(count("studio_v3_message")).isEqualTo(4);
        }finally{release.countDown();pool.shutdownNow();}
    }
}
