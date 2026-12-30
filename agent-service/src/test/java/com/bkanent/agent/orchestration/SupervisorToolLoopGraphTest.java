package com.bkanent.agent.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.bkanent.agent.graph.official.*;
import com.bkanent.agent.mcp.AgentMcpClient;
import com.bkanent.agent.mcp.model.AgentMcpCallResult;
import com.bkanent.agent.mcp.model.AgentMcpToolDescriptor;
import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.service.A2aExecutionService;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.authorization.AgentAuthorizationConsumer;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.agent.security.AgentRagCredentialLeaseStore;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.agent.SkillSelection;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.skill.SkillDefinition;
import com.bkanent.common.skill.core.SkillRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

public class SupervisorToolLoopGraphTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final SupervisorCapabilityCatalog catalog = mock(SupervisorCapabilityCatalog.class);
    private final SupervisorModelTurn model = mock(SupervisorModelTurn.class);
    private final SkillRegistry skills = mock(SkillRegistry.class);
    private final SupervisorOrchestrationProperties properties = new SupervisorOrchestrationProperties();
    private final AtomicInteger effects = new AtomicInteger();
    private com.bkanent.agent.memory.SupervisorMemoryLifecycle memory;
    private OrchestrationStore store;
    private SupervisorToolLoopGraph factory;
    private SupervisorToolLoopRunner runner;
    private CompiledGraph graph;
    private final ApprovalResumeClaimStore claims = mock(ApprovalResumeClaimStore.class);
    private final SessionStreamService events = mock(SessionStreamService.class);
    private record PairComposition(com.bkanent.common.rpc.CustomerRecommendationSourceRpcService customers,
            java.util.function.Supplier<AuthzResponse> signed,java.security.KeyPair authority,java.security.KeyPair caller,Runnable prepareLatest){}
    private PairComposition pairComposition;
    private AutoCloseable pairProbe;


    @BeforeEach
    void setup() throws Exception {
        store = OrchestrationStoreTest.database(mapper);
        memory = successfulMemory();
        factory = newFactory(events);
        graph = factory.create(new MemorySaver());
        runner = new SupervisorToolLoopRunner(factory, graph, store, properties, claims);
        when(claims.claim(any(), anyString(), anyString())).thenAnswer(invocation -> {
            com.bkanent.common.agent.ApprovalCallbackRequest callback = invocation.getArgument(0);
            var pending = state(callback.taskId()).pendingApproval;
            assertThat(pending).isNotNull();
            assertThat(callback.approvalId()).isEqualTo(pending.approvalId());
            assertThat(callback.sessionId()).isEqualTo(pending.sessionId());
            assertThat(callback.approvalVersion()).isEqualTo(pending.subjectVersion());
            assertThat((String) invocation.getArgument(1)).isEqualTo(pending.subjectId());
            assertThat((String) invocation.getArgument(2)).isEqualTo(expectedDecisionHash(callback, pending.subjectId()));
            return ApprovalResumeClaimStore.ClaimResult.claimed();
        });
        when(skills.findOperationalSkills("supervisor")).thenReturn(List.of());
        when(skills.findSupervisorSkills()).thenReturn(List.of());
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:search", capability("search")));
    }
    @AfterEach void cleanup() throws Exception { if(pairProbe!=null)pairProbe.close();factory.close(); runner.close(); }

    private com.bkanent.agent.memory.SupervisorMemoryLifecycle successfulMemory() {
        var lifecycle = mock(com.bkanent.agent.memory.SupervisorMemoryLifecycle.class);
        doAnswer(invocation -> {
            ToolLoopState state = invocation.getArgument(0);
            state.memoryMode = "V2";
            state.memoryDeliveryAccepted = true;
            state.memoryStatus = "LOADED";
            return null;
        }).when(lifecycle).prepare(any());
        when(lifecycle.applies(any())).thenReturn(true);
        when(lifecycle.beforeModel(any(), anyString())).thenAnswer(invocation -> {
            ToolLoopState state = invocation.getArgument(0);
            return state.messages.stream().map(StoredModelMessage::message).toList();
        });
        return lifecycle;
    }

    private SupervisorToolLoopGraph newFactory(SessionStreamService stream) {
        return newFactory(stream, catalog);
    }

    private SupervisorToolLoopGraph newFactory(SessionStreamService stream, SupervisorCapabilityCatalog bindings) {
        var result = new SupervisorToolLoopGraph(bindings, model, skills, store, mapper, properties,
                stream, new OfficialSupervisorGraphSchema(), mock(DatabaseCheckpointSaverFactory.class));
        result.setMemory(memory);
        return result;
    }

    @Test
    void fixedMatchingUsesOriginalApprovalCallLedgerAndSingleDeterministicRunStatus() throws Exception {
        var transport = mock(com.bkanent.agent.client.SupervisedWorkflowTransport.class);
        factory.setCustomerMatch(new CustomerMatchRunProjection(transport,store,mapper));
        when(transport.customerMatchingConfigured()).thenReturn(true);
        // 受控已核授权/传输；实际 Graph、H2 调用账、原审批和查询适配器参与。
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var session = mock(AuthorizationSession.class);
        var authContext = mock(AuthorizationContext.class);
        when(entry.session()).thenReturn(session);
        when(session.context()).thenReturn(authContext);
        when(authContext.allowedOperations()).thenReturn(List.of("customer.match.own"));
        var credentials = mock(AgentRagCredentialLeaseStore.class);
        when(credentials.openLease(anyString(),anyString())).thenAnswer(inv -> AgentAuthorizationScope.open(entry));
        factory.setRagCredentials(credentials); runner.setRagCredentials(credentials);
        when(transport.exchangeCustomerMatch(anyString(),anyString(),any())).thenAnswer(inv -> {
            com.fasterxml.jackson.databind.JsonNode req = inv.getArgument(2);
            String run = req.path("workflowId").asText();
            String scenario = store.originalRequest(run).userMessage();
            var result = mapper.createObjectNode().put("schemaVersion","1.0").put("kind","RESULT")
                    .put("messageId","controlled-reply-"+run).put("workflowId",run)
                    .put("inReplyTo",req.path("messageId").asText()).put("sourceAgent","customer-agent")
                    .put("targetAgent","supervisor").put("action","customer.listings.match")
                    .put("contractVersion","1.0").put("sentAt",Instant.now().toString());
            var payload = result.putObject("payload");
            if (scenario.contains("wait")) {
                result.put("status","WAITING_HUMAN");
                payload.put("challengeId","controlled-challenge").put("humanAction","customer.match.confirm-criteria");
                payload.putObject("subject").put("resourceType","customer-profile").put("resourceId","123").put("revision","1");
                payload.putArray("allowedDecisions").add("CONFIRM");
                payload.putObject("view").put("customerId","123").putArray("requiredConfirmation").add("regionRefs").add("budgetUpperYuan");
            } else if (scenario.contains("failure") || scenario.contains("denied") || scenario.contains("not-ready")) {
                result.put("status","FAILED");
                payload.put("code",scenario.contains("denied")?"PERMISSION_DENIED":
                        scenario.contains("not-ready")?"MATCHING_RECORD_NOT_READY":"DEPENDENCY_UNAVAILABLE")
                        .put("message","受控错误原文，不可复制").put("recovery","NONE");
            } else {
                result.put("status","SUCCEEDED");
                boolean zero = scenario.contains("zero");
                payload.put("customerId","123").put("outcome",zero?"NO_MATCH":"MATCHED")
                        .put("demandHash","a".repeat(64)).put("observedAt","2026-12-26T10:00:00Z")
                        .put("matchRecordId","controlled-private-record");
                var criteria=payload.putObject("effectiveCriteria").put("budgetUpperYuan","1000000");
                criteria.putArray("regionRefs").add("440106");
                criteria.putArray("provenanceRefs").add("request:"+req.path("messageId").asText());
                var matches=payload.putArray("matches");
                if (zero) payload.put("reason","受控零候选");
                else {
                    var item=matches.addObject().put("listingVersion","listing-v1").put("observedAt","2026-12-26T10:00:00Z")
                            .put("listingStatus","ON_SALE").put("matchReason","受控理由").put("regionRef","440106")
                            .put("matchTier","EXACT_PREFERENCES");
                    item.putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId","321");
                    item.putObject("summary").put("title","controlled-private-listing").put("address","受控房源地址")
                            .put("layout","三房两厅").put("areaSquareMetres","100").put("askingPriceYuan","900000");
                    item.putObject("layoutFacts").put("bedrooms",3).put("livingRooms",2);
                    item.putArray("preferenceDifferences");
                }
            }
            return result;
        });
        var expected = Map.of("match","MATCHED","zero","NO_MATCH","wait","WAITING_HUMAN",
                "failure","FAILED","denied","FAILED","not-ready","FAILED");
        var checkpoints = mock(com.bkanent.agent.workflow.GraphCheckpointStore.class);
        when(checkpoints.load(anyString())).thenAnswer(inv -> graph.lastStateOf(com.alibaba.cloud.ai.graph.RunnableConfig.builder()
                .threadId(inv.getArgument(0)).build()).map(raw -> OfficialGraphStateAdapters.toWorkflowState(raw.state(),mapper)));
        var query = new com.bkanent.agent.service.SupervisorWorkflowQueryService(checkpoints,
                mock(com.bkanent.agent.memory.MemoryStoreClient.class),mock(AgentPermissionService.class),mapper);
        for(var item:expected.entrySet()) {
            String run="fixed-"+item.getKey();
            var request=new SupervisorTaskRequest("session","1",run,"trace","匹配本次明确客户 "+item.getKey(),
                    Map.of("requireApproval",true,"customerId","123","customerMatch",Map.of()),"studio",false);
            assertThat(runner.execute(request).status()).isEqualTo("WAITING_USER_APPROVAL");
            var pending=state(run).pendingApproval;
            assertThat(store.find(run,CustomerMatchRunProjection.CALL).status()).isEqualTo("PENDING");
            assertThat(pending.payload().get("calls").toString()).contains(CustomerMatchRunProjection.CALL,"inputHash");
            var receipt=runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(pending.approvalId(),run,
                    "session",com.bkanent.common.agent.ApprovalStatus.APPROVED,"1",null,"trace",pending.subjectVersion()));
            String outcome=item.getValue();
            String status=switch(outcome){case "MATCHED","NO_MATCH"->"COMPLETED";case "WAITING_HUMAN"->"WAITING_USER_INPUT";default->"FAILED";};
            assertThat(receipt.status()).as(run).isEqualTo(status);
            var summary=mapper.valueToTree(receipt.governanceMetadata().get("customerMatch"));
            assertThat(summary.path("outcome").asText()).as(run).isEqualTo(outcome);
            if ("MATCHED".equals(outcome)||"NO_MATCH".equals(outcome)) assertThat(summary.path("candidateCount").asInt()).isEqualTo("MATCHED".equals(outcome)?1:0);
            else assertThat(summary.has("candidateCount")).isFalse();
            var saved=store.find(run,CustomerMatchRunProjection.CALL);
            assertThat(saved.status()).isEqualTo("COMPLETED");
            assertThat(mapper.readTree(saved.result())).isEqualTo(summary);
            assertThat(saved.result()).doesNotContain("controlled-private-record","controlled-private-listing","customerId","effectiveCriteria");
            var view=query.findWorkflow(run,"1").orElseThrow();
            assertThat(view.workflowStatus()).isEqualTo(status);
            assertThat((com.fasterxml.jackson.databind.JsonNode) mapper.valueToTree(view.orchestration().get("customerMatch"))).isEqualTo(summary);
            assertThat(runner.execute(request).status()).isEqualTo(status);
            if("WAITING_USER_INPUT".equals(status)) {
                assertThatThrownBy(()->runner.execute(new SupervisorTaskRequest("session","1","new-input","trace","supplement",
                        Map.of(),"studio",false,null,run,null))).hasMessage("MATCHING_CONTINUATION_NOT_READY");
            }
        }
        // 现行 Studio HTTP/H2 Work 关联走同一 Graph；仅异步执行边界以同步受控适配代替。
        var ds=new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:studio-match-"+UUID.randomUUID()
                +";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new org.springframework.jdbc.core.JdbcTemplate(ds);
        try {
            var sql=java.nio.file.Path.of("../sql/migrations/20261015_studio_workspace.sql");
            if (!java.nio.file.Files.isRegularFile(sql)) sql=java.nio.file.Path.of("sql/migrations/20261015_studio_workspace.sql");
            for(String statement:java.nio.file.Files.readString(sql).split(";"))
                if(!statement.isBlank()&&!statement.stripLeading().startsWith("USE ")) jdbc.execute(statement);
            jdbc.execute("CREATE TABLE agent_event_audit(id BIGINT PRIMARY KEY,event_id VARCHAR(64),session_id VARCHAR(64))");
            var repository=new com.bkanent.agent.studio.StudioRepository(jdbc,new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
            var async=mock(com.bkanent.agent.service.SupervisorAsyncWorkflowService.class);
            when(async.submitWorkflow(any())).thenAnswer(inv->{
                SupervisorTaskRequest admitted=inv.getArgument(0);
                assertThat(admitted.context()).containsEntry("requireApproval",true).containsEntry("customerId","123").containsKey("customerMatch");
                var value=runner.execute(admitted);
                return new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse(value.sessionId(),
                        value.taskId(),"controlled-async-"+value.taskId(),value.status(),value.traceId());
            });
            var works=new com.bkanent.agent.studio.StudioWorkspaceService(repository,new com.bkanent.agent.studio.StudioJson(mapper),
                    async,query,store,null);
            var artifacts=mock(com.bkanent.agent.studio.StudioArtifactsService.class);
            when(artifacts.list(anyString(),anyString(),isNull(),anyInt())).thenReturn(Map.of("items",List.of()));
            var identity=mock(com.bkanent.agent.studio.StudioIdentity.class);
            when(identity.owner()).thenReturn("1");
            var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new com.bkanent.agent.studio.StudioController(identity,works,artifacts,null,null))
                    .setControllerAdvice(new com.bkanent.agent.studio.StudioExceptionHandler()).build();
            String path="/agent/studio/v1/works";
            var created=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                    .contentType("application/json").content("""
                    {"requestId":"studio-create","goal":"受控匹配","context":{"refs":[{"type":"customer","id":"123"}],"criteria":{}}}
                    """)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            String work=mapper.readTree(created.getContentAsByteArray()).at("/data/workId").asText();
            var requestBody=mapper.createObjectNode().put("requestId","studio-match-call").put("mode","NEW")
                    .put("message","studio wait").put("expectedContextRevision",1).put("action","customer.listings.match");
            requestBody.putArray("baseArtifactRefs");
            var accepted=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(requestBody.toString()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var initial=mapper.readTree(accepted.getContentAsByteArray()).path("data");
            assertThat(initial.path("action").asText()).isEqualTo("customer.listings.match");
            assertThat(initial.path("rawStatus").asText()).isEqualTo("WAITING_USER_APPROVAL");
            String run=initial.path("runId").asText(), sessionId=initial.path("sessionId").asText();
            var approval=state(run).pendingApproval;
            var response=runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(approval.approvalId(),run,sessionId,
                    com.bkanent.common.agent.ApprovalStatus.APPROVED,"1",null,"trace",approval.subjectVersion()));
            assertThat(response.status()).isEqualTo("WAITING_USER_INPUT");
            var reread=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var current=mapper.readTree(reread.getContentAsByteArray()).at("/data/activeRun");
            assertThat(current.path("runId").asText()).isEqualTo(run);
            assertThat(current.path("action").asText()).isEqualTo("customer.listings.match");
            assertThat(current.path("rawStatus").asText()).isEqualTo("WAITING_USER_INPUT");
            assertThat(current.path("customerMatch").path("outcome").asText()).isEqualTo("WAITING_HUMAN");
            assertThat(current.at("/customerMatchCall/status").asText()).isEqualTo("COMPLETED");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_run",Integer.class)).isEqualTo(1);
            var continueBody=mapper.createObjectNode().put("requestId","studio-continue").put("mode","CONTINUE")
                    .put("message","supplement").put("expectedContextRevision",1).put("continueRunId",run);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(continueBody.toString()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_run",Integer.class)).isEqualTo(1);
        } finally { jdbc.execute("SHUTDOWN"); }
        verify(transport,times(expected.size()+1)).exchangeCustomerMatch(anyString(),anyString(),any());
        verifyNoInteractions(model);
        verify(catalog,never()).snapshot(anyString(),anyBoolean());
        var captured=org.mockito.ArgumentCaptor.forClass(com.bkanent.common.agent.SessionStreamEvent.class);
        verify(events,atLeast(1)).publish(captured.capture());
        for(var item:expected.entrySet()) {
            String run="fixed-"+item.getKey();
            String outcome=item.getValue();
            String type=switch(outcome){case "MATCHED","NO_MATCH"->"supervisor.completed";case "WAITING_HUMAN"->"supervisor.waiting_user_input";default->"supervisor.failed";};
            var observed=captured.getAllValues().stream().filter(event->run.equals(event.taskId())
                    && event.eventType().equals(type)).toList();
            assertThat(observed).as(run).hasSize(1);
            assertThat(mapper.valueToTree(observed.get(0).metadata().get("customerMatch")).path("outcome").asText()).isEqualTo(outcome);
            assertThat(observed.get(0).metadata().toString()).doesNotContain("controlled-private-record","controlled-private-listing","effectiveCriteria");
        }
        assertThat(captured.getAllValues().stream().filter(e->e.eventType().equals("supervisor.completed")).count()).isEqualTo(2);
        System.out.println("CUSTOMER31_CONTROLLED_ORIGINAL_GRAPH_APPROVAL_CALL_QUERY_EVENT_DISTINCT_FIVE_OUTCOMES_NO_SOURCE_COPY_OK");
    }

    /** 独立本地组合验收：真实原 Studio/Graph/账本，跨模块只传原 SDK 调用及获准原记录读回。 */
    public static void verifyCustomer43Composition(
            java.util.function.Function<Map<String,Object>,com.fasterxml.jackson.databind.JsonNode> bridge,
            java.util.function.BiFunction<String,String,com.fasterxml.jackson.databind.JsonNode> detail,
            java.util.function.BiFunction<String,String,com.fasterxml.jackson.databind.JsonNode> runtimeDetail,
            java.util.function.BiFunction<String,String,com.fasterxml.jackson.databind.JsonNode> historyDetail) throws Exception {
        var fixture=new SupervisorToolLoopGraphTest();
        fixture.setup();
        try{fixture.composedCustomer43(bridge,detail,runtimeDetail,historyDetail,null);}finally{fixture.cleanup();}
    }

    /** 复用原工作、审批、Graph 及 SDK 桥，验证显式楼盘规则没有改成测试专用接口。 */
    public static void verifyCustomer45ProjectComposition(
            java.util.function.Function<Map<String,Object>,com.fasterxml.jackson.databind.JsonNode> bridge,String binding) throws Exception {
        var fixture=new SupervisorToolLoopGraphTest();fixture.setup();
        try{fixture.composedCustomer43(bridge,null,null,null,binding);}finally{fixture.cleanup();}
    }

    public static void verifyRecommendation13PairComposition(
            java.util.function.Function<Map<String,Object>,com.fasterxml.jackson.databind.JsonNode> bridge,String binding,
            com.bkanent.common.rpc.CustomerRecommendationSourceRpcService customers,java.util.function.Supplier<AuthzResponse> signed,
            java.security.KeyPair authority,java.security.KeyPair caller)throws Exception{
        var fixture=new SupervisorToolLoopGraphTest();fixture.setup();
        fixture.pairComposition=new PairComposition(customers,signed,authority,caller,null);
        try{fixture.composedCustomer43(bridge,null,null,null,binding);}finally{fixture.cleanup();}
    }

    public static void verifyRecommendation31PairComposition(
            java.util.function.Function<Map<String,Object>,com.fasterxml.jackson.databind.JsonNode> bridge,String binding,
            com.bkanent.common.rpc.CustomerRecommendationSourceRpcService customers,java.util.function.Supplier<AuthzResponse> signed,
            java.security.KeyPair authority,java.security.KeyPair caller,Runnable prepareLatest)throws Exception{
        var fixture=new SupervisorToolLoopGraphTest();fixture.setup();
        fixture.pairComposition=new PairComposition(customers,signed,authority,caller,prepareLatest);
        try{fixture.composedCustomer43(bridge,null,null,null,binding);}finally{fixture.cleanup();}
    }

    /** 实际Studio HTTP失败与领取回执须同真实域磁盘事实核对；旧报告始终保持原身份/事实。 */
    private com.fasterxml.jackson.databind.JsonNode verifyPublicationFault(
            org.springframework.test.web.servlet.MockMvc mvc,String path,String work,
            com.fasterxml.jackson.databind.node.ObjectNode command,com.fasterxml.jackson.databind.JsonNode original,
            org.springframework.jdbc.core.JdbcTemplate jdbc,long priorReports,String mode,
            java.util.concurrent.atomic.AtomicReference<String> generationId)throws Exception{
        pairProbe.getClass().getMethod("interruptPublication",String.class).invoke(pairProbe,mode);
        String endpoint=path+"/"+work+"/commands",requestId=command.path("requestId").asText();
        var failed=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(endpoint)
            .contentType("application/json").content(command.toString()))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable()).andReturn().getResponse();
        var failedBody=mapper.readTree(failed.getContentAsByteArray());
        assertThat(failedBody.path("code").asText()).isEqualTo("CAPABILITY_UNAVAILABLE");
        assertThat(failedBody.path("data").isNull()).isTrue();
        var noReceipt=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(endpoint+"/"+requestId))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound()).andReturn().getResponse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_command WHERE work_id=? AND request_id=?",Long.class,work,requestId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_artifact_series WHERE artifact_type='listing.comparison'",Long.class)).isEqualTo(priorReports);
        String domainKey=generationId.get();assertThat(domainKey).isNotBlank();
        var published=(com.fasterxml.jackson.databind.JsonNode)pairProbe.getClass().getMethod("publishedForGeneration",String.class).invoke(pairProbe,domainKey);
        if("AFTER".equals(mode)){
            assertThat(published.path("generationRequestId").asText()).isEqualTo(domainKey);
            assertThat(published.path("generationInputHash").asText()).matches("[a-f0-9]{64}");
            assertThat(published.path("sourceVersionHash").asText()).matches("[a-f0-9]{64}");
            assertThat(published.at("/report/previousReportId")).isEqualTo(original.at("/content/reportId"));
            assertThat(published.at("/report/criteria/budgetUpperYuan").asText()).isEqualTo("1200000");
            assertThat(published.at("/report/reportId")).isNotEqualTo(original.at("/content/reportId"));
            assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(priorReports+1L);
        }else{
            assertThat(published.isNull()).isTrue();
            assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(priorReports);
        }
        var history=readRecoveryOriginal(mvc,original);
        String prefix="target/recommendation33-real-studio-"+mode.toLowerCase(java.util.Locale.ROOT);
        java.nio.file.Files.writeString(java.nio.file.Path.of(prefix+"-failure.json"),failed.getContentAsString());
        java.nio.file.Files.writeString(java.nio.file.Path.of(prefix+"-no-receipt.json"),noReceipt.getContentAsString());
        java.nio.file.Files.writeString(java.nio.file.Path.of(prefix+"-old-history.json"),history.toString());
        if("AFTER".equals(mode))java.nio.file.Files.writeString(java.nio.file.Path.of(prefix+"-published-metadata.json"),published.toString());
        return published;
    }
    private com.fasterxml.jackson.databind.JsonNode readRecoveryOriginal(org.springframework.test.web.servlet.MockMvc mvc,
            com.fasterxml.jackson.databind.JsonNode original)throws Exception{
        var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+original.path("seriesId").asText()))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
        var history=mapper.readTree(response.getContentAsByteArray()).path("data");
        for(String id:List.of("seriesId","revisionId","version"))assertThat(history.path(id)).isEqualTo(original.path(id));
        assertThat(history.path("historyReadAuthorized").asBoolean()).isTrue();
        var oldFacts=(com.fasterxml.jackson.databind.node.ObjectNode)original.path("content").deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode)oldFacts.path("report")).remove("freshness");
        var observedFacts=(com.fasterxml.jackson.databind.node.ObjectNode)history.path("content").deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode)observedFacts.path("report")).remove("freshness");
        assertThat(observedFacts).isEqualTo(oldFacts);
        return history;
    }

    private void composedCustomer43(
            java.util.function.Function<Map<String,Object>,com.fasterxml.jackson.databind.JsonNode> bridge,
            java.util.function.BiFunction<String,String,com.fasterxml.jackson.databind.JsonNode> detail,
            java.util.function.BiFunction<String,String,com.fasterxml.jackson.databind.JsonNode> runtimeDetail,
            java.util.function.BiFunction<String,String,com.fasterxml.jackson.databind.JsonNode> historyDetail,String projectBinding) throws Exception {
        var transport=mock(com.bkanent.agent.client.SupervisedWorkflowTransport.class);
        var regenerationResponseFault=new java.util.concurrent.atomic.AtomicReference<String>("NONE");
        var lastGenerationId=new java.util.concurrent.atomic.AtomicReference<String>();
        var matchProjection=new CustomerMatchRunProjection(transport,store,mapper);
        if(Boolean.getBoolean("customer44.composed")){
            var historicalMemory=mock(com.bkanent.agent.memory.SupervisorMemoryLifecycle.class);
            doAnswer(call->{
                ToolLoopState current=call.getArgument(0);
                var request=mapper.createObjectNode().put("workflowId",current.runId);
                request.set("payload",call.getArgument(1));
                bridge.apply(Map.of("scenario","history-publish","sessionId",current.sessionId,"taskId",call.getArgument(2),"request",request));
                return null;
            }).when(historicalMemory).publishCustomerHistory(any(),any(),anyString());
            org.springframework.test.util.ReflectionTestUtils.setField(matchProjection,"historyMemory",historicalMemory);
        }
        factory.setCustomerMatch(matchProjection);
        when(transport.customerMatchingConfigured()).thenReturn(true);
        var entry=mock(AgentAuthorizationScope.Entry.class);
        var authSession=mock(AuthorizationSession.class);
        var context=mock(AuthorizationContext.class);
        when(entry.session()).thenReturn(authSession);when(authSession.context()).thenReturn(context);
        when(entry.requireActor(null)).thenReturn("123");
        when(context.allowedOperations()).thenReturn(List.of("customer.match.own","listing.read","customer.read"));
        boolean recommendation12=projectBinding!=null&&(Boolean.getBoolean("recommendation12.composed")||pairComposition!=null);
        if(recommendation12){
            when(context.businessIdentities()).thenReturn(Map.of("BROKER",41L,"COMPANY",50L));when(context.companyId()).thenReturn(50L);
            org.springframework.test.util.ReflectionTestUtils.setField(matchProjection,"recommendations",new SupervisorRecommendationService(transport,mapper));
            when(transport.exchangeListingRecommendation(anyString(),anyString(),any())).thenAnswer(inv->{
                if(pairComposition!=null){
                    var request=(com.fasterxml.jackson.databind.JsonNode)inv.getArgument(2);
                    pairProbe=(AutoCloseable)Class.forName("com.bkanent.listing.a2a.ListingSnapshotWorkflowHttpTest$PairProbe")
                        .getConstructor(java.security.KeyPair.class,java.security.KeyPair.class,String.class,String.class)
                        .newInstance(pairComposition.authority(),pairComposition.caller(),request.path("workflowId").asText(),inv.<String>getArgument(1));
                    return (com.fasterxml.jackson.databind.JsonNode)pairProbe.getClass().getMethod("exchange",com.fasterxml.jackson.databind.JsonNode.class,String.class)
                        .invoke(pairProbe,request,"listing.read");
                }
                return (com.fasterxml.jackson.databind.JsonNode)Class.forName("com.bkanent.listing.a2a.ListingSnapshotWorkflowHttpTest")
                        .getMethod("recommendation12ActualSdk",com.fasterxml.jackson.databind.JsonNode.class,String.class)
                        .invoke(null,inv.getArgument(2),inv.getArgument(1));
            });
        }
        var activeRun=new java.util.concurrent.atomic.AtomicReference<String>();
        var activeSession=new java.util.concurrent.atomic.AtomicReference<String>();
        var scenario=new java.util.concurrent.atomic.AtomicReference<String>();
        when(context.runId()).thenAnswer(ignored->activeRun.get());
        when(context.sessionId()).thenAnswer(ignored->activeSession.get());
        var credentials=mock(AgentRagCredentialLeaseStore.class);
        when(credentials.openLease(anyString(),anyString())).thenAnswer(inv->AgentAuthorizationScope.open(entry));
        factory.setRagCredentials(credentials);runner.setRagCredentials(credentials);
        var extraction=new com.bkanent.agent.client.CustomerMatchDialogueCriteria(store,mapper);
        when(transport.exchangeCustomerMatch(anyString(),anyString(),any())).thenAnswer(inv->{
            com.fasterxml.jackson.databind.JsonNode raw=inv.getArgument(2);
            var actual=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.referenceOnly(raw.path("payload"))?raw:extraction.enrich(raw);
            if(com.bkanent.common.a2a.workflow.MatchingDemandRuntime.referenceOnly(raw.path("payload"))){
                assertThat(raw.at("/payload/runtime").has("previousCriteria")).isFalse();
                assertThat(raw.at("/payload/criteria").has("regionRefs")).isFalse(); // 前版区域只能由Customer本域继承。
                assertThat(raw.toString()).doesNotContain("预算上限300万","3000000","summary","previousCriteria");
            }
            // 这里只替代跨域传输；候选、持久记录及结果从实际 Customer SDK 返回。
            return bridge.apply(Map.of("scenario",scenario.get(),"taskId",inv.<String>getArgument(0),
                    "sessionId",inv.<String>getArgument(1),"request",actual));
        });
        when(transport.exchangeCustomerMatchResume(anyString(),anyString(),any(),any())).thenAnswer(inv->{
            var original=(com.fasterxml.jackson.databind.JsonNode)inv.getArgument(2);
            var actual=(com.fasterxml.jackson.databind.JsonNode)inv.getArgument(3);
            new com.bkanent.common.a2a.workflow.WorkflowContractRegistry().validateResume("customer-agent","customer.listings.match","1.0",original,actual);
            return bridge.apply(Map.of("scenario",scenario.get(),"taskId",inv.<String>getArgument(0),
                    "sessionId",inv.<String>getArgument(1),"request",actual));
        });
        var checkpoints=mock(com.bkanent.agent.workflow.GraphCheckpointStore.class);
        when(checkpoints.load(anyString())).thenAnswer(inv->graph.lastStateOf(com.alibaba.cloud.ai.graph.RunnableConfig.builder()
                .threadId(inv.getArgument(0)).build()).map(raw->OfficialGraphStateAdapters.toWorkflowState(raw.state(),mapper)));
        var query=new com.bkanent.agent.service.SupervisorWorkflowQueryService(checkpoints,
                mock(com.bkanent.agent.memory.MemoryStoreClient.class),mock(AgentPermissionService.class),mapper);
        var ds=new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:studio43-"+UUID.randomUUID()
                +";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new org.springframework.jdbc.core.JdbcTemplate(ds);
        try{
            // 从 Agent 模块或 Customer 模块启动均使用同一原受管 Studio DDL。
            var sql=java.nio.file.Path.of("../sql/migrations/20261015_studio_workspace.sql");
            if(!java.nio.file.Files.isRegularFile(sql))sql=java.nio.file.Path.of("sql/migrations/20261015_studio_workspace.sql");
            for(String statement:java.nio.file.Files.readString(sql).split(";"))
                if(!statement.isBlank()&&!statement.stripLeading().startsWith("USE "))jdbc.execute(statement);
            jdbc.execute("CREATE TABLE agent_event_audit(id BIGINT PRIMARY KEY,event_id VARCHAR(64),session_id VARCHAR(64))");
            var waitSql=java.nio.file.Path.of("../sql/migrations/20261227_agent_customer_match_wait.sql");
            if(!java.nio.file.Files.isRegularFile(waitSql))waitSql=java.nio.file.Path.of("sql/migrations/20261227_agent_customer_match_wait.sql");
            for(String statement:java.nio.file.Files.readString(waitSql).replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin","").split(";"))
                if(!statement.isBlank()&&!statement.stripLeading().startsWith("USE "))jdbc.execute(statement);
            for(String statement:java.nio.file.Files.readString(waitSql.resolveSibling("20261227_studio_customer_demand_closure.sql")).split(";"))
                if(!statement.isBlank()&&!statement.stripLeading().startsWith("USE "))jdbc.execute(statement);
            var waitStore=new CustomerMatchWaitStore(jdbc,mapper,store);matchProjection.bindWaitStore(waitStore);
            var revisionSql=java.nio.file.Path.of("../sql/migrations/20261227_agent_customer_match_revision_input.sql");
            if(!java.nio.file.Files.isRegularFile(revisionSql))revisionSql=java.nio.file.Path.of("sql/migrations/20261227_agent_customer_match_revision_input.sql");
            for(String statement:java.nio.file.Files.readString(revisionSql).replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin","").split(";"))
                if(!statement.isBlank()&&!statement.stripLeading().startsWith("USE "))jdbc.execute(statement);
            var revisions=new CustomerMatchRevisionInputStore(jdbc,mapper,store);matchProjection.bindRevisionStore(revisions);
            var repository=new com.bkanent.agent.studio.StudioRepository(jdbc,new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
            var async=mock(com.bkanent.agent.service.SupervisorAsyncWorkflowService.class);
            var deferredContinuation=new java.util.concurrent.atomic.AtomicReference<SupervisorTaskRequest>();
            when(async.submitWorkflow(any())).thenAnswer(inv->{
                SupervisorTaskRequest admitted=inv.getArgument(0);activeRun.set(admitted.continueRunId()==null?admitted.requestId():admitted.continueRunId());activeSession.set(admitted.sessionId());
                if(admitted.continueRunId()!=null||admitted.context().containsKey(CustomerMatchRevisionInputStore.INPUT_REF)){
                    // 原Studio事务提交真实确认后，才由受控异步适配启动原执行。
                    deferredContinuation.set(admitted);
                    return new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse(admitted.sessionId(),admitted.continueRunId()==null?admitted.requestId():admitted.continueRunId(),
                            "controlled-continuation-"+admitted.requestId(),"ACCEPTED",admitted.traceId());
                }
                assertThat(admitted.context()).containsEntry("requireApproval",true).containsKey("customerMatch");
                var result=runner.execute(admitted);
                return new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse(result.sessionId(),result.taskId(),
                        "controlled-async-"+result.taskId(),result.status(),result.traceId());
            });
            var works=new com.bkanent.agent.studio.StudioWorkspaceService(repository,new com.bkanent.agent.studio.StudioJson(mapper),async,query,store,null);
            works.bindMatchWait(waitStore);works.bindMatchRevisions(revisions);
            var closure=new com.bkanent.agent.studio.StudioCustomerDemandClosureService(repository,new com.bkanent.agent.studio.StudioJson(mapper),mapper,store,query,
                    mock(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.class),transport);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(works,"bindDemandClosures",closure);
            when(transport.exchangeCustomerDemandFinalize(anyString(),anyString(),any(),eq("customer.update.own"))).thenAnswer(inv->bridge.apply(
                    Map.of("scenario","finalize","taskId",inv.<String>getArgument(0),"sessionId",inv.<String>getArgument(1),"request",inv.getArgument(2))));
            com.bkanent.agent.studio.StudioArtifactsService artifacts;
            var listingReader=mock(com.bkanent.agent.studio.StudioListingReader.class);
            if(recommendation12){
                // 实际 H2 Mapper、原持久化节点及 Studio 读回，Memory 物理网络仍为明确受控适配。
                jdbc.execute("CREATE TABLE agent_task_artifact(id BIGINT AUTO_INCREMENT PRIMARY KEY,artifact_id VARCHAR(128) UNIQUE,task_id VARCHAR(128),session_id VARCHAR(128),agent_id VARCHAR(128),artifact_type VARCHAR(64),version_no INT,content_json CLOB,metadata_json CLOB,created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_at TIMESTAMP,deleted INT DEFAULT 0)");
                var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();
                global.setMetaObjectHandler(new com.bkanent.agent.config.AgentMetaObjectHandler());
                var bean=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();
                bean.setDataSource(ds);bean.setConfiguration(new com.baomidou.mybatisplus.core.MybatisConfiguration());bean.setGlobalConfig(global);
                var factoryObject=bean.getObject();factoryObject.getConfiguration().addMapper(com.bkanent.agent.mapper.AgentTaskArtifactMapper.class);
                var mapperSession=new org.mybatis.spring.SqlSessionTemplate(factoryObject);
                factory.setArtifacts(new com.bkanent.agent.graph.node.PersistArtifactsNode(
                        new com.bkanent.agent.workflow.DbTaskArtifactStore(mapperSession.getMapper(com.bkanent.agent.mapper.AgentTaskArtifactMapper.class),mapper),events));
                var memoryClient=(com.bkanent.agent.memory.MemoryStoreClient)org.springframework.test.util.ReflectionTestUtils.getField(query,"memoryStoreClient");
                when(memoryClient.listArtifactsByTask(anyString(),anyString())).thenAnswer(inv->jdbc.query(
                        "SELECT artifact_id,task_id,session_id,agent_id,artifact_type,version_no,content_json,metadata_json,created_at FROM agent_task_artifact WHERE task_id=? AND session_id=?",(row,n)->{
                            try{
                                Map<String,Object> md=mapper.readValue(row.getString(8),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
                                return new com.bkanent.common.agent.ArtifactQueryResponse(new com.bkanent.common.agent.ArtifactMeta(
                                        row.getString(1),row.getString(2),row.getString(3),row.getString(4),row.getString(5),row.getInt(6),md,"trace",row.getTimestamp(9).toLocalDateTime()),mapper.readTree(row.getString(7)));
                            }catch(Exception e){throw new IllegalStateException(e);}
                        },inv.getArgument(0),inv.getArgument(1)));
                artifacts=new com.bkanent.agent.studio.StudioArtifactsService(repository,new com.bkanent.agent.studio.StudioJson(mapper),query,works,
                        listingReader);
            }else {
                artifacts=mock(com.bkanent.agent.studio.StudioArtifactsService.class);
                when(artifacts.list(anyString(),anyString(),isNull(),anyInt())).thenReturn(Map.of("items",List.of()));
            }
            var commands=new com.bkanent.agent.studio.StudioCommandService(repository,new com.bkanent.agent.studio.StudioJson(mapper),works,artifacts,listingReader);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(commands,"bindDemandClosures",closure);
            var identity=mock(com.bkanent.agent.studio.StudioIdentity.class);when(identity.owner()).thenReturn("123");
            var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new com.bkanent.agent.studio.StudioController(identity,works,artifacts,null,commands))
                    .setControllerAdvice(new com.bkanent.agent.studio.StudioExceptionHandler()).build();
            String path="/agent/studio/v1/works";
            if(projectBinding!=null){
                scenario.set("exact-project");
                var create=mapper.createObjectNode().put("requestId","compose-project-create").put("goal","本楼盘正式匹配");
                var contextInput=create.putObject("context");
                contextInput.putArray("refs").addObject().put("type","customer").put("id","1");contextInput.putObject("criteria");
                var made=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                    .contentType("application/json").content(create.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                String work=mapper.readTree(made.getContentAsByteArray()).at("/data/workId").asText();
                var input=mapper.createObjectNode().put("requestId","compose-project-run").put("mode","NEW").put("message","仅核对本次选定楼盘，不使用其他内容")
                    .put("expectedContextRevision",1).put("action","customer.listings.match");input.putArray("baseArtifactRefs");
                var pick=input.putObject("matchingProject").put("relationId","100").put("expectedVersion","1").put("bindingRef",projectBinding);
                var conditions=pick.putObject("criteria").put("budgetUpperYuan","1000000");
                conditions.putArray("regionRefs").add("440106");
                if(recommendation12){
                    conditions.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
                    conditions.put("preferredLayout","南北通透");
                }
                var mixed=input.deepCopy();mixed.putObject("matchingHistory");
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(mixed.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().is4xxClientError());
                var admitted=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(input.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                var first=mapper.readTree(admitted.getContentAsByteArray()).path("data");
                assertThat(first.path("rawStatus").asText()).isEqualTo("WAITING_USER_APPROVAL");
                String run=first.path("runId").asText(),session=first.path("sessionId").asText();
                var approval=state(run).pendingApproval;
                var result=runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(approval.approvalId(),run,session,
                    com.bkanent.common.agent.ApprovalStatus.APPROVED,"123",null,"trace",approval.subjectVersion()));
                assertThat(result.status()).isEqualTo("COMPLETED");
                org.springframework.mock.web.MockHttpServletResponse reread;
                try(var scope=AgentAuthorizationScope.open(entry)){
                    reread=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                }
                var active=mapper.readTree(reread.getContentAsByteArray()).at("/data/activeRun");
                assertThat(active.path("runId").asText()).isEqualTo(run);assertThat(active.at("/customerMatch/outcome").asText()).isEqualTo("MATCHED");
                assertThat(active.toString()).doesNotContain(projectBinding,"1000000","effectiveCriteria");
                verify(transport,times(1)).exchangeCustomerMatch(anyString(),anyString(),any());verifyNoInteractions(model);
                if(recommendation12){
                    verify(transport,times(1)).exchangeListingRecommendation(anyString(),anyString(),any());
                    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_task_artifact WHERE artifact_type='listing.recommendation'",Long.class)).isEqualTo(1L);
                    var content=mapper.readTree(jdbc.queryForObject("SELECT content_json FROM agent_task_artifact WHERE artifact_type='listing.recommendation'",String.class));
                    assertThat(content.path("customerMatchSource").path("runId").asText()).isEqualTo(run);
                    assertThat(content.path("candidateCount").asInt()).isEqualTo(1);
                    assertThat(content.has("criteria")).isFalse();assertThat(content.has("candidates")).isFalse();
                    if(pairComposition!=null){
                        // 真实授权签名与实际Customer、Listing提供者。跨域物理网络用已知同进程桥接。
                        var signed=pairComposition.signed().get();when(authSession.context()).thenReturn(signed.context());
                        when(authSession.snapshot()).thenReturn(signed.snapshot());when(authSession.freshness()).thenReturn(signed.freshness());
                        var beanFactory=new org.springframework.beans.factory.support.StaticListableBeanFactory();
                        beanFactory.addBean("customerSource",pairComposition.customers());beanFactory.addBean("listingSource",pairProbe);
                        var authorization=mock(AgentAuthorizationProperties.class);when(authorization.isEnabled()).thenReturn(true);
                        when(authorization.getKeyId()).thenReturn("fixture-agent");when(authorization.signingKey()).thenReturn(pairComposition.caller().getPrivate());
                        var sourceReader=new com.bkanent.agent.studio.StudioRecommendationSourceReader(
                            beanFactory.getBeanProvider(com.bkanent.common.rpc.CustomerRecommendationSourceRpcService.class),
                            beanFactory.getBeanProvider(com.bkanent.common.rpc.ListingRecommendationSourceRpcService.class),authorization,mapper);
                        org.springframework.test.util.ReflectionTestUtils.setField(artifacts,"pairSourceReader",sourceReader);
                        org.springframework.test.util.ReflectionTestUtils.setField(artifacts,"pairTransport",transport);
                        var pairs=new com.bkanent.agent.studio.StudioRecommendationPairService(repository,new com.bkanent.agent.studio.StudioJson(mapper),
                            artifacts,works,sourceReader,mock(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.class),transport,mapper);
                        org.springframework.test.util.ReflectionTestUtils.setField(commands,"pairs",pairs);
                        org.springframework.test.util.ReflectionTestUtils.setField(commands,"comparisonSource",sourceReader);
                        when(transport.recommendationConfigured()).thenReturn(true);
                        when(transport.exchangeListingComparisonPair(anyString(),anyString(),any())).thenAnswer(inv->
                            pairProbe.getClass().getMethod("exchange",com.fasterxml.jackson.databind.JsonNode.class,String.class)
                                .invoke(pairProbe,inv.getArgument(2),"compare.report.create"));
                        when(transport.exchangeListingComparisonRegeneration(anyString(),anyString(),any())).thenAnswer(inv->{
                            var wire=(com.fasterxml.jackson.databind.JsonNode)inv.getArgument(2);
                            lastGenerationId.set(wire.path("idempotencyKey").asText());
                            var actual=(com.fasterxml.jackson.databind.JsonNode)pairProbe.getClass().getMethod("exchange",com.fasterxml.jackson.databind.JsonNode.class,String.class)
                                .invoke(pairProbe,wire,"compare.report.create");
                            // 只在实际下架响应之后注入一次受控错误，核实请求边界不会把别单或任意文本视作本单失败。
                            if(!"NONE".equals(regenerationResponseFault.get())){
                                assertThat(actual.at("/payload/outcome").asText()).isEqualTo("REGENERATION_UNAVAILABLE");
                                var altered=(com.fasterxml.jackson.databind.node.ObjectNode)actual.deepCopy();
                                if("WRONG_REPORT".equals(regenerationResponseFault.get()))altered.withObject("/payload").put("reportId","ffffffffffffffffffffffffffffffff");
                                else if("NOTICE".equals(regenerationResponseFault.get()))altered.withObject("/payload").put("notice","不可信返回文本");
                                else if("AUTH_RECHECK".equals(regenerationResponseFault.get()))pairProbe.getClass().getMethod("historyFailure",String.class).invoke(pairProbe,"AUTHORIZATION");
                                return altered;
                            }
                            return actual;
                        });
                        when(listingReader.recommendationVersionsCurrent(eq("123"),anyList())).thenAnswer(inv->
                            pairProbe.getClass().getMethod("check",AuthzResponse.class,List.class).invoke(pairProbe,signed,inv.getArgument(1)));
                    }
                    try(var scope=AgentAuthorizationScope.open(entry)){
                        var resultArtifacts=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work+"/artifacts"))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                        var view=mapper.readTree(resultArtifacts.getContentAsByteArray()).at("/data/items/0");
                        assertThat(view.path("type").asText()).isEqualTo("listing.recommendation");
                        assertThat(view.at("/freshness/status").asText()).isEqualTo("CURRENT");
                        if(pairComposition==null)assertThat(view.path("actions").size()).isEqualTo(0);
                        else {
                            assertThat(view.at("/actions/0/kind").asText()).isEqualTo("CREATE_COMPARISON_PAIR");
                            String series=view.path("seriesId").asText(),revision=view.path("revisionId").asText();
                            String resource="/agent/studio/v1/artifact-series/"+series;
                            if(Boolean.getBoolean("recommendation43.composed")){
                                var detailResponse=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(resource).param("version","1"))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var actualDetail=mapper.readTree(detailResponse.getContentAsByteArray()).path("data");
                                for(String field:List.of("seriesId","revisionId","version","content","actions"))
                                    assertThat(actualDetail.path(field)).isEqualTo(view.path(field));
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation43-formal-studio-source.json"),actualDetail.toString());
                            }
                            var candidatesResp=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(resource+"/recommendation-candidates").param("version","1"))
                                .andReturn().getResponse();
                            assertThat(candidatesResp.getStatus()).as(candidatesResp.getContentAsString()).isEqualTo(200);
                            var candidates=mapper.readTree(candidatesResp.getContentAsByteArray()).path("data");
                            assertThat(candidates.path("criteriaHash")).isEqualTo(view.at("/content/criteriaHash"));
                            assertThat(candidates.path("items").size()).isEqualTo(2);
                            assertThat(candidates.toString()).contains("\"91\"","\"93\"").doesNotContain("\"94\"","\"92\"");
                            var command=mapper.createObjectNode().put("requestId","comparison-create-41000000-0000-4000-8000-000000000001").put("expectedContextRevision",1)
                                .put("actionId",view.at("/actions/0/actionId").asText());
                            command.putArray("artifactRefs").addObject().put("seriesId",series).put("revisionId",revision).put("version",1);
                            var selection=command.putObject("input").putArray("selection");
                            for(var row:candidates.path("items")){
                                var selected=selection.addObject().put("expectedRevision",row.path("listingVersion").asText());
                                selected.set("listingRef",row.get("listingRef"));
                            }
                            var dup=command.deepCopy().put("requestId","invalid-duplicate-13");
                            var duplicate=(com.fasterxml.jackson.databind.node.ArrayNode)dup.at("/input/selection");duplicate.set(1,duplicate.get(0));
                            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                .contentType("application/json").content(dup.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
                            var stale=command.deepCopy().put("requestId","invalid-version-13");stale.withObject("/input/selection/1").put("expectedRevision","listing-v4");
                            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                .contentType("application/json").content(stale.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
                            if(Boolean.getBoolean("studioRecommendationV3.composed")){
                                var reader=(com.bkanent.agent.studio.StudioRecommendationSourceReader)org.springframework.test.util.ReflectionTestUtils.getField(artifacts,"pairSourceReader");
                                com.bkanent.agent.studio.StudioConversationRecommendationFormalFixture.compare(jdbc,repository,artifacts,commands,reader,mapper,
                                    "123",work,activeRun.get(),activeSession.get(),command);
                            }
                            var submitted=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                .contentType("application/json").content(command.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                            var receipt=mapper.readTree(submitted.getContentAsByteArray()).path("data");
                            String reportSeries=receipt.at("/artifactRefs/0/seriesId").asText();assertThat(reportSeries).isNotBlank();
                            var rereadReport=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                            var report=mapper.readTree(rereadReport.getContentAsByteArray()).path("data");
                            assertThat(report.at("/content/comparisonMode").asText()).isEqualTo("PAIR");
                            assertThat(report.at("/content/report/cards").size()).isEqualTo(2);
                            assertThat(report.at("/content/report/reportId").asText()).matches("[a-f0-9]{32}");
                            assertThat(report.at("/content/selection")).isEqualTo(command.at("/input/selection"));
                            assertThat(report.at("/content/report").has("criteria")).isFalse();
                            // 实际领域行与工作台转置表格逐项对照；推荐只属于原工件。
                            var rawRows=report.at("/content/report/rows");assertThat(rawRows.size()).isEqualTo(2);
                            var fieldNames=java.util.Map.of("totalPrice","totalPriceCny","area","areaSquareMetres","unitPrice","unitPriceCnyPerSquareMetre",
                                "layout","layout","floor","floorLevel","decoration","decoration","schoolZone","schoolZone","traffic","traffic",
                                "verificationStatus","verificationStatus","status","status");
                            for(var row:report.at("/content/rows")){
                                for(var fact:rawRows){
                                    String key=fact.at("/listingRef/sourceSystem").asText()+":"+fact.at("/listingRef/sourceId").asText();
                                    assertThat(row.path("values").path(key)).isEqualTo(fact.path("values").path(fieldNames.get(row.path("key").asText())));
                                }
                            }
                            assertThat(report.at("/content/report/cards").toString()).doesNotContain("matchReason","matchTier","preferenceDifferences");
                            assertThat(view.at("/content/recommendationRef")).isEqualTo(report.at("/content/recommendationRef"));
                            assertThat(view.at("/content/customerMatchSource/recordId").asText()).isNotBlank();
                            System.out.println("COMPARISON23_REAL_STUDIO_DOMAIN_ROWS_CARDS_METRICS_ORIGINAL_RECOMMENDATION_POINTER_OK");

                            var repeat=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                .contentType("application/json").content(command.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                            assertThat(mapper.readTree(repeat.getContentAsByteArray()).at("/data/artifactRefs/0/seriesId").asText()).isEqualTo(reportSeries);
                            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_artifact_series WHERE artifact_type='listing.comparison'",Long.class)).isEqualTo(1L);
                            assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(1L);
                            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation13-real-studio-candidates.json"),candidates.toString());
                            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation13-real-studio-report.json"),report.toString());
                            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation13-real-studio-source.json"),view.toString());
                            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation13-real-studio-command-receipt.json"),receipt.toString());
                            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-pair-command.json"),command.toString());
                            // 4.2 同一真实域报告和原客户账，使用独立实际签名角色会话，而不是让模拟许可永远通过。
                            var signedRoles=pairComposition.signed().get();
                            var readonly=signedRoles.context().allowedOperations().stream().filter(op->!op.equals("compare.report.create")).toList();
                            var roleRestricted=verifiedComparisonEntry(signedRoles,readonly,pairComposition.authority(),false);
                            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation42-real-studio-authorized.json"),report.toString());
                            try(var limited=AgentAuthorizationScope.open(roleRestricted)){
                                var readOnlyResult=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var readOnlyView=mapper.readTree(readOnlyResult.getContentAsByteArray()).path("data");
                                assertThat(readOnlyView.path("historyReadAuthorized").asBoolean()).isTrue();
                                assertThat(readOnlyView.at("/content/reportId")).isEqualTo(report.at("/content/reportId"));
                                assertThat(readOnlyView.at("/content/report/cards")).isEqualTo(report.at("/content/report/cards"));
                                assertThat(readOnlyView.path("actions").toString()).doesNotContain("REGENERATE_COMPARISON");
                                var readOnlySource=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(resource))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var noCreateView=mapper.readTree(readOnlySource.getContentAsByteArray()).path("data");
                                assertThat(noCreateView.path("actions").toString()).doesNotContain("CREATE_COMPARISON_PAIR");
                                var deniedCreate=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                    .contentType("application/json").content(command.deepCopy().put("requestId","role-denied-create-42").toString()))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden()).andReturn().getResponse();
                                var regen=mapper.createObjectNode().put("requestId","regeneration-role-denied-42").put("actionId","regenerate-comparison:"+reportSeries).put("expectedContextRevision",1);
                                regen.putArray("artifactRefs").addObject().put("seriesId",reportSeries).put("revisionId",report.path("revisionId").asText()).put("version",1);
                                regen.putObject("input");
                                var deniedRegen=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                    .contentType("application/json").content(regen.toString()))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden()).andReturn().getResponse();
                                for(var denied:List.of(deniedCreate,deniedRegen))assertThat(mapper.readTree(denied.getContentAsByteArray()).path("data").isNull()).isTrue();
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation42-real-studio-readonly.json"),readOnlyView.toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation42-real-studio-readonly-source.json"),noCreateView.toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation42-real-studio-readonly-create-denied.json"),deniedCreate.getContentAsString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation42-real-studio-readonly-regen-denied.json"),deniedRegen.getContentAsString());
                            }
                            for(String revokedRole:List.of("compare.report.read.own","listing.read","customer.read","agent.workflow.artifact.read")){
                                var allowed=signedRoles.context().allowedOperations().stream().filter(op->!op.equals(revokedRole)).toList();
                                // 即便旧业务管理员标志仍存在，也只能使用已授予的角色权限。
                                try(var revokedScope=AgentAuthorizationScope.open(verifiedComparisonEntry(signedRoles,allowed,pairComposition.authority(),true))){
                                    var refused=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden()).andReturn().getResponse();
                                    assertThat(mapper.readTree(refused.getContentAsByteArray()).path("data").isNull()).isTrue();
                                    assertThat(refused.getContentAsString()).doesNotContain("historyReadAuthorized",report.at("/content/reportId").asText());
                                    if(revokedRole.equals("compare.report.read.own"))java.nio.file.Files.writeString(
                                        java.nio.file.Path.of("target/recommendation42-real-studio-revoked-role.json"),refused.getContentAsString());
                                }
                            }
                            var unknownEntry=verifiedComparisonEntry(signedRoles,signedRoles.context().allowedOperations(),pairComposition.authority(),false);
                            unknownEntry.session().markUnverified();
                            try(var unknownScope=AgentAuthorizationScope.open(unknownEntry)){
                                var unknown=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable()).andReturn().getResponse();
                                assertThat(mapper.readTree(unknown.getContentAsByteArray()).path("data").isNull()).isTrue();
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation42-real-studio-auth-unavailable.json"),unknown.getContentAsString());
                            }
                            assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(1L);
                            System.out.println("COMPARISON42_REAL_VERIFIED_ROLE_SESSION_STUDIO_HISTORY_READONLY_CREATE_REGEN_AND_SOURCE_DENIED_OK");
                            com.fasterxml.jackson.databind.node.ObjectNode regenerateCommand=null;long expectedDomainReports=1L;
                            if(pairComposition.prepareLatest()!=null){
                                // 原正式运行尚不等于当前正式需求，先验证缺精确正式来源不会生成。
                                boolean recovery33=Boolean.getBoolean("recommendation33.composed");
                                regenerateCommand=mapper.createObjectNode().put("requestId",recovery33?"regeneration-33000000-0000-4000-8000-000000000001":"regeneration-31000000-0000-4000-8000-000000000001")
                                    .put("actionId","regenerate-comparison:"+reportSeries).put("expectedContextRevision",1);
                                regenerateCommand.putArray("artifactRefs").addObject().put("seriesId",reportSeries)
                                    .put("revisionId",report.path("revisionId").asText()).put("version",1);
                                regenerateCommand.putObject("input");
                                assertThat(report.path("actions").toString()).contains("REGENERATE_COMPARISON");
                                var beforeFormal=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                    .contentType("application/json").content(regenerateCommand.toString()))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict()).andReturn().getResponse();
                                assertThat(mapper.readTree(beforeFormal.getContentAsByteArray()).path("code").asText()).isEqualTo("FORMAL_DEMAND_UNAVAILABLE");
                                assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(1L);
                                // 由实际 Customer SDK 新匹配、真实正式结束提交；旧运行预算100万，新版本120万。
                                pairComposition.prepareLatest().run();
                                var freshAuth=pairComposition.signed().get();
                                when(authSession.context()).thenReturn(freshAuth.context());when(authSession.snapshot()).thenReturn(freshAuth.snapshot());
                                when(authSession.freshness()).thenReturn(freshAuth.freshness());
                                String originalDiskSeal=null,originalPdfSeal=null;
                                if(recovery33){
                                    String domainOriginal=report.at("/content/reportId").asText();
                                    originalDiskSeal=(String)pairProbe.getClass().getMethod("metadataDigest",String.class).invoke(pairProbe,domainOriginal);
                                    originalPdfSeal=(String)pairProbe.getClass().getMethod("pdfDigest",AuthzResponse.class,String.class).invoke(pairProbe,freshAuth,domainOriginal);
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-original.json"),report.toString());
                                }
                                pairProbe.getClass().getMethod("changePriceForRegeneration").invoke(pairProbe);
                                if(recovery33)verifyPublicationFault(mvc,path,work,regenerateCommand,report,jdbc,1L,"BEFORE",lastGenerationId);
                                var regen=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                    .contentType("application/json").content(regenerateCommand.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var regenReceipt=mapper.readTree(regen.getContentAsByteArray()).path("data");
                                String regeneratedSeries=regenReceipt.at("/artifactRefs/0/seriesId").asText();
                                assertThat(regeneratedSeries).isNotEqualTo(reportSeries);
                                var newer=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+regeneratedSeries))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var newReport=mapper.readTree(newer.getContentAsByteArray()).path("data");
                                String originalId=report.at("/content/reportId").asText(),newId=newReport.at("/content/reportId").asText();
                                assertThat(newId).isNotEqualTo(originalId);
                                assertThat(newReport.at("/content/previousReportId").asText()).isEqualTo(originalId);
                                assertThat(newReport.at("/content/report/previousReportId").asText()).isEqualTo(originalId);
                                assertThat(newReport.at("/content/previousArtifactRef/seriesId").asText()).isEqualTo(reportSeries);
                                assertThat(newReport.at("/content/criteriaHash")).isNotEqualTo(report.at("/content/criteriaHash"));
                                assertThat(newReport.at("/content/report/cards/0/listingRef")).isEqualTo(report.at("/content/report/cards/0/listingRef"));
                                assertThat(newReport.at("/content/report/cards/1/listingRef")).isEqualTo(report.at("/content/report/cards/1/listingRef"));
                                assertThat(newReport.at("/content/report/cards/0/totalPrice/amount").asText()).isEqualTo("1100000");
                                assertThat(newReport.at("/content/report/cards/0/revision").asText()).isEqualTo("listing-v6");
                                assertThat(newReport.at("/content/report").has("criteria")).isFalse();
                                assertThat(newReport.at("/content/recommendationRef")).isEqualTo(report.at("/content/recommendationRef"));
                                var replay=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                    .contentType("application/json").content(regenerateCommand.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                assertThat(mapper.readTree(replay.getContentAsByteArray()).at("/data/artifactRefs/0/seriesId").asText()).isEqualTo(regeneratedSeries);
                                if(recovery33){
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-before-report.json"),newReport.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-before-receipt.json"),regenReceipt.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-before-replay-receipt.json"),mapper.readTree(replay.getContentAsByteArray()).path("data").toString());
                                }
                                var secondCommand=regenerateCommand.deepCopy().put("requestId",recovery33?"regeneration-33000000-0000-4000-8000-000000000002":"regeneration-31000000-0000-4000-8000-000000000002");
                                com.fasterxml.jackson.databind.JsonNode alreadyPublished=recovery33?verifyPublicationFault(mvc,path,work,secondCommand,report,jdbc,2L,"AFTER",lastGenerationId):null;
                                var second=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                    .contentType("application/json").content(secondCommand.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                String secondSeries=mapper.readTree(second.getContentAsByteArray()).at("/data/artifactRefs/0/seriesId").asText();
                                var secondView=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+secondSeries))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var secondReport=mapper.readTree(secondView.getContentAsByteArray()).path("data");
                                assertThat(secondReport.at("/content/reportId").asText()).isNotIn(originalId,newId);
                                assertThat(secondReport.at("/content/report/cards")).isEqualTo(newReport.at("/content/report/cards"));
                                assertThat(secondReport.at("/content/report/previousReportId").asText()).isEqualTo(originalId);
                                expectedDomainReports=3L;
                                assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports);
                                if(recovery33){
                                    assertThat(secondReport.at("/content/reportId")).isEqualTo(alreadyPublished.at("/report/reportId"));
                                    assertThat(secondReport.at("/content/previousReportId")).isEqualTo(alreadyPublished.at("/report/previousReportId"));
                                    var secondReceipt=mapper.readTree(second.getContentAsByteArray()).path("data");
                                    var afterReplay=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                        .contentType("application/json").content(secondCommand.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    assertThat(mapper.readTree(afterReplay.getContentAsByteArray()).path("data")).isEqualTo(secondReceipt);
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-after-report.json"),secondReport.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-after-receipt.json"),secondReceipt.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-after-replay-receipt.json"),mapper.readTree(afterReplay.getContentAsByteArray()).path("data").toString());
                                    var independentCommand=regenerateCommand.deepCopy().put("requestId","regeneration-33000000-0000-4000-8000-000000000003");
                                    var independent=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                        .contentType("application/json").content(independentCommand.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var independentReceipt=mapper.readTree(independent.getContentAsByteArray()).path("data");
                                    var independentView=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+independentReceipt.at("/artifactRefs/0/seriesId").asText()))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var independentReport=mapper.readTree(independentView.getContentAsByteArray()).path("data");
                                    assertThat(independentReport.at("/content/reportId").asText()).isNotIn(originalId,newId,secondReport.at("/content/reportId").asText());
                                    assertThat(independentReport.at("/content/report/previousReportId").asText()).isEqualTo(originalId);
                                    assertThat(independentReport.at("/content/report/cards")).isEqualTo(secondReport.at("/content/report/cards"));
                                    expectedDomainReports++;
                                    assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports);
                                    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_artifact_series WHERE artifact_type='listing.comparison'",Long.class)).isEqualTo(expectedDomainReports);
                                    assertThat(pairProbe.getClass().getMethod("metadataDigest",String.class).invoke(pairProbe,originalId)).isEqualTo(originalDiskSeal);
                                    assertThat(pairProbe.getClass().getMethod("pdfDigest",AuthzResponse.class,String.class).invoke(pairProbe,freshAuth,originalId)).isEqualTo(originalPdfSeal);
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-final-old-history.json"),readRecoveryOriginal(mvc,report).toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-independent-report.json"),independentReport.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation33-real-studio-independent-receipt.json"),independentReceipt.toString());
                                    System.out.println("COMPARISON33_REAL_STUDIO_PRE_POST_ATOMIC_FAILURE_503_NO_RECEIPT_COLD_RECOVERY_SAME_KEY_SAME_ID_INDEPENDENT_OLD_JSON_PDF_OK");
                                }
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-real-studio-original.json"),report.toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-real-studio-new.json"),newReport.toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-real-studio-second.json"),secondReport.toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-real-studio-receipt.json"),regenReceipt.toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-real-studio-replay-receipt.json"),mapper.readTree(replay.getContentAsByteArray()).path("data").toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-real-studio-second-receipt.json"),mapper.readTree(second.getContentAsByteArray()).path("data").toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-real-studio-no-formal.json"),beforeFormal.getContentAsString());
                                System.out.println("COMPARISON31_REAL_STUDIO_CURRENT_FORMAL_DEMAND_NEW_PRICE_SAME_IDS_TWO_INSTANCES_IDEMPOTENT_OLD_PRESERVED_OK");
                            }
                            if(Boolean.getBoolean("recommendation21.composed")){
                                assertThat(report.path("historyReadAuthorized").asBoolean()).isTrue();
                                var currentFresh=report.at("/content/report/freshness");
                                assertThat(currentFresh.path("state").asText()).isEqualTo("CURRENT");
                                assertThat(currentFresh.has("notice")).isFalse();
                                var currentChecked=java.time.Instant.parse(currentFresh.path("checkedAt").textValue());
                                String storedComparison=jdbc.queryForObject("SELECT content_json FROM studio_artifact_revision WHERE series_id=? AND version_no=1",String.class,reportSeries);
                                var originalFacts=(com.fasterxml.jackson.databind.node.ObjectNode)report.path("content").deepCopy();
                                ((com.fasterxml.jackson.databind.node.ObjectNode)originalFacts.path("report")).remove("freshness");
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation22-real-studio-current.json"),report.toString());
                                pairProbe.getClass().getMethod("changePriceAndTakeOffline").invoke(pairProbe);
                                if(regenerateCommand!=null){
                                    var off=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                        .contentType("application/json").content(regenerateCommand.deepCopy().put("requestId","regeneration-31000000-0000-4000-8000-000000000003").toString()))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict()).andReturn().getResponse();
                                    assertThat(mapper.readTree(off.getContentAsByteArray()).path("code").asText()).isEqualTo("REGENERATION_UNAVAILABLE");
                                    assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports);
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-real-studio-off-sale.json"),off.getContentAsString());
                                    if(Boolean.getBoolean("recommendation32.composed")){
                                        var unavailableBody=mapper.readTree(off.getContentAsByteArray());
                                        assertThat(unavailableBody.path("message").asText()).isEqualTo("原房源已不在售，无法重新生成；请另起对比。");
                                        assertThat(unavailableBody.path("data").isNull()).isTrue();
                                        String failedRequest="regeneration-31000000-0000-4000-8000-000000000003";
                                        var noReceipt=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work+"/commands/"+failedRequest))
                                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound()).andReturn().getResponse();
                                        var repeatedOff=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                            .contentType("application/json").content(regenerateCommand.deepCopy().put("requestId",failedRequest).toString()))
                                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict()).andReturn().getResponse();
                                        assertThat(mapper.readTree(repeatedOff.getContentAsByteArray())).isEqualTo(unavailableBody);
                                        regenerationResponseFault.set("WRONG_REPORT");
                                        var wrongReport=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                            .contentType("application/json").content(regenerateCommand.deepCopy().put("requestId","regeneration-32000000-0000-4000-8000-000000000001").toString()))
                                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable()).andReturn().getResponse();
                                        assertThat(mapper.readTree(wrongReport.getContentAsByteArray()).path("code").asText()).isEqualTo("STUDIO_DEPENDENCY_UNAVAILABLE");
                                        assertThat(wrongReport.getContentAsString()).doesNotContain("原房源已不在售","请另起对比","reportId");
                                        regenerationResponseFault.set("NOTICE");
                                        var alteredNotice=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                            .contentType("application/json").content(regenerateCommand.deepCopy().put("requestId","regeneration-32000000-0000-4000-8000-000000000002").toString()))
                                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict()).andReturn().getResponse();
                                        assertThat(mapper.readTree(alteredNotice.getContentAsByteArray())).isEqualTo(unavailableBody);
                                        regenerationResponseFault.set("AUTH_RECHECK");
                                        var authRecheck=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                            .contentType("application/json").content(regenerateCommand.deepCopy().put("requestId","regeneration-32000000-0000-4000-8000-000000000004").toString()))
                                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable()).andReturn().getResponse();
                                        regenerationResponseFault.set("NONE");
                                        pairProbe.getClass().getMethod("historyFailure",String.class).invoke(pairProbe,"NONE");
                                        assertThat(mapper.readTree(authRecheck.getContentAsByteArray()).path("code").asText()).isEqualTo("AUTHORIZATION_UNAVAILABLE");
                                        assertThat(authRecheck.getContentAsString()).doesNotContain("原房源已不在售","请另起对比","reportId");
                                        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_artifact_series WHERE artifact_type='listing.comparison'",Long.class)).isEqualTo(expectedDomainReports);
                                        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_command WHERE work_id=? AND request_id IN (?,?,?,?)",Long.class,work,failedRequest,"regeneration-32000000-0000-4000-8000-000000000001","regeneration-32000000-0000-4000-8000-000000000002","regeneration-32000000-0000-4000-8000-000000000004")).isZero();
                                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-auth-unavailable-command.json"),authRecheck.getContentAsString());
                                        assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports);
                                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-off-sale.json"),off.getContentAsString());
                                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-no-receipt.json"),noReceipt.getContentAsString());
                                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-wrong-report.json"),wrongReport.getContentAsString());
                                        System.out.println("COMPARISON32_REAL_STUDIO_OFF_SALE_EXACT_ERROR_NO_RECEIPT_NO_NEW_REPORT_WRONG_RESPONSE_DENIED_OK");
                                    }
                                }
                                var changed=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var history=mapper.readTree(changed.getContentAsByteArray()).path("data");
                                assertThat(history.path("historyReadAuthorized").asBoolean()).isTrue();
                                assertThat(history.at("/freshness/status").asText()).isEqualTo("STALE");
                                var changedFresh=history.at("/content/report/freshness");
                                assertThat(changedFresh.path("state").asText()).isEqualTo("CHANGED");
                                assertThat(changedFresh.path("notice").asText()).isEqualTo(com.bkanent.common.listing.ComparisonFreshness.CHANGED_NOTICE);
                                assertThat(java.time.Instant.parse(changedFresh.path("checkedAt").textValue())).isAfterOrEqualTo(currentChecked);
                                assertThat(history.at("/freshness/reasons").isEmpty()).isTrue();
                                var changedFacts=(com.fasterxml.jackson.databind.node.ObjectNode)history.path("content").deepCopy();
                                ((com.fasterxml.jackson.databind.node.ObjectNode)changedFacts.path("report")).remove("freshness");
                                assertThat(changedFacts).isEqualTo(originalFacts);
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation21-real-studio-history.json"),history.toString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation22-real-studio-changed.json"),history.toString());
                                if(Boolean.getBoolean("recommendation32.composed")){
                                    assertThat(history.path("seriesId")).isEqualTo(report.path("seriesId"));
                                    assertThat(history.path("revisionId")).isEqualTo(report.path("revisionId"));
                                    assertThat(history.path("version")).isEqualTo(report.path("version"));
                                    assertThat(history.at("/content/reportId")).isEqualTo(report.at("/content/reportId"));
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-old-history.json"),history.toString());
                                    // 独立现行 CREATE_PAIR 只接受经纪人重新明确的在售选项；此前失败不会替换原报告。
                                    pairProbe.getClass().getMethod("prepareExplicitNewComparison").invoke(pairProbe);
                                    var availableSelection=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(resource))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var availableSelectionView=mapper.readTree(availableSelection.getContentAsByteArray()).path("data");
                                    assertThat(availableSelectionView.path("actions").toString()).contains("CREATE_COMPARISON_PAIR","AVAILABLE");
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-explicit-new-source.json"),availableSelectionView.toString());
                                    var freshCandidatesResponse=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(resource+"/recommendation-candidates").param("version","1"))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var freshItems=mapper.readTree(freshCandidatesResponse.getContentAsByteArray()).path("data");
                                    assertThat(freshItems.path("items").size()).isEqualTo(2);
                                    assertThat(freshItems.toString()).contains("\"93\"","\"95\"").doesNotContain("\"91\"");
                                    var explicitChoice=command.deepCopy().put("requestId","explicit-new-pair-32");
                                    var picks=explicitChoice.withObject("/input").putArray("selection");
                                    for(var item:freshItems.path("items"))picks.addObject().put("expectedRevision",item.path("listingVersion").asText()).set("listingRef",item.path("listingRef"));
                                    var explicitResponse=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                        .contentType("application/json").content(explicitChoice.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var explicitReceipt=mapper.readTree(explicitResponse.getContentAsByteArray()).path("data");
                                    var explicitView=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+explicitReceipt.at("/artifactRefs/0/seriesId").asText()))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var explicitReport=mapper.readTree(explicitView.getContentAsByteArray()).path("data");
                                    assertThat(explicitReport.at("/content/reportId")).isNotEqualTo(report.at("/content/reportId"));
                                    assertThat(explicitReport.path("content").has("previousReportId")).isFalse();
                                    assertThat(explicitReport.at("/content/selection")).isEqualTo(picks);
                                    expectedDomainReports++;
                                    assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports);
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-explicit-new.json"),explicitReport.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-explicit-new-candidates.json"),freshItems.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-explicit-new-receipt.json"),explicitReceipt.toString());
                                    System.out.println("COMPARISON32_REAL_STUDIO_OLD_REPORT_ID_REVISION_UNCHANGED_EXPLICIT_NEW_PAIR_ONLY_OK");
                                }
                                if(Boolean.getBoolean("recommendation22.composed")){
                                    pairProbe.getClass().getMethod("historyFailure",String.class).invoke(pairProbe,"OBSERVATION");
                                    var rereadUnknown=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var unknown=mapper.readTree(rereadUnknown.getContentAsByteArray()).path("data");
                                    assertThat(unknown.path("historyReadAuthorized").asBoolean()).isTrue();
                                    var unknownFresh=unknown.at("/content/report/freshness");
                                    assertThat(unknownFresh.path("state").asText()).isEqualTo("UNVERIFIED");
                                    assertThat(unknownFresh.path("notice").asText()).isEqualTo(com.bkanent.common.listing.ComparisonFreshness.UNVERIFIED_NOTICE);
                                    assertThat(java.time.Instant.parse(unknownFresh.path("checkedAt").textValue()))
                                        .isAfterOrEqualTo(java.time.Instant.parse(changedFresh.path("checkedAt").textValue()));
                                    assertThat(unknown.at("/freshness/reasons").isEmpty()).isTrue();
                                    var unknownFacts=(com.fasterxml.jackson.databind.node.ObjectNode)unknown.path("content").deepCopy();
                                    ((com.fasterxml.jackson.databind.node.ObjectNode)unknownFacts.path("report")).remove("freshness");
                                    assertThat(unknownFacts).isEqualTo(originalFacts);
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation22-real-studio-unverified.json"),unknown.toString());
                                    pairProbe.getClass().getMethod("historyFailure",String.class).invoke(pairProbe,"AUTHORIZATION");
                                    var unavailable=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable()).andReturn().getResponse();
                                    var deniedBody=mapper.readTree(unavailable.getContentAsByteArray());
                                    assertThat(deniedBody.path("code").asText()).isEqualTo("AUTHORIZATION_UNAVAILABLE");
                                    assertThat(deniedBody.path("data").isNull()).isTrue();
                                    assertThat(unavailable.getContentAsString()).doesNotContain("950000","合成房源","historyReadAuthorized");
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation22-real-studio-auth-unavailable.json"),unavailable.getContentAsString());
                                    pairProbe.getClass().getMethod("historyFailure",String.class).invoke(pairProbe,"NONE");
                                }
                                var reselect=command.deepCopy().put("requestId","recheck-new-selection-21");
                                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                  .contentType("application/json").content(reselect.toString()))
                                  .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
                                // 原选择第一套新版本即使已明确复核，第二套下架仍拒绝新对比。
                                reselect.put("requestId","recheck-off-sale-21");
                                reselect.withObject("/input/selection/0").put("expectedRevision","listing-v6");
                                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                  .contentType("application/json").content(reselect.toString()))
                                  .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
                                pairProbe.getClass().getMethod("revokeSource").invoke(pairProbe);
                                if(Boolean.getBoolean("recommendation32.composed")){
                                    var noLongerAuthorized=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                        .contentType("application/json").content(regenerateCommand.deepCopy().put("requestId","regeneration-32000000-0000-4000-8000-000000000003").toString()))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden()).andReturn().getResponse();
                                    assertThat(mapper.readTree(noLongerAuthorized.getContentAsByteArray()).path("code").asText()).isNotEqualTo("REGENERATION_UNAVAILABLE");
                                    assertThat(noLongerAuthorized.getContentAsString()).doesNotContain("reportId","原房源已不在售","请另起对比");
                                    assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports);
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-real-studio-revoked-command.json"),noLongerAuthorized.getContentAsString());
                                    System.out.println("COMPARISON32_REAL_STUDIO_TRUE_REVOKE_NOT_BUSINESS_UNAVAILABLE_NO_NEW_REPORT_OK");
                                }
                                var revoked=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden()).andReturn().getResponse();
                                assertThat(revoked.getContentAsString()).doesNotContain("950000","合成房源");
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation21-real-studio-denied.json"),revoked.getContentAsString());
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation22-real-studio-denied.json"),revoked.getContentAsString());
                                assertThat(jdbc.queryForObject("SELECT content_json FROM studio_artifact_revision WHERE series_id=? AND version_no=1",String.class,reportSeries)).isEqualTo(storedComparison);
                                assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports);
                                if(Boolean.getBoolean("recommendation22.composed"))System.out.println("COMPARISON22_REAL_STUDIO_CURRENT_CHANGED_UNVERIFIED_AUTH_UNAVAILABLE_REVOKED_ORIGINAL_FACTS_NO_WRITE_OK");
                                System.out.println("COMPARISON21_REAL_STUDIO_HISTORY_CHANGED_ORIGINAL_AND_REVOKED_DENIED_OK");
                                // 4.1 原通用 2–6 命令真实关联领域报告；旧无领域编号的存量工件单独回看，不补造。
                                pairProbe.getClass().getMethod("prepareLegacyStudio").invoke(pairProbe);
                                var legacyAuth=pairComposition.signed().get();
                                when(listingReader.source(any())).thenCallRealMethod();
                                when(listingReader.sourceRef(any())).thenCallRealMethod();
                                when(listingReader.publicListing(any())).thenCallRealMethod();
                                when(listingReader.readCurrent(eq("123"),anyList())).thenAnswer(inv->{
                                    List<com.bkanent.common.listing.ListingRef> legacyRefs=inv.getArgument(1);
                                    return pairProbe.getClass().getMethod("legacyRead",AuthzResponse.class,List.class,Map.class)
                                        .invoke(pairProbe,legacyAuth,legacyRefs.stream().map(r->
                                            new com.bkanent.common.listing.ListingSourceVersionRef(r,null)).toList(),null);
                                });
                                when(listingReader.readExpected(eq("123"),anyList(),anyMap())).thenAnswer(inv->
                                    pairProbe.getClass().getMethod("legacyRead",AuthzResponse.class,List.class,Map.class)
                                        .invoke(pairProbe,legacyAuth,inv.getArgument(1),inv.getArgument(2)));
                                var legacyCreate=mapper.createObjectNode().put("requestId","legacy-comparison-23").put("goal","存量通用房源对比");
                                var legacyCtx=legacyCreate.putObject("context");var legacyIds=legacyCtx.putArray("refs");
                                for(int i=21;i<=26;i++)legacyIds.addObject().put("type","listing").put("id",Integer.toString(i)).put("sourceSystem","legacy-local");
                                legacyCtx.putObject("criteria");
                                var madeLegacy=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                                    .contentType("application/json").content(legacyCreate.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var legacyWork=mapper.readTree(madeLegacy.getContentAsByteArray()).at("/data/workId").asText();
                                var load=mapper.createObjectNode().put("requestId","legacy-load-23").put("actionId","load-context-listings").put("expectedContextRevision",1);
                                var loaded=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+legacyWork+"/commands")
                                    .contentType("application/json").content(load.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var legacySeries=mapper.readTree(loaded.getContentAsByteArray()).at("/data/artifactRefs/0/seriesId").asText();
                                var loadedDetails=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+legacySeries))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var legacyDetail=mapper.readTree(loadedDetails.getContentAsByteArray()).path("data");
                                assertThat(legacyDetail.at("/content/items").size()).isEqualTo(6);
                                assertThat(legacyDetail.at("/actions/0/kind").asText()).isEqualTo("COMPARE_LISTINGS");
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-source.json"),legacyDetail.toString());
                                String firstGenericSeries=null,firstGenericId=null,oldLegacySeries=null;com.fasterxml.jackson.databind.JsonNode firstGeneric=null,firstRequest=null;
                                for(int count=2;count<=6;count++){
                                    var compare=mapper.createObjectNode().put("requestId",String.format("comparison-create-41000000-0000-4000-8000-%012d",count))
                                        .put("actionId","compare:"+legacySeries).put("expectedContextRevision",1);
                                    compare.putArray("artifactRefs").addObject().put("seriesId",legacySeries)
                                        .put("revisionId",legacyDetail.path("revisionId").asText()).put("version",1);
                                    var compareInput=compare.putObject("input");var ids=compareInput.putArray("listingIds");var versions=compareInput.putArray("sourceVersions");
                                    for(int i=0;i<count;i++){
                                        var item=legacyDetail.at("/content/items/"+i);ids.add(item.path("id").asText());
                                        versions.addObject().put("id",item.path("id").asText()).put("sourceRevision",item.path("sourceRevision").asText());
                                    }
                                    String receiptPath=path+"/"+legacyWork+"/commands/"+compare.path("requestId").asText();
                                    if(count==2){
                                        long beforeReports=(Long)pairProbe.getClass().getMethod("stored").invoke(pairProbe);
                                        long beforeArtifacts=jdbc.queryForObject("SELECT COUNT(*) FROM studio_artifact_series WHERE work_id=?",Long.class,legacyWork);
                                        var invalidContext=compare.deepCopy().put("expectedContextRevision",2);
                                        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+legacyWork+"/commands")
                                            .contentType("application/json").content(invalidContext.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
                                        var invalidBase=compare.deepCopy();invalidBase.withObject("/artifactRefs/0").put("revisionId","foreign-revision");
                                        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+legacyWork+"/commands")
                                            .contentType("application/json").content(invalidBase.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
                                        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands")
                                            .contentType("application/json").content(compare.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
                                        assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(beforeReports);
                                        pairProbe.getClass().getMethod("failGenericHistoryOnce").invoke(pairProbe);
                                        var failed=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+legacyWork+"/commands")
                                            .contentType("application/json").content(compare.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable()).andReturn().getResponse();
                                        var missing=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(receiptPath))
                                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound()).andReturn().getResponse();
                                        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_artifact_series WHERE work_id=?",Long.class,legacyWork)).isEqualTo(beforeArtifacts);
                                        assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(beforeReports+1);
                                        firstGenericId=(String)pairProbe.getClass().getMethod("lastGenericReportId").invoke(pairProbe);
                                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-failure.json"),failed.getContentAsString());
                                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-no-receipt.json"),missing.getContentAsString());
                                    }
                                    var legacyReceipt=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+legacyWork+"/commands")
                                        .contentType("application/json").content(compare.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var compareSeries=mapper.readTree(legacyReceipt.getContentAsByteArray()).at("/data/artifactRefs/0/seriesId").asText();
                                    var legacyReport=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+compareSeries))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var legacyView=mapper.readTree(legacyReport.getContentAsByteArray()).path("data");
                                    assertThat(legacyView.path("historyReadAuthorized").asBoolean()).isTrue();
                                    assertThat(legacyView.at("/content/columns").size()).isEqualTo(count);
                                    assertThat(legacyView.at("/content/freshness/state").asText()).isEqualTo("CURRENT");
                                    assertThat(legacyView.path("content").has("report")).isFalse();
                                    assertThat(legacyView.path("content").has("cards")).isFalse();
                                    assertThat(legacyView.at("/content/comparisonMode").asText()).isEqualTo("GENERIC_DOMAIN");
                                    var linkedId=legacyView.at("/content/reportId").asText();assertThat(linkedId).matches("[a-f0-9]{32}");
                                    if(count==2)assertThat(linkedId).isEqualTo(firstGenericId);
                                    assertThat(legacyView.path("actions").size()).isZero();
                                    var domainReport=(com.fasterxml.jackson.databind.JsonNode)pairProbe.getClass().getMethod("genericReport",AuthzResponse.class,String.class)
                                        .invoke(pairProbe,legacyAuth,linkedId);
                                    assertThat(domainReport.path("reportId")).isEqualTo(legacyView.at("/content/reportId"));
                                    assertThat(domainReport.path("rulesVersion")).isEqualTo(legacyView.at("/content/rulesVersion"));
                                    assertThat(domainReport.path("createdAt")).isEqualTo(legacyView.at("/content/createdAt"));
                                    assertThat(domainReport.path("sources").size()).isEqualTo(count);
                                    for(int index=0;index<count;index++){
                                        var actual=domainReport.at("/sources/"+index);var column=legacyView.at("/content/columns/"+index);
                                        assertThat(actual.at("/listingRef/sourceSystem")).isEqualTo(column.path("sourceSystem"));
                                        assertThat(actual.at("/listingRef/sourceId")).isEqualTo(column.path("sourceId"));
                                        assertThat(actual.path("revision")).isEqualTo(column.path("sourceRevision"));
                                        assertThat(actual.path("contentHash")).isEqualTo(column.path("contentHash"));
                                    }
                                    var receiptView=mapper.readTree(legacyReceipt.getContentAsByteArray()).path("data");
                                    assertThat(receiptView.path("requestId")).isEqualTo(compare.path("requestId"));
                                    assertThat(receiptView.path("workId").asText()).isEqualTo(legacyWork);
                                    assertThat(legacyView.path("contextRevision").asInt()).isEqualTo(1);
                                    assertThat(legacyView.at("/content/baseArtifactRef")).isEqualTo(compare.at("/artifactRefs/0"));
                                    var queried=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(receiptPath))
                                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    var replay=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+legacyWork+"/commands")
                                        .contentType("application/json").content(compare.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                    assertThat(mapper.readTree(queried.getContentAsByteArray()).path("data")).isEqualTo(receiptView);
                                    assertThat(mapper.readTree(replay.getContentAsByteArray()).path("data")).isEqualTo(receiptView);
                                    if(count==2){
                                        firstGenericSeries=compareSeries;firstGeneric=legacyView;firstRequest=compare;
                                        // 从已保存原回执模拟错误修订号，GET 不得宣告另一工件版本成功。
                                        String originalReceipt=jdbc.queryForObject("SELECT receipt_json FROM studio_command WHERE work_id=? AND request_id=?",String.class,legacyWork,compare.path("requestId").asText());
                                        var wrongReceipt=(com.fasterxml.jackson.databind.node.ObjectNode)receiptView.deepCopy();
                                        wrongReceipt.withObject("/artifactRefs/0").put("revisionId","foreign-revision");
                                        jdbc.update("UPDATE studio_command SET receipt_json=? WHERE work_id=? AND request_id=?",wrongReceipt.toString(),legacyWork,compare.path("requestId").asText());
                                        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(receiptPath))
                                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
                                        jdbc.update("UPDATE studio_command SET receipt_json=? WHERE work_id=? AND request_id=?",originalReceipt,legacyWork,compare.path("requestId").asText());
                                        var otherBody=compare.deepCopy();otherBody.withArray("/input/listingIds").remove(1);
                                        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+legacyWork+"/commands")
                                            .contentType("application/json").content(otherBody.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
                                    }
                                    // 只生成一份显式旧格式历史样本：沿用真实原快照，不填入任何新领域关联。
                                    if(count==3){
                                        var historical=new com.bkanent.agent.studio.StudioJson(mapper);
                                        var oldContent=historical.read(legacyView.path("content").toString());
                                        for(var key:List.of("comparisonMode","reportId","rulesVersion","createdAt","freshness"))oldContent.remove(key);
                                        var oldSources=historical.objects(mapper.convertValue(legacyView.path("sourceRefs"),java.util.List.class));
                                        var oldRef=(Map<String,Object>)repository.transaction(()->org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                                            artifacts,"create","123",legacyWork,null,null,"listing.comparison","存量原表",oldContent,oldSources,1L,"COMMAND"));
                                        oldLegacySeries=oldRef.get("seriesId").toString();
                                        var oldResponse=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+oldLegacySeries).param("version","1"))
                                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                        var oldView=mapper.readTree(oldResponse.getContentAsByteArray()).path("data");
                                        assertThat(oldView.path("historyReadAuthorized").asBoolean()).isTrue();
                                        assertThat(oldView.path("content").has("reportId")).isFalse();
                                        assertThat(oldView.at("/content/rows")).isEqualTo(legacyView.at("/content/rows"));
                                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-legacy-history.json"),oldView.toString());
                                    }
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-domain-"+count+".json"),domainReport.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-receipt-"+count+".json"),receiptView.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-command-"+count+".json"),compare.toString());
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-detail-"+count+".json"),legacyView.toString());
                                    for(var column:legacyView.at("/content/columns"))
                                        for(var row:legacyView.at("/content/rows"))
                                            assertThat(row.path("values").has(column.path("sourceKey").asText())).isTrue();
                                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation23-real-studio-legacy-"+count+".json"),legacyView.toString());
                                }
                                assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports+5);
                                String firstStored=jdbc.queryForObject("SELECT content_json FROM studio_artifact_revision WHERE series_id=? AND version_no=1",String.class,firstGenericSeries);
                                String linkedFirst=(String)pairProbe.getClass().getMethod("metadataDigest",String.class).invoke(pairProbe,firstGenericId);
                                pairProbe.getClass().getMethod("changeLegacyStudio").invoke(pairProbe);
                                var changedGeneric=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+firstGenericSeries).param("version","1"))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                var changedGenericView=mapper.readTree(changedGeneric.getContentAsByteArray()).path("data");
                                assertThat(changedGenericView.at("/content/freshness/state").asText()).isEqualTo("CHANGED");
                                assertThat(changedGenericView.at("/content/rows")).isEqualTo(firstGeneric.at("/content/rows"));
                                assertThat(changedGenericView.at("/content/reportId")).isEqualTo(firstGeneric.at("/content/reportId"));
                                assertThat(changedGenericView.at("/content/columns")).isEqualTo(firstGeneric.at("/content/columns"));
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-changed.json"),changedGenericView.toString());
                                var changedOld=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+oldLegacySeries).param("version","1"))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                                assertThat(mapper.readTree(changedOld.getContentAsByteArray()).at("/data/content/freshness/state").asText()).isEqualTo("CHANGED");
                                pairProbe.getClass().getMethod("revokeLegacyStudio").invoke(pairProbe);
                                var deniedGeneric=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+firstGenericSeries).param("version","1"))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden()).andReturn().getResponse();
                                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+legacyWork+"/commands/"+firstRequest.path("requestId").asText()))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
                                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+oldLegacySeries).param("version","1"))
                                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
                                assertThat(deniedGeneric.getContentAsString()).doesNotContain(firstGenericId);
                                assertThat(jdbc.queryForObject("SELECT content_json FROM studio_artifact_revision WHERE series_id=? AND version_no=1",String.class,firstGenericSeries)).isEqualTo(firstStored);
                                assertThat(pairProbe.getClass().getMethod("metadataDigest",String.class).invoke(pairProbe,firstGenericId)).isEqualTo(linkedFirst);
                                assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(expectedDomainReports+5);
                                java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation41-real-generic-denied.json"),deniedGeneric.getContentAsString());
                                System.out.println("COMPARISON41_REAL_GENERIC_DOMAIN_2_3_4_5_6_REPORT_IDS_VERSIONS_WORK_RECEIPTS_ROLLBACK_RETRY_LEGACY_HISTORY_REVOKE_OK");

                            }
                            System.out.println("COMPARISON13_REAL_STUDIO_PROJECT_SIGNED_CUSTOMER_SOURCE_REAL_LISTING_PAGE_PAIR_REPORT_PERSISTENCE_AND_REPLAY_OK");
                        }
                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation12-studio-artifact.json"),view.toString());
                        System.out.println("COMPARISON12_REAL_STUDIO_GRAPH_FORMAL_POINTER_PERSISTENCE_READ_OK");
                    }
                }
                System.out.println("CUSTOMER45_REAL_STUDIO_NEW_APPROVAL_GRAPH_PROJECT_SELECTED_CUSTOMER_SDK_H2_BOUND_RECORD_OK");
                if(pairComposition!=null&&Boolean.getBoolean("recommendation43.composed"))
                    verifyTemporaryComparison43(mvc,path,jdbc,repository,works,artifacts,commands,listingReader,async,transport,credentials);
                return;
            }
            var expected=Map.of("match","MATCHED","zero","NO_MATCH","wait","WAITING_HUMAN","failure","FAILED","denied","FAILED");
            var runOutcomes=new LinkedHashMap<String,String>();
            for(var item:expected.entrySet()){
                scenario.set(item.getKey());
                var create=mapper.createObjectNode().put("requestId","compose-create-"+item.getKey()).put("goal","受控原单匹配");
                var workContext=create.putObject("context");
                workContext.putArray("refs").addObject().put("type","customer").put("id","denied".equals(item.getKey())?"2":"1");
                workContext.putObject("criteria");
                var created=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                        .contentType("application/json").content(create.toString()))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                String work=mapper.readTree(created.getContentAsByteArray()).at("/data/workId").asText();
                var input=mapper.createObjectNode().put("requestId","compose-call-"+item.getKey()).put("mode","NEW")
                        .put("message","wait".equals(item.getKey())?"需要匹配房源":"行政区编码440106，预算不超过100万")
                        .put("expectedContextRevision",1).put("action","customer.listings.match");
                input.putArray("baseArtifactRefs");
                var accepted=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                        .contentType("application/json").content(input.toString()))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                var initial=mapper.readTree(accepted.getContentAsByteArray()).path("data");
                assertThat(initial.path("rawStatus").asText()).isEqualTo("WAITING_USER_APPROVAL");
                String run=initial.path("runId").asText(),sessionId=initial.path("sessionId").asText();
                var approval=state(run).pendingApproval;
                assertThat(store.find(run,CustomerMatchRunProjection.CALL).status()).isEqualTo("PENDING");
                var response=runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(approval.approvalId(),run,sessionId,
                        com.bkanent.common.agent.ApprovalStatus.APPROVED,"123",null,"trace",approval.subjectVersion()));
                String outcome=item.getValue();runOutcomes.put(run,outcome);
                String status=switch(outcome){case "MATCHED","NO_MATCH"->"COMPLETED";case "WAITING_HUMAN"->"WAITING_USER_INPUT";default->"FAILED";};
                assertThat(response.status()).as(item.getKey()).isEqualTo(status);
                var projected=(com.fasterxml.jackson.databind.JsonNode)mapper.valueToTree(response.governanceMetadata().get("customerMatch"));
                assertThat(projected.path("outcome").asText()).isEqualTo(outcome);
                var reread=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
                var active=mapper.readTree(reread.getContentAsByteArray()).at("/data/activeRun");
                assertThat(active.path("runId").asText()).isEqualTo(run);
                assertThat(active.path("rawStatus").asText()).isEqualTo(status);
                assertThat(active.path("customerMatch")).isEqualTo(projected);
                assertThat(active.at("/customerMatchCall/status").asText()).isEqualTo("COMPLETED");
                assertThat(query.findWorkflow(run,"123").orElseThrow().workflowStatus()).isEqualTo(status);
                assertThat(mapper.readTree(store.find(run,CustomerMatchRunProjection.CALL).result())).isEqualTo(projected);
                if("COMPLETED".equals(status)){
                    var original=detail.apply(run,sessionId);
                    assertThat(original.path("outcome").asText()).isEqualTo(outcome);
                    assertThat(original.path("matchRecordId").asText()).startsWith("match-");
                    assertThat(original.path("matches").size()).isEqualTo(projected.path("candidateCount").asInt());
                    assertThat(active.at("/customerMatch/recordId").asText()).isEqualTo(original.path("matchRecordId").asText());
                    assertThat(active.toString()).doesNotContain("effectiveCriteria");
                }else{
                    assertThat(projected.has("candidateCount")).isFalse();
                    if("denied".equals(item.getKey()))assertThat(projected.path("code").asText()).isEqualTo("PERMISSION_DENIED");
                    if("failure".equals(item.getKey()))assertThat(projected.path("code").asText()).isEqualTo("DEPENDENCY_UNAVAILABLE");
                }
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_run",Integer.class)).isEqualTo(5);
            verify(transport,times(5)).exchangeCustomerMatch(anyString(),anyString(),any());
            verifyNoInteractions(model);
            var captured=org.mockito.ArgumentCaptor.forClass(com.bkanent.common.agent.SessionStreamEvent.class);
            verify(events,atLeast(1)).publish(captured.capture());
            for(var item:runOutcomes.entrySet()){
                String type=switch(item.getValue()){case "MATCHED","NO_MATCH"->"supervisor.completed";case "WAITING_HUMAN"->"supervisor.waiting_user_input";default->"supervisor.failed";};
                var observed=captured.getAllValues().stream().filter(event->item.getKey().equals(event.taskId())&&type.equals(event.eventType())).toList();
                assertThat(observed).hasSize(1);
                assertThat(mapper.valueToTree(observed.get(0).metadata().get("customerMatch")).path("outcome").asText()).isEqualTo(item.getValue());
            }
            assertThat(captured.getAllValues().stream().filter(e->"supervisor.completed".equals(e.eventType())).count()).isEqualTo(2);
            System.out.println("CUSTOMER31_COMPOSED_REAL_STUDIO_GRAPH_CUSTOMER_SDK_H2_RECORD_FIVE_OUTCOMES_CURRENT_DETAIL_OK");
            // 同原Studio首次无历史WAIT补问；原五分支以上已逐项验证，独立第六工作只一次最终匹配。
            scenario.set("wait-resume");
            var create=mapper.createObjectNode().put("requestId","compose-create-original-wait").put("goal","原补问匹配");
            var workContext=create.putObject("context");workContext.putArray("refs").addObject().put("type","customer").put("id","1");workContext.putObject("criteria");
            var made=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).contentType("application/json").content(create.toString()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            String work=mapper.readTree(made.getContentAsByteArray()).at("/data/workId").asText();
            var input=mapper.createObjectNode().put("requestId","compose-original-wait-call").put("mode","NEW")
                    .put("message","预算上限300万").put("expectedContextRevision",1).put("action","customer.listings.match");
            input.putArray("baseArtifactRefs");
            var first=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(input.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var initial=mapper.readTree(first.getContentAsByteArray()).path("data");
            String run=initial.path("runId").asText(),sessionId=initial.path("sessionId").asText();
            var approval=state(run).pendingApproval;
            var waiting=runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(approval.approvalId(),run,sessionId,
                    com.bkanent.common.agent.ApprovalStatus.APPROVED,"123",null,"trace",approval.subjectVersion()));
            assertThat(waiting.status()).isEqualTo("WAITING_USER_INPUT");
            var currentWaitView=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            assertThat(mapper.readTree(currentWaitView.getContentAsByteArray()).at("/data/activeRun/matchingContinuationAvailable").asBoolean()).isTrue();
            var current=runtimeDetail.apply(run,sessionId);
            assertThat(current.path("runId").asText()).isEqualTo(run);assertThat(current.path("runtimeRevision").asText()).isEqualTo("1");
            assertThat(current.at("/criteria/budgetUpperYuan").asText()).isEqualTo("3000000");
            assertThat(current.at("/missingFields/0").asText()).isEqualTo("regionRefs");
            var continuation=mapper.createObjectNode().put("requestId","compose-real-answer").put("mode","CONTINUE")
                    .put("continueRunId",run).put("message","确认补充当前明确区域").put("expectedContextRevision",1);
            continuation.putArray("baseArtifactRefs");
            continuation.putObject("matchingAnswers").put("runtimeRef",current.path("runtimeRef").asText())
                    .putObject("criteria").put("budgetUpperYuan","3000000").putArray("regionRefs").add("440106");
            var wrong=continuation.deepCopy().put("requestId","compose-wrong-runtime");
            wrong.withObject("/matchingAnswers").put("runtimeRef","unrelated-runtime");
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs").contentType("application/json").content(wrong.toString()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
            assertThat(deferredContinuation.get()).isNull();
            var accepted=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                     .contentType("application/json").content(continuation.toString())).andReturn().getResponse();
            assertThat(accepted.getStatus()).as("原等待确认响应：%s",mapper.readTree(accepted.getContentAsByteArray()).path("code").asText()).isEqualTo(200);
            var sameRun=mapper.readTree(accepted.getContentAsByteArray()).path("data");
            assertThat(sameRun.path("runId").asText()).isEqualTo(run);assertThat(sameRun.path("sessionId").asText()).isEqualTo(sessionId);
            assertThat(sameRun.path("action").asText()).isEqualTo("customer.listings.match");
            var admitted=deferredContinuation.get();assertThat(admitted.continueRunId()).isEqualTo(run);
            assertThat(admitted.context().toString()).doesNotContain("3000000","440106");
            assertThat(jdbc.queryForObject("SELECT input_json FROM studio_run WHERE work_id=? AND request_id='compose-real-answer'",String.class,work))
                    .doesNotContain("matchingAnswers","budgetUpperYuan","440106");
            var immutableOriginal=new LinkedHashMap<>(state(run).request.context());immutableOriginal.remove("userId");
            var submittedContext=new LinkedHashMap<>(admitted.context());submittedContext.remove("userId");submittedContext.remove(CustomerMatchWaitStore.INPUT_REF);
            assertThat(store.canonical(store.json(submittedContext)).equals(store.canonical(store.json(immutableOriginal))))
                    .as("原图与持久业务上下文规范JSON精确一致（不输出业务条件）").isTrue();
            var pending=runner.execute(admitted);
            assertThat(pending.status()).isEqualTo("WAITING_USER_APPROVAL");
            var second=state(run).pendingApproval;
            assertThat(second.approvalId()).isNotEqualTo(approval.approvalId());
            assertThat(second.subjectId()).isNotEqualTo(approval.subjectId());
            String currentCall=CustomerMatchRunProjection.callId(state(run));assertThat(currentCall).startsWith("customer-match-resume-");
            assertThat(store.find(run,currentCall).status()).isEqualTo("PENDING");
            verify(transport,never()).exchangeCustomerMatchResume(anyString(),anyString(),any(),any());
            var completed=runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(second.approvalId(),run,sessionId,
                    com.bkanent.common.agent.ApprovalStatus.APPROVED,"123",null,"trace",second.subjectVersion()));
            assertThat(completed.status()).isEqualTo("COMPLETED");
            var record=detail.apply(run,sessionId);
            assertThat(record.at("/effectiveCriteria/budgetUpperYuan").asText()).isEqualTo("3000000");
            assertThat(record.at("/effectiveCriteria/regionRefs/0").asText()).isEqualTo("440106");
            var finalView=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var active=mapper.readTree(finalView.getContentAsByteArray()).at("/data/activeRun");
            assertThat(active.path("runId").asText()).isEqualTo(run);assertThat(active.path("rawStatus").asText()).isEqualTo("COMPLETED");
            assertThat(active.at("/customerMatchCall/callId").asText()).isEqualTo(currentCall);
            assertThat(active.path("customerMatch").path("outcome").asText()).isEqualTo("MATCHED");
            assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT run_id) FROM studio_run WHERE work_id=?",Integer.class,work)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM studio_run WHERE work_id=?",Integer.class,work)).isEqualTo(2);
            // 同Studio请求原键只回原受理，不产生新逻辑run、确认、审批或远端调用。
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(continuation.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
            verify(transport,times(6)).exchangeCustomerMatch(anyString(),anyString(),any());
            verify(transport,times(1)).exchangeCustomerMatchResume(anyString(),anyString(),any(),any());
            verifyNoInteractions(model);
            var waitEvents=org.mockito.ArgumentCaptor.forClass(com.bkanent.common.agent.SessionStreamEvent.class);
            verify(events,atLeast(1)).publish(waitEvents.capture());
            assertThat(waitEvents.getAllValues().stream().filter(e->run.equals(e.taskId())&&"supervisor.completed".equals(e.eventType())).count()).isEqualTo(1);
            System.out.println("CUSTOMER32_COMPOSED_REAL_STUDIO_ORIGINAL_WAIT_RESUME_FRESH_APPROVAL_SAME_RUN_ONE_RECORD_OK");
            // 同一个已完成 Work 的真实下轮，前轮当前读取获得可信引用，本轮只发送明确修改字段。
            assertThat(active.path("matchingRevisionAvailable").asBoolean()).isTrue();
            var oldHead=runtimeDetail.apply(run,sessionId);assertThat(oldHead.path("runtimeRevision").asText()).isEqualTo("2");
            var next=mapper.createObjectNode().put("requestId","compose-current-revision").put("mode","NEW")
                    .put("message","预算改为350万，明确确认本轮预算上限").put("expectedContextRevision",1).put("action","customer.listings.match");
            next.putArray("baseArtifactRefs");next.putObject("matchingRevision").put("previousRunId",run).put("runtimeRef",oldHead.path("runtimeRef").asText())
                    .putObject("criteria").put("budgetUpperYuan","3500000");
            var incorrect=next.deepCopy().put("requestId","compose-wrong-previous");incorrect.withObject("/matchingRevision").put("previousRunId","unrelated-run");
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs").contentType("application/json").content(incorrect.toString()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
            scenario.set("new-revision");
            var acceptedNext=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(next.toString())).andReturn().getResponse();
            assertThat(acceptedNext.getStatus()).as("本轮确认响应：%s",mapper.readTree(acceptedNext.getContentAsByteArray()).path("code").asText()).isEqualTo(200);
            var nextView=mapper.readTree(acceptedNext.getContentAsByteArray()).path("data");
            String newRun=nextView.path("runId").asText();assertThat(newRun).isNotEqualTo(run);assertThat(nextView.path("sessionId").asText()).isEqualTo(sessionId);
            var newAdmitted=deferredContinuation.get();assertThat(newAdmitted.requestId()).isEqualTo(newRun);
            assertThat(jdbc.queryForObject("SELECT input_json FROM studio_run WHERE work_id=? AND request_id='compose-current-revision'",String.class,work))
                    .doesNotContain("matchingRevision\"","budgetUpperYuan","previousRuntimeRef","previousCriteria");
            try(var actualMemory=new SupervisorMemoryIntegrationTest.CurrentReferenceMemory(store,mapper,model,credentials,state(run))){
                factory.setMemory(actualMemory.lifecycle);
                assertThat(runner.execute(newAdmitted).status()).isEqualTo("WAITING_USER_APPROVAL");
                var newApproval=state(newRun).pendingApproval;assertThat(newApproval.approvalId()).isNotEqualTo(second.approvalId());
                assertThat(actualMemory.remote.snapshot.messages()).anyMatch(message->run.equals(message.association().runId()));
                int beforeApproval=actualMemory.remote.count("checkBoundary");assertThat(beforeApproval).isPositive();
                assertThat(runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(newApproval.approvalId(),newRun,sessionId,
                        com.bkanent.common.agent.ApprovalStatus.APPROVED,"123",null,"trace",newApproval.subjectVersion())).status()).isEqualTo("COMPLETED");
                assertThat(actualMemory.remote.count("checkBoundary")).isGreaterThan(beforeApproval);
                System.out.println("CUSTOMER32_REAL_MEMORY_CURRENT_REF_WITH_PRIOR_HISTORY_CURRENT_SOURCE_CHECKS_OK");
            }finally{factory.setMemory(memory);}
            var newRecord=detail.apply(newRun,sessionId);assertThat(newRecord.at("/effectiveCriteria/budgetUpperYuan").asText()).isEqualTo("3500000");
            assertThat(record.at("/effectiveCriteria/budgetUpperYuan").asText()).isEqualTo("3000000");
            assertThat(newRecord.path("matchRecordId")).isNotEqualTo(record.path("matchRecordId"));
            assertThat(newRecord.path("demandHash")).isNotEqualTo(record.path("demandHash"));
            assertThat(runtimeDetail.apply(newRun,sessionId).path("runtimeRevision").asText()).isEqualTo("3");
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(next.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
            verify(transport,times(7)).exchangeCustomerMatch(anyString(),anyString(),any());
            verify(transport,times(1)).exchangeCustomerMatchResume(anyString(),anyString(),any(),any());
            verifyNoInteractions(model);
            System.out.println("CUSTOMER32_COMPOSED_REAL_STUDIO_COMPLETED_NEW_RUN_CURRENT_REF_DELTA_APPROVAL_OLD_NEW_RECORDS_OK");
            var currentRuntime=runtimeDetail.apply(newRun,sessionId);
            var end=mapper.createObjectNode().put("requestId","composed-end").put("actionId","customer.demand.finalize").put("expectedContextRevision",1);
            var endInput=end.putObject("input");
            for(String field:List.of("runId","sessionId","runtimeRef","baselineDemandVersion","runtimeRevision","roleVersion"))
                endInput.set(field,currentRuntime.path(field).deepCopy());
            try(var explicitScope=AgentAuthorizationScope.open(entry)){
                when(context.allowedOperations()).thenReturn(List.of("customer.update.own"));
                when(entry.requireActor("123")).thenReturn("123");
                var post=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/commands");
                var closed=mvc.perform(post.contentType("application/json").content(end.toString())).andReturn().getResponse();
                assertThat(closed.getStatus()).isEqualTo(200);
                var saved=mapper.readTree(closed.getContentAsByteArray()).path("data");
                assertThat(saved.path("status").asText()).as(saved.toString()).isEqualTo("COMPLETED");
                assertThat(saved.path("outcome").asText()).isEqualTo("UPDATED");
                var recover=end.deepCopy();recover.putObject("input").put("recoverOriginal",true);
                var retry=mvc.perform(post.contentType("application/json").content(recover.toString())).andReturn().getResponse();
                assertThat(retry.getStatus()).isEqualTo(200);
                assertThat(mapper.readTree(retry.getContentAsByteArray()).path("data")).isEqualTo(saved);
            }
            System.out.println("CUSTOMER42_COMPOSED_REAL_STUDIO_HTTP_ORIGINAL_RUN_EXPLICIT_FINALIZE_CUSTOMER_SDK_H2_AND_RECEIPT_OK");
            when(context.allowedOperations()).thenReturn(List.of("customer.match.own","listing.read"));
            var historyRuns=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work+"/runs"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var historyRows=mapper.readTree(historyRuns.getContentAsByteArray()).at("/data/items");
            assertThat(java.util.stream.StreamSupport.stream(historyRows.spliterator(),false)
                    .filter(h->h.path("runId").asText().equals(run)).anyMatch(h->h.at("/customerMatch/recordId").asText().equals(record.path("matchRecordId").asText()))).isTrue();
            var oldMessages=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work+"/messages"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            assertThat(oldMessages.getContentAsString()).contains("明确确认本轮预算上限");
            var previousHistory=historyDetail.apply(run,sessionId);
            assertThat(previousHistory.at("/record/effectiveCriteria/budgetUpperYuan").asText()).isEqualTo("3000000");
            assertThat(previousHistory.at("/currentDemand/budgetUpperYuan").asText()).isEqualTo("3500000");
            var currentHistory=historyDetail.apply(newRun,sessionId);assertThat(currentHistory.path("selection").isObject()).isTrue();
            verify(transport,times(7)).exchangeCustomerMatch(anyString(),anyString(),any());
            var select=mapper.createObjectNode().put("requestId","compose-explicit-history-version").put("mode","NEW")
                    .put("message","明确采用已确认的新档案需求，重新匹配").put("expectedContextRevision",1).put("action","customer.listings.match");
            select.putArray("baseArtifactRefs");select.set("matchingHistory",currentHistory.path("selection").deepCopy());
            scenario.set("zero");
            var acceptedHistory=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
                    .contentType("application/json").content(select.toString())).andReturn().getResponse();
            assertThat(acceptedHistory.getStatus()).as(acceptedHistory.getContentAsString()).isEqualTo(200);
            var selectedRun=mapper.readTree(acceptedHistory.getContentAsByteArray()).at("/data/runId").asText();
            assertThat(jdbc.queryForObject("SELECT input_json FROM studio_run WHERE work_id=? AND request_id='compose-explicit-history-version'",String.class,work))
                    .doesNotContain("matchingHistory","runtimeRef","recordId","currentDemandVersion");
            var actualSelected=deferredContinuation.get();assertThat(actualSelected.requestId()).isEqualTo(selectedRun);
            try(var actualMemory=new SupervisorMemoryIntegrationTest.CurrentReferenceMemory(store,mapper,model,credentials,state(newRun))){
                factory.setMemory(actualMemory.lifecycle);
                assertThat(runner.execute(actualSelected).status()).isEqualTo("WAITING_USER_APPROVAL");
                var approvalSelected=state(selectedRun).pendingApproval;
                assertThat(runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(approvalSelected.approvalId(),selectedRun,sessionId,
                    com.bkanent.common.agent.ApprovalStatus.APPROVED,"123",null,"trace",approvalSelected.subjectVersion())).status()).isEqualTo("COMPLETED");
            }finally{factory.setMemory(memory);}
            var selectedRecord=detail.apply(selectedRun,sessionId);
            assertThat(selectedRecord.path("outcome").asText()).isEqualTo("NO_MATCH");
            assertThat(selectedRecord.at("/effectiveCriteria/budgetUpperYuan").asText()).isEqualTo("3500000");
            assertThat(historyDetail.apply(run,sessionId).at("/record/matchRecordId").asText()).isEqualTo(record.path("matchRecordId").asText());
            System.out.println("CUSTOMER43_COMPOSED_REAL_STUDIO_HISTORY_ORIGINAL_MESSAGES_STABLE_RECORD_AND_EXPLICIT_CURRENT_VERSION_OK");
        }finally{jdbc.execute("SHUTDOWN");}
    }

    @Test
    void invalidChildSkillIsRejectedBeforeApprovalAndClaimThenModelCanCorrectIt() {
        doThrow(new IllegalArgumentException("SKILL_NOT_FOUND")).when(catalog).validateArguments(any(), eq(Map.of("skill", Map.of("name", "invalid"))));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("invalid", "search", "{\"skill\":{\"name\":\"invalid\"}}")),
                calls(call("corrected", "search", "{}")), new AssistantMessage("done"));
        var response = runner.execute(request("child-guard", null, null, "find"));
        assertThat(response.status()).isEqualTo("COMPLETED");
        assertThat(store.find("child-guard", "invalid")).isNull();
        assertThat(store.find("child-guard", "corrected").status()).isEqualTo("COMPLETED");
        assertThat(effects).hasValue(1);
    }

    @Test
    void graphReplansCheckOneAuthorizationHeadAndToolBatchAddsNoPerToolAuthOrRedisReads() throws Exception {
        long now = 1_800_000_000L;
        String actor = "1";
        String token = "verified-test-token";
        var clock = Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC);
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var authority = generator.generateKeyPair();
        var caller = generator.generateKeyPair();
        var authorizationProperties = new AgentAuthorizationProperties();
        authorizationProperties.setEnabled(true);
        authorizationProperties.setKeyId("agent-key");
        authorizationProperties.setPublicKey(Base64.getEncoder().encodeToString(caller.getPublic().getEncoded()));
        authorizationProperties.setAuthorityPublicKeys(Map.of("auth-key",
                Base64.getEncoder().encodeToString(authority.getPublic().getEncoded())));
        var authorizationRpc = mock(AuthAuthorizationRpcService.class);
        var legacyRpc = mock(AuthPermissionRpcService.class);
        AtomicInteger headReads = new AtomicInteger();

        byte[] body = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String nonce = authzNonce((byte) 1);
        String policyDigest = AuthzCanonicalHash.bodyHash(new byte[0]);
        var binding = new RequestBinding("gateway", "agent-service", "POST", "/agent/chat", "/agent/chat",
                List.of(), "run-19", "run-19", "session-19", AuthzCanonicalHash.bodyHash(body),
                policyDigest, nonce, now - 1, now + 59);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 4, 1, false,
                List.of("agent.chat.use"), null, AuthzContract.ALGORITHM, "auth-key", null), authority.getPrivate());
        String permissionHash = AuthzCanonicalHash.snapshotHash(snapshot);
        String requestHash = AuthzCanonicalHash.resolveRequestHash(token, binding);
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 4, 2, AuthorizationStatus.ACTIVE,
                permissionHash, now - 1, now + 29, authzNonce((byte) 2), AuthzContract.ALGORITHM,
                "auth-key", null), authority.getPrivate());
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 4, 2, permissionHash,
                snapshot.permissions(), "agent-service", binding.requestId(), binding.runId(), binding.sessionId(),
                policyDigest, requestHash, nonce, now - 1, now + 120, now + 120,
                AuthzContract.ALGORITHM, "auth-key", null), authority.getPrivate());
        var monitor = new AuthorizationVersionMonitor(users -> {
            headReads.incrementAndGet();
            return Map.of(actor, freshness);
        }, authorizationProperties.authorityKeys(), clock);
        var consumer = new AgentAuthorizationConsumer(authorizationProperties,
                new AuthorizationCache(16, 1_000_000, java.time.Duration.ofMinutes(1), 8), monitor, clock,
                authorizationRpc);
        var entry = consumer.verify(new AuthzResponse(snapshot, context, freshness), binding, token,
                "POST", "/agent/chat", null, body);

        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("legacyAuth", legacyRpc);
        var credentials = new AgentRagCredentialLeaseStore(new AgentRagConsumerProperties(),
                beans.getBeanProvider(AuthPermissionRpcService.class), clock);
        AtomicInteger memoryResourceChecks = new AtomicInteger();
        doAnswer(invocation -> { memoryResourceChecks.incrementAndGet(); return null; })
                .when(memory).authorizeStoredOutput(any());
        factory.setAuthorizationConsumer(consumer);
        factory.setAuthorizationProperties(authorizationProperties);
        factory.setRagCredentials(credentials);
        runner.setRagCredentials(credentials);
        when(model.call(anyList(), anyList())).thenReturn(calls(
                        call("tool-1", "search", "{}"), call("tool-2", "search", "{}"), call("tool-3", "search", "{}")),
                new AssistantMessage("done"));

        try (var authorization = AgentAuthorizationScope.open(entry);
             var verifiedCredentials = credentials.openVerifiedAuthorization(token, entry)) {
            var response = runner.execute(new SupervisorTaskRequest("session-19", actor, "run-19", "trace-19",
                    "find", Map.of(), "api", false));
            assertThat(response.status()).isEqualTo("COMPLETED");
        } finally {
            credentials.discard("run-19");
        }

        assertThat(effects).hasValue(3);
        assertThat(headReads).hasValue(1);
        verify(model, times(2)).call(anyList(), anyList());
        verify(authorizationRpc, never()).refreshAuthorization(anyString(), any(), any(), any());
        verifyNoInteractions(legacyRpc);
        verify(memory, times(2)).beforeModel(any(), anyString());
        assertThat(memoryResourceChecks.get()).isEqualTo(4);
        var streamEvents = org.mockito.ArgumentCaptor.forClass(com.bkanent.common.agent.SessionStreamEvent.class);
        verify(events, times(4)).publish(streamEvents.capture());
        assertThat(streamEvents.getAllValues()).extracting(com.bkanent.common.agent.SessionStreamEvent::eventType)
                .containsExactlyInAnyOrder("tool.completed", "tool.completed", "tool.completed", "supervisor.completed");
        assertThat(headReads).hasValue(1);
    }


    @Test
    void scopedListingUsesOriginalApprovalAndNeverTreatsModelAnswerAsApplicationFact() {
        var source=mock(com.bkanent.agent.studio.StudioListingSubmissionExecution.class);
        var count=new AtomicInteger();var id=com.bkanent.agent.studio.StudioListingSubmissionExecution.CAPABILITY;
        ToolCallback cb=new ToolCallback(){
            public ToolDefinition getToolDefinition(){return ToolDefinition.builder().name("submitSelectedListingApplication").description("原指定房源送审").inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}").build();}
            public String call(String in){throw new AssertionError("不能丢失原工作上下文");}
            public String call(String in,org.springframework.ai.chat.model.ToolContext ctx){
                assertThat(ctx.getContext()).containsEntry("userId","1").containsEntry("runId","submit-approved");count.incrementAndGet();return "{\"submissionStatus\":\"PENDING\"}";
            }
        };
        when(source.capability(any())).thenReturn(new SupervisorCapability(id,"studio-scoped","listing-master-service","1",cb));
        when(source.admitted(any())).thenReturn(true);
        when(source.actualCompletion(any())).thenAnswer(i->count.get()==1?"原申请已受理，等待真实性审核。":null);
        factory.bindStudioListing(source);properties.setApprovalCapabilities(Set.of("a2a:listing-agent"));
        when(model.call(anyList(),anyList())).thenReturn(new AssistantMessage("已上架"));
        assertThat(runner.execute(request("claim-only",null,null,"请为这套房源申请上架")).governanceMetadata()).containsEntry("errorCode","LISTING_SUBMISSION_NOT_CONFIRMED");
        assertThat(count).hasValue(0);
        when(model.call(anyList(),anyList())).thenReturn(calls(call("orig","submitSelectedListingApplication","{}")),new AssistantMessage("已上架"));
        assertThat(runner.execute(request("submit-approved",null,null,"请为这套房源申请上架")).status()).isEqualTo("WAITING_USER_APPROVAL");
        assertThat(count).hasValue(0);
        var gate=state("submit-approved").pendingApproval;
        var res=runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(gate.approvalId(),"submit-approved","session",com.bkanent.common.agent.ApprovalStatus.APPROVED,"1",null,"trace",gate.subjectVersion()));
        assertThat(res.status()).isEqualTo("COMPLETED");assertThat(res.finalAnswer()).contains("等待真实性审核").doesNotContain("已上架");
        assertThat(count).hasValue(1);assertThat(store.find("submit-approved","orig").status()).isEqualTo("COMPLETED");
    }
    @Test
    void waitingAndActualResultEventsCarryOwnerSkillIdentityAndRemainReplayable() {
        when(skills.getByName("find")).thenReturn(SkillDefinition.builder().name("find").description("find").domain("supervisor")
                .tools(List.of("search")).systemPrompt("body").build());
        when(model.call(anyList(), anyList())).thenReturn(calls(call("input", "request_input", "{\"question\":\"地区\"}")),
                calls(call("actual", "search", "{}")), new AssistantMessage("done"));
        runner.execute(request("stream", new SkillSelection("find", "1"), null, "find"));
        runner.execute(request("input-request", null, "stream", "浦东"));
        var capture = org.mockito.ArgumentCaptor.forClass(com.bkanent.common.agent.SessionStreamEvent.class);
        verify(events, atLeast(3)).publish(capture.capture());
        assertThat(capture.getAllValues()).anySatisfy(event -> {
            if (!"supervisor.waiting_user_input".equals(event.eventType())) throw new AssertionError("not waiting");
            assertThat(event.metadata()).containsEntry("userId", "1").containsEntry("mode", "EXPLICIT_SKILL").containsEntry("terminal", false);
            assertThat(event.metadata()).containsKeys("pendingInput", "skill", "runId");
        }).anySatisfy(event -> {
            if (!"tool.completed".equals(event.eventType())) throw new AssertionError("not tool result");
            assertThat(event.metadata()).containsEntry("callId", "actual").containsEntry("capabilityId", "local:search")
                    .containsEntry("terminal", false).containsEntry("userId", "1");
        });
    }

    @Test
    void confirmedFailedRemoteTaskIsAResultWithoutAFabricatedArtifact() {
        var artifacts = mock(com.bkanent.agent.graph.node.PersistArtifactsNode.class);
        factory.setArtifacts(artifacts);
        ToolCallback failedRemote = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("remote").description("remote").inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) { return "{\"status\":\"FAILED\",\"errorCode\":\"REMOTE_FAILURE\"}"; }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("a2a:listing-agent", new SupervisorCapability("a2a:listing-agent", "a2a", "remote", "1", failedRemote)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("failed", "remote", "{}")), new AssistantMessage("远端失败已确认"));
        assertThat(runner.execute(request("remote-failed", null, null, "find")).status()).isEqualTo("COMPLETED");
        verifyNoInteractions(artifacts);
        assertThat(store.find("remote-failed", "failed").result()).contains("REMOTE_FAILURE");
    }

    @Test
    void modelChoosesActualToolAndNextHintsNeverTriggerImplicitHandoff() {
        when(model.call(anyList(), anyList())).thenReturn(calls(call("one", "search", "{}")), new AssistantMessage("done"));
        var response = runner.execute(request("run", null, null, "find"));
        assertThat(response.status()).isEqualTo("COMPLETED");
        assertThat(effects).hasValue(1);
        assertThat(runner.execute(request("run", null, null, "find"))).isEqualTo(response);
        assertThat(effects).hasValue(1);
        assertThat(store.find("run", "one").result()).contains("nextHints");
    }

    @Test
    void mixedControlBatchRejectsEveryCallWithNoActivationWaitingApprovalOrBusinessSideEffect() {
        when(model.call(anyList(), anyList())).thenReturn(calls(
                call("skill-call", "skill", "{\"name\":\"find\",\"task\":\"find\"}"),
                call("business-call", "search", "{}"),
                call("input-call", "request_input", "{\"question\":\"预算?\"}")), new AssistantMessage("done"));
        runner.execute(request("mixed", null, null, "find"));
        assertThat(effects).hasValue(0);
        var state = state("mixed");
        assertThat(state.skillSnapshot).isNull();
        assertThat(state.pendingApproval).isNull();
        assertThat(state.question).isNull();
        assertThat(state.messages.stream().filter(message -> "tool".equals(message.role())).findFirst().orElseThrow().responses())
                .extracting(ToolResponseMessage.ToolResponse::id).containsExactly("skill-call", "business-call", "input-call");
        verify(skills, never()).getByName(anyString());
    }

    @Test
    void explicitSkillIsLoadedBeforeModelAndModelCanFinishWithoutBusinessStepChecks() {
        var definition = SkillDefinition.builder().name("find").description("find").domain("supervisor")
                .tools(List.of("search")).systemPrompt("先理解预算，再搜索，再汇总").build();
        when(skills.getByName("find")).thenReturn(definition);
        when(model.call(anyList(), anyList())).thenAnswer(invocation -> {
            List<Message> messages = invocation.getArgument(0);
            String combined = messages.stream().map(Message::getText).filter(Objects::nonNull).reduce("", (left, right) -> left + "\n" + right);
            assertThat(combined).contains("预算300万", "先理解预算，再搜索，再汇总");
            return new AssistantMessage("需要先确认地区");
        });
        var response = runner.execute(request("explicit", new SkillSelection("find", "1"), null, "预算300万"));
        assertThat(response.status()).isEqualTo("COMPLETED");
        assertThat(response.governanceMetadata()).containsEntry("mode", "EXPLICIT_SKILL");
        assertThat(effects).hasValue(0);
    }

    @Test
    void waitingInputResumesSameSnapshotAndCumulativeBudgetAndDeduplicatesInput() {
        when(skills.getByName("find")).thenReturn(SkillDefinition.builder().name("find").description("find").domain("supervisor")
                .tools(List.of("search")).systemPrompt("old body").build());
        when(model.call(anyList(), anyList())).thenReturn(calls(call("question", "request_input", "{\"question\":\"在哪个地区\"}")), new AssistantMessage("done"));
        var waiting = runner.execute(request("waiting", new SkillSelection("find", "1"), null, "find"));
        assertThat(waiting.status()).isEqualTo("WAITING_USER_INPUT");
        assertThat(effects).hasValue(0);
        when(skills.getByName("find")).thenReturn(SkillDefinition.builder().name("find").description("find").domain("supervisor")
                .version("2").tools(List.of("search")).systemPrompt("new body").build());
        var input = request("input-1", null, "waiting", "浦东");
        var completed = runner.execute(input);
        assertThat(completed.taskId()).isEqualTo("waiting");
        assertThat(state("waiting").skillSnapshot.definition().systemPrompt()).isEqualTo("old body");
        assertThat(state("waiting").rounds).isEqualTo(2);
        assertThat(runner.execute(input)).isEqualTo(completed);
        verify(model, times(2)).call(anyList(), anyList());
    }

    @Test
    void unknownExecutionStopsFurtherModelTurnsAndNeverResends() {
        ToolCallback failing = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("search").description("effect")
                    .inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) { effects.incrementAndGet(); throw new IllegalStateException("network lost after send"); }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:search", new SupervisorCapability("local:search", "local", "search", "1", failing)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("uncertain", "search", "{}")));
        var response = runner.execute(request("unknown", null, null, "find"));
        assertThat(response.governanceMetadata()).containsEntry("errorCode", "OUTCOME_UNKNOWN");
        assertThat(store.find("unknown", "uncertain").status()).isEqualTo("OUTCOME_UNKNOWN");
        runner.execute(request("unknown", null, null, "find"));
        assertThat(effects).hasValue(1);
        verify(model, times(1)).call(anyList(), anyList());
    }

    @Test
    void actualCallApprovalResumesOriginalParametersAndRejectionCannotReachModelAgain() {
        var request = new SupervisorTaskRequest("session", "1", "approval", "trace", "find",
                Map.of("requireApproval", true), "api", false);
        when(model.call(anyList(), anyList())).thenReturn(calls(call("approved-call", "search", "{}")), new AssistantMessage("done"));
        assertThat(runner.execute(request).status()).isEqualTo("WAITING_USER_APPROVAL");
        assertThat(effects).hasValue(0);
        var pending = state("approval").pendingApproval;
        assertThat(pending.payload().get("calls").toString()).contains("approved-call", "local:search", "argumentsHash");
        var approved = runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(pending.approvalId(), "approval", "session",
                com.bkanent.common.agent.ApprovalStatus.APPROVED, "1", null, "trace", pending.subjectVersion()));
        assertThat(approved.status()).isEqualTo("COMPLETED");
        assertThat(effects).hasValue(1);

        when(model.call(anyList(), anyList())).thenReturn(calls(call("denied-call", "search", "{}")));
        runner.execute(new SupervisorTaskRequest("session", "1", "denial", "trace", "find", Map.of("requireApproval", true), "api", false));
        var deniedPending = state("denial").pendingApproval;
        var denied = runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(deniedPending.approvalId(), "denial", "session",
                com.bkanent.common.agent.ApprovalStatus.REJECTED, "1", null, "trace", deniedPending.subjectVersion()));
        assertThat(denied.status()).isEqualTo("CANCELED");
        assertThat(effects).hasValue(1);
        assertThat(runner.execute(new SupervisorTaskRequest("session", "1", "denial", "trace", "find",
                Map.of("requireApproval", true), "api", false)).status()).isEqualTo("CANCELED");
    }

    @Test
    void configuredMarketingConfirmCapabilityWaitsForApprovalAndRejectedConfirmNeverExecutes() {
        String confirmId = "mcp:marketing-mcp-server:confirmMarketingCampaign";
        properties.setApprovalCapabilities(Set.of(confirmId));
        AtomicInteger confirms = new AtomicInteger();
        ToolCallback confirm = new ToolCallback() {
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name("confirmMarketingCampaign").description("confirm exact plan")
                        .inputSchema("{\"type\":\"object\"}").build();
            }
            public String call(String input) { confirms.incrementAndGet(); return "{\"receiptId\":\"receipt-1\"}"; }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of(confirmId,
                new SupervisorCapability(confirmId, "mcp", "marketing-mcp-server", "schema-v1", confirm)));
        when(model.call(anyList(), anyList())).thenReturn(
                calls(call("confirm-approved", "confirmMarketingCampaign", "{\"planId\":\"plan-1\",\"expectedPlanVersion\":1}")),
                new AssistantMessage("receipt-1"),
                calls(call("confirm-rejected", "confirmMarketingCampaign", "{\"planId\":\"plan-2\",\"expectedPlanVersion\":1}")));

        var waiting = runner.execute(request("marketing-approved", null, null, "发布计划"));
        assertThat(waiting.status()).isEqualTo("WAITING_USER_APPROVAL");
        assertThat(confirms).hasValue(0);
        var pending = state("marketing-approved").pendingApproval;
        assertThat(pending.payload().get("calls").toString()).contains(confirmId, "confirm-approved");
        var approved = runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(pending.approvalId(),
                "marketing-approved", "session", com.bkanent.common.agent.ApprovalStatus.APPROVED,
                "1", null, "trace", pending.subjectVersion()));
        assertThat(approved.status()).isEqualTo("COMPLETED");
        assertThat(confirms).hasValue(1);

        var rejectedWaiting = runner.execute(request("marketing-rejected", null, null, "发布另一个计划"));
        assertThat(rejectedWaiting.status()).isEqualTo("WAITING_USER_APPROVAL");
        var rejectedPending = state("marketing-rejected").pendingApproval;
        var rejected = runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(rejectedPending.approvalId(),
                "marketing-rejected", "session", com.bkanent.common.agent.ApprovalStatus.REJECTED,
                "1", null, "trace", rejectedPending.subjectVersion()));
        assertThat(rejected.status()).isEqualTo("CANCELED");
        assertThat(confirms).hasValue(1);
    }

    @Test
    void failedAndExplicitOnlyGuessedSkillLoadsDoNotActivate() {
        when(skills.getByName("private")).thenReturn(SkillDefinition.builder().name("private").description("private")
                .domain("supervisor").tools(List.of("search")).explicitOnly(true).systemPrompt("private body").build());
        when(model.call(anyList(), anyList())).thenReturn(calls(call("load", "skill", "{\"name\":\"private\",\"task\":\"find\"}")), new AssistantMessage("done"));
        runner.execute(request("private", null, null, "find"));
        assertThat(state("private").skillSnapshot).isNull();
        assertThat(store.find("private", "load").status()).isEqualTo("COMPLETED");
        assertThat(store.find("private", "load").result()).contains("SKILL_EXPLICIT_REQUIRED");
    }

    @Test
    void newRequestInSameSessionDoesNotInheritExplicitAndDisabledMcpConflictFailsBeforeModel() {
        when(skills.getByName("find")).thenReturn(SkillDefinition.builder().name("find").description("find")
                .domain("supervisor").tools(List.of("search")).systemPrompt("selected body").build());
        when(model.call(anyList(), anyList())).thenReturn(new AssistantMessage("done"));
        runner.execute(request("selected", new SkillSelection("find", "1"), null, "find"));
        runner.execute(request("new-auto", null, null, "find"));
        assertThat(state("new-auto").skillSnapshot).isNull();
        assertThat(state("new-auto").mode).isEqualTo("AUTO");
        when(skills.getByName("mcp-required")).thenReturn(SkillDefinition.builder().name("mcp-required").description("mcp")
                .domain("supervisor").capabilities(new com.bkanent.common.skill.SkillCapabilityPolicy("allowlist", List.of("mcp:server:tool"))).build());
        when(catalog.snapshot("1", false)).thenReturn(Map.of());
        assertThat(runner.execute(new SupervisorTaskRequest("session", "1", "mcp-disabled", "trace", "find", Map.of(), "api", false,
                new SkillSelection("mcp-required", "1"), null, false)).status()).isEqualTo("FAILED");
        verify(model, times(2)).call(anyList(), anyList());
    }

    @Test
    void invalidQuestionDoesNotSuspendAndModelFailureUsesBoundedSameModeRetry() {
        when(model.call(anyList(), anyList())).thenReturn(calls(call("invalid-question", "request_input", "{}")), new AssistantMessage("done"));
        assertThat(runner.execute(request("bad-input", null, null, "find")).status()).isEqualTo("COMPLETED");
        when(model.call(anyList(), anyList())).thenThrow(new IllegalStateException("model down"));
        assertThat(runner.execute(request("model-down", null, null, "find")).governanceMetadata()).containsEntry("errorCode", "MODEL_UNAVAILABLE");
        assertThat(effects).hasValue(0);
        assertThat(state("model-down").rounds).isEqualTo(3);
    }

    @Test
    void catalogIsLightweightUntilSuccessfulSkillLoadAndMultipleControlCallsAreRejected() {
        var ordinary = SkillDefinition.builder().name("find").description("ordinary summary").domain("supervisor")
                .tools(List.of("search")).systemPrompt("full skill body").build();
        var privateSkill = SkillDefinition.builder().name("private").description("private summary").domain("supervisor")
                .tools(List.of("search")).systemPrompt("private body").explicitOnly(true).build();
        when(skills.findOperationalSkills("supervisor")).thenReturn(List.of(ordinary, privateSkill));
        when(skills.getByName("find")).thenReturn(ordinary);
        AtomicInteger turns = new AtomicInteger();
        when(model.call(anyList(), anyList())).thenAnswer(invocation -> {
            List<Message> messages = invocation.getArgument(0);
            String prompt = messages.get(0).getText();
            int turn = turns.getAndIncrement();
            if (turn == 0) {
                assertThat(prompt).contains("ordinary summary").doesNotContain("full skill body", "private summary", "private body");
                return calls(call("load-one", "skill", "{\"name\":\"find\",\"task\":\"find\"}"),
                        call("load-two", "skill", "{\"name\":\"find\",\"task\":\"find\"}"));
            }
            if (turn == 1) {
                assertThat(prompt).doesNotContain("full skill body");
                return calls(call("load-only", "skill", "{\"name\":\"find\",\"task\":\"find\"}"));
            }
            assertThat(prompt).contains("full skill body", "原始任务");
            return new AssistantMessage("done");
        });
        runner.execute(request("catalog", null, null, "原始任务"));
        assertThat(state("catalog").skillSnapshot.definition()).isEqualTo(ordinary);
        assertThat(effects).hasValue(0);
        verify(skills, times(1)).getByName("find");
    }

    @Test
    void changedInputIdentityAndOwnerAndPolicyAreRejected() {
        when(model.call(anyList(), anyList())).thenReturn(calls(call("question", "request_input", "{\"question\":\"地区\"}")), new AssistantMessage("done"));
        runner.execute(request("waiting-policy", null, null, "find"));
        assertThatThrownBy(() -> runner.execute(new SupervisorTaskRequest("session", "2", "input", "trace", "浦东", Map.of(), "api", false, null, "waiting-policy", null)))
                .hasMessage("CONTINUATION_OWNER_MISMATCH");
        assertThatThrownBy(() -> runner.execute(new SupervisorTaskRequest("session", "1", "input", "trace", "浦东", Map.of(), "api", false, null, "waiting-policy", false)))
                .hasMessage("CONTINUATION_POLICY_CHANGED");
        runner.execute(request("input", null, "waiting-policy", "浦东"));
        assertThatThrownBy(() -> runner.execute(request("input", null, "waiting-policy", "徐汇"))).hasMessage("TOOL_CALL_ID_CONFLICT");
        assertThatThrownBy(() -> runner.execute(request("another", null, "waiting-policy", "浦东"))).hasMessage("CONTINUATION_STATE_INVALID");
    }

    @Test
    void explicitBodyOrderDoesNotAddBusinessPrerequisiteNodes() {
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:first", capability("first"), "local:second", capability("second")));
        when(skills.getByName("ordered")).thenReturn(SkillDefinition.builder().name("ordered").description("steps").domain("supervisor")
                .tools(List.of("first", "second")).systemPrompt("先 first，再 second").build());
        when(model.call(anyList(), anyList())).thenReturn(calls(call("two", "second", "{}")), calls(call("one", "first", "{}")), new AssistantMessage("done"));
        assertThat(runner.execute(request("reorder", new SkillSelection("ordered", "1"), null, "find")).status()).isEqualTo("COMPLETED");
        assertThat(effects).hasValue(2);
        assertThat(store.invocations("reorder")).extracting(OrchestrationStore.Invocation::capabilityId).containsExactly("local:second", "local:first");
    }

    @Test
    void originalCallResultsSurviveEventFailureAndCanReconcileWithoutResend() {
        SessionStreamService broken = mock(SessionStreamService.class);
        doThrow(new IllegalStateException("events down")).when(broken).publish(any());
        factory.close();
        factory = newFactory(broken);
        try { graph = factory.create(new MemorySaver()); } catch (Exception exception) { throw new IllegalStateException(exception); }
        runner.close(); runner = new SupervisorToolLoopRunner(factory, graph, store, properties, claims);
        when(model.call(anyList(), anyList())).thenReturn(calls(call("one", "search", "{}")), new AssistantMessage("done"));
        assertThat(runner.execute(request("events", null, null, "find")).status()).isEqualTo("COMPLETED");
        assertThat(store.find("events", "one").status()).isEqualTo("COMPLETED");
        assertThat(effects).hasValue(1);
    }

    @Test
    void cancellationWhileWaitingCannotBeBypassedByContinuation() {
        when(model.call(anyList(), anyList())).thenReturn(calls(call("question", "request_input", "{\"question\":\"地区\"}")));
        runner.execute(request("cancel", null, null, "find"));
        assertThat(runner.cancel("cancel", "1").status()).isEqualTo("CANCELED");
        assertThatThrownBy(() -> runner.execute(request("input", null, "cancel", "浦东"))).hasMessage("CONTINUATION_STATE_INVALID");
        assertThat(effects).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void activeOriginalCancellationStopsAndRequiresDurableRemoteOutcome(boolean confirmed) throws Exception {
        properties.setToolTimeoutMs(3000);
        String run = confirmed ? "cancel-original-confirmed" : "cancel-original-unconfirmed";
        String callId = "original";
        var accepted = new com.bkanent.agent.client.AcceptedA2aTask(
                new com.bkanent.agent.registry.RegisteredAgentDescriptor("listing-agent", "http://localhost", "/card", "/a2a",
                        com.bkanent.agent.registry.AgentRuntimeType.ALIBABA_A2A,
                        com.bkanent.agent.registry.AgentDescriptorSource.STATIC_CONFIG, null, Map.of()),
                "original-remote", new com.bkanent.common.agent.AgentTaskInvokeRequest("session", "child", run, "trace",
                        "supervisor-agent", "listing-agent", null, null, "find", Map.of("userId", "1"),
                        List.of(), List.of(), "json", callId, true));
        var sent = new java.util.concurrent.CountDownLatch(1);
        var interrupted = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        ToolCallback callback = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return capability("search").callback().getToolDefinition(); }
            public String call(String input) {
                effects.incrementAndGet();
                store.remoteAccepted(run, callId, accepted);
                sent.countDown();
                try { release.await(); }
                catch (InterruptedException exception) { interrupted.countDown(); Thread.currentThread().interrupt(); }
                throw new IllegalStateException("local wait interrupted without remote receipt");
            }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("a2a:listing-agent",
                new SupervisorCapability("a2a:listing-agent", "a2a", "search", "1", callback)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call(callId, "search", "{}")));
        // 受控替身只模拟原控制端晚到的确定回执；本地Future的中断本身从不等同远端取消。
        var reconciler = mock(RemoteTaskReconciler.class);
        factory.setReconciler(reconciler);
        String terminal = "{\"status\":\"CANCELLED\"}";
        when(reconciler.reconcile(run, callId, "1", true)).thenAnswer(inv -> {
            assertThat(interrupted.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            if (confirmed) {
                // 明确先观察本地中断，再提交同一原关联的模拟终态，复现实际活动控制竞态。
                Thread.sleep(150);
                return store.completeRemoteIfPending(run, callId, store.json(accepted), terminal);
            }
            return store.find(run, callId);
        });
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var original = executor.submit(() -> runner.execute(request(run, null, null, "find")));
            assertThat(sent.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var control = runner.cancel(run, "1");
            assertThat(control.taskId()).isEqualTo(run);
            assertThat(control.sessionId()).isEqualTo("session");
            var result = original.get(7, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(effects).hasValue(1);
            verify(model, times(1)).call(anyList(), anyList());
            verify(reconciler, times(1)).reconcile(run, callId, "1", true);
            if (confirmed) {
                assertThat(control.status()).isIn("CANCELED", "CANCEL_REQUESTED");
                assertThat(result.status()).isEqualTo("CANCELED");
                assertThat(store.find(run, callId).status()).isEqualTo("COMPLETED");
                assertThat(store.find(run, callId).result()).isEqualTo(terminal);
                assertThat(runner.current(run, "1").status()).isEqualTo("CANCELED");
                assertThat(runner.cancel(run, "1").status()).isEqualTo("CANCELED");
                verify(reconciler, times(1)).reconcile(run, callId, "1", true);
            } else {
                assertThat(control.status()).isNotEqualTo("CANCELED");
                assertThat(result.status()).isEqualTo("FAILED");
                assertThat(result.governanceMetadata()).containsEntry("errorCode", "OUTCOME_UNKNOWN");
                assertThat(store.find(run, callId).status()).isEqualTo("OUTCOME_UNKNOWN");
            }
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test
    void invalidatedAcceptedOriginalCallKeepsUnknownAndDoesNotInvokeNextModel() {
        String run = "expired-original-stream";
        var accepted = new com.bkanent.agent.client.AcceptedA2aTask(
                new com.bkanent.agent.registry.RegisteredAgentDescriptor("listing-agent", "http://localhost", "/card", "/a2a",
                        com.bkanent.agent.registry.AgentRuntimeType.ALIBABA_A2A,
                        com.bkanent.agent.registry.AgentDescriptorSource.STATIC_CONFIG, null, Map.of()),
                "original-remote", new com.bkanent.common.agent.AgentTaskInvokeRequest("session", "child", run, "trace",
                        "supervisor-agent", "listing-agent", null, null, "find", Map.of("userId", "1"),
                        List.of(), List.of(), "json", "original", true));
        ToolCallback callback = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return capability("search").callback().getToolDefinition(); }
            public String call(String input) {
                effects.incrementAndGet();
                store.remoteAccepted(run, "original", accepted);
                throw new AuthzException(AuthzErrorCode.EXPIRED);
            }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("a2a:listing-agent",
                new SupervisorCapability("a2a:listing-agent", "a2a", "search", "1", callback)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("original", "search", "{}")));
        var result = runner.execute(request(run, null, null, "find"));
        assertThat(result.status()).isEqualTo("FAILED");
        assertThat(result.governanceMetadata()).containsEntry("errorCode", "OUTCOME_UNKNOWN");
        var journal = store.find(run, "original");
        assertThat(journal.status()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(journal.remoteAssociation()).isEqualTo(store.json(accepted));
        assertThat(journal.result()).isNull();
        assertThat(journal.authorizationStop()).isNull(); // 无真实已验证原scope时不补造具体撤权证据。
        verify(model, times(1)).call(anyList(), anyList());
        assertThat(effects).hasValue(1);
    }

    @Test
    void cancellationOfCompletedOriginalDoesNotChangeItsReceiptOrCallRemoteAgain() {
        when(model.call(anyList(), anyList())).thenReturn(calls(call("one", "search", "{}")), new AssistantMessage("done"));
        var original = runner.execute(request("completed-original-cancel", null, null, "find"));
        var reconciler = mock(RemoteTaskReconciler.class);
        factory.setReconciler(reconciler);
        var canceled = runner.cancel("completed-original-cancel", "1");
        assertThat(canceled).isEqualTo(original);
        assertThat(original.status()).isEqualTo("COMPLETED");
        assertThat(effects).hasValue(1);
        verifyNoInteractions(reconciler);
    }

    @Test
    void confirmedLateResultReturnsToModelWithoutExecutingToolAgain() {
        ToolCallback failed = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("search").description("search").inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) { effects.incrementAndGet(); throw new IllegalStateException("network"); }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:search", new SupervisorCapability("local:search", "local", "search", "1", failed)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("unknown", "search", "{}")), new AssistantMessage("confirmed"));
        runner.execute(request("late", null, null, "find"));
        store.complete("late", "unknown", "confirmed actual result");
        assertThat(runner.reconcile("late", "1").status()).isEqualTo("COMPLETED");
        assertThat(effects).hasValue(1);
        assertThat(state("late").messages.stream().filter(message -> "tool".equals(message.role())).findFirst().orElseThrow().responses().get(0).responseData())
                .isEqualTo("confirmed actual result");
    }

    @Test
    void separateChangedParametersRequireNewApprovalAndRepeatedCallbackCannotExecuteAgain() {
        when(model.call(anyList(), anyList())).thenReturn(calls(call("original", "search", "{\"limit\":1}")),
                calls(call("changed", "search", "{\"limit\":2}")), new AssistantMessage("done"));
        runner.execute(new SupervisorTaskRequest("session", "1", "twice", "trace", "find", Map.of("requireApproval", true), "api", false));
        var first = state("twice").pendingApproval;
        var callback = new com.bkanent.common.agent.ApprovalCallbackRequest(first.approvalId(), "twice", "session", com.bkanent.common.agent.ApprovalStatus.APPROVED, "1", null, "trace", first.subjectVersion());
        var originalReceipt = runner.resume(callback);
        assertThat(originalReceipt.status()).isEqualTo("WAITING_USER_APPROVAL");
        assertThat(effects).hasValue(1);
        var second = state("twice").pendingApproval;
        assertThat(second.subjectId()).isNotEqualTo(first.subjectId());
        // 新待办存在时，旧审批只能凭原冻结证据读取其原回执。
        String digest = expectedDecisionHash(callback, first.subjectId());
        when(claims.binding(first.approvalId())).thenReturn(new ApprovalResumeClaimStore.Binding(
                "twice", "session", first.subjectVersion(), first.subjectId(), digest));
        when(claims.completed(callback, first.subjectId(), digest)).thenReturn(originalReceipt);
        var mismatched = new com.bkanent.common.agent.ApprovalCallbackRequest(first.approvalId(), "twice", "session",
                com.bkanent.common.agent.ApprovalStatus.APPROVED, "1", null, "trace", second.subjectVersion());
        assertThatThrownBy(() -> runner.resume(mismatched)).isInstanceOf(IllegalArgumentException.class);
        var omittedVersion = new com.bkanent.common.agent.ApprovalCallbackRequest(first.approvalId(), "twice", "session",
                com.bkanent.common.agent.ApprovalStatus.APPROVED, "1", null, "trace");
        assertThat(runner.resume(omittedVersion)).isEqualTo(originalReceipt);
        assertThat(effects).hasValue(1);
        runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(second.approvalId(), "twice", "session", com.bkanent.common.agent.ApprovalStatus.APPROVED, "1", null, "trace", second.subjectVersion()));
        assertThat(effects).hasValue(2);
    }

    private String expectedDecisionHash(com.bkanent.common.agent.ApprovalCallbackRequest command, String subject) {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("kind", "supervisor-tool-approval-v1");
        fields.put("approvalId", command.approvalId());
        fields.put("taskId", command.taskId());
        fields.put("sessionId", command.sessionId());
        fields.put("actor", command.reviewerId());
        fields.put("status", command.status());
        fields.put("feedback", command.feedback());
        fields.put("subjectVersion", command.approvalVersion());
        fields.put("subjectHash", subject);
        return store.hash(store.json(fields));
    }

    @Test
    void independentCallsRunInParallelAndBudgetStopsUnboundedCalls() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.CountDownLatch(1);
        ToolCallback parallel = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("search").description("search").inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) {
                entered.countDown();
                try { if (!release.await(2, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("not parallel"); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new IllegalStateException(exception); }
                effects.incrementAndGet(); return "actual";
            }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:search", new SupervisorCapability("local:search", "local", "search", "1", parallel)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("a", "search", "{}"), call("b", "search", "{}")), new AssistantMessage("done"));
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> runner.execute(request("parallel", null, null, "find")));
            assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue(); release.countDown();
            assertThat(result.get(3, java.util.concurrent.TimeUnit.SECONDS).status()).isEqualTo("COMPLETED");
        } finally { release.countDown(); executor.shutdownNow(); }
        assertThat(effects).hasValue(2);
        properties.setMaxToolCalls(1);
        when(model.call(anyList(), anyList())).thenReturn(calls(call("c", "search", "{}"), call("d", "search", "{}")));
        assertThat(runner.execute(request("budget", null, null, "find")).governanceMetadata()).containsEntry("errorCode", "BUDGET_EXHAUSTED");
        assertThat(effects).hasValue(2);
    }

    @Test
    void modelDeadlineAndPauseNewAcceptancePreserveSameModeRecovery() {
        properties.setModelTimeoutMs(20); properties.setModelRetries(0);
        when(model.call(anyList(), anyList())).thenAnswer(invocation -> { Thread.sleep(5000); return new AssistantMessage("late"); });
        assertThat(runner.execute(request("timeout", null, null, "find")).governanceMetadata()).containsEntry("errorCode", "MODEL_UNAVAILABLE");
        properties.setAccepting(false);
        assertThatThrownBy(() -> runner.execute(request("new", null, null, "find"))).hasMessage("SUPERVISOR_ACCEPTANCE_PAUSED");
        assertThat(runner.execute(request("timeout", null, null, "find")).status()).isEqualTo("FAILED");
        assertThat(effects).hasValue(0);
    }

    @Test
    void catalogFailuresAtPrepareModelGuardAndApprovalBecomeDurableFailures() {
        for (int failureAt = 0; failureAt < 4; failureAt++) {
            AtomicInteger snapshots = new AtomicInteger();
            int position = failureAt;
            when(catalog.snapshot("1", true)).thenAnswer(invocation -> {
                if (snapshots.getAndIncrement() == position) throw new IllegalStateException("duplicate catalog entry");
                return Map.of("local:search", capability("search"));
            });
            when(model.call(anyList(), anyList())).thenReturn(calls(call("catalog-call", "search", "{}")));
            var response = runner.execute(request("catalog-" + failureAt, null, null, "find"));
            assertThat(response.status()).isEqualTo("FAILED");
            assertThat(response.governanceMetadata()).containsEntry("errorCode", "CAPABILITY_CATALOG_UNAVAILABLE");
            assertThat(state("catalog-" + failureAt).status).isEqualTo("FAILED");
        }
        assertThat(effects).hasValue(0);
    }

    @Test
    void approvedTargetDisappearingOrChangingVersionFailsWithoutSending() {
        for (boolean removed : List.of(true, false)) {
            String id = "approved-" + removed;
            when(catalog.snapshot("1", true)).thenReturn(Map.of("local:search", capability("search")));
            when(model.call(anyList(), anyList())).thenReturn(calls(call("target", "search", "{}")));
            runner.execute(new SupervisorTaskRequest("session", "1", id, "trace", "find", Map.of("requireApproval", true), "api", false));
            var pending = state(id).pendingApproval;
            when(catalog.snapshot("1", true)).thenReturn(removed ? Map.of() : Map.of("local:search",
                    new SupervisorCapability("local:search", "local", "search", "2", capability("search").callback())));
            var response = runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(pending.approvalId(), id, "session",
                    com.bkanent.common.agent.ApprovalStatus.APPROVED, "1", null, "trace", pending.subjectVersion()));
            assertThat(response.status()).isEqualTo("FAILED");
            assertThat(response.governanceMetadata()).containsEntry("errorCode", removed ? "CAPABILITY_UNAVAILABLE" : "CAPABILITY_VERSION_CHANGED");
            assertThat(store.find(id, "target").status()).isEqualTo("REJECTED");
            assertThat(state(id).pendingApproval).isNull();
        }
        assertThat(effects).hasValue(0);
    }

    private static final String MCP_ID = "mcp:one:search";
    private static final String MCP_INPUT = "{\"type\":\"object\"}";
    private static final String MCP_OUTPUT = "{\"type\":\"object\",\"properties\":{\"count\":{\"type\":\"integer\"}}}";

    private AgentMcpToolDescriptor searchTool(String output) {
        return new AgentMcpToolDescriptor("one", "search", "search", MCP_INPUT, output);
    }

    private AgentMcpClient waitForMcpApproval(String runId, String output) throws Exception {
        var mcp = mock(AgentMcpClient.class);
        when(mcp.listTools()).thenReturn(List.of(searchTool(output)));
        var permissions = mock(AgentPermissionService.class);
        when(permissions.canUseMcpTools("1")).thenReturn(true);
        when(permissions.canReadMcpServer("1", "one")).thenReturn(true);
        var bindings = new SupervisorCapabilityCatalog(mock(AgentRegistry.class), mcp, permissions,
                mock(A2aExecutionService.class), ToolCallbackProvider.from(), mapper);
        runner.close();
        factory.close();
        factory = newFactory(events, bindings);
        graph = factory.create(new MemorySaver());
        runner = new SupervisorToolLoopRunner(factory, graph, store, properties, claims);
        when(model.call(anyList(), anyList())).thenReturn(calls(call("target", SupervisorCapabilityCatalog.alias(MCP_ID), "{}")),
                new AssistantMessage("done"));
        var waiting = runner.execute(new SupervisorTaskRequest("session", "1", runId, "trace", "find",
                Map.of("requireApproval", true), "api", false));
        assertThat(waiting.status()).isEqualTo("WAITING_USER_APPROVAL");
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
        return mcp;
    }

    private com.bkanent.agent.model.distributed.SupervisorTaskResponse approveMcp(String runId) {
        var approval = state(runId).pendingApproval;
        return runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(approval.approvalId(), runId, "session",
                com.bkanent.common.agent.ApprovalStatus.APPROVED, "1", null, "trace", approval.subjectVersion()));
    }

    @Test
    void mcpOutputOnlyChangeRejectsApprovedCallBeforeSend() throws Exception {
        String runId = "changed-output";
        var mcp = waitForMcpApproval(runId, MCP_OUTPUT);
        when(mcp.listTools()).thenReturn(List.of(searchTool(MCP_OUTPUT.replace("integer", "string"))));
        assertMcpVersionRejected(runId, mcp);
    }

    @Test
    void formattingOnlyMcpOutputChangeSendsApprovedCallOnce() throws Exception {
        String runId = "same-output";
        var mcp = waitForMcpApproval(runId, MCP_OUTPUT);
        when(mcp.listTools()).thenReturn(List.of(searchTool("""
                {"properties": {"count": {"type": "integer"}}, "type": "object"}
                """)));
        when(mcp.callTool("one", "search", Map.of())).thenReturn(new AgentMcpCallResult("one", "search", "ok", Map.of("count", 1)));
        assertThat(approveMcp(runId).status()).isEqualTo("COMPLETED");
        verify(mcp).callTool("one", "search", Map.of());
        assertThat(store.find(runId, "target").status()).isEqualTo("COMPLETED");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = MCP_OUTPUT)
    void legacyRawInputCheckpointNeverAuthorizesMcpResume(String output) throws Exception {
        String runId = "legacy-input-only";
        var mcp = waitForMcpApproval(runId, output);
        var checkpoint = graph.lastStateOf(com.alibaba.cloud.ai.graph.RunnableConfig.builder().threadId(runId).build()).orElseThrow();
        var legacy = factory.stateOf(checkpoint.state());
        legacy.visibleCapabilityVersions.put(MCP_ID, MCP_INPUT);
        graph.updateState(checkpoint.config(), factory.updates(legacy, "PauseApproval"));
        assertMcpVersionRejected(runId, mcp);
    }

    private void assertMcpVersionRejected(String runId, AgentMcpClient mcp) {
        var response = approveMcp(runId);
        assertThat(response.status()).isEqualTo("FAILED");
        assertThat(response.governanceMetadata()).containsEntry("errorCode", "CAPABILITY_VERSION_CHANGED");
        assertThat(store.find(runId, "target").status()).isEqualTo("REJECTED");
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
    }

    @Test
    void approvalRejectionDoesNotDependOnLiveCatalog() {
        when(model.call(anyList(), anyList())).thenReturn(calls(call("denied", "search", "{}")));
        runner.execute(new SupervisorTaskRequest("session", "1", "offline-deny", "trace", "find", Map.of("requireApproval", true), "api", false));
        var pending = state("offline-deny").pendingApproval;
        when(catalog.snapshot("1", true)).thenThrow(new IllegalStateException("offline"));
        assertThat(runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(pending.approvalId(), "offline-deny", "session",
                com.bkanent.common.agent.ApprovalStatus.REJECTED, "1", null, "trace", pending.subjectVersion())).status()).isEqualTo("CANCELED");
        assertThat(store.find("offline-deny", "denied").status()).isEqualTo("REJECTED");
        assertThat(effects).hasValue(0);
    }

    @Test
    void saturatedExecutorAuditsUnsentCallsAndSharedDeadlineBoundsWholeBatch() throws Exception {
        factory.close(); runner.close();
        properties.setMaxConcurrency(1); properties.setMaxQueuedCalls(1); properties.setToolTimeoutMs(200);
        factory = newFactory(events);
        graph = factory.create(new MemorySaver());
        runner = new SupervisorToolLoopRunner(factory, graph, store, properties, claims);
        var release = new java.util.concurrent.CountDownLatch(1);
        ToolCallback blocking = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return capability("search").callback().getToolDefinition(); }
            public String call(String input) {
                effects.incrementAndGet();
                // A submitted remote call cannot prove cancellation merely from a local interrupt.
                boolean done = false;
                while (!done) { try { done = release.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { } }
                return "actual";
            }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:search", new SupervisorCapability("local:search", "local", "search", "1", blocking)));
        var original = request("saturated", null, null, "find");
        store.register("saturated", original);
        store.prepare("saturated", "cached", "local:search", "{}");
        store.complete("saturated", "cached", "known result");
        when(model.call(anyList(), anyList())).thenReturn(calls(call("running", "search", "{}"), call("queued", "search", "{}"),
                call("rejected", "search", "{}"), call("cached", "search", "{}")));
        try {
            long start = System.nanoTime();
            var response = runner.execute(request("saturated", null, null, "find"));
            assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(550);
            assertThat(response.governanceMetadata()).containsEntry("errorCode", "OUTCOME_UNKNOWN");
            assertThat(store.find("saturated", "running").status()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(store.find("saturated", "queued").status()).isEqualTo("REJECTED");
            assertThat(store.find("saturated", "queued").result()).contains("CALL_DEADLINE_EXCEEDED");
            assertThat(store.find("saturated", "rejected").status()).isEqualTo("REJECTED");
            assertThat(store.find("saturated", "rejected").result()).contains("EXECUTOR_BUSY");
            assertThat(store.find("saturated", "cached").result()).isEqualTo("known result");
            assertThat(state("saturated").messages.stream().filter(message -> "tool".equals(message.role()))
                    .flatMap(message -> message.responses().stream()).filter(result -> "cached".equals(result.id())))
                    .singleElement().satisfies(result -> assertThat(result.responseData()).isEqualTo("known result"));
            var captured = org.mockito.ArgumentCaptor.forClass(com.bkanent.common.agent.SessionStreamEvent.class);
            verify(events, atLeastOnce()).publish(captured.capture());
            assertThat(captured.getAllValues()).anySatisfy(event -> {
                assertThat(event.eventType()).isEqualTo("tool.rejected");
                assertThat(event.metadata()).containsEntry("callId", "rejected");
            });
            assertThat(effects).hasValue(1);
        } finally { release.countDown(); }
    }

    @Test
    void definiteKnowledgeFailureCompletesAndFinishedLedgerDoesNotResend() {
        ToolCallback read = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("milvusKnowledgeSearch").description("read").inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) { effects.incrementAndGet(); throw new com.bkanent.common.rag.RagException(com.bkanent.common.rag.RagErrorCode.DEPENDENCY_UNAVAILABLE); }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:milvusKnowledgeSearch", new SupervisorCapability("local:milvusKnowledgeSearch", "local", "milvusKnowledgeSearch", "1", read)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("read", "milvusKnowledgeSearch", "{}")),
                calls(call("read", "milvusKnowledgeSearch", "{}")), new AssistantMessage("dependency unavailable"));
        assertThat(runner.execute(request("knowledge-failure", null, null, "find")).status()).isEqualTo("COMPLETED");
        assertThat(store.find("knowledge-failure", "read").status()).isEqualTo("COMPLETED");
        assertThat(store.find("knowledge-failure", "read").result()).contains("DEPENDENCY_UNAVAILABLE", "readOnly").doesNotContain("OUTCOME_UNKNOWN", "PERMISSION_DENIED");
        runner.execute(request("knowledge-failure", null, null, "find"));
        assertThat(effects).hasValue(1);
    }

    @Test
    void knowledgeTimeoutAndLateSuccessKeepFirstTerminalResult() throws Exception {
        properties.setToolTimeoutMs(100);
        var release = new java.util.concurrent.CountDownLatch(1);
        var returned = new java.util.concurrent.CountDownLatch(1);
        ToolCallback read = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("milvusKnowledgeSearch").description("read").inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) {
                effects.incrementAndGet();
                while (release.getCount() != 0) { try { release.await(); } catch (InterruptedException ignored) { } }
                returned.countDown(); return "late success";
            }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:milvusKnowledgeSearch", new SupervisorCapability("local:milvusKnowledgeSearch", "local", "milvusKnowledgeSearch", "1", read)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("read", "milvusKnowledgeSearch", "{}")), new AssistantMessage("timeout"));
        try {
            assertThat(runner.execute(request("knowledge-timeout", null, null, "find")).status()).isEqualTo("COMPLETED");
            assertThat(store.find("knowledge-timeout", "read").result()).contains("TIMEOUT").doesNotContain("OUTCOME_UNKNOWN");
            release.countDown(); assertThat(returned.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            store.completeKnowledgeRead("knowledge-timeout", "read", "late success", null);
            assertThat(store.find("knowledge-timeout", "read").result()).contains("TIMEOUT").doesNotContain("late success");
            runner.execute(request("knowledge-timeout", null, null, "find"));
            assertThat(effects).hasValue(1);
        } finally { release.countDown(); }
    }

    @Test
    void knowledgeMissingCredentialsIsNotPermissionOrUnknownAndOrdinarySupervisorNeedsNoRag() {
        ToolCallback read = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("milvusKnowledgeSearch").description("read").inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) { throw new com.bkanent.agent.security.AgentRagAuthenticationException("AUTHENTICATION_REQUIRED"); }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:milvusKnowledgeSearch", new SupervisorCapability("local:milvusKnowledgeSearch", "local", "milvusKnowledgeSearch", "1", read)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("read", "milvusKnowledgeSearch", "{}")), new AssistantMessage("authenticate"), new AssistantMessage("ordinary response"));
        runner.execute(request("knowledge-missing", null, null, "find"));
        assertThat(store.find("knowledge-missing", "read").result()).contains("AUTHENTICATION_REQUIRED").doesNotContain("PERMISSION_DENIED", "OUTCOME_UNKNOWN");
        assertThat(runner.execute(request("no-knowledge", null, null, "hello")).finalAnswer()).isEqualTo("ordinary response");
    }

    @Test
    void abandonedKnowledgeReadIsDefiniteFailureWithoutResendingOriginalClaim() {
        store.register("read-recovery", request("read-recovery", null, null, "find"));
        store.prepare("read-recovery", "read", "local:milvusKnowledgeSearch", "{}");
        store.claim("read-recovery", "read");
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:milvusKnowledgeSearch", capability("milvusKnowledgeSearch")));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("read", "milvusKnowledgeSearch", "{}")), new AssistantMessage("not resent"));
        assertThat(runner.execute(request("read-recovery", null, null, "find")).status()).isEqualTo("COMPLETED");
        assertThat(store.find("read-recovery", "read").result()).contains("DEPENDENCY_UNAVAILABLE").doesNotContain("OUTCOME_UNKNOWN");
        assertThat(effects).hasValue(0);
    }

    @Test
    void workerUsesBoundedDedicatedLeaseWithoutCredentialsInModelOrCheckpoint() throws Exception {
        var auth = mock(com.bkanent.common.rpc.AuthPermissionRpcService.class);
        when(auth.resolvePrincipal("transport-only-value")).thenReturn(new com.bkanent.common.rpc.AuthenticatedPrincipal(1L));
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("auth", auth);
        var leases = new com.bkanent.agent.security.AgentRagCredentialLeaseStore(new com.bkanent.agent.config.AgentRagConsumerProperties(), beans.getBeanProvider(com.bkanent.common.rpc.AuthPermissionRpcService.class));
        factory.setRagCredentials(leases); runner.setRagCredentials(leases);
        try (var header = leases.openAuthorization("Bearer transport-only-value")) { leases.capture("async-read", "1"); }
        ToolCallback read = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("milvusKnowledgeSearch").description("read").inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) { assertThat(leases.credentials("1").accessToken()).isEqualTo("transport-only-value"); effects.incrementAndGet(); return "safe result"; }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:milvusKnowledgeSearch", new SupervisorCapability("local:milvusKnowledgeSearch", "local", "milvusKnowledgeSearch", "1", read)));
        when(model.call(anyList(), anyList())).thenAnswer(call -> {
            assertThat(mapper.writeValueAsString(call.getArgument(0))).doesNotContain("transport-only-value");
            return effects.get() == 0 ? calls(call("read", "milvusKnowledgeSearch", "{}")) : new AssistantMessage("done");
        });
        assertThat(runner.execute(request("async-read", null, null, "find")).status()).isEqualTo("COMPLETED");
        assertThat(mapper.writeValueAsString(state("async-read"))).doesNotContain("transport-only-value");
        assertThat(store.json(store.originalRequest("async-read"))).doesNotContain("transport-only-value");
        try (var lease = leases.openLease("async-read", "1")) { assertThatThrownBy(() -> leases.credentials("1")).hasMessage("AUTHENTICATION_REQUIRED"); }
        assertThat(effects).hasValue(1);
    }

    @Test
    void completedRunRejectsCrossSessionChangedBodyAndPolicyBeforeAnyFurtherEffect() {
        when(model.call(anyList(), anyList())).thenReturn(calls(call("original", "search", "{}")), new AssistantMessage("done"));
        var original = request("identity", null, null, "find");
        var completed = runner.execute(original);
        clearInvocations(model, events, catalog, memory);
        for (var conflicting : List.of(
                new SupervisorTaskRequest("other-session", "1", "identity", "trace", "find", Map.of(), "api", false),
                request("identity", null, null, "changed"),
                new SupervisorTaskRequest("session", "1", "identity", "trace", "find", Map.of("requireApproval", true), "api", false))) {
            assertThatThrownBy(() -> runner.execute(conflicting)).hasMessage("RUN_REQUEST_ID_CONFLICT");
        }
        verifyNoInteractions(model, events, catalog, memory);
        assertThat(effects).hasValue(1);
        assertThat(runner.execute(original)).isEqualTo(completed);
    }

    @Test
    void unknownRunRejectsChangedInputWithoutResendingItsOriginalCall() {
        ToolCallback failing = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return capability("search").callback().getToolDefinition(); }
            public String call(String input) { effects.incrementAndGet(); throw new IllegalStateException("unknown remote effect"); }
        };
        when(catalog.snapshot("1", true)).thenReturn(Map.of("local:search", new SupervisorCapability("local:search", "local", "search", "1", failing)));
        when(model.call(anyList(), anyList())).thenReturn(calls(call("original-unknown", "search", "{}")));
        runner.execute(request("unknown-identity", null, null, "find"));
        assertThatThrownBy(() -> runner.execute(request("unknown-identity", null, null, "different"))).hasMessage("RUN_REQUEST_ID_CONFLICT");
        assertThat(store.find("unknown-identity", "original-unknown").status()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(effects).hasValue(1);
        verify(model, times(1)).call(anyList(), anyList());
    }

    @Test
    void chatContinuationSessionIsTakenFromOriginalOwnerNotSuppliedModelIdentity() {
        store.register("chat-run", request("chat-run", null, null, "find"));
        assertThat(runner.sessionIdForChat("chat-run", null, null, "1")).isEqualTo("session");
        assertThatThrownBy(() -> runner.sessionIdForChat("chat-run", null, "another", "1")).hasMessage("CONTINUATION_SESSION_MISMATCH");
        assertThatThrownBy(() -> runner.sessionIdForChat("chat-run", null, null, "2")).hasMessage("CONTINUATION_OWNER_MISMATCH");
        assertThat(runner.sessionIdForChat(null, null, null, "1")).isNotBlank();
        assertThat(runner.sessionIdForChat(null, "chat-run", null, "1")).isEqualTo("session");
        assertThatThrownBy(() -> runner.sessionIdForChat(null, "chat-run", "other", "1")).hasMessage("RUN_REQUEST_ID_CONFLICT");
        verifyNoInteractions(model, events);
    }

    private ToolLoopState state(String id) { return factory.stateOf(graph.lastStateOf(com.alibaba.cloud.ai.graph.RunnableConfig.builder().threadId(id).build()).orElseThrow().state()); }
    private SupervisorTaskRequest request(String id, SkillSelection skill, String continueId, String message) {
        return new SupervisorTaskRequest("session", "1", id, "trace", message, Map.of(), "api", false, skill, continueId, null);
    }
    private static String authzNonce(byte value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    private SupervisorCapability capability(String name) {
        ToolCallback callback = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name(name).description("actual " + name).inputSchema("{\"type\":\"object\"}").build(); }
            public String call(String input) { effects.incrementAndGet(); return "{\"nextHints\":[\"contract\"],\"result\":\"real\"}"; }
        };
        return new SupervisorCapability("local:" + name, "local", name, "1", callback);
    }
    private AssistantMessage.ToolCall call(String id, String name, String arguments) { return new AssistantMessage.ToolCall(id, "function", name, arguments); }
    private AssistantMessage calls(AssistantMessage.ToolCall... calls) { return AssistantMessage.builder().content("").toolCalls(List.of(calls)).build(); }
    /** 最终同一样例：真实临时对话推荐到实际Studio选择/域报告，不绑定客户档案、不新增业务服务。 */
    private void verifyTemporaryComparison43(org.springframework.test.web.servlet.MockMvc mvc,String path,
            org.springframework.jdbc.core.JdbcTemplate jdbc,com.bkanent.agent.studio.StudioRepository repository,
            com.bkanent.agent.studio.StudioWorkspaceService works,com.bkanent.agent.studio.StudioArtifactsService artifacts,
            com.bkanent.agent.studio.StudioCommandService commands,com.bkanent.agent.studio.StudioListingReader listingReader,
            com.bkanent.agent.service.SupervisorAsyncWorkflowService async,com.bkanent.agent.client.SupervisedWorkflowTransport transport,
            AgentRagCredentialLeaseStore credentials)throws Exception{
        if(pairProbe!=null){pairProbe.close();pairProbe=null;}
        var create=mapper.createObjectNode().put("requestId","temporary-work-43").put("goal","临时三房推荐与对比");
        create.putObject("context").putArray("refs");create.withObject("/context").putObject("criteria");
        var made=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
            .contentType("application/json").content(create.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
        var actualWork=mapper.readTree(made.getContentAsByteArray()).path("data");
        String work=actualWork.path("workId").asText(),sessionId=actualWork.path("sessionId").asText();
        String requestId="temporary-run-43";
        String run=UUID.nameUUIDFromBytes(("123:"+work+":"+requestId).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        assertThat(work).isNotBlank();assertThat(sessionId).isNotBlank();
        var signed=pairComposition.signed().get();
        var operations=signed.context().allowedOperations().stream().filter(op->!op.startsWith("customer.")).toList();
        var entry=verifiedComparisonEntry(signed,operations,pairComposition.authority(),false,run,sessionId);
        var auth=entry.response();
        doAnswer(inv->AgentAuthorizationScope.open(entry)).when(credentials).openLease(anyString(),anyString());
        pairProbe=(AutoCloseable)Class.forName("com.bkanent.listing.a2a.ListingSnapshotWorkflowHttpTest$PairProbe")
            .getConstructor(java.security.KeyPair.class,java.security.KeyPair.class,String.class,String.class)
            .newInstance(pairComposition.authority(),pairComposition.caller(),run,sessionId);
        var provider=new org.springframework.beans.factory.support.StaticListableBeanFactory();
        // 临时推荐不依靠Customer服务或任何建档客户权。
        provider.addBean("listingSource",pairProbe);
        var authorization=mock(AgentAuthorizationProperties.class);when(authorization.isEnabled()).thenReturn(true);
        when(authorization.getKeyId()).thenReturn("fixture-agent");when(authorization.signingKey()).thenReturn(pairComposition.caller().getPrivate());
        var source=new com.bkanent.agent.studio.StudioRecommendationSourceReader(provider.getBeanProvider(com.bkanent.common.rpc.CustomerRecommendationSourceRpcService.class),
            provider.getBeanProvider(com.bkanent.common.rpc.ListingRecommendationSourceRpcService.class),authorization,mapper);
        org.springframework.test.util.ReflectionTestUtils.setField(artifacts,"pairSourceReader",source);
        // 手工组装测试中的实际查询服务也接通生产的推荐源核对依赖，而非绕过临时成果的当前源权限门。
        var workflowQuery=org.springframework.test.util.ReflectionTestUtils.getField(artifacts,"queries");
        org.springframework.test.util.ReflectionTestUtils.setField(workflowQuery,"recommendationSources",listingReader);
        org.springframework.test.util.ReflectionTestUtils.setField(commands,"pairs",new com.bkanent.agent.studio.StudioRecommendationPairService(repository,
            new com.bkanent.agent.studio.StudioJson(mapper),artifacts,works,source,mock(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.class),transport,mapper));
        doAnswer(inv->
            pairProbe.getClass().getMethod("check",AuthzResponse.class,List.class).invoke(pairProbe,auth,inv.getArgument(1)))
            .when(listingReader).recommendationVersionsCurrent(eq("123"),anyList());
        doAnswer(inv->{
            assertThat(inv.<String>getArgument(1)).isEqualTo(sessionId);
            return pairProbe.getClass().getMethod("exchange",com.fasterxml.jackson.databind.JsonNode.class,String.class)
                .invoke(pairProbe,inv.getArgument(2),"listing.read");
        }).when(transport).exchangeListingRecommendation(anyString(),anyString(),any());
        var contracts=new com.bkanent.common.a2a.workflow.WorkflowContractRegistry();
        String action=SupervisorRecommendationService.ACTION;
        var ext=Map.of("uri",com.bkanent.common.a2a.workflow.WorkflowContractRegistry.COMPARISON_EXTENSION,
            "params",Map.of("availability","PARTIAL","readyActions",List.of(action),
                "fingerprints",Map.of(action,contracts.fingerprint("listing-agent",action,"1.0"))));
        var card=new com.bkanent.common.agent.AgentCard("listing-agent","listing","房源","1",
            List.of(),List.of("listing"),false,true,"http://listing/a2a",List.of("text"),List.of("application/json"),
            List.of(),Map.of("extensions",List.of(ext)),"JSONRPC","0.2.5");
        var descriptor=new com.bkanent.agent.registry.RegisteredAgentDescriptor("listing-agent","http://listing",
            "/.well-known/agent.json","/a2a",com.bkanent.agent.registry.AgentRuntimeType.ALIBABA_A2A,
            com.bkanent.agent.registry.AgentDescriptorSource.DISCOVERED_CARD,card,Map.of());
        var registry=mock(AgentRegistry.class);when(registry.listDescriptors()).thenReturn(List.of(descriptor));
        when(registry.getByAgentId("listing-agent")).thenReturn(Optional.of(descriptor));
        var permission=mock(AgentPermissionService.class);when(permission.canInvokeChildAgent("123",descriptor)).thenReturn(true);
        var realCatalog=new SupervisorCapabilityCatalog(registry,mock(AgentMcpClient.class),permission,mock(A2aExecutionService.class),
            ToolCallbackProvider.from(new ToolCallback[0]),mapper);
        org.springframework.test.util.ReflectionTestUtils.setField(realCatalog,"recommendations",new SupervisorRecommendationService(transport,mapper));
        doAnswer(inv->realCatalog.snapshot("123",inv.getArgument(1))).when(catalog).snapshot(eq("123"),anyBoolean());
        doAnswer(inv->{realCatalog.validateArguments(inv.getArgument(0),inv.getArgument(1));return null;}).when(catalog).validateArguments(any(),anyMap());
        // 仅受控提供用户明确的工具参数；生产Catalog、Graph、持久结果、领域求值均实际执行。
        var args=mapper.createObjectNode();var criteria=args.putObject("prepareRecommendation").put("budgetUpperYuan","1200000.00");
        criteria.putArray("regionRefs").add("440106");criteria.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
        criteria.put("preferredLayout","南北通透");
        doReturn(calls(call("temporary-recommendation-43",SupervisorCapabilityCatalog.alias("a2a:listing-agent"),args.toString())),
            new AssistantMessage("已完成本轮临时推荐。")).when(model).call(anyList(),anyList());
        doAnswer(inv->{
            SupervisorTaskRequest admitted=inv.getArgument(0);
            assertThat(admitted.requestId()).isEqualTo(run);assertThat(admitted.sessionId()).isEqualTo(sessionId);
            assertThat(admitted.context()).doesNotContainKey("customerMatch").doesNotContainKey("customerId");
            var result=runner.execute(admitted);
            return new com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse(result.sessionId(),result.taskId(),"controlled-temporary-"+run,result.status(),result.traceId());
        }).when(async).submitWorkflow(any());
        var runInput=mapper.createObjectNode().put("requestId",requestId).put("mode","NEW").put("expectedContextRevision",1)
            .put("message","临时按440106，预算120万元，三房两厅，偏好南北通透，暂不建立客户档案");
        runInput.putArray("baseArtifactRefs");
        var admitted=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path+"/"+work+"/runs")
            .contentType("application/json").content(runInput.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
        var actualRun=mapper.readTree(admitted.getContentAsByteArray()).path("data");
        assertThat(actualRun.path("runId").asText()).isEqualTo(run);
        assertThat(actualRun.path("rawStatus").asText()).isEqualTo("WAITING_USER_APPROVAL");
        var approval=state(run).pendingApproval;
        var completed=runner.resume(new com.bkanent.common.agent.ApprovalCallbackRequest(approval.approvalId(),run,sessionId,
            com.bkanent.common.agent.ApprovalStatus.APPROVED,"123",null,"trace",approval.subjectVersion()));
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_task_artifact WHERE artifact_type='listing.recommendation' AND task_id=?",Long.class,run)).isEqualTo(1L);
        assertThat(store.find(run,"temporary-recommendation-43").status()).isEqualTo("COMPLETED");
        try(var scope=AgentAuthorizationScope.open(entry)){
            var sourceResponse=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path+"/"+work+"/artifacts"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var sourceItems=mapper.readTree(sourceResponse.getContentAsByteArray()).at("/data/items");
            assertThat(sourceItems.size()).as("实际源权限核对后的临时推荐列表").isEqualTo(1);
            var listSource=sourceItems.get(0);
            var actualDetail=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/agent/studio/v1/artifact-series/"+listSource.path("seriesId").asText()).param("version","1"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var original=mapper.readTree(actualDetail.getContentAsByteArray()).path("data");
            for(String field:List.of("seriesId","revisionId","version","content","actions"))assertThat(original.path(field)).isEqualTo(listSource.path(field));
            assertThat(original.path("type").asText()).isEqualTo("listing.recommendation");
            assertThat(original.at("/content/criteria/budgetUpperYuan").asText()).isEqualTo("1200000");
            assertThat(original.path("content").has("customerMatchSource")).isFalse();
            assertThat(original.at("/content/candidates").size()).isEqualTo(3);
            assertThat(original.at("/actions/0/kind").asText()).isEqualTo("CREATE_COMPARISON_PAIR");
            String series=original.path("seriesId").asText(),resource="/agent/studio/v1/artifact-series/"+series;
            var pageResponse=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(resource+"/recommendation-candidates").param("version","1"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var page=mapper.readTree(pageResponse.getContentAsByteArray()).path("data");
            assertThat(page.path("criteriaHash")).isEqualTo(original.at("/content/criteriaHash"));
            var command=mapper.createObjectNode().put("requestId","comparison-create-43000000-0000-4000-8000-000000000001").put("expectedContextRevision",1)
                .put("actionId",original.at("/actions/0/actionId").asText());
            command.putArray("artifactRefs").addObject().put("seriesId",series).put("revisionId",original.path("revisionId").asText()).put("version",1);
            var selection=command.putObject("input").putArray("selection");
            for(String id:List.of("93","91")){
                var candidate=page.path("items").valueStream().filter(row->id.equals(row.at("/listingRef/sourceId").asText())).findFirst().orElseThrow();
                selection.addObject().put("expectedRevision",candidate.path("listingVersion").asText()).set("listingRef",candidate.path("listingRef"));
            }
            String endpoint=path+"/"+work+"/commands";
            var madeReport=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(endpoint)
                .contentType("application/json").content(command.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var receipt=mapper.readTree(madeReport.getContentAsByteArray()).path("data");
            String reportSeries=receipt.at("/artifactRefs/0/seriesId").asText();
            var report=mapper.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+reportSeries))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
            assertThat(report.at("/content/selection")).isEqualTo(selection);
            String reportId=report.at("/content/reportId").asText();
            assertThat(reportId).matches("[a-f0-9]{32}");
            var replay=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(endpoint).contentType("application/json").content(command.toString()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            assertThat(mapper.readTree(replay.getContentAsByteArray()).path("data")).isEqualTo(receipt);
            assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(1L);
            String seal=(String)pairProbe.getClass().getMethod("metadataDigest",String.class).invoke(pairProbe,reportId);
            String pdf=(String)pairProbe.getClass().getMethod("pdfDigest",AuthzResponse.class,String.class).invoke(pairProbe,auth,reportId);
            pairProbe.getClass().getMethod("changePriceForRegeneration").invoke(pairProbe);
            var changed=readRecoveryOriginal(mvc,report);
            assertThat(changed.at("/content/report/freshness/state").asText()).isEqualTo("CHANGED");
            var regeneration=mapper.createObjectNode().put("requestId","regeneration-43000000-0000-4000-8000-000000000001")
                .put("actionId","regenerate-comparison:"+reportSeries).put("expectedContextRevision",1);
            regeneration.putArray("artifactRefs").addObject().put("seriesId",reportSeries).put("revisionId",report.path("revisionId").asText()).put("version",1);
            regeneration.putObject("input");
            var regenResponse=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(endpoint)
                .contentType("application/json").content(regeneration.toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse();
            var regenReceipt=mapper.readTree(regenResponse.getContentAsByteArray()).path("data");
            var current=mapper.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/studio/v1/artifact-series/"+regenReceipt.at("/artifactRefs/0/seriesId").asText()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
            String currentId=current.at("/content/reportId").asText();
            assertThat(currentId).isNotEqualTo(reportId);
            assertThat(current.at("/content/report/previousReportId").asText()).isEqualTo(reportId);
            assertThat(current.at("/content/criteriaHash")).isEqualTo(original.at("/content/criteriaHash"));
            assertThat(current.at("/content/selection/0/listingRef")).isEqualTo(report.at("/content/selection/0/listingRef"));
            assertThat(current.at("/content/selection/1/listingRef")).isEqualTo(report.at("/content/selection/1/listingRef"));
            assertThat(current.at("/content/selection/0/expectedRevision").asText()).isEqualTo("listing-v6");
            var domain=(com.fasterxml.jackson.databind.JsonNode)pairProbe.getClass().getMethod("genericReport",AuthzResponse.class,String.class).invoke(pairProbe,auth,currentId);
            assertThat(domain.path("criteria")).isEqualTo(original.at("/content/criteria"));
            pairProbe.getClass().getMethod("takeTemporaryOffline").invoke(pairProbe);
            var rejected=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(endpoint).contentType("application/json")
                .content(regeneration.deepCopy().put("requestId","regeneration-43000000-0000-4000-8000-000000000002").toString())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict()).andReturn().getResponse();
            assertThat(mapper.readTree(rejected.getContentAsByteArray()).path("code").asText()).isEqualTo("REGENERATION_UNAVAILABLE");
            var finalHistory=readRecoveryOriginal(mvc,report);
            assertThat(pairProbe.getClass().getMethod("stored").invoke(pairProbe)).isEqualTo(2L);
            assertThat(pairProbe.getClass().getMethod("metadataDigest",String.class).invoke(pairProbe,reportId)).isEqualTo(seal);
            assertThat(pairProbe.getClass().getMethod("pdfDigest",AuthzResponse.class,String.class).invoke(pairProbe,auth,reportId)).isEqualTo(pdf);
            var actual=Map.ofEntries(Map.entry("source",original),Map.entry("candidates",page),Map.entry("command",command),Map.entry("receipt",receipt),
                Map.entry("report",report),Map.entry("history",changed),Map.entry("regen-command",regeneration),Map.entry("regen-receipt",regenReceipt),
                Map.entry("regen-report",current),Map.entry("off-sale",mapper.readTree(rejected.getContentAsByteArray())),Map.entry("final-history",finalHistory),
                Map.entry("regen-domain",domain),Map.entry("run-input",runInput));
            for(var item:actual.entrySet())java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation43-temporary-studio-"+item.getKey()+".json"),item.getValue().toString());
            System.out.println("COMPARISON43_REAL_TEMPORARY_DIALOGUE_GRAPH_STUDIO_SAME_SCHEMA_DOMAIN_PAIR_REGEN_HISTORY_PDF_OFFSALE_NO_CUSTOMER_OK");
        }
    }
    private static AgentAuthorizationScope.Entry verifiedComparisonEntry(AuthzResponse original,List<String> operations,
            java.security.KeyPair authority,boolean legacyAdmin)throws Exception{
        return verifiedComparisonEntry(original,operations,authority,legacyAdmin,original.context().runId(),original.context().sessionId());
    }
    private static AgentAuthorizationScope.Entry verifiedComparisonEntry(AuthzResponse original,List<String> operations,
            java.security.KeyPair authority,boolean legacyAdmin,String run,String workSession)throws Exception{
        long now=Instant.now().getEpochSecond();var prior=original.context();var oldSnapshot=original.snapshot();
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        long revision=prior.permissionRevision()+1;
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(prior.actorId(),revision,oldSnapshot.catalogVersion(),
            legacyAdmin,operations,null,prior.businessIdentities(),AuthzContract.ALGORITHM,prior.keyId(),null),authority.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snapshot);
        var ctx=AuthzSignature.sign(new AuthorizationContext(prior.actorId(),revision,prior.credentialEpoch(),hash,operations,
            prior.audience(),prior.requestId(),run,workSession,prior.policyDigest(),prior.requestHash(),nonce,
            now,now+60,now+60,prior.businessIdentities(),AuthzContract.ALGORITHM,prior.keyId(),null),authority.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(ctx.actorId(),revision,ctx.credentialEpoch(),AuthorizationStatus.ACTIVE,
            hash,now,now+30,nonce,AuthzContract.ALGORITHM,ctx.keyId(),null),authority.getPrivate());
        var response=new AuthzResponse(snapshot,ctx,fresh);
        var session=AuthorizationSession.fromEntry(response,ctx.audience(),new AuthorizationSession.ResponseCorrelation(
            ctx.requestId(),ctx.requestHash(),nonce),new AuthorizationCache(4,1024*1024,java.time.Duration.ofMinutes(1),2),
            Map.of(ctx.keyId(),authority.getPublic()),Clock.systemUTC());
        var ctor=AgentAuthorizationScope.Entry.class.getDeclaredConstructor(AuthzResponse.class,RequestBinding.class,AuthorizationSession.class);
        ctor.setAccessible(true);
        return ctor.newInstance(response,null,session);
    }

}
