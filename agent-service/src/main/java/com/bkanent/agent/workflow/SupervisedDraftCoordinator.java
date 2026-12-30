package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.agent.SessionStreamEvent;
import com.bkanent.common.agent.SessionStreamVisibility;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.bkanent.agent.client.SupervisedWorkflowTransport.DRAFT_REFRESH_IMAGES;
import static com.bkanent.agent.client.SupervisedWorkflowTransport.DRAFT_REPLACE_IMAGES;
import static com.bkanent.agent.client.SupervisedWorkflowTransport.DRAFT_SUBMIT_LICENSED_IMAGES;
import static com.bkanent.agent.client.SupervisedWorkflowTransport.isDraftImageAdjustment;
import static com.bkanent.agent.workflow.SupervisedDraftStore.Call;
import static com.bkanent.agent.workflow.SupervisedDraftStore.Exchange;
import static com.bkanent.agent.workflow.SupervisedDraftStore.Row;
import static com.bkanent.agent.workflow.SupervisedDraftStore.State;

/** Explicit Supervisor business path; no model output or UI parameter can select a remote capability. */
@Service
public final class SupervisedDraftCoordinator {
    static final String MARKETING = "marketing-agent";
    static final String LISTING = "listing-agent";
    static final String SAVE = "marketing.draft.save";
    static final String SUBMIT = "marketing.draft.submit";
    private static final String APPLY_PUBLICATION = "marketing.publication.apply-v2";
    @org.springframework.beans.factory.annotation.Value("${marketing.publication.application-v2.enabled:false}")
    private boolean publicationApplicationV2;
    @org.springframework.beans.factory.annotation.Value("${marketing.publication.application-contract-2.enabled:false}")
    private boolean publicationContract2;
    static final String SUBMIT_IMAGES = "marketing.draft.submit-with-images";
    static final String SNAPSHOT = "listing.snapshot.read";
    static final String WRITE = "marketing.draft.write.own";
    static final String REVIEW = "marketing.draft.review.own";
    static final String READ_LISTING = "listing.read";
    private static final String VERSION = "1.0";
    private static final long LEASE_MS = 60_000;
    private static final int MAX_EXCHANGES = 4;

    private final SupervisedDraftStore store;
    private final OrchestrationStore canonical;
    private final ObjectMapper json;
    private final SupervisedWorkflowTransport transport;
    private final SessionStreamService stream;
    private final Clock clock;
    private HandoffStoreSaveWitnessWorker storeSaveWorker;
    private AgentHrDraftBusinessOrigin hrDraftBusiness;
    private AgentHrBusinessDomain hrBusinessReservation;
    @org.springframework.beans.factory.annotation.Value("${handoff.hr-rehearsal.store-continuation-enabled:false}")
    private boolean hrStoreContinuation;
    @Autowired(required=false)
    void bindHrDraftBusinessOrigin(AgentHrDraftBusinessOrigin source){ hrDraftBusiness=source; }
    @Autowired(required=false)
    void bindHrBusinessReservation(AgentHrBusinessDomain source){ hrBusinessReservation=source; }
    @Autowired(required=false)
    void setStoreSaveWitnessWorker(HandoffStoreSaveWitnessWorker worker) { storeSaveWorker=worker; }

    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();

    @Autowired
    SupervisedDraftCoordinator(SupervisedDraftStore store, OrchestrationStore canonical, ObjectMapper json,
                               SupervisedWorkflowTransport transport, SessionStreamService stream) {
        this(store, canonical, json, transport, stream, Clock.systemUTC());
    }

    SupervisedDraftCoordinator(SupervisedDraftStore store, OrchestrationStore canonical, ObjectMapper json,
                               SupervisedWorkflowTransport transport, SessionStreamService stream, Clock clock) {
        this.store = store;
        this.canonical = canonical;
        this.json = json;
        this.transport = transport;
        this.stream = stream;
        this.clock = clock;
    }

    public JsonNode command(String actor, String runId, String sessionId, String requestId, JsonNode command) {
        id(runId); id(sessionId); id(requestId);
        var entry = identity(actor);
        entry.requireRunAssociation();
        if (!runId.equals(entry.session().context().runId()) || !sessionId.equals(entry.session().context().sessionId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        String type = checkCommand(command);
        var continued=com.bkanent.common.authz.HrHandoffStoreContinuation.parse(runId);
        if(continued!=null){
            if(!hrStoreContinuation||!Set.of("SAVE","SUBMIT","DECIDE","RECOVER").contains(type))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if("SAVE".equals(type)&&(command.has("expectedDraft")||command.has("generatedDraft")||command.has("clearImages")
                    ||!"legacy-local".equals(command.at("/listingRef/sourceSystem").textValue())
                    ||!Long.toString(continued.listing()).equals(command.at("/listingRef/sourceId").textValue())))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if("SUBMIT".equals(type)&&(!command.path("selectedAssets").isArray()||!command.path("selectedAssets").isEmpty()))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        String executionHash = canonical.hash(canonical.json(Map.of("kind", "supervised-marketing-draft-command-v1",
                "actor", actor, "runId", runId, "sessionId", sessionId, "requestId", requestId, "command", command)));
        if (entry.executionBinding() == null || !executionHash.equals(entry.executionBinding().executionHash())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        String hash = canonical.hash(canonical.json(command));
        Admission admission = store.atomic(() -> admit(actor, runId, sessionId, requestId, command, type, hash));
        if (admission.replay() != null) {
            if ("RECOVER".equals(type)) require(actor, READ_LISTING);
            require(actor, admission.operation());
            return receiptView(admission.replay(), admission.row().state());
        }
        try {
            return advance(admission.row(), admission.request(), admission.operation(), admission.token(), admission.storeSave());
        } finally {
            store.release(runId, admission.token());
        }
    }

    /** V3 仅核对本次原命令收据；不续租、不重新下发、不从当前稿替代历史结果。 */
    public record OriginalCommandReceipt(String acceptedStatus, JsonNode view) { }
    public String commandInputHash(JsonNode command) {
        return canonical.hash(canonical.json(command));
    }
    /** 仅问原命令是否实际准入。V3 本地摘要不代表领域已获原请求，未准入重试仍核原选择。 */
    public boolean originalCommandKnown(String actor,String run,String sessionId,String request,String inputHash) {
        id(run);id(sessionId);id(request);require(actor,WRITE);require(actor,READ_LISTING);
        var row=store.find(actor,run,false);if(row==null)return false;
        if(!sessionId.equals(row.session()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var receipt=store.receipt(run,request);if(receipt==null)return false;
        if(!WRITE.equals(receipt.operation())||!inputHash.equals(receipt.hash()))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        require(actor,WRITE);require(actor,READ_LISTING);return true;
    }
    public OriginalCommandReceipt originalCommandReceipt(String actor, String run, String sessionId,
                                                           String request, String inputHash) {
        id(run); id(sessionId); id(request);
        require(actor, WRITE); require(actor, READ_LISTING);
        var row = store.find(actor, run, false);
        if (row == null) return null;
        if (!sessionId.equals(row.session())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var receipt = store.receipt(run, request);
        if (receipt == null) return null;
        if (!WRITE.equals(receipt.operation()) || !receipt.hash().equals(inputHash))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        require(actor, WRITE); require(actor, READ_LISTING);
        if (receipt.result() == null) return null;
        return new OriginalCommandReceipt(receipt.result().path("status").asText(), receiptView(receipt.result(), row.state()));
    }

    public String existingSession(String actor, String runId) {
        id(runId);
        requireAnyDraftPermission(actor);
        Row row = store.find(actor, runId, false);
        return row == null ? null : row.session();
    }

    public String recoveryOperation(String actor, String runId, String sessionId, String requestId) {
        id(runId); id(sessionId); id(requestId);
        requireAnyDraftPermission(actor);
        require(actor, READ_LISTING);
        String operation = store.recoveryOperation(actor, runId, sessionId, requestId);
        if (operation != null) requireRecoveryPermission(actor, operation);
        return operation;
    }

    public TradeConversionOrigin tradeConversionOrigin(String actor, String runId, String sourceRequestId) {
        id(runId);
        if (sourceRequestId != null) id(sourceRequestId);
        require(actor, WRITE);
        require(actor, READ_LISTING);
        Row row = store.find(actor, runId, false);
        if (row == null) return null;
        // 历史只认同一本人工作已落账的命令回执，不接客户端抄来的稿号、修订和摘要。
        var receipt = sourceRequestId == null ? null : store.receipt(runId, sourceRequestId);
        JsonNode draft = sourceRequestId == null ? row.state().draft()
                : receipt == null || receipt.result() == null ? null : receipt.result().path("draft");
        if (draft == null || !draft.isObject()) return null;
        var ref = draft.path("ref");
        String content = ref.path("contentId").asText("");
        String hash = ref.path("contentHash").asText("");
        var revision = ref.path("revision");
        if (!content.matches("mwd-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || !hash.matches("[a-f0-9]{64}") || !revision.isIntegralNumber() || !revision.canConvertToLong()
                || revision.longValue() < 1) throw new IllegalStateException("DRAFT_STATE_INVALID");
        require(actor, WRITE);
        require(actor, READ_LISTING);
        return new TradeConversionOrigin(row.session(), content, revision.longValue(), hash);
    }

    public TradeConversionOrigin tradeShowcaseOrigin(String actor, String runId, String sourceRequestId) {
        if (sourceRequestId == null) return null;
        var origin = tradeConversionOrigin(actor, runId, sourceRequestId);
        if (origin == null) return null;
        var receipt = store.receipt(runId, sourceRequestId);
        if (receipt == null || receipt.result() == null) return null;
        var result = receipt.result();
        // 只认原审核因房源不可选留下的失败回执；故障、退回、保存失败和成功都不是本动作的来源。
        return REVIEW.equals(receipt.operation()) && "FAILED".equals(result.path("status").asText())
                && "DRAFT_LISTING_UNAVAILABLE".equals(result.at("/failure/code").asText())
                ? origin : null;
    }

    public record TradeConversionOrigin(String sessionId, String contentId, long revision, String contentHash) { }

    public JsonNode get(String actor, String runId) {
        id(runId);
        requireAnyDraftPermission(actor);
        Row row = store.withRecovery(actor, runId, clock.millis());
        requireAnyDraftPermission(actor);
        if (row == null) return null;
        ObjectNode view = runView(row, row.state());
        var session = identity(actor).session();
        if (row.activeRequest() != null && Set.of("PROCESSING", "RECOVERY_REQUIRED").contains(row.state().status())
                && (WRITE.equals(row.recoveryOperation()) || REVIEW.equals(row.recoveryOperation()))
                && session.context().allowedOperations().containsAll(List.of(READ_LISTING, row.recoveryOperation()))) {
            session.requirePermission(READ_LISTING);
            session.requirePermission(row.recoveryOperation());
            view.put("recoveryRequestId", row.activeRequest());
        }
        return view;
    }

    public List<JsonNode> recent(String actor, int page, int pageSize) {
        requireAnyDraftPermission(actor);
        if (page < 1 || pageSize < 1 || pageSize > 50) throw new IllegalArgumentException("INVALID_DRAFT_PAGE");
        long now = clock.millis();
        var rows = store.recent(actor, pageSize + 1, (long) (page - 1) * pageSize);
        requireAnyDraftPermission(actor);
        return rows.stream().<JsonNode>map(row -> {
            State state = row.state();
            var summary = json.createObjectNode().put("runId", row.run())
                    .put("status", displayStatus(state, now))
                    .put("updatedAt", Instant.ofEpochMilli(row.updatedMs()).toString());
            if (state.draft() != null) {
                summary.put("title", state.draft().path("title").textValue());
                summary.set("revision", state.draft().at("/ref/revision"));
            }
            return summary;
        }).toList();
    }

    /** Read-only index of unresolved original commands whose execution lease is no longer active. */
    public List<JsonNode> recoverable(String actor, int page, int pageSize) {
        require(actor, READ_LISTING);
        requireAnyDraftPermission(actor);
        if (page < 1 || pageSize < 1 || pageSize > 50) throw new IllegalArgumentException("INVALID_DRAFT_PAGE");
        var allowed = identity(actor).session().context().allowedOperations();
        boolean write = allowed.contains(WRITE), review = allowed.contains(REVIEW);
        if (write) require(actor, WRITE);
        if (review) require(actor, REVIEW);
        var rows = store.recoverable(actor, clock.millis(), write, review, pageSize + 1, (long) (page - 1) * pageSize);
        require(actor, READ_LISTING);
        if (write) require(actor, WRITE);
        if (review) require(actor, REVIEW);
        return rows.stream().<JsonNode>map(row -> json.createObjectNode().put("runId", row.run())
                .put("status", "RECOVERY_REQUIRED").put("updatedAt", Instant.ofEpochMilli(row.updatedMs()).toString())).toList();
    }

    public JsonNode approval(String actor, String approvalId) {
        id(approvalId);
        require(actor, REVIEW);
        Row row = store.byApproval(actor, approvalId, clock.millis());
        return row == null ? null : approvalView(row, true);
    }

    public List<JsonNode> pending(String actor, int page, int pageSize) {
        require(actor, REVIEW);
        if (page < 1 || pageSize < 1 || pageSize > 50) throw new IllegalArgumentException("INVALID_DRAFT_PAGE");
        return store.pending(actor, clock.millis(), pageSize, (long) (page - 1) * pageSize).stream()
                .map(row -> approvalView(row, false)).toList();
    }

    private Admission admit(String actor, String run, String session, String request, JsonNode input, String type, String hash) {
        boolean recover = "RECOVER".equals(type);
        require(actor, recover ? READ_LISTING : "DECIDE".equals(type) ? REVIEW : WRITE);
        long now = clock.millis();
        boolean firstSave = "SAVE".equals(type) && !input.has("expectedDraft");
        if(hrBusinessReservation!=null)hrBusinessReservation.lockStoreDraftActor(actor);
        if (firstSave) store.register(run, actor, session, now);
        Row row = store.find(actor, run, true);
        if (row == null || !session.equals(row.session())) throw conflict("DRAFT_WORKFLOW_NOT_FOUND");
        State state = row.state();
        String active = row.activeRequest();
        var receipt = store.receipt(run, request);
        if (recover && (receipt == null || (receipt.result() == null && !request.equals(active)))) {
            throw conflict("DRAFT_NOT_IN_FLIGHT");
        }
        String operation = "DECIDE".equals(type) ? REVIEW : WRITE;
        if(hrBusinessReservation!=null&&(receipt==null||receipt.result()==null)) hrBusinessReservation.requireUnreserved(run,false);
        if (receipt != null) {
            operation = receipt.operation();
            if (recover) requireRecoveryPermission(actor, operation);
            else {
                require(actor, operation);
                if (!receipt.hash().equals(hash)) throw conflict("DRAFT_REQUEST_CONFLICT");
            }
            if (receipt.result() != null) return new Admission(row, request, operation, null, receipt.result(), null);
            if (!request.equals(active) || state.call() == null) throw conflict("DRAFT_STATE_INVALID");
        } else {
            if (active != null) throw conflict("DRAFT_COMMAND_BUSY");
            state = begin(row, request, input, type, firstSave);
            store.insertReceipt(run, request, hash, operation);
            recordNewCommandOrigin(row, request, operation, now);
            if(hrDraftBusiness!=null&&firstSave&&!input.has("generatedDraft")
                    &&!com.bkanent.common.authz.HrHandoffStoreContinuation.reserved(run))
                hrDraftBusiness.admit(row,request,state,hash,identity(actor));
        }
        boolean refresh = isDraftImageAdjustment(state.root().path("action").textValue());
        if (!(refresh ? transport.marketingConfigured() : transport.configured())) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        String token = UUID.randomUUID().toString();
        store.claim(row, request, state, token, now + LEASE_MS, now);
        // 原请求已存在、恢复或读回绝不从当前组织补造；只捕获陌生命令的已签 STORE 执行上下文。
        var original=receipt==null && "SAVE".equals(type) && !input.has("generatedDraft")
                && !com.bkanent.common.authz.HrHandoffStoreContinuation.reserved(run) ? captureStoreSave(actor) : null;
        return new Admission(new Row(run, actor, session, state, request), request, operation, token, null, original);
    }

    private AuthzResponse captureStoreSave(String actor) {
        if (storeSaveWorker==null) return null;
        try {
            var session=identity(actor).session();
            var context=session.context();
            if (context.companyId()==null || context.orgStoreId()==null || context.departmentId()!=null) return null;
            return new AuthzResponse(session.snapshot(),context,session.freshness());
        } catch (RuntimeException unavailable) { return null; }
    }

    private void recordNewCommandOrigin(Row row, String request, String operation, long now) {
        var verified = identity(row.actor()).session();
        verified.requirePermission(operation);
        var bound = verified.context();
        var company = bound.companyId();
        var department = bound.departmentId();
        // 组织信息只采信验签且绑定确切执行的上下文。任一项未提供有效标识即留空，不从经办人现属组织猜补。
        if (company == null || company < 1 || department == null || department < 1) return;
        if (!row.run().equals(bound.runId()) || !row.session().equals(bound.sessionId())) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        store.insertCommandOrigin(row, request, company, department,
                bound.permissionRevision(), bound.credentialEpoch(), now);
    }

    private State begin(Row row, String requestId, JsonNode input, String type, boolean firstSave) {
        State old = row.state();
        if ("DECIDE".equals(type)) {
            JsonNode wait = old.waitResult();
            if (!"WAITING_HUMAN".equals(old.status()) || wait == null || old.expiresMs() == null
                    || old.expiresMs() <= clock.millis() || !input.path("approvalId").asText().equals(old.approval())) {
                throw conflict("DRAFT_APPROVAL_NOT_CURRENT");
            }
            if (!input.get("subject").equals(wait.path("payload").path("subject"))) {
                throw conflict("DRAFT_REVISION_CHANGED");
            }
            verifyFingerprint(old);
            String action = old.root().path("action").textValue();
            var resume = envelope(row.run(), MARKETING, action, "RESUME_HUMAN");
            resume.put("inReplyTo", wait.path("messageId").textValue());
            var payload = resume.putObject("payload")
                    .put("agentTaskId", old.root().path("messageId").textValue())
                    .put("challengeId", wait.path("payload").path("challengeId").textValue())
                    .put("approvalId", old.approval()).put("decisionId", resume.path("messageId").textValue())
                    .put("humanAction", wait.path("payload").path("humanAction").textValue())
                    .put("decision", input.path("decision").asText());
            payload.set("subject", input.get("subject"));
            payload.set("answers", input.get("answers"));
            contracts.validateResume(MARKETING, action, VERSION, wait, resume);
            var decision = payload.deepCopy();
            if ("marketing.resolve-draft-price".equals(payload.path("humanAction").asText())) {
                decision.put("originalApprovalId", old.originalApproval());
                // Local checkpoint metadata, not a field of the signed RESUME_HUMAN payload.
                decision.set("noticedSnapshot", wait.at("/payload/view/currentListingSnapshot"));
                decision.put("priceNoticeHash", MarketingReturnLineage.requestHash(wait));
            } else {
                decision.put("originalApprovalId", old.approval());
            }
            return running(old.draft(), old.root(), old.fingerprint(), new Call(resume, null, decision));
        }
        boolean submit = "SUBMIT".equals(type) || "SUBMIT_WITH_IMAGES".equals(type) || "SUBMIT_WITH_LICENSED_IMAGES".equals(type);
        boolean refresh = "REFRESH_IMAGES".equals(type) || "REPLACE_IMAGES".equals(type);
        if (input.path("reopenForReview").asBoolean() && !"APPROVED".equals(old.status())) {
            throw conflict("DRAFT_NOT_EDITABLE");
        }
        boolean application = "APPLY_PUBLICATION".equals(type);
        if (application && (!publicationApplicationV2 || !"APPROVED".equals(old.status()))) {
            throw conflict("DRAFT_NOT_EDITABLE");
        }
        if ((!refresh && !application && "APPROVED".equals(old.status())) || (submit && "WAITING_HUMAN".equals(old.status())
                && old.expiresMs() != null && old.expiresMs() > clock.millis())) {
            throw conflict("DRAFT_NOT_EDITABLE");
        }
        if (firstSave != (old.draft() == null) || (!firstSave && !input.path("SAVE".equals(type) ? "expectedDraft" : "draft")
                .equals(old.draft().path("ref")))) {
            throw conflict("DRAFT_REVISION_CHANGED");
        }
        String action = switch (type) {
            case "SAVE" -> SAVE;
            case "SUBMIT_WITH_IMAGES" -> SUBMIT_IMAGES;
            case "SUBMIT_WITH_LICENSED_IMAGES" -> DRAFT_SUBMIT_LICENSED_IMAGES;
            case "REFRESH_IMAGES" -> DRAFT_REFRESH_IMAGES;
            case "REPLACE_IMAGES" -> DRAFT_REPLACE_IMAGES;
            case "APPLY_PUBLICATION" -> APPLY_PUBLICATION;
            default -> SUBMIT;
        };
        var dispatch = envelope(row.run(), MARKETING, action, "REQUEST").put("idempotencyKey", requestId);
        var payload = ((ObjectNode) input).deepCopy();
        // 确切产物输入用于本地签名与幂等，领域仍走原 SAVE 契约并重新从房源取事实。
        payload.remove(java.util.List.of("type", "generatedDraft"));
        String version = application && publicationContract2 ? WorkflowContractRegistry.PUBLICATION_CONTRACT_VERSION : VERSION;
        if (application) {
            payload.put("requestId", requestId);
            if (!VERSION.equals(version)) {
                // 只对新明确申请选 2.0，已持久化的原请求和重放从不在这里重新选版。
                dispatch.put("contractVersion", version);
                payload.set("reviewedDraft", payload.remove("draft"));
            }
        }
        dispatch.set("payload", payload);
        contracts.validateRequest(MARKETING, action, version, dispatch);
        return running(old.draft(), dispatch, contracts.fingerprint(MARKETING, action, version),
                new Call(dispatch, null, null, refresh ? old : null));
    }

    private JsonNode advance(Row row, String request, String operation, String token, AuthzResponse storeSave) {
        State state = row.state();
        for (int exchange = 0; exchange < MAX_EXCHANGES; exchange++) {
            verifyFingerprint(state);
            Call call = state.call();
            JsonNode outbound = call.request();
            String target = outbound.path("targetAgent").asText();
            String action = outbound.path("action").asText();
            boolean child = LISTING.equals(target);
            String exactOperation = child ? READ_LISTING : operation;
            require(row.actor(), exactOperation);
            JsonNode response;
            String sdkTaskId = UUID.randomUUID().toString();
            try {
                response = transport.exchange(target, exactOperation, sdkTaskId, row.session(), outbound);
                contracts.validateResponse(target, action, WorkflowContractRegistry.supervisedVersion(target, action, outbound), outbound, response);
            } catch (IllegalArgumentException | SupervisedWorkflowTransport.ProtocolException invalid) {
                return uncertain(row, request, token, state, "DRAFT_RESULT_INVALID");
            } catch (SupervisedWorkflowTransport.TransportException unknown) {
                // The exact business message remains persisted. Only receipt-backed Marketing
                // actions and read-only Listing can be resumed with a fresh physical task and proof.
                return uncertain(row, request, token, state, "DRAFT_TRANSPORT_UNKNOWN");
            }
            require(row.actor(), exactOperation);
            Exchange accepted = new Exchange(sdkTaskId, outbound, response);
            JsonNode payload = response.path("payload");
            String status = response.path("status").asText();
            if (isDraftImageAdjustment(action)) {
                return refreshOutcome(row, request, token, state, accepted, payload, status);
            }
            if (child) {
                JsonNode wait = call.pendingDomain();
                if (!Set.of("SUCCEEDED", "FAILED").contains(status) || !matchingListing(outbound, payload, status)) {
                    return uncertain(row, request, token, state, "DRAFT_RESULT_INVALID");
                }
                String parentAction = state.root().path("action").asText();
                String parentVersion = WorkflowContractRegistry.supervisedVersion(MARKETING, parentAction, state.root());
                var resume = envelope(row.run(), MARKETING, parentAction, "RESUME_DOMAIN")
                        .put("contractVersion", parentVersion).put("inReplyTo", wait.path("messageId").textValue());
                var resumePayload = resume.putObject("payload").put("agentTaskId", state.root().path("messageId").textValue())
                        .put("dependencyId", wait.path("payload").path("dependencyId").textValue());
                resumePayload.putObject("outcome").put("status", status)
                        .put("messageId", response.path("messageId").textValue()).set("payload", payload);
                contracts.validateResume(MARKETING, parentAction, parentVersion, wait, resume);
                state = running(state.draft(), state.root(), state.fingerprint(), new Call(resume, null, call.humanDecision()));
                saveStep(row, request, token, state, accepted);
                continue;
            }
            if ("WAITING_DOMAIN".equals(status)) {
                if ("RESUME_DOMAIN".equals(outbound.path("kind").asText()) || !validDependency(state, payload)) {
                    return uncertain(row, request, token, state, "DRAFT_DEPENDENCY_INVALID");
                }
                var listing = envelope(row.run(), LISTING, SNAPSHOT, "REQUEST")
                        .put("idempotencyKey", payload.path("dependencyId").asText())
                        .put("causationId", response.path("messageId").textValue());
                listing.set("payload", payload.path("request"));
                contracts.validateRequest(LISTING, SNAPSHOT, VERSION, listing);
                state = running(state.draft(), state.root(), state.fingerprint(), new Call(listing, response, call.humanDecision()));
                saveStep(row, request, token, state, accepted);
                continue;
            }
            if (APPLY_PUBLICATION.equals(state.root().path("action").asText()) && "SUCCEEDED".equals(status)) {
                return finishPublication(row, request, token, state, payload, accepted);
            }
            State result = outcome(state, response);
            if (result.failure() != null && "DRAFT_RESULT_INVALID".equals(result.failure().path("code").asText())
                    && !"FAILED".equals(status)) return uncertain(row, request, token, state, "DRAFT_RESULT_INVALID");
            var completed=finish(row, request, token, result, accepted);
            // finish() 已提交真实成功回执；可选核实在正常响应之外，绝不成为业务成功条件。
            if (storeSave!=null) storeSaveWorker.afterCommit(row.run(),request,state.root(),accepted,completed,storeSave);
            return completed;
        }
        return uncertain(row, request, token, state, "DRAFT_DEPENDENCY_LIMIT");
    }

    private JsonNode finishPublication(Row row,String request,String token,State running,JsonNode result,Exchange exchange) {
        var original=running.draft();
        var application=running.root().path("payload");
        var state=result.path("state").textValue();
        if ("ACCEPTED".equals(state) && original.path("ref").equals(result.at("/accepted/draft"))
                && application.path("channel").equals(result.at("/accepted/channel"))
                && application.path("targetRef").equals(result.at("/accepted/targetRef"))
                && row.actor().equals(result.at("/accepted/applicantUserId").textValue())) {
            return finish(row,request,token,new State("APPROVED",original,null,null,null,null,null,null,null,null),exchange,result);
        }
        var working=result.path("workingDraft");
        // 回草稿只产生可编辑的新版本，不得静默删素材、修改正文或覆盖此前审核。
        if ("RETURNED_TO_DRAFT".equals(state) && nextRevision(original.path("ref"),working.path("ref"))
                && matchesCopy(original,working) && original.path("assetRefs").equals(working.path("assetRefs"))
                && original.path("listingSnapshot").equals(working.path("listingSnapshot"))) {
            return finish(row,request,token,new State("SAVED",working,null,null,null,null,null,null,null,null),exchange,result);
        }
        return uncertain(row, request, token, running, "DRAFT_RESULT_INVALID");
    }

    private boolean validDependency(State state, JsonNode payload) {
        boolean save = SAVE.equals(state.root().path("action").asText());
        JsonNode expected = save ? state.root().path("payload").path("listingRef")
                : state.draft().path("listingSnapshot").path("listingRef");
        var requested = payload.path("request");
        return LISTING.equals(payload.path("targetAgent").asText()) && SNAPSHOT.equals(payload.path("action").asText())
                && VERSION.equals(payload.path("contractVersion").asText())
                && expected.equals(requested.path("listingRef")) && (save ? "MARKETING_DRAFT_CREATE" : "MARKETING_DRAFT_CONFIRM")
                .equals(requested.path("purpose").asText());
    }

    private boolean matchingListing(JsonNode request, JsonNode payload, String status) {
        return !"SUCCEEDED".equals(status) || !"AVAILABLE".equals(payload.path("status").asText())
                || request.at("/payload/listingRef/sourceId").equals(payload.at("/snapshot/listingId"));
    }

    private static JsonNode availableListing(State state) {
        // This exact RESUME_DOMAIN message (including the accepted Listing outcome) is stored before dispatch.
        JsonNode resume = state.call().request();
        JsonNode outcome = resume.at("/payload/outcome");
        return "RESUME_DOMAIN".equals(resume.path("kind").textValue())
                && "SUCCEEDED".equals(outcome.path("status").textValue())
                && "AVAILABLE".equals(outcome.at("/payload/status").textValue())
                ? outcome.at("/payload/snapshot") : null;
    }

    private static boolean matchesListingSnapshot(JsonNode listing, JsonNode ref, JsonNode projection) {
        return matchesListingFacts(listing, ref, projection)
                && listing.path("observedAt").equals(projection.path("observedAt"));
    }

    private static boolean matchesListingFacts(JsonNode listing, JsonNode ref, JsonNode projection) {
        return listing != null && ref.isObject() && ref.equals(projection.path("listingRef"))
                && ref.path("sourceId").equals(listing.path("listingId"))
                && listing.path("listingVersion").equals(projection.path("sourceRevision"))
                && listing.path("contentHash").equals(projection.path("contentHash"))
                && listing.path("listingStatus").equals(projection.path("status"))
                && "CNY".equals(projection.at("/askingPrice/currency").textValue())
                && sameAmount(listing.path("askingPriceYuan"), projection.at("/askingPrice/amount"));
    }

    private static boolean sameAmount(JsonNode first, JsonNode second) {
        if (!first.isTextual() || !second.isTextual()) return false;
        try {
            return new BigDecimal(first.textValue()).compareTo(new BigDecimal(second.textValue())) == 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private JsonNode refreshOutcome(Row row, String request, String token, State state, Exchange exchange,
                                    JsonNode payload, String status) {
        State original = state.call().refreshBase();
        if (original == null) return uncertain(row, request, token, state, "DRAFT_RESULT_INVALID");
        JsonNode replacement = state.root().at("/payload/replacementAssets");
        boolean reopen = state.root().at("/payload/reopenForReview").asBoolean();
        require(row.actor(), WRITE);
        if ("FAILED".equals(status) || ("SUCCEEDED".equals(status) && !reopen && original.draft().equals(payload)
                && (replacement.isMissingNode() || replacement.equals(payload.path("assetRefs"))))) {
            // An unchanged revision still has exactly its original review state; neither a no-op nor
            // a domain refusal may emit a new approval or consume the original pending review.
            JsonNode result = runView(row, "FAILED".equals(status)
                    ? failed(original.draft(), payload.path("code").asText()) : original);
            store.finish(row.run(), request, token, original, result, exchange, clock.millis());
            return result;
        }
        if (!"SUCCEEDED".equals(status) || !validRefreshedDraft(original.draft(), payload, replacement, reopen)) {
            return uncertain(row, request, token, state, "DRAFT_RESULT_INVALID");
        }
        return finish(row, request, token, new State("SAVED", payload, null, null, null, null, null, null, null, null), exchange);
    }

    private static boolean validRefreshedDraft(JsonNode original, JsonNode refreshed, JsonNode replacement, boolean reopen) {
        JsonNode oldRef = original.path("ref");
        JsonNode newRef = refreshed.path("ref");
        JsonNode oldRevision = oldRef.path("revision");
        JsonNode newRevision = newRef.path("revision");
        return oldRevision.isIntegralNumber() && oldRevision.canConvertToLong()
                && newRevision.isIntegralNumber() && newRevision.canConvertToLong()
                && oldRevision.longValue() < Long.MAX_VALUE && nextRevision(oldRef, newRef)
                && !oldRef.path("contentHash").equals(newRef.path("contentHash"))
                && matchesCopy(original, refreshed) && original.path("listingSnapshot").equals(refreshed.path("listingSnapshot"))
                && (reopen ? !original.path("assetRefs").isEmpty() && original.path("assetRefs").equals(refreshed.path("assetRefs"))
                        : replacement.isMissingNode() ? imageVersionsAdvanced(original.path("assetRefs"), refreshed.path("assetRefs"))
                        : replacement.equals(refreshed.path("assetRefs")));
    }

    private static boolean imageVersionsAdvanced(JsonNode previous, JsonNode current) {
        if (current.isEmpty() || current.size() > 9 || (!previous.isEmpty() && previous.size() != current.size())) return false;
        // Before first review the selections may exist only in Marketing; when present in our draft,
        // a refresh can only advance those same UUIDs in place, not add/remove/reorder images.
        boolean advanced = previous.isEmpty();
        Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < current.size(); i++) {
            JsonNode image = current.get(i);
            String id = image.path("assetId").textValue();
            JsonNode version = image.path("version");
            if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}") || !seen.add(id)
                    || !version.isIntegralNumber() || !version.canConvertToLong()) return false;
            if (!previous.isEmpty()) {
                JsonNode old = previous.get(i);
                long oldVersion = old.path("version").asLong();
                if (!id.equals(old.path("assetId").textValue()) || version.longValue() < oldVersion
                        || (version.longValue() == oldVersion && !image.equals(old))) return false;
                advanced |= version.longValue() > oldVersion;
            }
        }
        return advanced;
    }

    private State outcome(State state, JsonNode response) {
        String status = response.path("status").asText();
        JsonNode payload = response.path("payload");
        return switch (status) {
            case "SUCCEEDED" -> {
                boolean save = SAVE.equals(state.root().path("action").asText());
                JsonNode draft = save ? payload : payload.path("draft");
                var decision = state.call().humanDecision();
                JsonNode listing = availableListing(state);
                boolean valid = save ? validSavedDraft(state, draft, listing)
                        : draft.equals(state.draft()) && validApproval(listing, decision, payload, draft);
                if (!valid) {
                    yield failed(state.draft(), "DRAFT_RESULT_INVALID");
                }
                yield new State(save ? "SAVED" : "APPROVED", draft, null, null, null, null, null, null, null, null);
            }
            case "FAILED" -> domainFailure(state, payload.path("code").asText());
            case "WAITING_HUMAN" -> waiting(state, response);
            default -> failed(state.draft(), "DRAFT_RESULT_INVALID");
        };
    }

    private static boolean validSavedDraft(State state, JsonNode draft, JsonNode listing) {
        JsonNode input = state.root().path("payload");
        return matchesCopy(input, draft) && draft.path("assetRefs").isEmpty()
                && (state.draft() == null || nextRevision(state.draft().path("ref"), draft.path("ref")))
                && matchesListingSnapshot(listing, input.path("listingRef"), draft.path("listingSnapshot"));
    }

    private static boolean validApproval(JsonNode listing, JsonNode decision, JsonNode payload, JsonNode draft) {
        if (listing == null || decision == null || !decision.path("originalApprovalId").equals(payload.path("approvalId"))) {
            return false;
        }
        // ApprovedDraft exposes the frozen draft, not the observation made during approval.
        JsonNode original = draft.path("listingSnapshot");
        JsonNode ref = original.path("listingRef");
        return switch (decision.path("decision").asText()) {
            case "APPROVE" -> matchesListingFacts(listing, ref, original);
            case "KEEP_DRAFT_PRICE" -> matchesListingFacts(listing, ref, decision.path("noticedSnapshot"));
            default -> false;
        };
    }

    private State waiting(State state, JsonNode response) {
        JsonNode payload = response.path("payload");
        JsonNode view = payload.path("view");
        String action = payload.path("humanAction").asText();
        String rootAction = state.root().path("action").asText();
        if (!Set.of(SUBMIT, SUBMIT_IMAGES, DRAFT_SUBMIT_LICENSED_IMAGES).contains(rootAction)
                || state.draft() == null || !payload.hasNonNull("expiresAt")) {
            return failed(state.draft(), "DRAFT_RESULT_INVALID");
        }
        if (DRAFT_SUBMIT_LICENSED_IMAGES.equals(rootAction)
                && !state.root().at("/payload/publicationTarget").equals(view.path("publicationTarget"))) {
            return failed(state.draft(), "DRAFT_RESULT_INVALID");
        }
        boolean reviewDraft = "marketing.review-draft".equals(action);
        JsonNode draft = reviewDraft ? view.path("draft") : state.draft();
        JsonNode subject = payload.path("subject");
        var ref = draft.path("ref");
        var decision = state.call().humanDecision();
        JsonNode listing = availableListing(state);
        JsonNode oldSnapshot = state.draft().path("listingSnapshot");
        if (!"marketing-draft".equals(subject.path("resourceType").asText())
                || !ref.path("contentId").equals(subject.path("resourceId"))
                || !ref.path("revision").asText().equals(subject.path("revision").textValue())) {
            return failed(state.draft(), "DRAFT_RESULT_INVALID");
        }
        if (reviewDraft ? !validReviewDraft(state, draft, decision, listing)
                : !validPriceReview(view, ref, oldSnapshot, listing)) {
            return failed(state.draft(), "DRAFT_RESULT_INVALID");
        }
        long expires = Instant.parse(payload.path("expiresAt").asText()).toEpochMilli();
        // The returned revision may already be durable in Marketing even though its review expired.
        if (expires <= clock.millis()) return failed(draft, "DRAFT_APPROVAL_EXPIRED");
        String originalApproval = "marketing.resolve-draft-price".equals(action) && decision != null
                ? decision.path("originalApprovalId").textValue() : null;
        return new State("WAITING_HUMAN", draft, null, null, state.root(), state.fingerprint(), response,
                UUID.randomUUID().toString(), expires, originalApproval);
    }

    private static boolean validPriceReview(JsonNode view, JsonNode ref, JsonNode oldSnapshot, JsonNode listing) {
        JsonNode current = view.path("currentListingSnapshot");
        JsonNode draftAmount = view.at("/draftPrice/amount");
        return ref.equals(view.path("draft"))
                && matchesListingSnapshot(listing, oldSnapshot.path("listingRef"), current)
                && sameAmount(oldSnapshot.at("/askingPrice/amount"), draftAmount)
                && !sameAmount(draftAmount, current.at("/askingPrice/amount"));
    }

    private static boolean validReviewDraft(State state, JsonNode draft, JsonNode decision, JsonNode listing) {
        JsonNode existing = state.draft();
        JsonNode listingRef = existing.at("/listingSnapshot/listingRef");
        String action = state.root().path("action").asText();
        if (SUBMIT_IMAGES.equals(action) || DRAFT_SUBMIT_LICENSED_IMAGES.equals(action)) {
            return decision == null && nextRevision(existing.path("ref"), draft.path("ref"))
                    && matchesCopy(existing, draft) && existing.path("listingSnapshot").equals(draft.path("listingSnapshot"))
                    && state.root().at("/payload/selectedAssets").equals(draft.path("assetRefs"));
        }
        if (existing.equals(draft)) {
            // Initial submit, or the recheck found that the price returned to the saved price.
            return decision == null || matchesListingFacts(listing, listingRef, existing.path("listingSnapshot"));
        }
        return decision != null && "UPDATE_DRAFT_PRICE".equals(decision.path("decision").asText())
                && draft.path("assetRefs").isEmpty() && nextRevision(existing.path("ref"), draft.path("ref"))
                && matchesCopy(decision.path("answers"), draft)
                && matchesListingFacts(listing, listingRef, decision.path("noticedSnapshot"))
                && matchesListingSnapshot(listing, listingRef, draft.path("listingSnapshot"));
    }

    private static boolean matchesCopy(JsonNode input, JsonNode draft) {
        // Listing facts.title is not part of Marketing's snapshot or the user's draft copy.
        return input.path("title").equals(draft.path("title")) && input.path("body").equals(draft.path("body"));
    }

    private static boolean nextRevision(JsonNode previous, JsonNode next) {
        return previous.path("contentId").equals(next.path("contentId"))
                && next.path("revision").asLong() == previous.path("revision").asLong() + 1;
    }

    private void saveStep(Row row, String request, String token, State state, Exchange exchange) {
        long now = clock.millis();
        store.step(row.run(), request, token, state, exchange, now + LEASE_MS, now);
    }

    private JsonNode uncertain(Row row, String request, String token, State state, String code) {
        State pending = new State("RECOVERY_REQUIRED", state.draft(), json.createObjectNode().put("code", code),
                state.call(), state.root(), state.fingerprint(), null, null, null, null);
        saveStep(row, request, token, pending, null);
        return runView(row, pending);
    }

    private JsonNode finish(Row row, String request, String token, State state, Exchange exchange) {
        return finish(row,request,token,state,exchange,null);
    }

    private JsonNode finish(Row row, String request, String token, State state, Exchange exchange,JsonNode application) {
        requireAnyDraftPermission(row.actor());
        if (state.failure() instanceof ObjectNode failure && failure.path("showcaseCommand").isObject()) {
            var choice = (ObjectNode) failure.path("showcaseCommand");
            choice.put("path", "/agent/supervisor/marketing-draft-runs/" + row.run() + "/trade-conversions/showcase")
                    .put("sourceRequestId", request);
        }
        JsonNode result = runView(row, state);
        if (application != null) ((ObjectNode) result).set("publicationApplication",application);
        store.finish(row.run(), request, token, state, result, exchange, clock.millis());
        boolean waiting = "WAITING_HUMAN".equals(state.status());
        try {
            stream.publish(new SessionStreamEvent(row.session(), row.run(), "supervisor", switch (state.status()) {
                case "WAITING_HUMAN" -> "supervisor.draft.waiting_human";
                case "APPROVED" -> "supervisor.draft.approved";
                case "SAVED" -> "supervisor.draft.saved";
                default -> "supervisor.draft.failed";
            }, null, waiting ? Map.of("status", state.status(), "approvalId", state.approval()) : Map.of("status", state.status()),
                    null, clock.millis(), null, null, null, null, null, state.status(), !waiting, SessionStreamVisibility.USER));
        } catch (RuntimeException deliveryFailure) {
            // Durable state remains the recovery path if the live notifier is unavailable.
        }
        return result;
    }

    private void verifyFingerprint(State state) {
        if (state.root() == null) throw conflict("CAPABILITY_VERSION_CHANGED");
        String action = state.root().path("action").asText();
        String version = WorkflowContractRegistry.supervisedVersion(MARKETING, action, state.root());
        if (!version.equals(state.root().path("contractVersion").textValue())
                || (!VERSION.equals(version) && !publicationContract2)
                || !contracts.fingerprint(MARKETING, action, version).equals(state.fingerprint())) {
            throw conflict("CAPABILITY_VERSION_CHANGED");
        }
    }

    private JsonNode receiptView(JsonNode receipt, State current) {
        if (!receipt.hasNonNull("approvalId")) return receipt;
        String approval = receipt.path("approvalId").textValue();
        boolean sameApproval = "WAITING_HUMAN".equals(current.status()) && approval != null
                && approval.equals(current.approval()) && current.expiresMs() != null;
        if (sameApproval && current.expiresMs() > clock.millis()) return receipt;
        // Keep the original result and revision; current state is only an actionability check.
        ObjectNode view = receipt.deepCopy();
        view.remove("approvalId");
        if (sameApproval) return view.put("status", "APPROVAL_EXPIRED");
        view.putObject("failure").put("code", "DRAFT_APPROVAL_NOT_CURRENT");
        return view.put("status", "FAILED");
    }

    private ObjectNode runView(Row row, State state) {
        String status = displayStatus(state, clock.millis());
        ObjectNode result = json.createObjectNode().put("runId", row.run()).put("sessionId", row.session()).put("status", status);
        if (state.draft() != null) result.set("draft", state.draft());
        if (state.failure() != null) result.set("failure", state.failure());
        if (state.approval() != null && state.expiresMs() != null && !"APPROVAL_EXPIRED".equals(status)) {
            result.put("approvalId", state.approval());
        }
        return result;
    }

    private static String displayStatus(State state, long now) {
        return state.approval() != null && state.expiresMs() != null && state.expiresMs() <= now
                ? "APPROVAL_EXPIRED" : state.status();
    }

    private JsonNode approvalView(Row row, boolean detail) {
        State state = row.state();
        JsonNode wait = state.waitResult().path("payload");
        ObjectNode result = json.createObjectNode().put("runId", row.run()).put("sessionId", row.session())
                .put("approvalId", state.approval()).put("humanAction", wait.path("humanAction").textValue())
                .put("expiresAt", wait.path("expiresAt").textValue());
        if (detail) {
            result.set("subject", wait.path("subject"));
            result.set("view", wait.path("view"));
            result.set("allowedDecisions", wait.path("allowedDecisions"));
        }
        return result;
    }

    private ObjectNode envelope(String run, String target, String action, String kind) {
        return json.createObjectNode().put("schemaVersion", VERSION).put("contractVersion", VERSION).put("kind", kind)
                .put("messageId", UUID.randomUUID().toString()).put("workflowId", run).put("sourceAgent", "supervisor")
                .put("targetAgent", target).put("action", action).put("sentAt", clock.instant().toString());
    }

    private State domainFailure(State state, String code) {
        var failure = json.createObjectNode().put("code", code);
        var request = state.call().request();
        // Only expose the accepted return's own signed input, never a provider's failure message.
        if ("DRAFT_RETURNED".equals(code) && "RESUME_HUMAN".equals(request.path("kind").textValue())
                && "marketing.review-draft".equals(request.at("/payload/humanAction").textValue())
                && "RETURN_FOR_CHANGES".equals(request.at("/payload/decision").textValue())) {
            String reason = request.at("/payload/answers/reason").textValue();
            if (reason != null && !reason.isBlank()) failure.put("returnReason", reason);
        }
        var decision = state.call().humanDecision();
        if ("DRAFT_LISTING_UNAVAILABLE".equals(code) && decision != null
                && Set.of("APPROVE", "KEEP_DRAFT_PRICE", "UPDATE_DRAFT_PRICE").contains(decision.path("decision").asText())) {
            // 仅提供显式命令入口，不声称已获样板资格。房源故障时不提供此动作。
            failure.putObject("showcaseCommand").put("requiresExplicitChoice", true);
        }
        return failed(state.draft(), failure);
    }

    private State failed(JsonNode draft, String code) {
        return failed(draft, json.createObjectNode().put("code", code));
    }

    private State failed(JsonNode draft, ObjectNode failure) {
        return new State("FAILED", draft, failure, null, null, null, null, null, null, null);
    }

    private static State running(JsonNode draft, JsonNode root, String fingerprint, Call call) {
        return new State("PROCESSING", draft, null, call, root, fingerprint, null, null, null, null);
    }

    private static String checkCommand(JsonNode command) {
        if (command == null || !command.isObject()) throw new IllegalArgumentException("INVALID_DRAFT_COMMAND");
        String type = command.path("type").asText();
        Set<String> fields = switch (type) {
            case "SAVE" -> Set.of("type", "listingRef", "title", "body", "generatedDraft", "expectedDraft", "clearImages", "bodyProvenance");
            case "SUBMIT", "SUBMIT_WITH_IMAGES" -> Set.of("type", "draft", "selectedAssets");
            case "SUBMIT_WITH_LICENSED_IMAGES" -> Set.of("type", "draft", "selectedAssets", "publicationTarget");
            case "REFRESH_IMAGES" -> Set.of("type", "draft", "reopenForReview");
            case "REPLACE_IMAGES" -> Set.of("type", "draft", "replacementAssets");
            case "APPLY_PUBLICATION" -> Set.of("type", "draft", "channel", "targetRef");
            case "DECIDE" -> Set.of("type", "approvalId", "subject", "decision", "answers");
            case "RECOVER" -> Set.of("type");
            default -> throw new IllegalArgumentException("INVALID_DRAFT_COMMAND");
        };
        var names = command.fieldNames();
        while (names.hasNext()) if (!fields.contains(names.next())) throw new IllegalArgumentException("INVALID_DRAFT_COMMAND");
        if ("DECIDE".equals(type)) {
            id(command.path("approvalId").textValue());
            if (!command.path("subject").isObject() || !command.path("answers").isObject() || !command.path("decision").isTextual()) {
                throw new IllegalArgumentException("INVALID_DRAFT_COMMAND");
            }
        }
        return type;
    }

    private static AgentAuthorizationScope.Entry identity(String actor) {
        var entry = AgentAuthorizationScope.current();
        if (entry == null) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(actor);
        return entry;
    }

    private static void require(String actor, String operation) {
        var session = identity(actor).session();
        if (!session.context().allowedOperations().contains(operation)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        session.requirePermission(operation);
    }

    private static void requireRecoveryPermission(String actor, String operation) {
        if (!WRITE.equals(operation) && !REVIEW.equals(operation)) throw conflict("DRAFT_STATE_INVALID");
        require(actor, operation);
    }

    private static void requireAnyDraftPermission(String actor) {
        var permissions = identity(actor).session().context().allowedOperations();
        if (!permissions.contains(WRITE) && !permissions.contains(REVIEW)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    private static void id(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("INVALID_DRAFT_ID");
        }
    }

    private static IllegalStateException conflict(String code) { return new IllegalStateException(code); }

    private record Admission(Row row, String request, String operation, String token, JsonNode replay, AuthzResponse storeSave) { }
}
