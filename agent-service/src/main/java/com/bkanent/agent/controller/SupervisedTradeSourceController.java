package com.bkanent.agent.controller;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.security.AgentPrincipalException;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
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
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/** 当前交易文案的只读资格和待审查询，不生成送审、批准或发布凭据。 */
@RestController
@RequestMapping(value = "/agent/supervisor/marketing-trade-drafts", produces = MediaType.APPLICATION_JSON_VALUE)
public final class SupervisedTradeSourceController {
    private static final String WRITE = "marketing.draft.write.own";
    private static final String READ = "listing.read";
    private static final String REVIEW = "marketing.draft.review.own";
    private static final String ID = "^mtd-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$";
    private static final String PACKET = "^mtp-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$";
    private enum Query { SOURCE, CASE_ALTERNATIVES, TEXT_REVIEW, IMAGE_REVIEW }

    private final SupervisedWorkflowTransport transport;
    private final AgentExecutionBindingCoordinator execution;
    private final SupervisorSessionOwnershipService ownership;
    private final SupervisorGovernanceService governance;
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    public SupervisedTradeSourceController(SupervisedWorkflowTransport transport, AgentExecutionBindingCoordinator execution,
                                           SupervisorSessionOwnershipService ownership, SupervisorGovernanceService governance,
                                           ObjectMapper mapper) {
        this.transport = transport;
        this.execution = execution;
        this.ownership = ownership;
        this.governance = governance;
        this.mapper = mapper;
        this.reader = mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = "/{draftId}/source-check", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<Map<String, Object>>> check(HttpServletRequest request,
            @PathVariable(name = "draftId") String draftId, @RequestBody byte[] raw) throws IOException {
        return query(request, draftId, raw, Query.SOURCE);
    }

    @PostMapping(value = "/{draftId}/case-alternatives", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<Map<String, Object>>> caseAlternatives(HttpServletRequest request,
            @PathVariable(name = "draftId") String draftId, @RequestBody byte[] raw) throws IOException {
        return query(request, draftId, raw, Query.CASE_ALTERNATIVES);
    }

    @PostMapping(value = "/{draftId}/pending-review-check", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<Map<String, Object>>> pendingReview(HttpServletRequest request,
            @PathVariable(name = "draftId") String draftId, @RequestBody byte[] raw) throws IOException {
        return query(request, draftId, raw, Query.TEXT_REVIEW);
    }

    @PostMapping(value = "/{draftId}/pending-image-review-check", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<Map<String, Object>>> pendingImageReview(HttpServletRequest request,
            @PathVariable(name = "draftId") String draftId, @RequestBody byte[] raw) throws IOException {
        return query(request, draftId, raw, Query.IMAGE_REVIEW);
    }

    private ResponseEntity<ApiResponse<Map<String, Object>>> query(HttpServletRequest request, String draftId,
                                                                    byte[] raw, Query kind) throws IOException {
        boolean pending = kind == Query.TEXT_REVIEW || kind == Query.IMAGE_REVIEW;
        boolean image = kind == Query.IMAGE_REVIEW;
        var entry = AgentAuthorizationScope.fromRequest(request);
        var actor = entry.requireActor(null);
        var input = reader.<JsonNode>readValue(raw);
        if (!draftId.matches(ID) || input == null || !input.isObject() || input.size() != (image ? 6 : 4)
                || !input.path("contentDigest").asText("").matches("[a-f0-9]{64}")
                || !input.path("contentDigest").isTextual()
                || !input.path("revision").isIntegralNumber() || !input.path("revision").canConvertToLong()
                || input.path("revision").longValue() < 1
                || !input.path("sessionId").isTextual() || !input.path("requestId").isTextual()
                || image && (!input.path("packetId").isTextual() || !input.path("packetId").textValue().matches(PACKET)
                    || !input.path("previewSha256").isTextual() || !input.path("previewSha256").textValue().matches("[a-f0-9]{64}"))) {
            throw new IllegalArgumentException("Invalid trade source check");
        }
        var session = SupervisedDraftHttp.id(input.path("sessionId").textValue());
        var id = SupervisedDraftHttp.id(input.path("requestId").textValue());
        var digest = input.path("contentDigest").textValue();
        long revision = input.path("revision").longValue();
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(READ);
        if (pending) entry.session().requirePermission(REVIEW);
        ownership.assertOwned(session, actor);
        try {
            governance.assertRateLimit("supervisor.tasks", new SupervisorTaskRequest(session, actor, id, null,
                    null, Map.of(), "studio", false));
        } catch (IllegalStateException failure) {
            if (!"rate limit exceeded for supervisor.tasks".equals(failure.getMessage())) throw failure;
            return failed(429, "DRAFT_RATE_LIMITED");
        }

        // 新建的是一次短读的签名运行，不借旧在售工作流，不把前端的来源或身份签成事实。
        var bound = mapper.createObjectNode().put("type", switch (kind) {
            case IMAGE_REVIEW -> "READ_TRADE_PENDING_IMAGE_REVIEW";
            case TEXT_REVIEW -> "READ_TRADE_PENDING_REVIEW";
            case SOURCE -> "CHECK_TRADE_SOURCE";
            case CASE_ALTERNATIVES -> "READ_CASE_ALTERNATIVES";
        }).put("draftId", draftId).put("revision", revision).put("contentDigest", digest);
        String run = (pending ? "trade-review-read-" : "trade-source-") + UUID.randomUUID();
        Map<String, Object> result;
        if (pending) {
            String packet = image ? input.path("packetId").textValue() : null;
            String preview = image ? input.path("previewSha256").textValue() : null;
            if (image) bound.put("packetId", packet).put("previewSha256", preview);
            execution.bindSupervisedTradeReviewRead(actor, run, session, id, bound);
            var view = image ? transport.readTradePendingImage(draftId, revision, digest, packet, preview)
                    : transport.readTradePendingReview(draftId, revision, digest);
            String state = view.path("state").textValue();
            String reference = image ? "packetId" : "reviewId";
            result = view.has(reference)
                    ? Map.of("draftId", draftId, "revision", revision, "status", state,
                            reference, view.path(reference).textValue())
                    : Map.of("draftId", draftId, "revision", revision, "status", state);
            entry.session().requirePermission(REVIEW);
        } else {
            execution.bindSupervisedDraft(actor, run, session, id, bound, WRITE);
            if (kind == Query.CASE_ALTERNATIVES) {
                var items = transport.findCaseAlternatives(draftId, revision, digest);
                result = Map.of("draftId", draftId, "revision", revision, "items", items);
            } else {
                transport.checkTradeDraftSource(draftId, revision, digest);
                result = Map.of("draftId", draftId, "revision", revision, "status", "SOURCE_VERIFIED");
            }
        }
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(READ);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(result));
    }

    @ExceptionHandler(AuthzException.class)
    ResponseEntity<ApiResponse<Map<String,Object>>> authorization(AuthzException failure) {
        return failed(failure.code().httpStatus(), failure.code().name());
    }

    @ExceptionHandler({IllegalArgumentException.class, JsonProcessingException.class})
    ResponseEntity<ApiResponse<Map<String,Object>>> invalid(Exception ignored) {
        return failed(400, "INVALID_DRAFT_REQUEST");
    }

    @ExceptionHandler(AgentPrincipalException.class)
    ResponseEntity<ApiResponse<Map<String,Object>>> missingSession(AgentPrincipalException ignored) {
        return failed(404, "DRAFT_WORKFLOW_NOT_FOUND");
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiResponse<Map<String,Object>>> unavailable(RuntimeException ignored) {
        return failed(503, "DRAFT_DEPENDENCY_UNAVAILABLE");
    }

    private static ResponseEntity<ApiResponse<Map<String,Object>>> failed(int status,String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponse.fail(code,code));
    }
}
