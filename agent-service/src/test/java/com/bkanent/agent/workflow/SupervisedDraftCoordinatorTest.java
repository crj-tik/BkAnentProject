package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSession;
import com.bkanent.common.authz.ExecutionBinding;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SupervisedDraftCoordinatorTest {
    private static final String WRITE = "marketing.draft.write.own";
    private static final String ACTOR = "42";
    private static final String RUN = "draft-run";
    private static final String SESSION = "draft-session";
    private static final String LISTING_READ = "listing.read";
    private final ObjectMapper json = new ObjectMapper();
    private final SupervisedWorkflowTransport transport = mock(SupervisedWorkflowTransport.class);
    private final SessionStreamService stream = mock(SessionStreamService.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T09:00:00Z"), ZoneOffset.UTC);

    @Test
    void recoversSameLogicalMessageWithNewPhysicalTaskAndDurableReceipt() throws Exception {
        var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
        try {
            var jdbc = new JdbcTemplate(db);
            var store = new SupervisedDraftStore(jdbc, json, new DataSourceTransactionManager(db));
            var hashes = new OrchestrationStore(jdbc, json);
            when(transport.configured()).thenReturn(true);
            var firstMessage = new AtomicReference<JsonNode>();
            var firstTask = new AtomicReference<String>();
            when(transport.exchange(anyString(), anyString(), anyString(), eq(SESSION), any())).thenAnswer(call -> {
                String target = call.getArgument(0);
                JsonNode outbound = call.getArgument(4);
                String task = call.getArgument(2);
                var response = json.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                        .put("kind", "RESULT").put("messageId", "reply-" + outbound.path("messageId").asText())
                        .put("workflowId", RUN).put("inReplyTo", outbound.path("messageId").asText())
                        .put("sentAt", clock.instant().toString()).put("sourceAgent", target).put("targetAgent", "supervisor")
                        .put("action", outbound.path("action").asText());
                if ("marketing-agent".equals(target) && "REQUEST".equals(outbound.path("kind").asText())) {
                    if (firstMessage.compareAndSet(null, outbound)) {
                        firstTask.set(task);
                        throw new SupervisedWorkflowTransport.TransportException();
                    }
                    assertThat(outbound).isEqualTo(firstMessage.get());
                    assertThat(task).isNotEqualTo(firstTask.get());
                    response.put("status", "WAITING_DOMAIN").putObject("payload").put("dependencyId", "listing-dependency")
                            .put("targetAgent", "listing-agent").put("action", "listing.snapshot.read").put("contractVersion", "1.0")
                            .putObject("request").put("purpose", "MARKETING_DRAFT_CREATE").set("listingRef", outbound.at("/payload/listingRef"));
                } else if ("listing-agent".equals(target)) {
                    assertThat(call.getArgument(1, String.class)).isEqualTo(LISTING_READ);
                    response.put("status", "SUCCEEDED").putObject("payload").put("status", "UNAVAILABLE");
                } else {
                    assertThat(outbound.at("/payload/agentTaskId")).isEqualTo(firstMessage.get().path("messageId"));
                    response.put("status", "FAILED").putObject("payload").put("code", "DRAFT_LISTING_UNAVAILABLE")
                            .put("message", "Not available").put("recovery", "NONE");
                }
                return response;
            });
            var save = json.readTree("""
                    {"type":"SAVE","title":"Title","body":"Body","listingRef":{"sourceSystem":"legacy-local","sourceId":"21"}}
                    """);
            var first = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            assertThat(command(first, hashes, "save-1", save).path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            verifyNoInteractions(stream);
            var restarted = new SupervisedDraftCoordinator(store, hashes, json, transport, stream, clock);
            var recovered = command(restarted, hashes, "save-1", json.createObjectNode().put("type", "RECOVER"));
            assertThat(recovered.at("/failure/code").textValue()).isEqualTo("DRAFT_LISTING_UNAVAILABLE");
            assertThat(command(restarted, hashes, "save-1", save)).isEqualTo(recovered);
            verify(transport, times(4)).exchange(anyString(), anyString(), anyString(), eq(SESSION), any());
            verify(stream).publish(argThat(event -> "supervisor.draft.failed".equals(event.eventType())));
        } finally {
            db.shutdown();
        }
    }

    private JsonNode command(SupervisedDraftCoordinator coordinator, OrchestrationStore hashes, String id, JsonNode command) throws Exception {
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var session = mock(AuthorizationSession.class);
        var context = mock(AuthorizationContext.class);
        var binding = mock(ExecutionBinding.class);
        when(entry.session()).thenReturn(session);
        when(session.context()).thenReturn(context);
        when(context.allowedOperations()).thenReturn(List.of(WRITE, LISTING_READ));
        when(context.runId()).thenReturn(RUN);
        when(context.sessionId()).thenReturn(SESSION);
        String digest = hashes.hash(hashes.json(Map.of("kind", "supervised-marketing-draft-command-v1", "actor", ACTOR,
                "runId", RUN, "sessionId", SESSION, "requestId", id, "command", command)));
        when(binding.executionHash()).thenReturn(digest);
        when(entry.executionBinding()).thenReturn(binding);
        try (var ignored = AgentAuthorizationScope.open(entry)) {
            return coordinator.command(ACTOR, RUN, SESSION, id, command);
        }
    }
}
