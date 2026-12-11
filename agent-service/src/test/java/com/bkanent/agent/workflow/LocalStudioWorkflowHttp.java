package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.controller.AgentController;
import com.bkanent.agent.controller.AgentPrincipalExceptionHandler;
import com.bkanent.agent.controller.SupervisedDraftController;
import com.bkanent.agent.security.AgentPrincipalContext;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.agent.controller.SupervisedPublicationController;
import com.bkanent.agent.memory.MemoryStoreClient;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.bkanent.common.agent.SessionMemoryResponse;
import com.bkanent.common.agent.SessionStreamEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.concurrent.atomic.AtomicReference;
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
    private final AtomicReference<SseEmitter> subscribed = new AtomicReference<>();

    LocalStudioWorkflowHttp(ObjectMapper json, SupervisedDraftCoordinator draft, SupervisedPublicationCoordinator publication) {
        this(json, draft, publication, null);
    }

    LocalStudioWorkflowHttp(ObjectMapper json, SupervisedDraftCoordinator draft, SupervisedPublicationCoordinator publication,
                            SessionStreamService stream) {
        this(json, draft, publication, stream, null);
    }

    LocalStudioWorkflowHttp(ObjectMapper json, SupervisedDraftCoordinator draft, SupervisedPublicationCoordinator publication,
                            SessionStreamService stream, SupervisorWorkflowQueryService queries) {
        this.json = json;
        var memory = mock(MemoryStoreClient.class);
        when(memory.getSessionMemory(SESSION)).thenReturn(Optional.of(new SessionMemoryResponse(
                SESSION, ACTOR, Map.of(), null, null, 1)));
        var ownership = new SupervisorSessionOwnershipService(memory);
        var governance = mock(SupervisorGovernanceService.class);
        Object controller = draft == null ? new SupervisedPublicationController(publication, binding, ownership, governance, json)
                : new SupervisedDraftController(draft, binding, ownership, governance, json, queries);
        if (stream == null) {
            mvc = MockMvcBuilders.standaloneSetup(controller).build();
        } else {
            var capture = new SessionStreamService() {
                @Override public SseEmitter subscribe(String session) {
                    return subscribe(session, null, null, null);
                }
                @Override public SseEmitter subscribe(String session, String task, String cursor, Long sequence) {
                    var emitter = stream.subscribe(session, task, cursor, sequence);
                    subscribed.set(emitter);
                    return emitter;
                }
                @Override public void publish(SessionStreamEvent event) { stream.publish(event); }
            };
            var principal = mock(AgentPrincipalContext.class);
            when(principal.userId()).thenAnswer(call -> AgentAuthorizationScope.current().requireActor(null));
            var streams = new AgentController(null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, capture, null, null, null, principal, ownership);
            mvc = MockMvcBuilders.standaloneSetup(streams, controller)
                    .setControllerAdvice(new AgentPrincipalExceptionHandler()).build();
        }
    }

    JsonNode publicationCommand(String run, String request, String operation, JsonNode input) throws Exception {
        var body = ((com.fasterxml.jackson.databind.node.ObjectNode) input.deepCopy()).put("sessionId", SESSION).put("requestId", request);
        var result = response(post(PUBLICATION + "/" + run + "/commands").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)), true);
        if (result.http() != 200) {
            assertThat(result.http()).isEqualTo(409);
            assertThat(result.message().path("success").asBoolean()).isFalse();
            throw new IllegalStateException(result.message().path("code").textValue());
        }
        // HTTP 信封只说明命令视图可读取；是否发布必须另查 data.status 和回执。
        assertThat(result.message().path("success").asBoolean()).isTrue();
        assertThat(result.cacheControl()).isEqualTo("no-store");
        // Jackson can choose a smaller Java integer type on HTTP decoding; compare the exact JSON command.
        var decoded = json.readTree(json.writeValueAsBytes(input));
        verify(binding).bindSupervisedPublication(ACTOR, 24L, run, SESSION, request, decoded, operation);
        return result.message().path("data");
    }

    JsonNode draftCommand(String run, String request, JsonNode input) throws Exception {
        return draftCommand(run, request, input, input);
    }

    JsonNode draftCommand(String run, String request, JsonNode input, JsonNode expectedBound) throws Exception {
        var body = ((com.fasterxml.jackson.databind.node.ObjectNode) input.deepCopy()).put("sessionId", SESSION).put("requestId", request);
        var result = response(post(DRAFT + "/" + run + "/commands").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)), true);
        assertThat(result.http()).as("draft command %s: %s", request, result.message()).isEqualTo(200);
        var decoded = json.readTree(json.writeValueAsBytes(expectedBound));
        verify(binding).bindSupervisedDraft(eq(ACTOR), eq(run), eq(SESSION), eq(request), eq(decoded), anyString());
        return result.message().path("data");
    }

    void expectDraftConflict(String run, String request, JsonNode input, String code) throws Exception {
        expectDraftError(run, request, input, 409, code);
    }

    void expectDraftError(String run, String request, JsonNode input, int status, String code) throws Exception {
        var body = ((com.fasterxml.jackson.databind.node.ObjectNode) input.deepCopy()).put("sessionId", SESSION).put("requestId", request);
        var result = response(post(DRAFT + "/" + run + "/commands").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)), true);
        assertThat(result.http()).as("rejected draft command %s: %s", request, result.message()).isEqualTo(status);
        assertThat(result.message().path("success").asBoolean()).isFalse();
        assertThat(result.message().path("code").asText()).isEqualTo(code);
    }

    JsonNode read(String path, int status, boolean signed) throws Exception {
        var result = response(get(path), signed);
        assertThat(result.http()).as("GET %s: %s", path, result.message()).isEqualTo(status);
        if (status == 200) assertThat(result.cacheControl()).isEqualTo("no-store");
        return result.message().path("data");
    }

    SseSubscription openStream(String run, String lastEventId, int expectedHttp) throws Exception {
        var request = get("/agent/supervisor/stream").param("sessionId", SESSION).param("taskId", run)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON);
        if (lastEventId != null) request.header("Last-Event-ID", lastEventId);
        attributeAuthorization(request);
        var exchange = mvc.perform(request).andReturn();
        var reply = exchange.getResponse();
        assertThat(reply.getStatus()).isEqualTo(expectedHttp);
        assertThat(exchange.getRequest().isAsyncStarted()).isEqualTo(expectedHttp == 200);
        var emitter = subscribed.getAndSet(null);
        if (expectedHttp == 200) {
            assertThat(emitter).isNotNull();
            // MockMvc does not commit a content type on an idle emitter until it emits bytes.
            if (reply.getContentAsByteArray().length > 0) {
                assertThat(reply.getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
            }
        } else assertThat(emitter).isNull();
        return new SseSubscription(reply, emitter);
    }

    record SseSubscription(MockHttpServletResponse response, SseEmitter emitter) implements AutoCloseable {
        String body() throws Exception { return response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8); }
        @Override public void close() { if (emitter != null) emitter.complete(); }
    }

    private void attributeAuthorization(MockHttpServletRequestBuilder request) {
        var entry = AgentAuthorizationScope.current();
        assertThat(entry).isNotNull();
        request.requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, entry)
                .requestAttr(AgentAuthorizationScope.RESPONSE_ATTRIBUTE, entry.response());
        if (entry.binding() != null) request.requestAttr(AgentAuthorizationScope.BINDING_ATTRIBUTE, entry.binding());
    }

    private HttpResult response(MockHttpServletRequestBuilder request, boolean signed) throws Exception {
        if (signed) attributeAuthorization(request);
        var reply = mvc.perform(request).andReturn().getResponse();
        return new HttpResult(reply.getStatus(), reply.getHeader("Cache-Control"), json.readTree(reply.getContentAsByteArray()));
    }

    private record HttpResult(int http, String cacheControl, JsonNode message) { }
}
