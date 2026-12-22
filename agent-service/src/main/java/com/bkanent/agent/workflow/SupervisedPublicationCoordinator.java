package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.bkanent.agent.client.SupervisedWorkflowTransport.*;
import static com.bkanent.agent.workflow.SupervisedPublicationStore.*;

/** Explicit human commands only. This is neither a model capability nor a background workflow. */
@Service
public final class SupervisedPublicationCoordinator {
    private static final String MARKETING = "marketing-agent";
    private static final String VERSION = "1.0";
    private static final String CONFIRM = "marketing.confirm-publish";
    private static final String RESEND_CONFIRM = "marketing.confirm-republish";
    private static final String LOGIN = "marketing.restore-channel-login";
    private static final String SUBJECT = "marketing-publication";
    private static final long LEASE_MS = 30_000;

    private final SupervisedPublicationStore store;
    private final OrchestrationStore hashes;
    private final ObjectMapper json;
    private final SupervisedWorkflowTransport transport;
    private final Clock clock;
    private AgentHrBusinessDomain hrBusinessReservation;
    @Autowired(required=false)
    void bindHrBusinessReservation(AgentHrBusinessDomain source){ hrBusinessReservation=source; }
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();

    @Autowired
    SupervisedPublicationCoordinator(SupervisedPublicationStore store, OrchestrationStore hashes,
                                     ObjectMapper json, SupervisedWorkflowTransport transport) {
        this(store, hashes, json, transport, Clock.systemUTC());
    }

    SupervisedPublicationCoordinator(SupervisedPublicationStore store, OrchestrationStore hashes,
                                     ObjectMapper json, SupervisedWorkflowTransport transport, Clock clock) {
        this.store = store;
        this.hashes = hashes;
        this.json = json;
        this.transport = transport;
        this.clock = clock;
    }

    public enum Action {
        PREPARE(PUBLICATION_PREPARE, null), PUBLISH(PUBLICATION_PUBLISH, CONFIRM), CHECK_LOGIN(PUBLICATION_PUBLISH, LOGIN),
        MARK_NOT_PUBLISHED(PUBLICATION_PUBLISH, null), MANAGER_MARK_NOT_PUBLISHED(PUBLICATION_MANAGE, null),
        MARK_PUBLISHED(PUBLICATION_PUBLISH, null), MANAGER_MARK_PUBLISHED(PUBLICATION_MANAGE, null),
        PREPARE_RESEND(PUBLICATION_PUBLISH, null), REPUBLISH(PUBLICATION_PUBLISH, RESEND_CONFIRM);

        private final String operation;
        private final String humanAction;

        Action(String operation, String humanAction) {
            this.operation = operation;
            this.humanAction = humanAction;
        }

        public String operation() { return operation; }
        public boolean startsRun() { return humanAction == null; }
        boolean verifiesPublished() { return this == MARK_PUBLISHED || this == MANAGER_MARK_PUBLISHED; }
        boolean marks() { return verifiesPublished() || this == MARK_NOT_PUBLISHED || this == MANAGER_MARK_NOT_PUBLISHED; }
        String contract() {
            return switch (this) {
                case MARK_PUBLISHED, MANAGER_MARK_PUBLISHED -> PUBLICATION_VERIFY;
                case MARK_NOT_PUBLISHED, MANAGER_MARK_NOT_PUBLISHED -> PUBLICATION_MARK;
                case PREPARE_RESEND, REPUBLISH -> PUBLICATION_RESEND;
                default -> PUBLICATION;
            };
        }
    }

    public String existingSession(String actor, long department, String run, Action action) {
        require(actor, department, action.operation());
        Row row = store.find(run, actor, department, false);
        return row == null ? null : row.session();
    }

    public JsonNode get(String actor, long department, String run) {
        require(actor, department, PUBLICATION_READ);
        Row row = store.find(run, actor, department, false);
        require(actor, department, PUBLICATION_READ);
        return row == null ? null : view(row, clock.millis());
    }

    public JsonNode command(String actor, long department, String run, String session, String request, JsonNode input) {
        Action action = validateCommand(run, session, request, input);
        String executionHash = AgentExecutionBindingCoordinator.publicationExecutionHash(hashes, actor, department,
                run, session, request, input);
        requireBound(actor, department, run, session, action, executionHash);
        if (!transport.publicationConfigured()) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        Admission admitted = store.atomic(() -> admit(actor, department, run, session, request, input, action, executionHash));
        if (admitted.token() == null) {
            requireBound(actor, department, run, session, action, executionHash);
            Row row = admitted.row();
            if (row.activeRequest() == null && admitted.response().equals(row.state().outcome())) {
                return view(row, clock.millis());
            }
            // An exact replay acknowledges the old click but does not reveal or revive a newer wait.
            return baseView(row).put("status", "COMMAND_RECORDED");
        }
        try {
            requireBound(actor, department, run, session, action, executionHash);
            if (!admitted.recovery()) requireNotExpired(admitted.row().state(), action, clock.millis());
            JsonNode response = transport.exchangePublication(department, action.operation(), id(), session, admitted.outbound());
            requireBound(actor, department, run, session, action, executionHash);
            long now = clock.millis();
            State result = accept(admitted.row().state(), admitted.outbound(), response, action, actor, department);
            store.finish(run, request, admitted.token(), result, response, now);
            return view(new Row(run, session, result, null, 0), now);
        } finally {
            store.release(run, admitted.token());
        }
    }

    private Admission admit(String actor, long department, String run, String session, String request,
                            JsonNode input, Action action, String hash) {
        if (action.startsRun()) store.register(run, actor, department, session);
        Row row = store.find(run, actor, department, true);
        if (row == null) throw conflict("PUBLICATION_NOT_FOUND");
        if (!session.equals(row.session())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        requireBound(actor, department, run, session, action, hash);
        long now = clock.millis();
        State state = row.state();
        Command previous = store.command(run, request);
        if(hrBusinessReservation!=null&&(previous==null||previous.response()==null)) hrBusinessReservation.requireUnreserved(run,true);
        JsonNode outbound;
        if (previous != null) {
            if (!hash.equals(previous.hash())) throw conflict("PUBLICATION_REQUEST_CONFLICT");
            if (previous.response() != null) return new Admission(row, null, null, previous.response(), true);
            if (!request.equals(row.activeRequest())) throw conflict("PUBLICATION_STATE_INVALID");
            outbound = previous.outbound();
            requireFingerprint(state, outbound.path("action").textValue());
        } else {
            if (row.activeRequest() != null) throw conflict("PUBLICATION_COMMAND_BUSY");
            if (action.startsRun()) {
                if (state.rootMessage() != null) throw conflict("PUBLICATION_ALREADY_PREPARED");
                String contract = action.contract();
                ObjectNode start = envelope(run, "REQUEST", contract).put("idempotencyKey", request);
                start.set("payload", action.marks() ? fields(input, "attemptId", "expectedAttemptVersion", "reason", "externalPublishId")
                        : action == Action.PREPARE_RESEND ? fields(input, "correctionId", "approvedDraft")
                        : fields(input, "approvedDraft", "platform", "followUpTaskId"));
                contracts.validateRequest(MARKETING, contract, VERSION, start);
                outbound = start;
                state = new State(start.path("messageId").textValue(), fingerprint(contract), fields(input,
                        "approvedDraft", "correctionId", "attemptId", "expectedAttemptVersion", "reason"), null, null,
                        null, null, null, null);
            } else {
                requireFingerprint(state, state.outcome() == null ? null : state.outcome().path("action").textValue());
                requireNotExpired(state, action, now);
                outbound = humanDecision(run, input, action, state);
            }
            store.insert(run, request, hash, outbound);
            if (action == Action.PREPARE || action == Action.PUBLISH || action == Action.CHECK_LOGIN) {
                var context = AgentAuthorizationScope.current().session().context();
                Long company = context.companyId();
                // 只使用已经绑定此执行摘要的原签名准入；不凭本人现属关系补公司。
                if (company != null && company > 0) {
                    String digest = hashes.hash(outbound.toString());
                    if (action == Action.PREPARE) {
                        store.recordPrepareOrigin(run, request, company, department, actor, action.operation(), digest);
                    } else if (action == Action.PUBLISH) {
                        // 手工发布点击有独立原指令，只取刚通过当前等待校验的计划和稿版。
                        store.recordPublishOrigin(run, request, company, department, actor, action.operation(), digest,
                                outbound, state);
                    } else {
                        store.recordFirstLoginCheckOrigin(run,request,company,department,actor,action.operation(),
                                digest,outbound,state);
                    }
                }
            }
        }
        String token = id();
        store.claim(run, request, token, state, now, now + LEASE_MS);
        return new Admission(new Row(run, session, state, request, now + LEASE_MS), outbound, token, null, previous != null);
    }

    private JsonNode humanDecision(String run, JsonNode input, Action action, State state) {
        JsonNode wait = state.outcome();
        if (state.approvalId() == null || wait == null || !state.approvalId().equals(input.path("approvalId").textValue())
                || !action.humanAction.equals(wait.at("/payload/humanAction").textValue())
                || !input.path("subject").equals(wait.at("/payload/subject"))) {
            throw conflict("PUBLICATION_APPROVAL_NOT_CURRENT");
        }
        String contract = wait.path("action").textValue();
        ObjectNode resume = envelope(run, "RESUME_HUMAN", contract).put("inReplyTo", wait.path("messageId").textValue());
        ObjectNode payload = resume.putObject("payload").put("agentTaskId", state.rootMessage())
                .put("challengeId", wait.at("/payload/challengeId").textValue())
                .put("humanAction", action.humanAction).put("approvalId", state.approvalId())
                .put("decisionId", resume.path("messageId").textValue()).put("decision", action.name());
        payload.set("subject", wait.at("/payload/subject"));
        payload.putObject("answers");
        contracts.validateResume(MARKETING, contract, VERSION, wait, resume);
        return resume;
    }

    private State accept(State state, JsonNode outbound, JsonNode response, Action action, String actor, long department) {
        try {
            contracts.validateResponse(MARKETING, outbound.path("action").textValue(), VERSION, outbound, response);
        } catch (IllegalArgumentException invalid) {
            throw conflict("PUBLICATION_RESULT_INVALID");
        }
        var payload = response.path("payload");
        return switch (response.path("status").asText()) {
            case "FAILED" -> {
                if ("PUBLICATION_QUEUE_OUTCOME_UNKNOWN".equals(payload.path("code").asText())
                        && (!mqPlan(state.plan()) || action != Action.PUBLISH || !payload.path("diagnosticId").isTextual())) {
                    throw conflict("PUBLICATION_RESULT_INVALID");
                }
                yield complete(state, response);
            }
            case "SUCCEEDED" -> {
                if (action.marks()) {
                    JsonNode requested = outbound.path("payload");
                    JsonNode attemptVersion = payload.path("attemptVersion");
                    if (!requested.path("attemptId").equals(payload.path("attemptId"))
                            || !requested.path("reason").equals(payload.path("reason"))
                            || !attemptVersion.isIntegralNumber() || !attemptVersion.canConvertToLong()
                            || requested.path("expectedAttemptVersion").longValue() != attemptVersion.longValue()
                            || (action.verifiesPublished() && (!actor.equals(payload.path("operatorUserId").textValue())
                            || !requested.path("externalPublishId").equals(payload.path("externalPublishId"))))) {
                        throw conflict("PUBLICATION_RESULT_INVALID");
                    }
                } else if ((action != Action.PUBLISH && action != Action.REPUBLISH) || state.plan() == null
                        || !samePlanRef(state.plan().path("ref"), payload.path("plan"))
                        || mqPlan(state.plan()) != "ENQUEUED".equals(payload.path("status").asText())
                        || (mqPlan(state.plan()) && !payload.path("attemptId").equals(payload.path("queueMessageKey")))
                        || (action == Action.REPUBLISH ? !state.approvedDraft().path("previousAttemptId").equals(payload.path("previousAttemptId"))
                        : payload.has("previousAttemptId"))) {
                    throw conflict("PUBLICATION_RESULT_INVALID");
                }
                yield complete(state, response);
            }
            case "WAITING_HUMAN" -> acceptWait(state, response, payload, action, department);
            default -> throw conflict("PUBLICATION_RESULT_INVALID");
        };
    }

    private State acceptWait(State state, JsonNode response, JsonNode payload, Action action, long department) {
        JsonNode waitView = payload.path("view");
        boolean resend = PUBLICATION_RESEND.equals(response.path("action").textValue());
        boolean confirm = (resend ? RESEND_CONFIRM : CONFIRM).equals(payload.path("humanAction").textValue());
        JsonNode plan = confirm ? (resend ? waitView.path("plan") : waitView) : state.plan();
        JsonNode decisions = payload.path("allowedDecisions");
        var subject = payload.path("subject");
        if (plan == null || action.marks() || (!confirm && !LOGIN.equals(payload.path("humanAction").textValue()))
                || (action.startsRun() && !confirm) || ((action == Action.PUBLISH || action == Action.REPUBLISH) && confirm)
                || !Long.toString(department).equals((confirm ? plan : waitView).at("/target/departmentId").textValue())
                || decisions.size() != 1 || !(confirm ? (resend ? "REPUBLISH" : "PUBLISH") : "CHECK_LOGIN").equals(decisions.path(0).textValue())
                || (!resend && !state.approvedDraft().path("approvedDraft").equals(plan.at("/approvedDraft/draft/ref")))
                || !planSubject(plan.path("ref")).equals(subject)) {
            throw conflict("PUBLICATION_RESULT_INVALID");
        }
        var input = (ObjectNode) state.approvedDraft().deepCopy();
        if (resend && confirm) {
            var correction = waitView.path("correction");
            if (!input.path("correctionId").equals(correction.path("correctionId"))
                    || (input.has("correction") && !input.path("correction").equals(correction))) {
                throw conflict("PUBLICATION_RESULT_INVALID");
            }
            var planRef = plan.path("ref");
            var originalPlanRef = correction.path("plan");
            // The correction always names the original plan, not the replacement awaiting approval.
            boolean matchesRequest = input.has("approvedDraft")
                    ? sameDraftRef(input.path("approvedDraft"), plan.at("/approvedDraft/draft/ref"))
                            && !planRef.path("planId").equals(originalPlanRef.path("planId"))
                    : samePlanRef(planRef, originalPlanRef);
            if (!matchesRequest) throw conflict("PUBLICATION_RESULT_INVALID");
            input.set("correction", correction);
            input.set("previousAttemptId", correction.path("attemptId"));
        }
        if (state.plan() != null && (!state.plan().equals(plan)
                || (!confirm && (!plan.path("target").equals(waitView.path("target"))
                || !plan.path("ref").equals(waitView.path("plan")))))) {
            throw conflict("PUBLICATION_RESULT_INVALID");
        }
        String challenge = payload.path("challengeId").textValue();
        if (state.outcome() != null && response.path("messageId").equals(state.outcome().path("messageId"))) {
            throw conflict("PUBLICATION_RESULT_INVALID");
        }
        if (confirm && (challenge.equals(state.lastConfirmChallenge()) || (state.outcome() != null
                && challenge.equals(state.outcome().at("/payload/challengeId").textValue())))) {
            throw conflict("PUBLICATION_RESULT_INVALID");
        }
        long expiry = timestamp(payload.path("expiresAt"));
        long planExpiry = state.planExpiresMs() == null ? expiry : state.planExpiresMs();
        if (!confirm) expiry = Math.min(expiry, timestamp(waitView.path("expiresAt")));
        return new State(state.rootMessage(), state.fingerprint(), input, plan, response, id(),
                Math.min(expiry, planExpiry), planExpiry, confirm ? challenge : state.lastConfirmChallenge());
    }

    private static State complete(State state, JsonNode outcome) {
        return new State(state.rootMessage(), state.fingerprint(), state.approvedDraft(), state.plan(), outcome,
                null, null, state.planExpiresMs(), state.lastConfirmChallenge());
    }

    private ObjectNode baseView(Row row) {
        return json.createObjectNode().put("runId", row.run()).put("sessionId", row.session());
    }

    private JsonNode view(Row row, long now) {
        State state = row.state();
        ObjectNode view = baseView(row);
        if (row.activeRequest() != null) {
            if (row.leaseUntil() > now) return view.put("status", "PROCESSING");
            // Expiry blocks new actions. The exact in-flight request can still recover a durable result.
            return view.put("status", "RECOVERY_REQUIRED").put("recoveryRequestId", row.activeRequest());
        }
        if (state.plan() != null) view.set("plan", state.plan());
        if (state.approvedDraft() != null && state.approvedDraft().has("correction")) {
            view.set("correction", state.approvedDraft().path("correction"));
        }
        if (state.outcome() == null) return view.put("status", "PROCESSING");
        JsonNode payload = state.outcome().path("payload");
        return switch (state.outcome().path("status").asText()) {
            case "WAITING_HUMAN" -> {
                if (state.expiresMs() <= now) yield view.put("status", "APPROVAL_EXPIRED");
                boolean login = LOGIN.equals(payload.path("humanAction").textValue());
                view.put("status", login ? "WAITING_LOGIN" : "WAITING_CONFIRMATION");
                ObjectNode approval = view.putObject("approval").put("approvalId", state.approvalId())
                        .put("expiresAt", Instant.ofEpochMilli(state.expiresMs()).toString());
                approval.setAll(fields(payload, "humanAction", "subject", "allowedDecisions"));
                if (login) view.putObject("login").setAll(fields(payload.path("view"), "qrRef", "expiresAt"));
                yield view;
            }
            case "SUCCEEDED" -> switch (state.outcome().path("action").textValue()) {
                case PUBLICATION_VERIFY -> view.put("status", "PUBLISHED_VERIFIED").set("verification", payload);
                case PUBLICATION_MARK -> view.put("status", "NOT_PUBLISHED").set("correction", payload);
                default -> view.put("status", payload.path("status").textValue()).set("receipt", payload);
            };
            case "FAILED" -> {
                String code = payload.path("code").textValue();
                if ("PUBLICATION_QUEUE_OUTCOME_UNKNOWN".equals(code) && payload.path("diagnosticId").isTextual()) {
                    yield view.put("status", "QUEUE_OUTCOME_UNKNOWN").put("failureCode", code)
                            .put("queueMessageKey", payload.path("diagnosticId").textValue());
                }
                yield view.put("status", "FAILED").put("failureCode", code);
            }
            default -> throw conflict("PUBLICATION_STATE_INVALID");
        };
    }

    public static long department(AgentAuthorizationScope.Entry entry) {
        entry.requireActor(null);
        Long department = entry.session().context().departmentId();
        if (department == null || department <= 0) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return department;
    }

    private static AgentAuthorizationScope.Entry require(String actor, long department, String operation) {
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(actor);
        if (department(entry) != department) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        entry.session().requirePermission(operation);
        return entry;
    }

    private static void requireBound(String actor, long department, String run, String session, Action action, String hash) {
        var entry = require(actor, department, action.operation());
        entry.requireRunAssociation();
        var context = entry.session().context();
        var binding = entry.executionBinding();
        if (binding == null || !hash.equals(binding.executionHash()) || !run.equals(context.runId())
                || !session.equals(context.sessionId())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        if (!List.of(action.operation()).equals(context.allowedOperations())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    private static void requireNotExpired(State state, Action action, long now) {
        if (!action.startsRun() && (state.expiresMs() == null || state.expiresMs() <= now)) {
            throw conflict("PUBLICATION_APPROVAL_NOT_CURRENT");
        }
    }

    private String fingerprint(String action) { return contracts.fingerprint(MARKETING, action, VERSION); }

    private void requireFingerprint(State state, String action) {
        if (state.fingerprint() == null || action == null) throw conflict("PUBLICATION_APPROVAL_NOT_CURRENT");
        if (!state.fingerprint().equals(fingerprint(action))) throw conflict("CAPABILITY_VERSION_CHANGED");
    }

    private static boolean mqPlan(JsonNode plan) {
        // 入队回执只匹配已确认的 MQ 计划，不接受旧渠道成功或另一消息键。
        return plan != null && "ROCKETMQ".equals(plan.path("deliveryMode").asText());
    }

    private static boolean samePlanRef(JsonNode expected, JsonNode actual) {
        return expected.path("planId").equals(actual.path("planId"))
                && expected.path("snapshotHash").equals(actual.path("snapshotHash"))
                && expected.path("planVersion").longValue() == actual.path("planVersion").longValue();
    }

    private static boolean sameDraftRef(JsonNode expected, JsonNode actual) {
        var revision = actual.path("revision");
        return expected.path("contentId").equals(actual.path("contentId"))
                && revision.isIntegralNumber() && expected.path("revision").bigIntegerValue().equals(revision.bigIntegerValue())
                && expected.path("contentHash").equals(actual.path("contentHash"));
    }

    private ObjectNode planSubject(JsonNode ref) {
        return json.createObjectNode().put("resourceType", SUBJECT).put("resourceId", ref.path("planId").textValue())
                .put("revision", ref.path("planVersion").asText());
    }

    private ObjectNode fields(JsonNode source, String... names) {
        ObjectNode result = json.createObjectNode();
        for (String name : names) if (source.has(name)) result.set(name, source.get(name));
        return result;
    }

    private ObjectNode envelope(String run, String kind, String action) {
        return json.createObjectNode().put("schemaVersion", VERSION).put("contractVersion", VERSION)
                .put("kind", kind).put("workflowId", run).put("messageId", id()).put("sentAt", clock.instant().toString())
                .put("sourceAgent", "supervisor").put("targetAgent", MARKETING).put("action", action);
    }

    public static Action validateCommand(String run, String session, String request, JsonNode input) {
        validateId(run); validateId(session); validateId(request);
        if (input == null || !input.isObject() || !input.path("type").isTextual()) throw invalid();
        Action action = Action.valueOf(input.path("type").textValue());
        if (action == Action.PREPARE) {
            boolean hasFollowUp = input.has("followUpTaskId");
            exactFields(input, hasFollowUp ? Set.of("type", "approvedDraft", "platform", "followUpTaskId")
                    : Set.of("type", "approvedDraft", "platform"));
            if (hasFollowUp) validateId(input.path("followUpTaskId").textValue());
            validateDraftRef(input.path("approvedDraft"));
            if (!"XIAOHONGSHU".equals(input.path("platform").textValue())) throw invalid();
        } else if (action.marks()) {
            exactFields(input, action.verifiesPublished()
                    ? Set.of("type", "attemptId", "expectedAttemptVersion", "reason", "externalPublishId")
                    : Set.of("type", "attemptId", "expectedAttemptVersion", "reason"));
            validateId(input.path("attemptId").textValue());
            var expected = input.path("expectedAttemptVersion");
            var reason = input.path("reason").textValue();
            if (!expected.isIntegralNumber() || !expected.canConvertToLong() || expected.longValue() < 1
                    || reason == null || reason.isBlank() || reason.length() > 1000 || !reason.strip().equals(reason)) throw invalid();
            if (action.verifiesPublished()) {
                String externalId = input.path("externalPublishId").textValue();
                if (externalId == null || !externalId.matches("[A-Za-z0-9._-]{1,128}")
                        || reason.codePoints().anyMatch(Character::isISOControl)) throw invalid();
            }
        } else if (action == Action.PREPARE_RESEND) {
            boolean hasDraftRef = input.has("approvedDraft");
            exactFields(input, hasDraftRef ? Set.of("type", "correctionId", "approvedDraft") : Set.of("type", "correctionId"));
            validateId(input.path("correctionId").textValue());
            if (hasDraftRef) validateDraftRef(input.path("approvedDraft"));
        } else {
            exactFields(input, Set.of("type", "approvalId", "subject"));
            validateId(input.path("approvalId").textValue());
            var subject = input.path("subject");
            exactFields(subject, Set.of("resourceType", "resourceId", "revision"));
            validateId(subject.path("resourceId").textValue());
            if (!SUBJECT.equals(subject.path("resourceType").textValue()) || !subject.path("revision").isTextual()
                    || !subject.path("revision").textValue().matches("[1-9][0-9]{0,18}")) throw invalid();
        }
        return action;
    }

    private static void validateDraftRef(JsonNode draft) {
        exactFields(draft, Set.of("contentId", "revision", "contentHash"));
        validateId(draft.path("contentId").textValue());
        var revision = draft.path("revision");
        var hash = draft.path("contentHash");
        if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
                || !hash.isTextual() || !hash.textValue().matches("[a-f0-9]{64}")) throw invalid();
    }

    private static void exactFields(JsonNode value, Set<String> allowed) {
        if (!value.isObject() || value.size() != allowed.size()) throw invalid();
        value.fieldNames().forEachRemaining(field -> {
            if (!allowed.contains(field)) throw invalid();
        });
    }

    public static void validateId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw invalid();
    }

    private static long timestamp(JsonNode value) {
        if (!value.isTextual()) throw conflict("PUBLICATION_RESULT_INVALID");
        try { return Instant.parse(value.textValue()).toEpochMilli(); }
        catch (DateTimeParseException | ArithmeticException invalid) { throw conflict("PUBLICATION_RESULT_INVALID"); }
    }

    private static String id() { return UUID.randomUUID().toString(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("INVALID_PUBLICATION_REQUEST"); }
    private static IllegalStateException conflict(String code) { return new IllegalStateException(code); }

    private record Admission(Row row, JsonNode outbound, String token, JsonNode response, boolean recovery) { }
}
