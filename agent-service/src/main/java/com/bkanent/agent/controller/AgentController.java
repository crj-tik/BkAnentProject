package com.bkanent.agent.controller;

import com.bkanent.agent.mcp.AgentMcpClient;
import com.bkanent.common.mcp.DynamicMcpClientManager;
import com.bkanent.agent.mcp.model.AgentMcpToolDescriptor;
import com.bkanent.agent.mcp.model.AgentToolCatalogItem;
import com.bkanent.agent.mcp.model.DiscoveredMcpTool;
import com.bkanent.common.mcp.DynamicMcpConnectionConfig;
import com.bkanent.agent.mcp.model.McpServerStatus;
import com.bkanent.agent.mcp.model.RegisteredMcpTool;
import com.bkanent.agent.model.chat.AgentChatRequest;
import com.bkanent.agent.model.chat.AgentChatResponse;
import com.bkanent.agent.model.distributed.SupervisorAsyncTaskCreateResponse;
import com.bkanent.agent.model.distributed.SupervisorAsyncTaskStatusResponse;
import com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowCreateResponse;
import com.bkanent.agent.model.distributed.SupervisorAsyncWorkflowStatusResponse;
import com.bkanent.agent.model.distributed.AgentCatalogView;
import com.bkanent.agent.model.distributed.GovernanceGrayReleaseOverrideRequest;
import com.bkanent.agent.model.distributed.GovernanceRateLimitOverrideRequest;
import com.bkanent.agent.model.distributed.SessionEventAuditView;
import com.bkanent.agent.model.distributed.SupervisorGovernanceView;
import com.bkanent.agent.model.distributed.SupervisorDiagnosticsView;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.bkanent.agent.model.distributed.SupervisorWorkflowView;
import com.bkanent.agent.model.distributed.TaskArtifactView;
import com.bkanent.agent.model.rag.ListingIndexRequest;
import com.bkanent.agent.model.rag.ListingRagQueryRequest;
import com.bkanent.agent.model.rag.ListingRagResponse;
import com.bkanent.agent.milvus.core.model.MilvusCollectionInitRequest;
import com.bkanent.agent.milvus.core.model.MilvusSearchResult;
import com.bkanent.agent.milvus.listing.ListingMilvusService;
import com.bkanent.agent.milvus.memory.AgentMemoryMilvusService;
import com.bkanent.agent.service.AgentCapabilityService;
import com.bkanent.agent.service.AgentOrchestratorService;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorAsyncTaskService;
import com.bkanent.agent.service.SupervisorAsyncWorkflowService;
import com.bkanent.agent.service.SupervisorAgentCatalogService;
import com.bkanent.agent.service.SupervisorDiagnosticsService;
import com.bkanent.agent.service.SupervisorEventAuditQueryService;
import com.bkanent.agent.service.SupervisorApprovalTodoService;
import com.bkanent.agent.service.SupervisorTaskService;
import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.bkanent.agent.service.SupervisorWorkflowService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.agent.service.AgentToolCatalogService;
import com.bkanent.agent.service.McpDebugService;
import com.bkanent.agent.security.AgentPrincipalContext;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.agent.AgentCard;
import com.bkanent.common.agent.ApprovalCallbackRequest;
import com.bkanent.common.agent.GovernanceErrorCodes;
import com.bkanent.common.agent.PermissionErrorCodes;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.model.HealthStatusDTO;
import com.bkanent.common.marketing.campaign.MarketingContentDraftResponse;
import com.bkanent.common.model.PublishRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * AgentController 控制器。
 */
@RestController
@RequestMapping("/agent")
public class AgentController {
    private com.bkanent.agent.authorization.AgentExecutionBindingCoordinator executionBinding;
    @org.springframework.beans.factory.annotation.Autowired
    public void setExecutionBinding(com.bkanent.agent.authorization.AgentExecutionBindingCoordinator coordinator) {
        this.executionBinding = coordinator;
    }
    private com.bkanent.agent.orchestration.SupervisorToolLoopRunner toolLoopRunner;
    @org.springframework.beans.factory.annotation.Autowired
    public void setToolLoopRunner(com.bkanent.agent.orchestration.SupervisorToolLoopRunner runner) { this.toolLoopRunner = runner; }
    private com.bkanent.agent.security.AgentRagCredentialLeaseStore requestCredentials;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRagCredentials(com.bkanent.agent.security.AgentRagCredentialLeaseStore credentials) {
        this.requestCredentials = credentials;
    }

    @PostMapping("/supervisor/runs/cancel")
    public ApiResponse<SupervisorTaskResponse> cancelRun(@RequestParam(name = "runId") String runId, @RequestParam(name = "userId", required = false) String userId) {
        return guardedOriginalControl(() -> {
            String actor = authenticatedPrincipal.resolveUserId(userId);
            if (supervisorWorkflowQueryService.findWorkflow(runId, actor).isEmpty()) return ApiResponse.fail("RUN_NOT_FOUND", "run not found");
            return ApiResponse.ok(toolLoopRunner.cancel(runId, actor));
        });
    }

    @PostMapping("/supervisor/runs/reconcile")
    public ApiResponse<SupervisorTaskResponse> reconcileRun(@RequestParam(name = "runId") String runId, @RequestParam(name = "userId", required = false) String userId) {
        return guardedOriginalControl(() -> {
            String actor = authenticatedPrincipal.resolveUserId(userId);
            if (supervisorWorkflowQueryService.findWorkflow(runId, actor).isEmpty()) return ApiResponse.fail("RUN_NOT_FOUND", "run not found");
            return ApiResponse.ok(toolLoopRunner.reconcile(runId, actor));
        });
    }

    /**
     * 字段：agentMemoryMilvusService。
     */
    private final AgentMemoryMilvusService agentMemoryMilvusService;
    /**
     * 字段：listingMilvusService。
     */
    private final ListingMilvusService listingMilvusService;
    /**
     * 字段：agentOrchestratorService。
     */
    private final AgentOrchestratorService agentOrchestratorService;
    /**
     * 字段：agentCapabilityService。
     */
    private final AgentCapabilityService agentCapabilityService;
    /**
     * 字段：agentMcpClient。
     */
    private final AgentMcpClient agentMcpClient;
    /**
     * 字段：agentToolCatalogService。
     */
    private final AgentToolCatalogService agentToolCatalogService;
    /**
     * 字段：mcpDebugService。
     */
    private final McpDebugService mcpDebugService;
    /**
     * 字段：supervisorTaskService。
     */
    private final SupervisorTaskService supervisorTaskService;
    private final SupervisorAsyncTaskService supervisorAsyncTaskService;
    private final SupervisorAsyncWorkflowService supervisorAsyncWorkflowService;
    /**
     * 字段：supervisorWorkflowService。
     */
    private final SupervisorWorkflowService supervisorWorkflowService;
    private final SupervisorWorkflowQueryService supervisorWorkflowQueryService;
    private final SupervisorApprovalTodoService supervisorApprovalTodoService;
    private final SupervisorDiagnosticsService supervisorDiagnosticsService;
    private final SupervisorAgentCatalogService supervisorAgentCatalogService;
    private final SupervisorEventAuditQueryService supervisorEventAuditQueryService;
    private final SessionStreamService sessionStreamService;
    private final AgentPermissionService agentPermissionService;
    private final SupervisorGovernanceService supervisorGovernanceService;
    private final DynamicMcpClientManager dynamicMcpClientManager;
    private final AgentPrincipalContext authenticatedPrincipal;
    private final SupervisorSessionOwnershipService supervisorSessionOwnershipService;

    /**
     * 构造 AgentController 实例。
     */
    public AgentController(AgentMemoryMilvusService agentMemoryMilvusService,
                           ListingMilvusService listingMilvusService,
                           AgentOrchestratorService agentOrchestratorService,
                           AgentCapabilityService agentCapabilityService,
                           AgentMcpClient agentMcpClient,
                           AgentToolCatalogService agentToolCatalogService,
                           McpDebugService mcpDebugService,
                           SupervisorTaskService supervisorTaskService,
                           SupervisorAsyncTaskService supervisorAsyncTaskService,
                           SupervisorAsyncWorkflowService supervisorAsyncWorkflowService,
                           SupervisorWorkflowService supervisorWorkflowService,
                           SupervisorWorkflowQueryService supervisorWorkflowQueryService,
                           SupervisorApprovalTodoService supervisorApprovalTodoService,
                           SupervisorDiagnosticsService supervisorDiagnosticsService,
                           SupervisorAgentCatalogService supervisorAgentCatalogService,
                           SupervisorEventAuditQueryService supervisorEventAuditQueryService,
                           SessionStreamService sessionStreamService,
                           AgentPermissionService agentPermissionService,
                           SupervisorGovernanceService supervisorGovernanceService,
                           DynamicMcpClientManager dynamicMcpClientManager,
                           AgentPrincipalContext authenticatedPrincipal,
                           SupervisorSessionOwnershipService supervisorSessionOwnershipService) {
        this.agentMemoryMilvusService = agentMemoryMilvusService;
        this.listingMilvusService = listingMilvusService;
        this.agentOrchestratorService = agentOrchestratorService;
        this.agentCapabilityService = agentCapabilityService;
        this.agentMcpClient = agentMcpClient;
        this.agentToolCatalogService = agentToolCatalogService;
        this.mcpDebugService = mcpDebugService;
        this.supervisorTaskService = supervisorTaskService;
        this.supervisorAsyncTaskService = supervisorAsyncTaskService;
        this.supervisorAsyncWorkflowService = supervisorAsyncWorkflowService;
        this.supervisorWorkflowService = supervisorWorkflowService;
        this.supervisorWorkflowQueryService = supervisorWorkflowQueryService;
        this.supervisorApprovalTodoService = supervisorApprovalTodoService;
        this.supervisorDiagnosticsService = supervisorDiagnosticsService;
        this.supervisorAgentCatalogService = supervisorAgentCatalogService;
        this.supervisorEventAuditQueryService = supervisorEventAuditQueryService;
        this.sessionStreamService = sessionStreamService;
        this.agentPermissionService = agentPermissionService;
        this.supervisorGovernanceService = supervisorGovernanceService;
        this.dynamicMcpClientManager = dynamicMcpClientManager;
        this.authenticatedPrincipal = authenticatedPrincipal;
        this.supervisorSessionOwnershipService = supervisorSessionOwnershipService;
    }

    /** Creates persisted marketing drafts, not a channel publication plan. */
    @PostMapping("/marketing/drafts")
    public ApiResponse<List<MarketingContentDraftResponse>> createMarketingDraft(@RequestBody PublishRequest request) {
        return ApiResponse.ok(agentCapabilityService.createMarketingDraft(request));
    }

    @PostMapping("/publish-preview")
    public org.springframework.http.ResponseEntity<ApiResponse<Void>> unavailablePublishPreview() {
        return org.springframework.http.ResponseEntity.status(409)
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .body(ApiResponse.fail("PUBLICATION_COMMAND_REQUIRED", "请在 Supervisor 核对并确认冻结的发布计划"));
    }

    /**
     * 处理milvusSearch。
     */
    @GetMapping({"/vector-store/milvus/search", "/mcp/milvus/search"})
    public ApiResponse<List<MilvusSearchResult>> milvusSearch(@RequestParam(name = "userId", required = false) String userId,
                                                              @RequestParam(name = "query") String query) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.rag.memory.search", "memory rag search");
            return ApiResponse.ok(agentMemoryMilvusService.searchKnowledge(authenticatedUserId, null, query, 5));
        });
    }

    /**
     * 查询mcpTools。
     */
    @GetMapping("/mcp/tools")
    public ApiResponse<List<AgentMcpToolDescriptor>> listMcpTools(@RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.mcp.tools.read", "mcp tool listing");
            return ApiResponse.ok(agentMcpClient.listTools().stream()
                    .filter(tool -> agentPermissionService.canInvokeMcpTool(authenticatedUserId,
                            tool.serverName(), tool.toolName()))
                    .toList());
        });
    }

    /**
     * 查询mcpToolCatalog。
     */
    @GetMapping("/mcp/tools/catalog")
    public ApiResponse<List<AgentToolCatalogItem>> listMcpToolCatalog(@RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.mcp.catalog.read", "mcp tool catalog");
            return ApiResponse.ok(agentToolCatalogService.listCatalog().stream()
                    .filter(item -> agentPermissionService.canInvokeMcpTool(authenticatedUserId,
                            item.serverName(), item.toolName()))
                    .toList());
        });
    }

    /**
     * 查询discoveredMcpTools。
     */
    @GetMapping("/mcp/tools/discovered")
    public ApiResponse<List<DiscoveredMcpTool>> listDiscoveredMcpTools(@RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.mcp.debug.read", "mcp discovered tool listing");
            return ApiResponse.ok(mcpDebugService.listDiscoveredTools().stream()
                    .filter(item -> agentPermissionService.canInvokeMcpTool(authenticatedUserId,
                            item.serverName(), item.toolName()))
                    .toList());
        });
    }

    /**
     * 查询registeredMcpTools。
     */
    @GetMapping("/mcp/tools/registered")
    public ApiResponse<List<RegisteredMcpTool>> listRegisteredMcpTools(@RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.mcp.debug.read", "mcp registered tool listing");
            return ApiResponse.ok(mcpDebugService.listRegisteredTools().stream()
                    .filter(item -> agentPermissionService.canInvokeMcpTool(authenticatedUserId,
                            item.serverName(), item.toolName()))
                    .toList());
        });
    }

    /**
     * 查询mcpServerStatuses。
     */
    @GetMapping("/mcp/servers/status")
    public ApiResponse<List<McpServerStatus>> listMcpServerStatuses(@RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.mcp.debug.read", "mcp server status listing");
            return ApiResponse.ok(mcpDebugService.listServerStatuses().stream()
                    .filter(item -> agentPermissionService.canReadMcpServer(authenticatedUserId, item.serverName()))
                    .toList());
        });
    }

    @GetMapping("/mcp/dynamic/connections")
    public ApiResponse<List<String>> listDynamicMcpConnections(@RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.mcp.debug.read", "dynamic mcp connection listing");
            return ApiResponse.ok(dynamicMcpClientManager.listConnectionNames());
        });
    }

    @PostMapping("/mcp/dynamic/connect")
    public ApiResponse<String> registerDynamicMcpConnection(@RequestParam(name = "userId", required = false) String userId,
                                                             @RequestBody DynamicMcpConnectionConfig config) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.mcp.admin.manage", "dynamic mcp connection registration");
            dynamicMcpClientManager.register(config);
            return ApiResponse.ok("Dynamic MCP connection '" + config.name() + "' registered successfully");
        });
    }

    @DeleteMapping("/mcp/dynamic/connect/{name}")
    public ApiResponse<String> unregisterDynamicMcpConnection(@RequestParam(name = "userId", required = false) String userId,
                                                               @PathVariable(name = "name") String name) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.mcp.admin.manage", "dynamic mcp connection removal");
            dynamicMcpClientManager.unregister(name);
            return ApiResponse.ok("Dynamic MCP connection '" + name + "' unregistered successfully");
        });
    }

    /**
     * 初始化collection。
     */
    @PostMapping({"/vector-store/milvus/collections/init", "/mcp/milvus/collections/init"})
    public ApiResponse<Void> initCollection(@RequestParam(name = "userId", required = false) String userId,
                                            @RequestBody MilvusCollectionInitRequest request) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedUserId, "agent.rag.memory.init", "memory collection init");
            agentMemoryMilvusService.initializeMemoryCollection(authenticatedUserId, request);
            return ApiResponse.ok(null);
        });
    }

    /**
     * 索引listing。
     */
    @PostMapping("/rag/listings/index")
    public ApiResponse<Void> indexListing(@RequestBody ListingIndexRequest request) {
        ListingIndexRequest authenticatedRequest = authenticatedPrincipal.bind(request);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedRequest.userId(), "agent.rag.listing.index", "listing rag indexing");
            listingMilvusService.indexListing(authenticatedRequest);
            return ApiResponse.ok(null);
        });
    }

    /**
     * 查询ingRag。
     */
    @PostMapping("/rag/listings/query")
    public ApiResponse<ListingRagResponse> listingRag(@RequestBody ListingRagQueryRequest request) {
        ListingRagQueryRequest authenticatedRequest = authenticatedPrincipal.bind(request);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedRequest.userId(), "agent.rag.listing.query", "listing rag query");
            return ApiResponse.ok(listingMilvusService.query(authenticatedRequest));
        });
    }

    /**
     * 处理对话。
     */
    @PostMapping("/chat")
    public ApiResponse<AgentChatResponse> chat(@RequestBody AgentChatRequest request) {
        AgentChatRequest authenticatedRequest = authenticatedPrincipal.bind(request);
        return guarded(() -> {
            agentPermissionService.assertPermission(authenticatedRequest.userId(), "agent.chat.use", "agent chat");
            if (Boolean.TRUE.equals(authenticatedRequest.allowMcp())) {
                agentPermissionService.assertPermission(authenticatedRequest.userId(), "agent.mcp.chat.use", "agent chat with mcp");
            }
            String sessionId = toolLoopRunner.sessionIdForChat(authenticatedRequest.continueRunId(), authenticatedRequest.requestId(),
                    authenticatedRequest.sessionId(), authenticatedRequest.userId());
            toolLoopRunner.assertChatIdentity(authenticatedRequest, sessionId);
            supervisorSessionOwnershipService.claim(sessionId, authenticatedRequest.userId());
            return ApiResponse.ok(agentOrchestratorService.chat(new AgentChatRequest(
                    authenticatedRequest.userId(), authenticatedRequest.message(), authenticatedRequest.collectionName(),
                    authenticatedRequest.topK(), authenticatedRequest.allowMcp(), authenticatedRequest.skill(),
                    authenticatedRequest.continueRunId(), sessionId, authenticatedRequest.requestId())));
        });
    }

    /**
     * 处理 supervisorTask。
     */
    @PostMapping("/supervisor/tasks")
    public ApiResponse<SupervisorTaskResponse> submitSupervisorTask(@RequestBody SupervisorTaskRequest request) {
        SupervisorTaskRequest authenticatedRequest = authenticatedPrincipal.bind(request);
        return guarded(() -> {
            if (authenticatedRequest.userMessage() == null || authenticatedRequest.userMessage().isBlank()) {
                return ApiResponse.fail("SUPERVISOR_INVALID_REQUEST", "userMessage must not be blank");
            }
            SupervisorTaskRequest governedRequest = supervisorGovernanceService.applyGrayContext(authenticatedRequest);
            toolLoopRunner.assertRequestIdentity(governedRequest);
            supervisorSessionOwnershipService.claim(governedRequest.sessionId(), governedRequest.userId());
            supervisorGovernanceService.assertRateLimit("supervisor.tasks", governedRequest);
            bindExecution(governedRequest);
            return ApiResponse.ok(supervisorTaskService.submitTask(governedRequest));
        });
    }

    @PostMapping("/supervisor/tasks/async")
    public ApiResponse<SupervisorAsyncTaskCreateResponse> submitSupervisorTaskAsync(@RequestBody SupervisorTaskRequest request) {
        SupervisorTaskRequest authenticatedRequest = authenticatedPrincipal.bind(request);
        return guarded(() -> {
            if (authenticatedRequest.userMessage() == null || authenticatedRequest.userMessage().isBlank()) {
                return ApiResponse.fail("SUPERVISOR_INVALID_REQUEST", "userMessage must not be blank");
            }
            SupervisorTaskRequest governedRequest = supervisorGovernanceService.applyGrayContext(authenticatedRequest);
            toolLoopRunner.assertRequestIdentity(governedRequest);
            supervisorSessionOwnershipService.claim(governedRequest.sessionId(), governedRequest.userId());
            supervisorGovernanceService.assertRateLimit("supervisor.tasks.async", governedRequest);
            bindExecution(governedRequest);
            return ApiResponse.ok(supervisorAsyncTaskService.submitTask(governedRequest));
        });
    }

    @GetMapping("/supervisor/tasks/async/status")
    public ApiResponse<SupervisorAsyncTaskStatusResponse> querySupervisorAsyncTaskStatus(@RequestParam(name = "asyncTaskId") String asyncTaskId,
                                                                                         @RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        SupervisorAsyncTaskStatusResponse response = supervisorAsyncTaskService.queryStatus(asyncTaskId, authenticatedUserId);
        if (response == null) {
            return ApiResponse.fail("SUPERVISOR_ASYNC_TASK_NOT_FOUND", "async task not found");
        }
        return ApiResponse.ok(response);
    }

    @GetMapping("/supervisor/tasks/async/stream")
    public SseEmitter streamSupervisorAsyncTask(@RequestParam(name = "asyncTaskId") String asyncTaskId,
                                                @RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        SseEmitter emitter = new SseEmitter(0L);
        var capturedContext = captureRequestContext();
        CompletableFuture.runAsync(() -> {
            try (AutoCloseable ignored = capturedContext.get()) {
                streamSupervisorAsyncTaskStatus(asyncTaskId, authenticatedUserId, emitter);
            } catch (Exception failure) {
                emitter.completeWithError(failure);
            }
        });
        return emitter;
    }

    private java.util.function.Supplier<AutoCloseable> captureRequestContext() {
        return requestCredentials == null
                ? com.bkanent.agent.authorization.AgentAuthorizationScope.capture()
                : requestCredentials.snapshot();
    }

    /**
     * 处理 supervisorWorkflow。
     */
    @PostMapping("/supervisor/workflows")
    public ApiResponse<SupervisorTaskResponse> startSupervisorWorkflow(@RequestBody SupervisorTaskRequest request) {
        SupervisorTaskRequest authenticatedRequest = authenticatedPrincipal.bind(request);
        return guarded(() -> {
            if (authenticatedRequest.userMessage() == null || authenticatedRequest.userMessage().isBlank()) {
                return ApiResponse.fail("SUPERVISOR_INVALID_REQUEST", "userMessage must not be blank");
            }
            SupervisorTaskRequest governedRequest = supervisorGovernanceService.applyGrayContext(authenticatedRequest);
            toolLoopRunner.assertRequestIdentity(governedRequest);
            supervisorSessionOwnershipService.claim(governedRequest.sessionId(), governedRequest.userId());
            supervisorGovernanceService.assertRateLimit("supervisor.workflows", governedRequest);
            bindExecution(governedRequest);
            return ApiResponse.ok(supervisorWorkflowService.startWorkflow(governedRequest));
        });
    }

    @PostMapping("/supervisor/workflows/async")
    public ApiResponse<SupervisorAsyncWorkflowCreateResponse> startSupervisorWorkflowAsync(@RequestBody SupervisorTaskRequest request) {
        SupervisorTaskRequest authenticatedRequest = authenticatedPrincipal.bind(request);
        return guarded(() -> {
            if (authenticatedRequest.userMessage() == null || authenticatedRequest.userMessage().isBlank()) {
                return ApiResponse.fail("SUPERVISOR_INVALID_REQUEST", "userMessage must not be blank");
            }
            SupervisorTaskRequest governedRequest = supervisorGovernanceService.applyGrayContext(authenticatedRequest);
            toolLoopRunner.assertRequestIdentity(governedRequest);
            supervisorSessionOwnershipService.claim(governedRequest.sessionId(), governedRequest.userId());
            supervisorGovernanceService.assertRateLimit("supervisor.workflows.async", governedRequest);
            bindExecution(governedRequest);
            return ApiResponse.ok(supervisorAsyncWorkflowService.submitWorkflow(governedRequest));
        });
    }

    @GetMapping("/supervisor/workflows/async/status")
    public ApiResponse<SupervisorAsyncWorkflowStatusResponse> querySupervisorAsyncWorkflowStatus(@RequestParam(name = "asyncWorkflowId") String asyncWorkflowId,
                                                                                                 @RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        SupervisorAsyncWorkflowStatusResponse response = supervisorAsyncWorkflowService.queryStatus(asyncWorkflowId, authenticatedUserId);
        if (response == null) {
            return ApiResponse.fail("SUPERVISOR_ASYNC_WORKFLOW_NOT_FOUND", "async workflow not found");
        }
        return ApiResponse.ok(response);
    }

    @GetMapping("/supervisor/workflows/async/stream")
    public SseEmitter streamSupervisorAsyncWorkflow(@RequestParam(name = "asyncWorkflowId") String asyncWorkflowId,
                                                    @RequestParam(name = "userId", required = false) String userId,
                                                    @RequestParam(name = "afterEventId", required = false) String afterEventId,
                                                    @RequestParam(name = "afterSequence", required = false) Long afterSequence,
                                                    @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return supervisorAsyncWorkflowService.subscribeWorkflowStream(
                asyncWorkflowId, authenticatedUserId, firstNonBlank(afterEventId, lastEventId), afterSequence);
    }

    @PostMapping("/supervisor/workflows/async/cancel")
    public ApiResponse<SupervisorAsyncWorkflowStatusResponse> cancelSupervisorAsyncWorkflow(@RequestParam(name = "asyncWorkflowId") String asyncWorkflowId,
                                                                                            @RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        SupervisorAsyncWorkflowStatusResponse response = supervisorAsyncWorkflowService.cancelWorkflow(asyncWorkflowId, authenticatedUserId);
        if (response == null) {
            return ApiResponse.fail("SUPERVISOR_ASYNC_WORKFLOW_NOT_FOUND", "async workflow not found");
        }
        return ApiResponse.ok(response);
    }

    @PostMapping("/supervisor/workflows/async/retry")
    public ApiResponse<SupervisorAsyncWorkflowCreateResponse> retrySupervisorAsyncWorkflow(@RequestParam(name = "asyncWorkflowId") String asyncWorkflowId,
                                                                                           @RequestParam(name = "userId", required = false) String userId) {
        try {
            String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
            requireSupportedControlBinding();
            SupervisorAsyncWorkflowCreateResponse response = supervisorAsyncWorkflowService.retryWorkflow(asyncWorkflowId, authenticatedUserId);
            if (response == null) {
                return ApiResponse.fail("SUPERVISOR_ASYNC_WORKFLOW_NOT_FOUND", "async workflow not found");
            }
            return ApiResponse.ok(response);
        } catch (IllegalStateException exception) {
            return ApiResponse.fail("SUPERVISOR_ASYNC_WORKFLOW_NOT_RETRYABLE", exception.getMessage());
        }
    }

    /**
     * 处理 approvalCallback。
     */
    @PostMapping("/supervisor/approvals/callback")
    public ApiResponse<SupervisorTaskResponse> handleApprovalCallback(@RequestBody ApprovalCallbackRequest request) {
        return guarded(() -> {
            String reviewerId = authenticatedPrincipal.resolveUserId(request.reviewerId());
            if (supervisorWorkflowQueryService.findWorkflow(request.taskId(), reviewerId).isEmpty())
                return ApiResponse.fail("SUPERVISOR_WORKFLOW_NOT_FOUND", "workflow not found");
            return ApiResponse.ok(supervisorWorkflowService.handleCallback(new ApprovalCallbackRequest(
                    request.approvalId(), request.taskId(), request.sessionId(), request.status(), reviewerId,
                    request.feedback(), request.traceId(), request.approvalVersion())));
        });
    }

    /**
     * 审批待办分页：按任务最新 checkpoint 判定「仍在等待」，owner 过滤与单任务工作流查询同口径。
     */
    @GetMapping("/supervisor/approvals/pending")
    public ApiResponse<Map<String, Object>> listPendingApprovals(
            @RequestParam(name = "userId", required = false) String userId,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> {
            agentPermissionService.assertCanReadApprovalTodos(authenticatedUserId);
            return ApiResponse.ok(supervisorApprovalTodoService.listPendingApprovals(authenticatedUserId, page, pageSize));
        });
    }

    @GetMapping("/supervisor/workflows/state")
    public ApiResponse<SupervisorWorkflowView> getWorkflowState(@RequestParam(name = "taskId") String taskId,
                                                                @RequestParam(name = "userId", required = false) String userId) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> ApiResponse.ok(supervisorWorkflowQueryService.findWorkflow(taskId, authenticatedUserId).orElse(null)));
    }

    @GetMapping("/supervisor/workflows/artifacts")
    public ApiResponse<List<TaskArtifactView>> listWorkflowArtifacts(@RequestParam(name = "taskId") String taskId,
                                                                     @RequestParam(name = "userId", required = false) String userId) {
        try {
            String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
            return ApiResponse.ok(supervisorWorkflowQueryService.listArtifacts(taskId, authenticatedUserId));
        } catch (IllegalStateException exception) {
            return ApiResponse.fail(PermissionErrorCodes.ARTIFACT_ACCESS_DENIED, exception.getMessage());
        }
    }

    @GetMapping("/supervisor/diagnostics")
    public ApiResponse<SupervisorDiagnosticsView> diagnostics(@RequestParam(name = "userId", required = false) String userId,
                                                              @RequestParam(name = "taskId", required = false) String taskId,
                                                              @RequestParam(name = "traceId", required = false) String traceId,
                                                              @RequestParam(name = "approvalId", required = false) String approvalId,
                                                              @RequestParam(name = "artifactId", required = false) String artifactId,
                                                              @RequestParam(name = "asyncTaskId", required = false) String asyncTaskId,
                                                              @RequestParam(name = "asyncWorkflowId", required = false) String asyncWorkflowId,
                                                              @RequestParam(name = "grayStrategyVersion", required = false) String grayStrategyVersion) {
        String authenticatedUserId = authenticatedPrincipal.resolveUserId(userId);
        return guarded(() -> ApiResponse.ok(supervisorDiagnosticsService.diagnose(
                authenticatedUserId, taskId, traceId, approvalId, artifactId, asyncTaskId, asyncWorkflowId, grayStrategyVersion
        )));
    }

    @GetMapping("/supervisor/agents/catalog")
    public ApiResponse<List<AgentCatalogView>> supervisorAgentCatalog() {
        return guarded(() -> ApiResponse.ok(supervisorAgentCatalogService.listCatalog()));
    }

    @GetMapping("/supervisor/event-audit")
    public ApiResponse<List<SessionEventAuditView>> eventAudit(@RequestParam(name = "taskId", required = false) String taskId,
                                                               @RequestParam(name = "traceId", required = false) String traceId,
                                                               @RequestParam(name = "approvalId", required = false) String approvalId,
                                                               @RequestParam(name = "artifactId", required = false) String artifactId,
                                                               @RequestParam(name = "asyncTaskId", required = false) String asyncTaskId,
                                                               @RequestParam(name = "grayStrategyVersion", required = false) String grayStrategyVersion,
                                                               @RequestParam(name = "asyncWorkflowId", required = false) String asyncWorkflowId,
                                                               @RequestParam(name = "includeArchived", required = false) Boolean includeArchived,
                                                               @RequestParam(name = "limit", required = false) Integer limit) {
        return guarded(() -> ApiResponse.ok(supervisorEventAuditQueryService.query(
                taskId, traceId, approvalId, artifactId, asyncTaskId, grayStrategyVersion, asyncWorkflowId, includeArchived, limit
        )));
    }

    @GetMapping("/supervisor/event-audit/business")
    public ApiResponse<List<SessionEventAuditView>> businessEventAudit(
            @RequestParam(name = "taskId", required = false) String taskId, @RequestParam(name = "traceId", required = false) String traceId,
            @RequestParam(name = "approvalId", required = false) String approvalId, @RequestParam(name = "artifactId", required = false) String artifactId,
            @RequestParam(name = "asyncTaskId", required = false) String asyncTaskId, @RequestParam(name = "grayStrategyVersion", required = false) String grayStrategyVersion,
            @RequestParam(name = "asyncWorkflowId", required = false) String asyncWorkflowId, @RequestParam(name = "includeArchived", required = false) Boolean includeArchived,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return guarded(() -> ApiResponse.ok(supervisorEventAuditQueryService.queryBusinessDiagnostics(
                taskId, traceId, approvalId, artifactId, asyncTaskId, grayStrategyVersion, asyncWorkflowId, includeArchived, limit)));
    }

    @GetMapping("/supervisor/governance")
    public ApiResponse<SupervisorGovernanceView> governance() {
        return guarded(() -> ApiResponse.ok(supervisorGovernanceService.viewGovernance()));
    }

    @PostMapping("/supervisor/governance/rate-limit")
    public ApiResponse<SupervisorGovernanceView> overrideRateLimit(@RequestBody GovernanceRateLimitOverrideRequest request) {
        return guarded(() -> ApiResponse.ok(supervisorGovernanceService.overrideRateLimit(request)));
    }

    @PostMapping("/supervisor/governance/rate-limit/clear")
    public ApiResponse<SupervisorGovernanceView> clearRateLimitOverride(@RequestParam(name = "entryType", required = false) String entryType) {
        return guarded(() -> ApiResponse.ok(supervisorGovernanceService.clearRateLimitOverride(entryType)));
    }

    @PostMapping("/supervisor/governance/gray-release")
    public ApiResponse<SupervisorGovernanceView> overrideGrayRelease(@RequestBody GovernanceGrayReleaseOverrideRequest request) {
        return guarded(() -> ApiResponse.ok(supervisorGovernanceService.overrideGrayRelease(request)));
    }

    @PostMapping("/supervisor/governance/gray-release/clear")
    public ApiResponse<SupervisorGovernanceView> clearGrayReleaseOverride() {
        return guarded(() -> ApiResponse.ok(supervisorGovernanceService.clearGrayReleaseOverride()));
    }

    /** Recovery controls need a fixed original checkpoint binding; until wired, no queue or side effects. */
    private void requireSupportedControlBinding() {
        if (com.bkanent.agent.authorization.AgentAuthorizationScope.current() != null)
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
    }

    private void bindExecution(SupervisorTaskRequest request) {
        if (executionBinding != null) executionBinding.bind(request);
        else if (com.bkanent.agent.authorization.AgentAuthorizationScope.current() != null)
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    // 仅内部原任务控制诊断：固定阶段及错误类别，无编号、原异常正文、堆栈内容或凭据。
    private <T> ApiResponse<T> guardedOriginalControl(java.util.function.Supplier<ApiResponse<T>> supplier) {
        return guarded(() -> {
            try { return supplier.get(); }
            catch (RuntimeException failure) {
                var log = org.slf4j.LoggerFactory.getLogger(AgentController.class);
                if (log.isDebugEnabled()) {
                    var stages = new java.util.LinkedHashSet<String>();
                    var categories = new java.util.LinkedHashSet<String>();
                    Throwable cause = failure;
                    for (int depth = 0; cause != null && depth < 5; depth++, cause = cause.getCause()) {
                        categories.add(originalControlFailureCategory(cause));
                        for (StackTraceElement frame : cause.getStackTrace()) {
                            String stage = originalControlFailureStage(frame);
                            if (stage != null) stages.add(stage);
                        }
                    }
                    log.debug("ORIGINAL_CONTROL_FAILURE categories={} stages={}", categories, stages);
                }
                throw failure;
            }
        });
    }

    private static String originalControlFailureCategory(Throwable failure) {
        if (failure instanceof com.bkanent.common.authz.AuthzException authz) return "AUTHZ_" + authz.code().name();
        if (failure instanceof com.bkanent.common.rag.RagException rag) return "RAG_" + rag.code().name();
        if (failure instanceof com.bkanent.common.memory.MemoryException memory) return "MEMORY_" + memory.code().name();
        if (failure instanceof com.fasterxml.jackson.core.JsonProcessingException) return "JSON_MAPPING";
        if (failure instanceof org.springframework.dao.DataAccessException) return "PERSISTENCE";
        if (failure instanceof com.bkanent.agent.service.A2aStatusQueryTimeoutException) return "REMOTE_STATUS_TIMEOUT";
        if (failure instanceof IllegalStateException) {
            String message = failure.getMessage();
            if ("REMOTE_TASK_ASSOCIATION_CONFLICT".equals(message)) return "REMOTE_ASSOCIATION_CONFLICT";
            if ("REMOTE_TASK_ASSOCIATION_UNREADABLE".equals(message)) return "REMOTE_ASSOCIATION_UNREADABLE";
            if ("CONTINUATION_OWNER_MISMATCH".equals(message)) return "ORIGINAL_OWNER_MISMATCH";
            return "ILLEGAL_STATE";
        }
        if (failure instanceof IllegalArgumentException) return "INVALID_ARGUMENT";
        if (failure instanceof java.util.concurrent.TimeoutException) return "TIMEOUT";
        return "OTHER";
    }

    private static String originalControlFailureStage(StackTraceElement frame) {
        return switch (frame.getClassName()) {
            case "com.bkanent.agent.orchestration.OrchestrationStore" -> switch (frame.getMethodName()) {
                case "remoteAccepted" -> "ORIGINAL_ACCEPTANCE_WRITE";
                case "read", "originalRequest", "existingSession" -> "ORIGINAL_FACT_READ";
                case "assertOwner" -> "ORIGINAL_OWNER_CHECK";
                default -> "ORCHESTRATION_FACT";
            };
            case "com.bkanent.agent.authorization.AgentExecutionBindingCoordinator" -> "CONTROL_BINDING";
            case "com.bkanent.agent.authorization.AgentAuthorizationScope$Entry" -> "CURRENT_AUTHORIZATION";
            case "com.bkanent.agent.security.AgentRagCredentialLeaseStore" -> "CURRENT_LEASE";
            case "com.bkanent.agent.service.AgentPermissionService" -> "CURRENT_PERMISSION";
            case "com.bkanent.agent.service.SupervisorWorkflowQueryService" -> "WORKFLOW_READ";
            case "com.bkanent.agent.orchestration.SupervisorToolLoopRunner" -> switch (frame.getMethodName()) {
                case "snapshot" -> "ORIGINAL_CHECKPOINT";
                case "bindRunControl" -> "CONTROL_BINDING";
                case "current" -> "CURRENT_WORKFLOW";
                default -> "ORIGINAL_RUN_CONTROL";
            };
            case "com.bkanent.agent.orchestration.SupervisorToolLoopGraph" -> "ORIGINAL_GRAPH";
            case "com.bkanent.agent.orchestration.RemoteTaskReconciler" -> switch (frame.getMethodName()) {
                case "requireOriginalAssociation", "assertOriginalTarget" -> "ORIGINAL_ASSOCIATION_CHECK";
                case "checkedStatus", "requireStatusAssociation" -> "ORIGINAL_STATUS_CHECK";
                default -> "ORIGINAL_REMOTE_CONTROL";
            };
            case "com.bkanent.agent.client.OfficialA2aAgentClient" -> switch (frame.getMethodName()) {
                case "restoreAsyncTask", "rememberTask", "bindingFor" -> "ORIGINAL_SDK_BINDING";
                case "authenticate", "verifyCurrent" -> "REMOTE_AUTHORIZATION";
                case "queryAsyncStatus" -> "REMOTE_GET";
                case "resubscribeAsyncTask" -> "REMOTE_RESUBSCRIBE";
                case "cancelAsyncTask" -> "REMOTE_CANCEL";
                default -> "OFFICIAL_SDK";
            };
            case "com.bkanent.agent.client.OfficialA2aResponseNormalizer" -> "ORIGINAL_ASSOCIATION_JSON";
            case "com.bkanent.agent.service.A2aExecutionService" -> "REMOTE_EXECUTION";
            case "com.bkanent.agent.memory.SupervisorMemoryLifecycle" -> "CURRENT_MEMORY";
            case "com.bkanent.agent.controller.AgentController" -> "CONTROL_HTTP";
            default -> null;
        };
    }

    private <T> ApiResponse<T> guarded(java.util.function.Supplier<ApiResponse<T>> supplier) {
        try {
            return supplier.get();
        } catch (com.bkanent.common.rag.RagException exception) {
            return ApiResponse.fail(exception.code().name(), exception.code().name());
        } catch (com.bkanent.agent.security.AgentRagAuthenticationException exception) {
            return ApiResponse.fail(exception.code(), exception.code());
        } catch (IllegalArgumentException exception) {
            return ApiResponse.fail("INVALID_ARGUMENT", "INVALID_ARGUMENT");
        } catch (IllegalStateException exception) {
            if ("RUN_REQUEST_ID_CONFLICT".equals(exception.getMessage())) {
                org.springframework.web.context.request.RequestAttributes attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
                if (attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet
                        && servlet.getResponse() != null) servlet.getResponse().setStatus(409);
                return ApiResponse.fail("RUN_REQUEST_ID_CONFLICT", "requestId is already bound to another session or input");
            }
            if (exception.getMessage() != null && exception.getMessage().contains("rate limit exceeded")) {
                return ApiResponse.fail(GovernanceErrorCodes.RATE_LIMITED, exception.getMessage());
            }
            return ApiResponse.fail(PermissionErrorCodes.PERMISSION_DENIED, exception.getMessage());
        }
    }

    @GetMapping("/supervisor/stream")
    public SseEmitter subscribeSupervisorStream(@RequestParam(name = "sessionId") String sessionId,
                                                @RequestParam(name = "taskId", required = false) String taskId,
                                                @RequestParam(name = "afterEventId", required = false) String afterEventId,
                                                @RequestParam(name = "afterSequence", required = false) Long afterSequence,
                                                @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        String authenticatedUserId = authenticatedPrincipal.userId();
        supervisorSessionOwnershipService.assertOwned(sessionId, authenticatedUserId);
        if(supervisorWorkflowQueryService.marketingSessionHidden(authenticatedUserId,sessionId,taskId))
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
        return sessionStreamService.subscribe(sessionId, taskId, firstNonBlank(afterEventId, lastEventId), afterSequence);
    }

    private String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }

    /**
     * 查询 supervisorAgents。
     */
    @GetMapping("/supervisor/agents")
    public ApiResponse<List<AgentCard>> listSupervisorAgents() {
        return ApiResponse.ok(supervisorTaskService.listAgents());
    }

    /**
     * 处理health。
     */
    @GetMapping("/health")
    public ApiResponse<HealthStatusDTO> health() {
        return ApiResponse.ok(new HealthStatusDTO("agent-service", "UP", "1.0.0-SNAPSHOT"));
    }

    private void streamSupervisorAsyncTaskStatus(String asyncTaskId, String userId, SseEmitter emitter) {
        try {
            while (true) {
                SupervisorAsyncTaskStatusResponse response = supervisorAsyncTaskService.queryStatus(asyncTaskId, userId);
                if (response == null) {
                    emitter.send(SseEmitter.event()
                            .name("supervisor-async-status")
                            .data(ApiResponse.fail("SUPERVISOR_ASYNC_TASK_NOT_FOUND", "async task not found")));
                    emitter.complete();
                    return;
                }
                emitter.send(SseEmitter.event().name("supervisor-async-status").data(response));
                if (isTerminalStatus(response.status())) {
                    emitter.complete();
                    return;
                }
                Thread.sleep(1000L);
            }
        } catch (IOException exception) {
            emitter.completeWithError(exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            emitter.completeWithError(exception);
        } catch (RuntimeException exception) {
            emitter.completeWithError(exception);
        }
    }


    private boolean isTerminalStatus(String status) {
        return com.bkanent.agent.orchestration.AsyncRunStatus.stopStatusStream(status);
    }
}
