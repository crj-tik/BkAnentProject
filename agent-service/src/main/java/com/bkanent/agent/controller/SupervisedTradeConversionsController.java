package com.bkanent.agent.controller;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.security.AgentPrincipalException;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.agent.workflow.SupervisedDraftCoordinator;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/** 以本人原在售工作的已保存草稿查转换记录，不重新执行原工作。 */
@RestController
public final class SupervisedTradeConversionsController {
    private static final String WRITE = "marketing.draft.write.own";
    private static final String LISTING = "listing.read";
    private final SupervisedDraftCoordinator drafts;
    private final AgentExecutionBindingCoordinator execution;
    private final SupervisorSessionOwnershipService ownership;
    private final SupervisorGovernanceService governance;
    private final SupervisedWorkflowTransport transport;
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    public SupervisedTradeConversionsController(SupervisedDraftCoordinator drafts, AgentExecutionBindingCoordinator execution,
            SupervisorSessionOwnershipService ownership, SupervisorGovernanceService governance,
            SupervisedWorkflowTransport transport, ObjectMapper mapper) {
        this.drafts = drafts;
        this.execution = execution;
        this.ownership = ownership;
        this.governance = governance;
        this.transport = transport;
        this.mapper = mapper;
        this.reader = mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> read(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String actor = entry.requireActor(null);
        SupervisedDraftHttp.id(runId);
        var input = reader.<JsonNode>readValue(raw);
        if (input == null || !input.isObject() || input.size() != (input.has("sourceRequestId") ? 4 : 3)
                || !input.path("requestId").isTextual() || input.has("sourceRequestId") && !input.path("sourceRequestId").isTextual()) {
            throw new IllegalArgumentException("Invalid trade conversion query");
        }
        String requestId = SupervisedDraftHttp.id(input.path("requestId").textValue());
        String historical = input.has("sourceRequestId") ? SupervisedDraftHttp.id(input.path("sourceRequestId").textValue()) : null;
        int page = bounded(input.path("page"), 500);
        int pageSize = bounded(input.path("pageSize"), 50);
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(LISTING);
        var origin = drafts.tradeConversionOrigin(actor, runId, historical);
        if (origin == null) return failure(404, "DRAFT_WORKFLOW_NOT_FOUND");
        ownership.assertOwned(origin.sessionId(), actor);
        try {
            governance.assertRateLimit("supervisor.tasks", new SupervisorTaskRequest(origin.sessionId(), actor,
                    requestId, null, null, Map.of(), "studio", false));
        } catch (IllegalStateException failure) {
            if (!"rate limit exceeded for supervisor.tasks".equals(failure.getMessage())) throw failure;
            return failure(429, "DRAFT_RATE_LIMITED");
        }
        // 签名只用于本次查询；返回的运行 ID 仍是已保存的本人原工作，不是查询绑定 ID。
        var command = mapper.createObjectNode().put("type", "READ_TRADE_SALE_CONVERSIONS").put("originalRunId", runId)
                .put("contentId", origin.contentId()).put("revision", origin.revision()).put("contentHash", origin.contentHash())
                .put("page", page).put("pageSize", pageSize);
        if (historical != null) command.put("sourceRequestId", historical);
        execution.bindSupervisedDraft(actor, "trade-sale-read-" + UUID.randomUUID(), origin.sessionId(), requestId, command, WRITE);
        var pageResult = transport.readTradeSaleConversions(origin.contentId(), origin.revision(), origin.contentHash(), page, pageSize);
        if (!origin.equals(drafts.tradeConversionOrigin(actor, runId, historical))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        ownership.assertOwned(origin.sessionId(), actor);
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(LISTING);
        var view = mapper.createObjectNode().put("originalRunId", runId).put("originalRevision", origin.revision())
                .put("page", page).put("pageSize", pageSize).put("sourceCurrent", pageResult.path("sourceCurrent").booleanValue())
                .put("hasMore", pageResult.path("hasMore").booleanValue());
        view.set("items", pageResult.path("items"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view));
    }

    private static int bounded(JsonNode value, int max) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1 || value.intValue() > max) {
            throw new IllegalArgumentException("Invalid trade conversion page");
        }
        return value.intValue();
    }

    @ExceptionHandler(AuthzException.class)
    ResponseEntity<ApiResponse<JsonNode>> auth(AuthzException failure) {
        return failure(failure.code().httpStatus(), failure.code().name());
    }

    @ExceptionHandler({JsonProcessingException.class, IllegalArgumentException.class})
    ResponseEntity<ApiResponse<JsonNode>> invalid(Exception ignored) {
        return failure(400, "INVALID_DRAFT_REQUEST");
    }

    @ExceptionHandler(AgentPrincipalException.class)
    ResponseEntity<ApiResponse<JsonNode>> unavailableSession(AgentPrincipalException ignored) {
        return failure(404, "DRAFT_WORKFLOW_NOT_FOUND");
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiResponse<JsonNode>> unavailable(IllegalStateException ignored) {
        return failure(503, "DRAFT_DEPENDENCY_UNAVAILABLE");
    }

    private static ResponseEntity<ApiResponse<JsonNode>> failure(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponse.fail(code, code));
    }
}
