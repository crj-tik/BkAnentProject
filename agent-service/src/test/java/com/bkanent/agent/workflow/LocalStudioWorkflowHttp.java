package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.controller.SupervisedDraftController;
import com.bkanent.agent.controller.SupervisedPublicationController;
import com.bkanent.agent.memory.MemoryStoreClient;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.common.agent.SessionMemoryResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.Optional;

import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.ACTOR;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.SESSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Real HTTP controllers and session ownership over fixtures for the ingress, binding RPC, rate limiter and Memory. */
final class LocalStudioWorkflowHttp {
    static final String DRAFT = "/agent/supervisor/marketing-draft-runs";
    static final String PUBLICATION = "/agent/supervisor/marketing-publication-runs";
    static final String APPROVALS = "/agent/studio/v1/marketing-draft-approvals";
    private final ObjectMapper json;
    private final MockMvc mvc;
    private final AgentExecutionBindingCoordinator binding = mock(AgentExecutionBindingCoordinator.class);

    LocalStudioWorkflowHttp(ObjectMapper json, SupervisedDraftCoordinator draft, SupervisedPublicationCoordinator publication) {
        this.json = json;
        var memory = mock(MemoryStoreClient.class);
        when(memory.getSessionMemory(SESSION)).thenReturn(Optional.of(new SessionMemoryResponse(
                SESSION, ACTOR, Map.of(), null, null, 1)));
        var ownership = new SupervisorSessionOwnershipService(memory);
        var governance = mock(SupervisorGovernanceService.class);
        Object controller = draft == null ? new SupervisedPublicationController(publication, binding, ownership, governance, json)
                : new SupervisedDraftController(draft, binding, ownership, governance, json);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    JsonNode publicationCommand(String run, String request, String operation, JsonNode input) throws Exception {
        var body = ((com.fasterxml.jackson.databind.node.ObjectNode) input.deepCopy()).put("sessionId", SESSION).put("requestId", request);
        var result = response(post(PUBLICATION + "/" + run + "/commands").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)), true);
        if (result.http() != 200) {
            assertThat(result.http()).isEqualTo(409);
            throw new IllegalStateException(result.message().path("code").textValue());
        }
        // Jackson can choose a smaller Java integer type on HTTP decoding; compare the exact JSON command.
        var decoded = json.readTree(json.writeValueAsBytes(input));
        verify(binding).bindSupervisedPublication(ACTOR, 24L, run, SESSION, request, decoded, operation);
        return result.message().path("data");
    }

    JsonNode draftCommand(String run, String request, JsonNode input) throws Exception {
        var body = ((com.fasterxml.jackson.databind.node.ObjectNode) input.deepCopy()).put("sessionId", SESSION).put("requestId", request);
        var result = response(post(DRAFT + "/" + run + "/commands").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)), true);
        assertThat(result.http()).as("draft command %s: %s", request, result.message()).isEqualTo(200);
        var decoded = json.readTree(json.writeValueAsBytes(input));
        verify(binding).bindSupervisedDraft(eq(ACTOR), eq(run), eq(SESSION), eq(request), eq(decoded), anyString());
        return result.message().path("data");
    }

    void expectDraftConflict(String run, String request, JsonNode input, String code) throws Exception {
        var body = ((com.fasterxml.jackson.databind.node.ObjectNode) input.deepCopy()).put("sessionId", SESSION).put("requestId", request);
        var result = response(post(DRAFT + "/" + run + "/commands").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)), true);
        assertThat(result.http()).as("rejected draft command %s: %s", request, result.message()).isEqualTo(409);
        assertThat(result.message().path("code").asText()).isEqualTo(code);
    }

    JsonNode read(String path, int status, boolean signed) throws Exception {
        var result = response(get(path), signed);
        assertThat(result.http()).as("GET %s: %s", path, result.message()).isEqualTo(status);
        if (status == 200) assertThat(result.cacheControl()).isEqualTo("no-store");
        return result.message().path("data");
    }

    private HttpResult response(MockHttpServletRequestBuilder request, boolean signed) throws Exception {
        if (signed) {
            var entry = AgentAuthorizationScope.current();
            assertThat(entry).isNotNull();
            request.requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, entry)
                    .requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE, entry.response());
            if (entry.binding() != null) request.requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE, entry.binding());
        }
        var reply = mvc.perform(request).andReturn().getResponse();
        return new HttpResult(reply.getStatus(), reply.getHeader("Cache-Control"), json.readTree(reply.getContentAsByteArray()));
    }

    private record HttpResult(int http, String cacheControl, JsonNode message) { }
}
