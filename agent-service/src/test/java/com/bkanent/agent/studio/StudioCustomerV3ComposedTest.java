package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.*;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.*;
import com.bkanent.agent.model.distributed.*;
import com.bkanent.agent.service.*;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.CustomerStudioReferenceRpcService;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.KeyPair;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** 组合入口由真实 Customer SDK 用例调用；模型、异步调度和事件查询为受控边界。 */
public final class StudioCustomerV3ComposedTest {
    public static void verify(CustomerStudioReferenceRpcService rpc,Supplier<AuthzResponse> logins,KeyPair authority,KeyPair agent,
                              Function<Map<String,Object>,JsonNode> actualSdk,String secret)throws Exception{
        var f=new StudioV3IngressFixture();var beans=new DefaultListableBeanFactory();beans.registerSingleton("operation",rpc);
        var customer=new StudioCustomerReferenceAdapter(com.bkanent.common.customer.StudioCustomerRef.DEFAULT_KEY_ID,secret,beans.getBeanProvider(CustomerStudioReferenceRpcService.class));
        var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(customer));
        var source=new StudioProjectMatchGoalSource(f.db,f.json,customer,f.queries);var events=new StudioConversationEvents(f.db,f.json,f.conversations,f.queries,List.of(source));
        var gov=mock(SupervisorGovernanceService.class);when(gov.applyGrayContext(any())).thenAnswer(i->i.getArgument(0));
        f.workspaces.setRunAdmission(mock(SupervisorToolLoopRunner.class),mock(SupervisorSessionOwnershipService.class),gov,mock(AgentExecutionBindingCoordinator.class));
        String owner=logins.get().context().actorId(),cid=(String)f.conversations.create(owner,Map.of("requestId","original")).get("conversationId");
        var accepted=new AtomicReference<SupervisorTaskRequest>();doAnswer(i->{
            SupervisorTaskRequest r=i.getArgument(0);accepted.set(r);return new SupervisorAsyncWorkflowCreateResponse(r.sessionId(),r.requestId(),"a-"+r.requestId(),"ACCEPTED","trace");
        }).when(f.workflows).submitWorkflow(any());
        f.modelDecision.set("{\"intent\":\"NEW_WORK\",\"selection\":null,\"reply\":\"\",\"goalEvidence\":\"BUYER_PROJECT_MATCH\"}");
        var req=Map.<String,Object>of("requestId","match","content","匹配房源，地区编码 440106，预算上限 100 万元","businessRefs",List.of(Map.of("type","BUYER_PROJECT_RELATION","id","100","version",1)));
        final Map<String,Object> receipt;String binding;
        try(var scope=AgentAuthorizationScope.open(entry(logins.get(),authority))){
            receipt=ingress.submit(owner,cid,req,()->{});assertEquals("NEW_WORK",receipt.get("intent"));
            assertEquals(receipt,ingress.submit(owner,cid,req,()->{}));assertEquals(1,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_run",Integer.class));
            binding=(String)customer.resolve(owner,"BUYER_PROJECT_RELATION","100",1L).get("matchBindingRef");assertNotNull(binding);
            assertTrue(f.json.objects(events.read(owner,cid,null,20).get("items")).isEmpty());}
        var request=accepted.get();String run=(String)receipt.get("runId"),session=request.sessionId();
        assertEquals("1",request.context().get("customerId"));assertEquals(binding,f.json.object(f.json.object(request.context().get("customerMatch")).get("projectRelation")).get("bindingRef"));
        // 采用正式匹配构造器及原 signed SDK；只接管传输边界，不自行编造记录或“零条”。
        var transport=mock(SupervisedWorkflowTransport.class);when(transport.customerMatchingConfigured()).thenReturn(true);
        when(transport.exchangeCustomerMatch(anyString(),anyString(),any())).thenAnswer(i->actualSdk.apply(Map.of("taskId",i.getArgument(0),"sessionId",i.getArgument(1),"request",i.getArgument(2))));
        var projection=new CustomerMatchRunProjection(transport,f.orchestration,f.mapper);var s=new ToolLoopState();s.userId=owner;s.sessionId=session;s.runId=run;s.request=request;
        var raw=logins.get();var c=raw.context();var bound=AuthzSignature.sign(new AuthorizationContext(c.actorId(),c.permissionRevision(),c.credentialEpoch(),c.permissionHash(),
            c.allowedOperations(),c.audience(),c.requestId(),run,session,c.policyDigest(),c.requestHash(),c.nonce(),c.issuedAtEpochSecond(),c.expiresAtEpochSecond(),c.runHardDeadlineEpochSecond(),c.businessIdentities(),c.algorithm(),c.keyId(),null),authority.getPrivate());
        JsonNode result;try(var scope=AgentAuthorizationScope.open(entry(new AuthzResponse(raw.snapshot(),bound,raw.freshness()),authority))){
            result=org.springframework.test.util.ReflectionTestUtils.invokeMethod(projection,"execute",s);
        }
        assertNotNull(result);assertTrue(result.path("recordId").asText().startsWith("match-"));var facts=f.json.read(result.toString());
        when(f.queries.findWorkflow(run,owner)).thenReturn(Optional.of(new SupervisorWorkflowView(session,run,"trace","COMPLETED",null,List.of(),List.of(),null,null,null,"",Map.of("customerMatch",facts))));
        try(var scope=AgentAuthorizationScope.open(entry(logins.get(),authority))){
            var body=f.json.objects(events.read(owner,cid,null,20).get("items"));assertEquals(1,body.size());
            var single=f.json.objects(body.get(0).get("objectOutcomes")).get(0);assertEquals("CUSTOMER_MATCH_RECORD",f.json.object(single.get("receiptRef")).get("type"));
            assertEquals(result.path("recordId").asText(),f.json.object(single.get("receiptRef")).get("id"));assertFalse(f.json.write(body).contains(binding));}
        System.out.println("STUDIO_V3_EXACT_PROJECT_CUSTOMER_SDK_RESULT_OK");
    }
    static AgentAuthorizationScope.Entry entry(AuthzResponse r,KeyPair a)throws Exception{
        var c=r.context();var s=AuthorizationSession.fromEntry(r,c.audience(),new AuthorizationSession.ResponseCorrelation(c.requestId(),c.requestHash(),c.nonce()),
            new AuthorizationCache(4,1024*1024,Duration.ofMinutes(1),2),Map.of(c.keyId(),a.getPublic()),Clock.systemUTC());
        var constructor=AgentAuthorizationScope.Entry.class.getDeclaredConstructor(AuthzResponse.class,RequestBinding.class,AuthorizationSession.class);
        constructor.setAccessible(true);return constructor.newInstance(r,null,s);
    }
}
