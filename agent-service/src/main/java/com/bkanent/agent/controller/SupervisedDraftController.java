package com.bkanent.agent.controller;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.security.AgentPrincipalException;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.bkanent.agent.workflow.SupervisedDraftCoordinator;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.RagException;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping(value = "/agent", produces = MediaType.APPLICATION_JSON_VALUE)
public class SupervisedDraftController {
    static final String RUNS = "/supervisor/marketing-draft-runs";
    static final String APPROVALS = "/studio/v1/marketing-draft-approvals";
    private static final String WRITE = "marketing.draft.write.own";
    private static final String REVIEW = "marketing.draft.review.own";
    private static final String NOT_FOUND = "DRAFT_WORKFLOW_NOT_FOUND";

    private final SupervisedDraftCoordinator drafts;
    private final AgentExecutionBindingCoordinator execution;
    private final SupervisorSessionOwnershipService ownership;
    private final SupervisorGovernanceService governance;
    private final SupervisorWorkflowQueryService queries;
    private final ObjectReader commands;
    @org.springframework.beans.factory.annotation.Value("${marketing.publication.application-v2.enabled:false}")
    private boolean v2Application;
    private com.bkanent.agent.studio.StudioMarketingDraftService studioMarketing;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindStudioMarketing(com.bkanent.agent.studio.StudioMarketingDraftService v){studioMarketing=v;}

    public SupervisedDraftController(SupervisedDraftCoordinator drafts, AgentExecutionBindingCoordinator execution,
                                     SupervisorSessionOwnershipService ownership, SupervisorGovernanceService governance,
                                     ObjectMapper json, SupervisorWorkflowQueryService queries) {
        this.drafts = drafts;
        this.execution = execution;
        this.ownership = ownership;
        this.governance = governance;
        this.queries = queries;
        this.commands = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = RUNS + "/{runId}/commands", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> command(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] body) throws IOException {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String actor = entry.requireActor(null);
        SupervisedDraftHttp.id(runId);
        var command = SupervisedDraftHttp.command(commands.readValue(body));
        boolean needsListing = command.type() != SupervisedDraftHttp.Type.REFRESH_IMAGES
                && command.type() != SupervisedDraftHttp.Type.REPLACE_IMAGES;
        if (needsListing) require(entry, "listing.read");
        String operation = switch (command.type()) {
            case SAVE, SUBMIT, SUBMIT_WITH_IMAGES, SUBMIT_WITH_LICENSED_IMAGES, REFRESH_IMAGES, REPLACE_IMAGES, APPLY_PUBLICATION -> WRITE;
            case DECIDE -> REVIEW;
            case RECOVER -> requireDraftPermission(entry);
        };
        require(entry, operation);
        boolean generated = command.input().has("generatedDraft");
        boolean pureGeneration=false;
        if (generated) requireGeneratedRead(entry);
        try {
            governance.assertRateLimit("supervisor.tasks", new SupervisorTaskRequest(command.sessionId(), actor,
                    command.requestId(), null, null, Map.of(), "studio", false));
        } catch (IllegalStateException rateLimit) {
            if (!"rate limit exceeded for supervisor.tasks".equals(rateLimit.getMessage())) throw rateLimit;
            return failure(429, "DRAFT_RATE_LIMITED");
        }

        String existingSession = drafts.existingSession(actor, runId);
        if (existingSession == null && !command.startsRun()) return failure(404, NOT_FOUND);
        if (existingSession != null && !existingSession.equals(command.sessionId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (command.type() == SupervisedDraftHttp.Type.RECOVER) {
            operation = drafts.recoveryOperation(actor, runId, command.sessionId(), command.requestId());
            if (operation == null) return failure(409, "DRAFT_NOT_IN_FLIGHT");
        }
        var input = command.input();
        if (input.has("bodyAuthority") && !v2Application) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if (generated) {
            ownership.assertOwned(command.sessionId(), actor);
            var source = input.path("generatedDraft");
            var selected=input.path("listingRef");
            try{
                var pure=queries.marketingGenerationSource(actor,command.sessionId(),source.path("taskId").textValue(),source.path("artifactId").textValue(),source.path("version").intValue());
                pureGeneration=pure.isPresent();
                if(pureGeneration&&(!"legacy-local".equals(selected.path("sourceSystem").textValue())
                        ||!pure.get().listingId().equals(selected.path("sourceId").textValue())))return failure(404,"DRAFT_GENERATED_SOURCE_NOT_FOUND");
            }catch(RuntimeException denied){return failure(404,"DRAFT_GENERATED_SOURCE_NOT_FOUND");}
            var copy = queries.savedMarketingCopy(actor, command.sessionId(), source.path("taskId").textValue(),
                    source.path("artifactId").textValue(), source.path("version").intValue());
            requireGeneratedRead(entry);
            if (copy.isEmpty()) return failure(404, "DRAFT_GENERATED_SOURCE_NOT_FOUND");
            input = input.deepCopy().put("body", copy.get());
            if (v2Application) {
                // 只有核过本人、同会话、实生成产物的原 SAVE 才写可信来源；不转发会话或产物正文之外的内容。
                var sourceId = source.path("taskId").textValue()+"\\n"+source.path("artifactId").textValue()
                        +"\\n"+source.path("version").intValue();
                input.putObject("bodyProvenance").put("kind","AGENT_GENERATED")
                        .put("generationVersion",source.path("version").intValue()).put("sourceSha256",bodyHash(sourceId));
            }
        } else if (input.has("bodyAuthority")) {
            input = input.deepCopy();
            var declared = (com.fasterxml.jackson.databind.node.ObjectNode)input.remove("bodyAuthority");
            input.set("bodyProvenance",declared);
        }
        if (input.has("bodyProvenance"))
            ((com.fasterxml.jackson.databind.node.ObjectNode)input.path("bodyProvenance"))
                    .put("bodySha256",bodyHash(input.path("body").textValue()));
        // V3 仍使用真实原 HTTP 路径和原授权绑定；保留请求号只允许本次已登记目标。
        if (command.requestId().startsWith("v3-marketing-")) {
            if (studioMarketing == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            studioMarketing.admit(actor, runId, command.sessionId(), command.requestId(), input);
        }
        if(pureGeneration)execution.bindSupervisedDraft(actor,runId,command.sessionId(),command.requestId(),input,operation,true);
        else execution.bindSupervisedDraft(actor, runId, command.sessionId(), command.requestId(), input, operation);
        entry.requireRunAssociation();
        var bound = entry.session().context();
        if (!runId.equals(bound.runId()) || !command.sessionId().equals(bound.sessionId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        // 从生成结果保存必须已有来源会话；仅普通新建命令允许认领新会话。
        if (existingSession == null && !generated) ownership.claim(command.sessionId(), actor);
        else ownership.assertOwned(command.sessionId(), actor);
        require(entry, operation);
        if (needsListing) require(entry, "listing.read");
        if (generated) requireGeneratedRead(entry);
        if(pureGeneration){
            entry.session().requirePermission(com.bkanent.common.marketing.StudioMarketingGeneration.OPERATION);
            var source=input.path("generatedDraft");
            try{
                var same=queries.marketingGenerationSource(actor,command.sessionId(),source.path("taskId").textValue(),source.path("artifactId").textValue(),source.path("version").intValue());
                if(same.isEmpty()||!same.get().listingId().equals(input.path("listingRef").path("sourceId").textValue()))return failure(404,"DRAFT_GENERATED_SOURCE_NOT_FOUND");
            }catch(RuntimeException denied){return failure(404,"DRAFT_GENERATED_SOURCE_NOT_FOUND");}
        }
        JsonNode result = drafts.command(actor, runId, command.sessionId(), command.requestId(), input);
        require(entry, operation);
        return ok(SupervisedDraftHttp.runView(result));
    }

    private static String bodyHash(String value) {
        return com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @GetMapping(RUNS)
    public ResponseEntity<ApiResponse<Map<String, Object>>> recent(HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String operation = requireDraftPermission(entry);
        if (page < 1 || pageSize < 1 || pageSize > 50) return failure(400, "INVALID_DRAFT_PAGE");
        var rows = drafts.recent(entry.requireActor(null), page, pageSize);
        require(entry, operation);
        var items = rows.stream().limit(pageSize).map(SupervisedDraftHttp::recentRun).toList();
        return ok(Map.of("items", items, "page", page, "pageSize", pageSize, "hasMore", rows.size() > pageSize));
    }

    @GetMapping("/studio/v1/marketing-draft-recovery")
    public ResponseEntity<ApiResponse<Map<String, Object>>> recoverable(HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String operation = requireDraftPermission(entry);
        if (!entry.session().context().allowedOperations().contains("listing.read")) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        require(entry, "listing.read");
        if (page < 1 || pageSize < 1 || pageSize > 50) return failure(400, "INVALID_DRAFT_PAGE");
        var rows = drafts.recoverable(entry.requireActor(null), page, pageSize);
        require(entry, operation);
        require(entry, "listing.read");
        var items = rows.stream().limit(pageSize).map(row -> Map.of("runId", row.path("runId").asText(),
                "status", "RECOVERY_REQUIRED", "updatedAt", row.path("updatedAt").asText())).toList();
        return ok(Map.of("items", items, "page", page, "pageSize", pageSize, "hasMore", rows.size() > pageSize));
    }

    @GetMapping(RUNS + "/{runId}")
    public ResponseEntity<ApiResponse<JsonNode>> run(HttpServletRequest request, @PathVariable(name = "runId") String runId) {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String operation = requireDraftPermission(entry);
        JsonNode result = drafts.get(entry.requireActor(null), SupervisedDraftHttp.id(runId));
        require(entry, operation);
        return result == null ? failure(404, NOT_FOUND) : ok(SupervisedDraftHttp.runView(result));
    }

    @GetMapping(APPROVALS)
    public ResponseEntity<ApiResponse<Map<String, Object>>> pending(HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        var entry = AgentAuthorizationScope.fromRequest(request);
        require(entry, REVIEW);
        if (page < 1 || pageSize < 1 || pageSize > 50) return failure(400, "INVALID_DRAFT_PAGE");
        List<JsonNode> items = drafts.pending(entry.requireActor(null), page, pageSize).stream()
                .map(SupervisedDraftHttp::approvalSummary).toList();
        require(entry, REVIEW);
        return ok(Map.of("items", items, "page", page, "pageSize", pageSize));
    }

    @GetMapping(APPROVALS + "/{approvalId}")
    public ResponseEntity<ApiResponse<JsonNode>> approval(HttpServletRequest request,
            @PathVariable(name = "approvalId") String approvalId) {
        var entry = AgentAuthorizationScope.fromRequest(request);
        require(entry, REVIEW);
        JsonNode result = drafts.approval(entry.requireActor(null), SupervisedDraftHttp.id(approvalId));
        require(entry, REVIEW);
        return result == null ? failure(404, "DRAFT_APPROVAL_NOT_FOUND") : ok(SupervisedDraftHttp.approvalView(result));
    }

    private static String requireDraftPermission(AgentAuthorizationScope.Entry entry) {
        entry.requireActor(null);
        String operation = entry.session().context().allowedOperations().contains(WRITE) ? WRITE : REVIEW;
        require(entry, operation);
        return operation;
    }

    private static void requireGeneratedRead(AgentAuthorizationScope.Entry entry) {
        require(entry, "agent.workflow.read");
        require(entry, "agent.workflow.artifact.read");
    }

    private static void require(AgentAuthorizationScope.Entry entry, String operation) {
        entry.session().requirePermission(operation);
    }

    @ExceptionHandler(AuthzException.class)
    ResponseEntity<ApiResponse<Void>> auth(AuthzException failure) {
        return failure(failure.code().httpStatus(), failure.code().name());
    }

    @ExceptionHandler({IllegalArgumentException.class, JsonProcessingException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class})
    ResponseEntity<ApiResponse<Void>> invalid(Exception ignored) {
        return failure(400, "INVALID_DRAFT_REQUEST");
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiResponse<Void>> conflict(IllegalStateException conflict) {
        String code = conflict.getMessage() == null ? "" : conflict.getMessage();
        return switch (code) {
            case NOT_FOUND -> failure(404, NOT_FOUND);
            case "DRAFT_APPROVAL_NOT_CURRENT", "DRAFT_COMMAND_BUSY", "DRAFT_NOT_EDITABLE", "DRAFT_NOT_IN_FLIGHT",
                 "DRAFT_REQUEST_CONFLICT", "DRAFT_REVISION_CHANGED", "CAPABILITY_VERSION_CHANGED" -> failure(409, code);
            default -> failure(503, "DRAFT_DEPENDENCY_UNAVAILABLE");
        };
    }

    @ExceptionHandler(AgentPrincipalException.class)
    ResponseEntity<ApiResponse<Void>> missingSession(AgentPrincipalException ignored) {
        return failure(404, NOT_FOUND);
    }

    @ExceptionHandler(RagException.class)
    ResponseEntity<ApiResponse<Void>> rag(RagException error) {
        return switch (error.code()) {
            case AUTHENTICATION_FAILED, AUTHENTICATION_EXPIRED -> failure(401, "AUTHENTICATION_REQUIRED");
            case FORBIDDEN -> failure(403, "PERMISSION_DENIED");
            default -> failure(503, "DRAFT_DEPENDENCY_UNAVAILABLE");
        };
    }

    @ExceptionHandler({org.springframework.dao.DataAccessException.class, org.springframework.web.client.RestClientException.class})
    ResponseEntity<ApiResponse<Void>> unavailable(Exception ignored) {
        return failure(503, "DRAFT_DEPENDENCY_UNAVAILABLE");
    }

    private static <T> ResponseEntity<ApiResponse<T>> ok(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(data));
    }

    private static <T> ResponseEntity<ApiResponse<T>> failure(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponse.fail(code, code));
    }
}
