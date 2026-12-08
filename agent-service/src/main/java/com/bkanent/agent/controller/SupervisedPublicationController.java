package com.bkanent.agent.controller;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.security.AgentPrincipalException;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.agent.workflow.SupervisedPublicationCoordinator;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.RagException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

import static com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_READ;
import static com.bkanent.agent.workflow.SupervisedPublicationCoordinator.Action;

@RestController
@RequestMapping(value = "/agent/supervisor/marketing-publication-runs", produces = MediaType.APPLICATION_JSON_VALUE)
public class SupervisedPublicationController {
    private final SupervisedPublicationCoordinator publication;
    private final AgentExecutionBindingCoordinator execution;
    private final SupervisorSessionOwnershipService ownership;
    private final SupervisorGovernanceService governance;
    private final ObjectReader reader;

    public SupervisedPublicationController(SupervisedPublicationCoordinator publication,
            AgentExecutionBindingCoordinator execution, SupervisorSessionOwnershipService ownership,
            SupervisorGovernanceService governance, ObjectMapper json) {
        this.publication = publication;
        this.execution = execution;
        this.ownership = ownership;
        this.governance = governance;
        this.reader = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = "/{runId}/commands", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> command(HttpServletRequest request, @PathVariable(name = "runId") String run,
                                                          @RequestBody byte[] body) throws IOException {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String actor = entry.requireActor(null);
        long department = SupervisedPublicationCoordinator.department(entry);
        if (body.length > 4096 || !(reader.readValue(body) instanceof ObjectNode input)) {
            throw new IllegalArgumentException("INVALID_PUBLICATION_REQUEST");
        }
        String session = input.path("sessionId").textValue();
        String requestId = input.path("requestId").textValue();
        input.remove(java.util.List.of("sessionId", "requestId"));
        Action action = SupervisedPublicationCoordinator.validateCommand(run, session, requestId, input);
        entry.session().requirePermission(action.operation());
        try {
            governance.assertRateLimit("supervisor.tasks", new SupervisorTaskRequest(session, actor, requestId,
                    null, null, Map.of(), "studio", false));
        } catch (IllegalStateException rateLimit) {
            if (!"rate limit exceeded for supervisor.tasks".equals(rateLimit.getMessage())) throw rateLimit;
            return failure(429, "PUBLICATION_RATE_LIMITED");
        }
        String existingSession = publication.existingSession(actor, department, run, action);
        if (existingSession == null && !action.startsRun()) return failure(404, "PUBLICATION_NOT_FOUND");
        if (existingSession != null && !existingSession.equals(session)) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        execution.bindSupervisedPublication(actor, department, run, session, requestId, input, action.operation());
        entry.requireRunAssociation();
        var bound = entry.session().context();
        if (!run.equals(bound.runId()) || !session.equals(bound.sessionId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        if (SupervisedPublicationCoordinator.department(entry) != department) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if (existingSession == null) ownership.claim(session, actor);
        else ownership.assertOwned(session, actor);
        return ok(publication.command(actor, department, run, session, requestId, input));
    }

    @GetMapping("/{runId}")
    public ResponseEntity<ApiResponse<JsonNode>> run(HttpServletRequest request, @PathVariable(name = "runId") String run) {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String actor = entry.requireActor(null);
        long department = SupervisedPublicationCoordinator.department(entry);
        SupervisedPublicationCoordinator.validateId(run);
        entry.session().requirePermission(PUBLICATION_READ);
        JsonNode result = publication.get(actor, department, run);
        if (result == null) return failure(404, "PUBLICATION_NOT_FOUND");
        ownership.assertOwned(result.path("sessionId").textValue(), actor);
        entry.session().requirePermission(PUBLICATION_READ);
        if (SupervisedPublicationCoordinator.department(entry) != department) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        return ok(result);
    }

    @ExceptionHandler(AuthzException.class)
    ResponseEntity<ApiResponse<Void>> auth(AuthzException error) {
        return failure(error.code().httpStatus(), error.code().name());
    }

    @ExceptionHandler({IllegalArgumentException.class, JsonProcessingException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class})
    ResponseEntity<ApiResponse<Void>> invalid(Exception ignored) { return failure(400, "INVALID_PUBLICATION_REQUEST"); }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiResponse<Void>> conflict(IllegalStateException error) {
        String code = error.getMessage() == null ? "" : error.getMessage();
        return switch (code) {
            case "PUBLICATION_NOT_FOUND" -> failure(404, code);
            case "PUBLICATION_APPROVAL_NOT_CURRENT", "PUBLICATION_COMMAND_BUSY", "PUBLICATION_ALREADY_PREPARED",
                    "PUBLICATION_REQUEST_CONFLICT", "CAPABILITY_VERSION_CHANGED" -> failure(409, code);
            default -> failure(503, "PUBLICATION_DEPENDENCY_UNAVAILABLE");
        };
    }

    @ExceptionHandler(AgentPrincipalException.class)
    ResponseEntity<ApiResponse<Void>> missing(AgentPrincipalException ignored) { return failure(404, "PUBLICATION_NOT_FOUND"); }

    @ExceptionHandler(RagException.class)
    ResponseEntity<ApiResponse<Void>> rag(RagException error) {
        return switch (error.code()) {
            case AUTHENTICATION_FAILED, AUTHENTICATION_EXPIRED -> failure(401, "AUTHENTICATION_REQUIRED");
            case FORBIDDEN -> failure(403, "PERMISSION_DENIED");
            default -> failure(503, "PUBLICATION_DEPENDENCY_UNAVAILABLE");
        };
    }

    @ExceptionHandler({org.springframework.dao.DataAccessException.class, org.springframework.web.client.RestClientException.class})
    ResponseEntity<ApiResponse<Void>> unavailable(Exception ignored) { return failure(503, "PUBLICATION_DEPENDENCY_UNAVAILABLE"); }

    private static <T> ResponseEntity<ApiResponse<T>> ok(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(data));
    }

    private static <T> ResponseEntity<ApiResponse<T>> failure(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponse.fail(code, code));
    }
}
