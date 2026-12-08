package com.bkanent.agent.controller;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.agent.workflow.SupervisedPublicationCoordinator;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSession;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static com.bkanent.agent.client.SupervisedWorkflowTransport.*;
import static com.bkanent.agent.workflow.SupervisedPublicationCoordinator.Action;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SupervisedPublicationHttpBoundaryTest {
    private static final String RUN = "/agent/supervisor/marketing-publication-runs/run-1";
    private static final String START = """
            {"sessionId":"session-1","requestId":"req-1","type":"PREPARE","platform":"XIAOHONGSHU",
             "approvedDraft":{"contentId":"draft-1","revision":3,"contentHash":"%s"}}
            """.formatted("a".repeat(64));
    private final ObjectMapper json = new ObjectMapper();
    private final SupervisedPublicationCoordinator publication = mock(SupervisedPublicationCoordinator.class);
    private final AgentExecutionBindingCoordinator binding = mock(AgentExecutionBindingCoordinator.class);
    private final SupervisorSessionOwnershipService ownership = mock(SupervisorSessionOwnershipService.class);
    private final SupervisorGovernanceService governance = mock(SupervisorGovernanceService.class);
    private final org.springframework.test.web.servlet.MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new SupervisedPublicationController(publication, binding, ownership, governance, json)).build();

    @Test
    void onlyClosedSignedCommandShapeReachesBindingAndOwnedRun() throws Exception {
        mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(START)
                .header("X-Authenticated-User-Id", "42")).andExpect(status().isUnauthorized());
        var scoped = entry(17L, PUBLICATION_PREPARE);
        try (var ignored = AgentAuthorizationScope.open(scoped)) {
            for (String bad : List.of(START.replace("\"type\":\"PREPARE\"", "\"type\":\"PREPARE\",\"actorId\":\"99\""),
                    START.replace("\"platform\":", "\"accountId\":\"forged\",\"platform\":"),
                    START.replace("\"type\":\"PREPARE\"", "\"type\":\"PUBLISH\",\"type\":\"PREPARE\""), START + "{}")) {
                mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(bad)
                        .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped)).andExpect(status().isBadRequest());
            }
        }
        var withoutDepartment = entry(null, PUBLICATION_PREPARE);
        try (var ignored = AgentAuthorizationScope.open(withoutDepartment)) {
            mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(START)
                    .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, withoutDepartment)).andExpect(status().isForbidden());
        }
        verifyNoInteractions(binding, ownership, publication);

        when(publication.command(eq("42"), eq(17L), eq("run-1"), eq("session-1"), eq("req-1"), any()))
                .thenReturn(json.createObjectNode().put("status", "WAITING_CONFIRMATION"));
        try (var ignored = AgentAuthorizationScope.open(scoped)) {
            mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(START)
                            .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.status").value("WAITING_CONFIRMATION"));
        }
        JsonNode expected = json.readTree(START);
        ((com.fasterxml.jackson.databind.node.ObjectNode) expected).remove(List.of("sessionId", "requestId"));
        var ordered = inOrder(publication, binding, ownership);
        ordered.verify(publication).existingSession("42", 17, "run-1", Action.PREPARE);
        ordered.verify(binding).bindSupervisedPublication("42", 17, "run-1", "session-1", "req-1", expected, PUBLICATION_PREPARE);
        ordered.verify(ownership).claim("session-1", "42");
        ordered.verify(publication).command("42", 17, "run-1", "session-1", "req-1", expected);
    }

    @Test
    void prepareFollowUpBindsTheExactCommandUnderTheExistingPreparePermission() throws Exception {
        var body = ((ObjectNode) json.readTree(START)).put("followUpTaskId", "marketing:original-task.1");
        ((ObjectNode) body.path("approvedDraft")).put("revision", 4).put("contentHash", "b".repeat(64));
        var denied = entry(17L, PUBLICATION_PUBLISH);
        try (var ignored = AgentAuthorizationScope.open(denied)) {
            mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(body.toString())
                    .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, denied)).andExpect(status().isForbidden());
        }
        var scoped = entry(17L, PUBLICATION_PREPARE);
        try (var ignored = AgentAuthorizationScope.open(scoped)) {
            for (var invalid : List.of(body.deepCopy().putNull("followUpTaskId"), body.deepCopy().put("followUpTaskId", 1),
                    body.deepCopy().put("followUpTaskId", "original/task"), body.deepCopy().put("followUpTaskId", ""),
                    body.deepCopy().put("followUpTaskId", "a".repeat(129)), body.deepCopy().put("departmentId", "99"),
                    body.deepCopy().put("accountId", "forged"), body.deepCopy().without("approvedDraft"),
                    body.deepCopy().put("type", "PREPARE_RESEND").put("correctionId", "correction-1").without("platform"))) {
                mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(invalid.toString())
                        .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped)).andExpect(status().isBadRequest());
            }
            verifyNoInteractions(binding, ownership, publication);
            var expected = body.deepCopy().remove(List.of("sessionId", "requestId"));
            when(publication.command("42", 17, "run-1", "session-1", "req-1", expected))
                    .thenReturn(json.createObjectNode().put("status", "WAITING_CONFIRMATION"));
            mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(body.toString())
                            .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("WAITING_CONFIRMATION"));
            var ordered = inOrder(binding, ownership, publication);
            ordered.verify(publication).existingSession("42", 17, "run-1", Action.PREPARE);
            ordered.verify(binding).bindSupervisedPublication("42", 17, "run-1", "session-1", "req-1", expected, PUBLICATION_PREPARE);
            ordered.verify(ownership).claim("session-1", "42");
            ordered.verify(publication).command("42", 17, "run-1", "session-1", "req-1", expected);
        }
    }

    @Test
    void resendBindsTheOriginalCommandWithItsOptionalExactDraftRef() throws Exception {
        String resend = """
                {"sessionId":"session-1","requestId":"req-1","type":"PREPARE_RESEND","correctionId":"correction-1",
                 "approvedDraft":{"contentId":"draft-1","revision":4,"contentHash":"%s"}}
                """.formatted("b".repeat(64));
        var scoped = entry(17L, PUBLICATION_PUBLISH);
        try (var ignored = AgentAuthorizationScope.open(scoped)) {
            for (String bad : List.of(resend.replace("\"revision\":4,", ""), resend.replace("\"revision\":4", "\"revision\":0"),
                    resend.replace("\"contentId\":", "\"accountId\":\"forged\",\"contentId\":"),
                    resend.replace("\"approvedDraft\":{", "\"extra\":null,\"approvedDraft\":{"),
                    resend.replaceFirst("\\{\"contentId\"[^}]*}", "null"))) {
                mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(bad)
                        .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped)).andExpect(status().isBadRequest());
            }
            verifyNoInteractions(binding, ownership, publication);

            var expected = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(resend);
            expected.remove(List.of("sessionId", "requestId"));
            when(publication.command("42", 17, "run-1", "session-1", "req-1", expected))
                    .thenReturn(json.createObjectNode().put("status", "WAITING_CONFIRMATION"));
            mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(resend)
                            .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("WAITING_CONFIRMATION"));
            var ordered = inOrder(publication, binding);
            ordered.verify(publication).existingSession("42", 17, "run-1", Action.PREPARE_RESEND);
            ordered.verify(binding).bindSupervisedPublication("42", 17, "run-1", "session-1", "req-1", expected, PUBLICATION_PUBLISH);
            ordered.verify(publication).command("42", 17, "run-1", "session-1", "req-1", expected);
        }
    }

    @Test
    void positiveVerificationRequiresTheExactOperationAndRejectsInvalidEvidenceBeforeBinding() throws Exception {
        var command = json.createObjectNode().put("type", "MARK_PUBLISHED").put("attemptId", "attempt-1")
                .put("expectedAttemptVersion", 2).put("reason", "Saw the original post").put("externalPublishId", "post-._1");
        for (var action : List.of(Action.MARK_PUBLISHED, Action.MANAGER_MARK_PUBLISHED)) {
            String operation = action == Action.MARK_PUBLISHED ? PUBLICATION_PUBLISH : PUBLICATION_MANAGE;
            String other = action == Action.MARK_PUBLISHED ? PUBLICATION_MANAGE : PUBLICATION_PUBLISH;
            var expected = command.deepCopy().put("type", action.name());
            var body = expected.deepCopy().put("sessionId", "session-1").put("requestId", "req-1");
            var denied = entry(17L, other);
            try (var ignored = AgentAuthorizationScope.open(denied)) {
                mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(body.toString())
                        .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, denied)).andExpect(status().isForbidden());
            }
            var scoped = entry(17L, operation);
            try (var ignored = AgentAuthorizationScope.open(scoped)) {
                for (var bad : List.of(body.deepCopy().without("externalPublishId"), body.deepCopy().put("externalPublishId", 42),
                        body.deepCopy().put("externalPublishId", "https://example.test/post/1"),
                        body.deepCopy().put("externalPublishId", "post 1"), body.deepCopy().put("externalPublishId", " post-1 "),
                        body.deepCopy().put("externalPublishId", "x".repeat(129)), body.deepCopy().put("decision", "PUBLISHED"))) {
                    mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(bad.toString())
                            .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped)).andExpect(status().isBadRequest());
                }
                verifyNoInteractions(binding, ownership, publication);
                when(publication.command("42", 17, "run-1", "session-1", "req-1", expected))
                        .thenReturn(json.createObjectNode().put("status", "PUBLISHED_VERIFIED"));
                mvc.perform(post(RUN + "/commands").contentType(MediaType.APPLICATION_JSON).content(body.toString())
                                .requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped))
                        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(jsonPath("$.data.status").value("PUBLISHED_VERIFIED"));
                verify(publication).existingSession("42", 17, "run-1", action);
                verify(binding).bindSupervisedPublication("42", 17, "run-1", "session-1", "req-1", expected, operation);
                clearInvocations(binding, ownership, publication);
            }
        }
    }

    @Test
    void legacyPublishPreviewDoesNotCreateDraftOrDispatchPublication() throws Exception {
        var agent = mock(AgentController.class);
        when(agent.unavailablePublishPreview()).thenCallRealMethod();
        var legacy = MockMvcBuilders.standaloneSetup(agent).build();
        legacy.perform(post("/agent/publish-preview").contentType(MediaType.APPLICATION_JSON).content(START))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PUBLICATION_COMMAND_REQUIRED"));
        verify(agent, never()).createMarketingDraft(any());
    }

    @Test
    void getOnlyReadsThroughOwnerDepartmentAndReadPermission() throws Exception {
        var scoped = entry(17L, PUBLICATION_READ);
        when(publication.get("42", 17, "run-1")).thenReturn(json.createObjectNode().put("sessionId", "session-1")
                .put("status", "WAITING_CONFIRMATION"));
        try (var ignored = AgentAuthorizationScope.open(scoped)) {
            mvc.perform(get(RUN).requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, scoped))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        }
        var withoutRead = entry(17L, PUBLICATION_PUBLISH);
        try (var ignored = AgentAuthorizationScope.open(withoutRead)) {
            mvc.perform(get(RUN).requestAttr(AgentAuthorizationScope.VERIFIED_ATTRIBUTE, withoutRead))
                    .andExpect(status().isForbidden());
        }
        verify(publication).get("42", 17, "run-1");
        verify(ownership).assertOwned("session-1", "42");
        verifyNoInteractions(binding, governance);
    }

    private AgentAuthorizationScope.Entry entry(Long department, String permission) {
        var entry = mock(AgentAuthorizationScope.Entry.class);
        var session = mock(AuthorizationSession.class);
        var context = mock(AuthorizationContext.class);
        when(entry.requireActor(null)).thenReturn("42");
        when(entry.session()).thenReturn(session);
        when(session.context()).thenReturn(context);
        when(context.runId()).thenReturn("run-1");
        when(context.sessionId()).thenReturn("session-1");
        when(context.departmentId()).thenReturn(department);
        doAnswer(call -> {
            if (!permission.equals(call.getArgument(0))) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return null;
        }).when(session).requirePermission(anyString());
        return entry;
    }
}
