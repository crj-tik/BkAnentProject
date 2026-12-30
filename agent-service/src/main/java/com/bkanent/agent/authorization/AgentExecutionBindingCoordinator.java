package com.bkanent.agent.authorization;

import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.security.PrivateKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** One independent binding at an admitted execution boundary, never a tool/model callback. */
@Component
public final class AgentExecutionBindingCoordinator {
    private final AgentAuthorizationProperties properties;
    private final ObjectProvider<AuthAuthorizationRpcService> auth;
    private final ObjectProvider<AgentAuthorizationConsumer> consumers;
    private final OrchestrationStore store;
    private final Clock clock;
    private final PrivateKey key;
    private final SecureRandom random = new SecureRandom();

    @org.springframework.beans.factory.annotation.Autowired
    public AgentExecutionBindingCoordinator(AgentAuthorizationProperties properties,
            @org.springframework.beans.factory.annotation.Qualifier("agentExecutionAuthorizationRpc")
            ObjectProvider<AuthAuthorizationRpcService> auth, ObjectProvider<AgentAuthorizationConsumer> consumers,
            OrchestrationStore store) {
        this(properties, auth, consumers, store, Clock.systemUTC(),
                properties.isEnabled() ? properties.signingKey() : null);
    }

    public AgentExecutionBindingCoordinator(AgentAuthorizationProperties properties,
            ObjectProvider<AuthAuthorizationRpcService> auth, ObjectProvider<AgentAuthorizationConsumer> consumers,
            OrchestrationStore store,
            Clock clock, PrivateKey key) {
        this.properties = properties; this.auth = auth; this.consumers = consumers;
        this.store = store; this.clock = clock; this.key = key;
    }

    public void bind(SupervisorTaskRequest request) {
        if (!properties.isEnabled()) return;
        if (request == null || blank(request.userId()) || blank(request.requestId()) || blank(request.sessionId()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        String runId = blank(request.continueRunId()) ? request.requestId() : request.continueRunId();
        String existingSession = store.existingSession(runId, request.userId());
        if (existingSession != null) {
            store.assertOwner(runId, request.userId());
            if (!existingSession.equals(request.sessionId())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            if (blank(request.continueRunId())) store.assertOriginalRequest(runId, request);
            else {
                String id = "input-" + store.hash(store.json(Map.of("requestId", request.requestId())));
                var previous = store.find(runId, id);
                var input = new java.util.LinkedHashMap<String, Object>();
                input.put("message", request.userMessage());
                if (request.matterIntent() != null) input.put("matterIntent", request.matterIntent());
                if(request.context()!=null&&request.context().containsKey(com.bkanent.agent.orchestration.CustomerMatchWaitStore.INPUT_REF))
                    input.put(com.bkanent.agent.orchestration.CustomerMatchWaitStore.INPUT_REF,request.context().get(com.bkanent.agent.orchestration.CustomerMatchWaitStore.INPUT_REF));
                if (previous != null && !previous.argumentsHash().equals(store.hash(store.json(input))))
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
        } else if (!blank(request.continueRunId())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        String executionHash = store.executionHash(request);
        bindTuple(request.userId(), runId, request.sessionId(), executionHash);
        // Persist the admitted tuple before async handoff, so omitted-session retries see the same run.
        if (blank(request.continueRunId())) store.register(runId, request);
    }

    public enum RunControl { CANCEL, RECONCILE }

    /** 控制入口只能从原持久运行事实和当前真实登录绑定，绝不注册新 run 或从 taskId 恢复身份。 */
    public void bindControl(String actor, String runId, RunControl control) {
        if (!properties.isEnabled()) return;
        if (blank(actor) || blank(runId) || control == null) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(actor);
        entry.session().requirePermission("agent.workflow.read");
        String sessionId = store.existingSession(runId, actor);
        if (blank(sessionId)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        store.assertOwner(runId, actor);
        var original = store.originalRequest(runId);
        if (!Objects.equals(actor, original.userId()) || !Objects.equals(runId, original.requestId())
                || !Objects.equals(sessionId, original.sessionId()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        // 本次原工作控制动作是独立已认证入口；当前授权有效期和权限仍由 Auth 重新签核。
        bindTuple(actor, runId, sessionId, store.hash(store.json(Map.of(
                "kind", "supervisor-original-run-control-v1", "actor", actor, "runId", runId,
                "sessionId", sessionId, "action", control.name(), "originalExecutionHash", store.executionHash(original)))));
    }

    /** 仅真实原工作明确结束命令绑定当前写操作；不沿用此前匹配票据，不开放一般历史写。 */
    public void bindCustomerDemandClosure(String actor,String runId,String sessionId,String workId,
                                          JsonNode payload,String operation){
        if(!properties.isEnabled())throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        if(!"customer.update.own".equals(operation)&&!"customer.update.all".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(actor);entry.session().requirePermission("agent.workflow.read");
        entry.session().requirePermission(operation);
        store.assertOwner(runId,actor);
        var original=store.originalRequest(runId);
        if(!Objects.equals(actor,original.userId())||!Objects.equals(runId,original.requestId())
                ||!Objects.equals(sessionId,original.sessionId())||!Objects.equals(workId,original.context().get("workId"))
                ||!Objects.equals(payload.path("customerId").textValue(),original.context().get("customerId"))
                ||!runId.equals(payload.path("sourceRunId").textValue())
                ||!com.bkanent.agent.orchestration.CustomerMatchRunProjection.requested(original))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        bindTuple(actor,runId,sessionId,store.hash(store.json(Map.of(
                "kind","customer-demand-closure-v1","actor",actor,"workId",workId,"runId",runId,
                "sessionId",sessionId,"originalExecutionHash",store.executionHash(original),"payload",payload))),
                java.util.List.of(operation));
    }

    /** 明确Studio两套选择，绑定真实原Work运行及本次固定请求，不沿用旧签名或开放通用模型工具。 */
    public void bindRecommendationPair(String actor,String workId,String runId,String sessionId,String requestId,JsonNode command){
        bindRecommendationCommand(actor,workId,runId,sessionId,requestId,command,"studio-recommendation-pair-v1");
    }
    public void bindComparisonRegeneration(String actor,String workId,String runId,String sessionId,String requestId,JsonNode command){
        bindRecommendationCommand(actor,workId,runId,sessionId,requestId,command,"studio-comparison-regeneration-v1");
    }
    private void bindRecommendationCommand(String actor,String workId,String runId,String sessionId,String requestId,JsonNode command,String kind){
        if(!properties.isEnabled())throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(actor);entry.session().requirePermission("agent.workflow.artifact.read");
        entry.session().requirePermission("compare.report.create");entry.session().requirePermission("compare.report.read.own");
        store.assertOwner(runId,actor);
        var original=store.originalRequest(runId);
        if(!Objects.equals(actor,original.userId())||!Objects.equals(sessionId,original.sessionId())
                ||!Objects.equals(workId,original.context().get("workId")))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        bindTuple(actor,runId,sessionId,store.hash(store.json(Map.of(
                "kind",kind,"actor",actor,"workId",workId,"runId",runId,"sessionId",sessionId,
                "requestId",requestId,"originalExecutionHash",store.executionHash(original),"command",command))));
    }

    /** 真人明确复盘专用入口，精确原工作、原body和单一现有操作；不得由模型或其它域调用。 */
    public void bindScopedReview(ReviewScopedDelegation.Intent intent){
        if(!properties.isEnabled()||intent==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(intent.actor());entry.requireVerifiedCredentialDigest();
        for(var permission:ReviewScopedDelegation.requiredPermissions(intent.operation()))entry.session().requirePermission(permission);
        var c=entry.session().context();var b=entry.binding();
        if(b==null||!"gateway".equals(b.callerService())||!"POST".equals(b.method())||!b.query().isEmpty()
                ||!intent.path().equals(b.targetPath())||!intent.path().equals(b.originalPath())||!intent.bodyHash().equals(b.bodyHash())
                ||!Objects.equals(c.businessIdentities().get(AuthzContract.COMPANY_IDENTITY),intent.company())
                ||!Objects.equals(c.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY),intent.storeOrg())
                ||!Objects.equals(c.businessIdentities().get("STORE"),intent.storeBusiness()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        store.assertOwner(intent.runId(),intent.actor());var original=store.originalRequest(intent.runId());
        if(!intent.actor().equals(original.userId())||!intent.sessionId().equals(original.sessionId())
                ||!intent.workId().equals(original.context().get("workId")))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        bindTuple(intent.actor(),intent.runId(),intent.sessionId(),intent.executionHash(),java.util.List.of(intent.operation()));
    }

    /** Caller must have checked the actual fixed approval/checkpoint before using this boundary. */
    public void bindApproval(String actor, String runId, String sessionId, Object validatedDecision) {
        if (!properties.isEnabled()) return;
        store.assertOwner(runId, actor);
        if (!Objects.equals(store.originalRequest(runId).sessionId(), sessionId))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        bindTuple(actor, runId, sessionId, store.hash(store.json(Map.of(
                "originalRequest", store.originalRequest(runId), "approvalDecision", validatedDecision))));
    }

    /** Fixed typed workflow admission; no legacy fallback or registration in the generic run store. */
    public void bindSupervisedDraft(String actor, String runId, String sessionId, String requestId,
                                    JsonNode command, String operation) {
        bindSupervisedDraft(actor,runId,sessionId,requestId,command,operation,false);
    }
    /** 只由原控制器在真实纯生成工件查证后附加当前生成用途权；原普通SAVE签发范围不变。 */
    public void bindSupervisedDraft(String actor,String runId,String sessionId,String requestId,JsonNode command,String operation,boolean pureGeneration){
        if (!properties.isEnabled()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        if (!"marketing.draft.write.own".equals(operation) && !"marketing.draft.review.own".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        String commandType = command.path("type").asText();
        boolean adjustsImages = "REFRESH_IMAGES".equals(commandType) || "REPLACE_IMAGES".equals(commandType);
        if (adjustsImages && !"marketing.draft.write.own".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        boolean generated = command.has("generatedDraft");
        if (generated && (!"SAVE".equals(commandType) || !"marketing.draft.write.own".equals(operation))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if(pureGeneration&&!generated)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        // 在专用的新本人确认请求里一并验既有写权，不用旧确认身份，也不改变普通工作流的签发。
        boolean hrReview=com.bkanent.common.authz.HrHandoffStoreContinuation.reserved(runId)
                && "marketing.draft.review.own".equals(operation);
        bindTuple(actor, runId, sessionId, supervisedDraftExecutionHash(actor, runId, sessionId, requestId, command),
                pureGeneration ? java.util.List.of("listing.read", operation, "agent.workflow.read", "agent.workflow.artifact.read",com.bkanent.common.marketing.StudioMarketingGeneration.OPERATION)
                        : generated ? java.util.List.of("listing.read", operation, "agent.workflow.read", "agent.workflow.artifact.read")
                        : adjustsImages ? java.util.List.of(operation) : hrReview
                        ? java.util.List.of("listing.read", operation, "marketing.draft.write.own") : java.util.List.of("listing.read", operation));
    }

    public void bindSupervisedTradeReviewRead(String actor, String runId, String sessionId, String requestId,
                                              JsonNode command) {
        if (!properties.isEnabled()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String type = command.path("type").textValue();
        if (!"READ_TRADE_PENDING_REVIEW".equals(type) && !"READ_TRADE_PENDING_IMAGE_REVIEW".equals(type)
                && !"READ_TRADE_SALE_CONVERSIONS_WITH_PENDING".equals(type))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        // 待读权限与营销工作台相同；此绑定只对应本次精确查询，不复制原审批或原运行。
        bindTuple(actor, runId, sessionId, supervisedDraftExecutionHash(actor, runId, sessionId, requestId, command),
                java.util.List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own"));
    }

    public void bindSupervisedTradeDecision(String actor, String runId, String sessionId, String requestId, JsonNode command) {
        if (!properties.isEnabled()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String type = command.path("type").textValue();
        if (!"DECIDE_TRADE_CONVERSION_REVIEW".equals(type) && !"RETURN_TRADE_CONVERSION_IMAGE_REVIEW".equals(type)
                && !"CONFIRM_TRADE_CONVERSION_IMAGE_REVIEW".equals(type)
                && !"DECIDE_TRADE_CONVERSION_IMAGE_GROUP_REVIEW".equals(type)) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        // 仅显式办理入口签发本次决定，不把待审查询当作批准授权。
        bindTuple(actor, runId, sessionId, supervisedDraftExecutionHash(actor, runId, sessionId, requestId, command),
                java.util.List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own"));
    }

    public String supervisedDraftExecutionHash(String actor, String runId, String sessionId, String requestId,
                                               JsonNode command) {
        return store.hash(store.json(Map.of("kind", "supervised-marketing-draft-command-v1", "actor", actor,
                "runId", runId, "sessionId", sessionId, "requestId", requestId, "command", command)));
    }

    /** An explicit publication command has exactly one signed operation and one department. */
    public void bindSupervisedPublication(String actor, long department, String runId, String sessionId,
                                          String requestId, JsonNode command, String operation) {
        if (!properties.isEnabled()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String type = command.path("type").asText();
        String required = switch (type) {
            case "PREPARE" -> com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_PREPARE;
            case "PUBLISH", "CHECK_LOGIN", "MARK_NOT_PUBLISHED", "MARK_PUBLISHED", "PREPARE_RESEND", "REPUBLISH" ->
                    com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_PUBLISH;
            case "MANAGER_MARK_NOT_PUBLISHED", "MANAGER_MARK_PUBLISHED" ->
                    com.bkanent.agent.client.SupervisedWorkflowTransport.PUBLICATION_MANAGE;
            default -> throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        };
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(actor);
        if (!required.equals(operation) || department <= 0
                || !Objects.equals(department, entry.session().context().departmentId())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        bindTuple(actor, runId, sessionId,
                publicationExecutionHash(store, actor, department, runId, sessionId, requestId, command),
                java.util.List.of(operation));
    }

    public static String publicationExecutionHash(OrchestrationStore store, String actor, long department,
            String runId, String sessionId, String requestId, JsonNode command) {
        return store.hash(store.json(Map.of("kind", "supervised-marketing-publication-command-v1", "actor", actor,
                "department", department, "runId", runId, "sessionId", sessionId, "requestId", requestId,
                "command", command)));
    }

    private void bindTuple(String actor, String runId, String sessionId, String executionHash) {
        bindTuple(actor, runId, sessionId, executionHash, null);
    }

    private void bindTuple(String actor, String runId, String sessionId, String executionHash,
                           java.util.List<String> narrowedOperations) {
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        synchronized (entry) {
            entry.requireActor(actor);
            var original = entry.response().context();
            long now = clock.instant().getEpochSecond();
            long deadline = Math.min(now + AuthzDeadlines.REQUEST_SECONDS,
                    Math.min(original.expiresAtEpochSecond(), original.runHardDeadlineEpochSecond()));
            byte[] nonceBytes = new byte[32]; random.nextBytes(nonceBytes);
            String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
            if (narrowedOperations != null) narrowedOperations.forEach(entry.session()::requirePermission);
            var operations = narrowedOperations == null ? original.allowedOperations() : narrowedOperations;
            var binding = new ExecutionBinding(properties.getCallerService(), actor, runId, sessionId,
                    operations, original.requestHash(), executionHash, original.policyDigest(),
                    UUID.randomUUID().toString(), nonce, now, deadline, AuthzContract.ALGORITHM);
            String tuple = AuthzCanonicalHash.executionBindingTupleHash(entry.response(), binding);
            if (entry.executionTupleHash() != null) {
                if (!entry.executionTupleHash().equals(tuple)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                entry.requireRunAssociation();
                return;
            }
            if (original.runId() != null || original.sessionId() != null)
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            AuthzSignature.verifyResponse(entry.response(), properties.getAudience(), original.requestId(),
                    original.requestHash(), original.nonce(), properties.authorityKeys(), clock.instant());
            String hash = AuthzCanonicalHash.executionBindingRequestHash(entry.response(), binding);
            var proof = AuthzSignature.sign(new CallerProof(properties.getCallerService(), "auth-service",
                    AuthzRpcOperation.BIND_EXECUTION, binding.requestId(), hash, nonce, now, deadline,
                    AuthzContract.ALGORITHM, properties.getKeyId(), null), key);
            var provider = auth.getIfAvailable();
            var consumer = consumers.getIfAvailable();
            if (provider == null || consumer == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            try {
                var response = provider.bindExecution(entry.response(), binding, proof);
                consumer.bind(entry, binding, response);
            } catch (AuthzException failure) { throw failure; }
            catch (RuntimeException failure) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    @Override public String toString() { return "AgentExecutionBindingCoordinator[REDACTED]"; }
}
