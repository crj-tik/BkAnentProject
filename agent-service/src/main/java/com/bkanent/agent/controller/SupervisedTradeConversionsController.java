package com.bkanent.agent.controller;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import com.bkanent.agent.security.AgentPrincipalException;
import com.bkanent.agent.service.SupervisorGovernanceService;
import com.bkanent.agent.service.SupervisorSessionOwnershipService;
import com.bkanent.agent.workflow.SupervisedDraftCoordinator;
import com.bkanent.common.authz.AuthzErrorCode;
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
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/** 以本人原在售工作的已保存草稿查转换记录，或明确另存样板。 */
@RestController
public final class SupervisedTradeConversionsController {
    private static final String WRITE = "marketing.draft.write.own";
    private static final String REVIEW = "marketing.draft.review.own";
    private static final String LISTING = "listing.read";
    private static final java.util.Set<String> GROUP_RETURN_REASONS = java.util.Set.of("ADDRESS_OR_LOCATION", "FACE_OR_CONTACT",
            "DOCUMENT_OR_TRANSACTION_DETAIL", "COMBINED_IDENTIFICATION_RISK", "USAGE_EVIDENCE_MISSING",
            "SALE_OR_APPOINTMENT_CLAIM");
    private final SupervisedDraftCoordinator drafts;
    private final AgentExecutionBindingCoordinator execution;
    private final SupervisorSessionOwnershipService ownership;
    private final SupervisorGovernanceService governance;
    private final SupervisedWorkflowTransport transport;
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    public SupervisedTradeConversionsController(SupervisedDraftCoordinator drafts, AgentExecutionBindingCoordinator execution,
            SupervisorSessionOwnershipService ownership, SupervisorGovernanceService governance,
            SupervisedWorkflowTransport transport, ObjectMapper mapper) {
        this.drafts = drafts;
        this.execution = execution;
        this.ownership = ownership;
        this.governance = governance;
        this.transport = transport;
        this.mapper = mapper;
        this.reader = mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> read(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String actor = entry.requireActor(null);
        SupervisedDraftHttp.id(runId);
        var input = reader.<JsonNode>readValue(raw);
        if (input == null || !input.isObject() || input.size() != 3 + (input.has("sourceRequestId") ? 1 : 0)
                    + (input.has("includePendingReviews") ? 1 : 0) + (input.has("includeImageGroupPending") ? 1 : 0)
                || input.has("includePendingReviews") && !input.path("includePendingReviews").isBoolean()
                || !input.path("requestId").isTextual() || input.has("sourceRequestId") && !input.path("sourceRequestId").isTextual()) {
            throw new IllegalArgumentException("Invalid trade conversion query");
        }
        String requestId = SupervisedDraftHttp.id(input.path("requestId").textValue());
        String historical = input.has("sourceRequestId") ? SupervisedDraftHttp.id(input.path("sourceRequestId").textValue()) : null;
        boolean includePending = input.path("includePendingReviews").booleanValue();
        boolean includeGroup = input.has("includeImageGroupPending");
        if (includeGroup && (!includePending || !input.path("includeImageGroupPending").isBoolean()
                || !input.path("includeImageGroupPending").booleanValue())) {
            throw new IllegalArgumentException("Invalid image group pending query");
        }
        if (includePending) entry.session().requirePermission(REVIEW);
        int page = bounded(input.path("page"), 500);
        int pageSize = bounded(input.path("pageSize"), 50);
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(LISTING);
        var origin = drafts.tradeConversionOrigin(actor, runId, historical);
        if (origin == null) return failure(404, "DRAFT_WORKFLOW_NOT_FOUND");
        ownership.assertOwned(origin.sessionId(), actor);
        try {
            governance.assertRateLimit("supervisor.tasks", new SupervisorTaskRequest(origin.sessionId(), actor,
                    requestId, null, null, Map.of(), "studio", false));
        } catch (IllegalStateException failure) {
            if (!"rate limit exceeded for supervisor.tasks".equals(failure.getMessage())) throw failure;
            return failure(429, "DRAFT_RATE_LIMITED");
        }
        // 签名只用于本次查询；返回的运行 ID 仍是已保存的本人原工作，不是查询绑定 ID。
        var command = mapper.createObjectNode().put("type", includePending ? "READ_TRADE_SALE_CONVERSIONS_WITH_PENDING"
                : "READ_TRADE_SALE_CONVERSIONS").put("originalRunId", runId)
                .put("contentId", origin.contentId()).put("revision", origin.revision()).put("contentHash", origin.contentHash())
                .put("page", page).put("pageSize", pageSize);
        if (historical != null) command.put("sourceRequestId", historical);
        // 新的待办类型仅在请求显式选择时返回，默认老列表及签名字段保持不变。
        if (includeGroup) command.put("includeImageGroupPending", true);
        if (includePending) {
            execution.bindSupervisedTradeReviewRead(actor, "trade-sale-pending-" + UUID.randomUUID(), origin.sessionId(),
                    requestId, command);
        } else {
            execution.bindSupervisedDraft(actor, "trade-sale-read-" + UUID.randomUUID(), origin.sessionId(), requestId, command, WRITE);
        }
        var pageResult = transport.readTradeSaleConversions(origin.contentId(), origin.revision(), origin.contentHash(),
                page, pageSize, includePending, includeGroup);
        if (!origin.equals(drafts.tradeConversionOrigin(actor, runId, historical))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        ownership.assertOwned(origin.sessionId(), actor);
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(LISTING);
        var view = mapper.createObjectNode().put("originalRunId", runId).put("originalRevision", origin.revision())
                .put("page", page).put("pageSize", pageSize).put("sourceCurrent", pageResult.path("sourceCurrent").booleanValue())
                .put("hasMore", pageResult.path("hasMore").booleanValue());
        if (includePending) {
            entry.session().requirePermission(REVIEW);
            var items = view.putArray("items");
            for (var item : pageResult.path("items")) {
                // 保留旧列表字段，独立数组才表示当前待审，不把旧审核号当作待办。
                var current = ((com.fasterxml.jackson.databind.node.ObjectNode) item.path("conversion")).deepCopy();
                current.set("pendingReviews", item.path("pendingReviews"));
                items.add(current);
            }
        } else {
            view.set("items", pageResult.path("items"));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view));
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/showcase",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> createShowcase(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        var entry = AgentAuthorizationScope.fromRequest(request);
        String actor = entry.requireActor(null);
        SupervisedDraftHttp.id(runId);
        var input = reader.<JsonNode>readValue(raw);
        if (input == null || !input.isObject() || input.size() != 2 || !input.path("requestId").isTextual()
                || !input.path("sourceRequestId").isTextual()) throw new IllegalArgumentException("Invalid showcase command");
        String requestId = SupervisedDraftHttp.id(input.path("requestId").textValue());
        String source = SupervisedDraftHttp.id(input.path("sourceRequestId").textValue());
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(LISTING);
        var origin = drafts.tradeShowcaseOrigin(actor, runId, source);
        if (origin == null) return failure(404, "DRAFT_SHOWCASE_SOURCE_NOT_FOUND");
        ownership.assertOwned(origin.sessionId(), actor);
        try {
            governance.assertRateLimit("supervisor.tasks", new SupervisorTaskRequest(origin.sessionId(), actor,
                    requestId, null, null, Map.of(), "studio", false));
        } catch (IllegalStateException failure) {
            if (!"rate limit exceeded for supervisor.tasks".equals(failure.getMessage())) throw failure;
            return failure(429, "DRAFT_RATE_LIMITED");
        }
        // 只有经纪人显式调用才另存，使用原审核失败回执内的确切草稿，不接受客户端房源或文案。
        var command = mapper.createObjectNode().put("type", "CREATE_SALE_SHOWCASE").put("originalRunId", runId)
                .put("sourceRequestId", source).put("contentId", origin.contentId()).put("revision", origin.revision())
                .put("contentHash", origin.contentHash());
        execution.bindSupervisedDraft(actor, "sale-showcase-" + UUID.randomUUID(), origin.sessionId(), requestId, command, WRITE);
        var saved = transport.createSaleShowcase(runId, requestId, origin.contentId(), origin.revision(), origin.contentHash());
        if (!origin.equals(drafts.tradeShowcaseOrigin(actor, runId, source))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        ownership.assertOwned(origin.sessionId(), actor);
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(LISTING);
        var view = mapper.createObjectNode().put("originalRunId", runId).put("originalRevision", origin.revision())
                .put("state", saved.path("state").textValue());
        if (saved.has("draft")) {
            view.put("nextAction", "SUBMIT_REVIEW").set("draft", saved.path("draft"));
        } else {
            view.put("nextAction", "SELECT_REPLACEMENT_LISTING");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view));
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/submit-review",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> submitReview(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        return handleReviewCommand(request, runId, raw, ReviewCommand.SUBMIT_TEXT);
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/submit-image-review",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> submitImageReview(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        return handleReviewCommand(request, runId, raw, ReviewCommand.SUBMIT_IMAGE);
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/submit-image-group-review",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> submitImageGroupReview(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        return handleReviewCommand(request, runId, raw, ReviewCommand.SUBMIT_GROUP);
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/decide-review",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> decideReview(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        return handleReviewCommand(request, runId, raw, ReviewCommand.DECIDE_TEXT);
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/return-image-review",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> returnImageReview(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        return handleReviewCommand(request, runId, raw, ReviewCommand.RETURN_IMAGE);
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/confirm-image-review",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> confirmImageReview(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        return handleReviewCommand(request, runId, raw, ReviewCommand.CONFIRM_IMAGE);
    }

    @PostMapping(value = "/agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/decide-image-group-review",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<JsonNode>> decideImageGroupReview(HttpServletRequest request,
            @PathVariable(name = "runId") String runId, @RequestBody byte[] raw) throws IOException {
        return handleReviewCommand(request, runId, raw, ReviewCommand.DECIDE_GROUP);
    }

    private enum ReviewCommand { SUBMIT_TEXT, SUBMIT_IMAGE, SUBMIT_GROUP, DECIDE_TEXT, RETURN_IMAGE, CONFIRM_IMAGE, DECIDE_GROUP }

    private ResponseEntity<ApiResponse<JsonNode>> handleReviewCommand(HttpServletRequest request, String runId, byte[] raw,
                                                                    ReviewCommand mode) throws IOException {
        boolean image = mode == ReviewCommand.SUBMIT_IMAGE;
        boolean group = mode == ReviewCommand.SUBMIT_GROUP;
        boolean decide = mode == ReviewCommand.DECIDE_TEXT;
        boolean returnImage = mode == ReviewCommand.RETURN_IMAGE;
        boolean confirmImage = mode == ReviewCommand.CONFIRM_IMAGE;
        boolean imageDecision = returnImage || confirmImage;
        boolean groupDecision = mode == ReviewCommand.DECIDE_GROUP;
        boolean review = decide || imageDecision || groupDecision;
        var entry = AgentAuthorizationScope.fromRequest(request);
        String actor = entry.requireActor(null);
        SupervisedDraftHttp.id(runId);
        var input = reader.<JsonNode>readValue(raw);
        String confirmation = review ? "confirmDecision" : "confirmSubmit";
        if (input == null || !input.isObject()
                || input.size() != 5 + (image ? 1 : group ? 2 : 0) + (input.has("sourceRequestId") ? 1 : 0)
                        + (decide ? 2 + (input.has("reason") ? 1 : 0) : imageDecision ? 3 : groupDecision ? 6 : 0)
                || !input.path("requestId").isTextual() || !input.path("draftId").isTextual()
                || !input.path("draftId").textValue().matches("mtd-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || !input.path("revision").isIntegralNumber() || !input.path("revision").canConvertToLong()
                || input.path("revision").longValue() <= 0
                || !input.path("contentDigest").isTextual() || !input.path("contentDigest").textValue().matches("[a-f0-9]{64}")
                || !input.path(confirmation).isBoolean() || !input.path(confirmation).booleanValue()
                || decide && !validDecision(input)
                || imageDecision && (!validImageReviewReference(input) || (returnImage
                        ? !input.path("reason").isTextual() || !input.path("reason").textValue().matches("[A-Z_]{1,48}")
                        : !input.path("humanReviewedDeidentification").isBoolean()
                            || !input.path("humanReviewedDeidentification").booleanValue()))
                || input.has("sourceRequestId") && !input.path("sourceRequestId").isTextual()
                || image && !validImage(input.path("image"))
                || (group || groupDecision) && !validGroup(input)
                || groupDecision && !validGroupDecision(input)) {
            throw new IllegalArgumentException("Invalid trade review command");
        }
        String requestId = SupervisedDraftHttp.id(input.path("requestId").textValue());
        String source = input.has("sourceRequestId") ? SupervisedDraftHttp.id(input.path("sourceRequestId").textValue()) : null;
        if (review) entry.session().requirePermission(REVIEW);
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(LISTING);
        var origin = drafts.tradeConversionOrigin(actor, runId, source);
        if (origin == null) return failure(404, "DRAFT_WORKFLOW_NOT_FOUND");
        ownership.assertOwned(origin.sessionId(), actor);
        try {
            governance.assertRateLimit("supervisor.tasks", new SupervisorTaskRequest(origin.sessionId(), actor,
                    requestId, null, null, Map.of(), "studio", false));
        } catch (IllegalStateException failure) {
            if (!"rate limit exceeded for supervisor.tasks".equals(failure.getMessage())) throw failure;
            return failure(429, "DRAFT_RATE_LIMITED");
        }

        // 原任务的在售来源由台账签发。客户端仅选择确切已保存的转换稿，不能写入来源、标题或批准。
        var command = mapper.createObjectNode().put("originalRunId", runId).put("requestId", requestId);
        command.putObject("origin").put("contentId", origin.contentId()).put("revision", origin.revision())
                .put("contentHash", origin.contentHash());
        command.putObject("draft").put("draftId", input.path("draftId").textValue())
                .put("revision", input.path("revision").longValue()).put("contentDigest", input.path("contentDigest").textValue());
        if (image) command.set("image", input.path("image"));
        if (imageDecision) {
            command.put("packetId", input.path("packetId").textValue()).put("previewSha256", input.path("previewSha256").textValue());
            // 只转交明确的人为确认；不能从打开待审或预览推断已经检查。
            if (confirmImage) command.set("humanReviewedDeidentification", input.path("humanReviewedDeidentification"));
            else command.put("reason", input.path("reason").textValue());
            var binding = command.deepCopy().put("type", confirmImage ? "CONFIRM_TRADE_CONVERSION_IMAGE_REVIEW"
                    : "RETURN_TRADE_CONVERSION_IMAGE_REVIEW");
            execution.bindSupervisedTradeDecision(actor, "trade-image-decision-" + UUID.randomUUID(), origin.sessionId(), requestId, binding);
            var result = confirmImage ? transport.confirmTradeConversionImage(command) : transport.returnTradeConversionImage(command);
            ownership.assertOwned(origin.sessionId(), actor);
            entry.session().requirePermission(REVIEW);
            String receiptField = confirmImage ? "confirmationId" : "findingId";
            var receipt = mapper.createObjectNode().put("originalRunId", runId)
                    .put(receiptField, result.path(receiptField).textValue())
                    .put("packetId", result.at("/command/packetId").textValue())
                    .put("state", confirmImage ? "INTERNAL_DEIDENTIFICATION_CONFIRMED" : "CHANGES_REQUESTED")
                    .put("publishable", false);
            if (returnImage) receipt.put("reason", result.at("/command/reason").textValue());
            receipt.set("draft", command.path("draft"));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt));
        }
        if (decide) {
            command.put("reviewId", input.path("reviewId").textValue()).put("decision", input.path("decision").textValue());
            if (input.has("reason")) command.set("reason", input.path("reason"));
            var binding = command.deepCopy().put("type", "DECIDE_TRADE_CONVERSION_REVIEW");
            execution.bindSupervisedTradeDecision(actor, "trade-decision-" + UUID.randomUUID(), origin.sessionId(), requestId, binding);
            var result = transport.decideTradeConversion(command);
            ownership.assertOwned(origin.sessionId(), actor);
            entry.session().requirePermission(REVIEW);
            var decision = mapper.createObjectNode().put("originalRunId", runId)
                    .put("decisionId", result.path("decisionId").textValue())
                    .put("reviewId", result.at("/command/reviewId").textValue())
                    .put("decision", result.at("/command/decision").textValue()).put("publishable", false);
            decision.set("draft", command.path("draft"));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(decision));
        }
        if (groupDecision) {
            command.putObject("group").put("groupId", input.path("groupId").textValue())
                    .put("groupHash", input.path("groupHash").textValue())
                    .put("submissionId", input.path("submissionId").textValue())
                    .set("previewSha256", input.path("previewSha256"));
            command.put("decision", input.path("decision").textValue()).set("confirmDecision", input.path("confirmDecision"));
            String evidence = input.has("reason") ? "reason" : "humanReviewedDeidentification";
            command.set(evidence, input.path(evidence));
            var binding = command.deepCopy().put("type", "DECIDE_TRADE_CONVERSION_IMAGE_GROUP_REVIEW");
            execution.bindSupervisedTradeDecision(actor, "trade-group-decision-" + UUID.randomUUID(), origin.sessionId(), requestId, binding);
            var result = transport.decideTradeConversionGroup(command);
            if (!origin.equals(drafts.tradeConversionOrigin(actor, runId, source))) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            ownership.assertOwned(origin.sessionId(), actor);
            entry.session().requirePermission(REVIEW);
            entry.session().requirePermission(WRITE);
            entry.session().requirePermission(LISTING);
            // 仅返回站内决定回执；查询、内部确认和退回都不能越过独立终审。
            var view = mapper.createObjectNode().put("originalRunId", runId).put("state", result.path("state").textValue())
                    .put("decisionId", result.path("decisionId").textValue()).put("publishable", false);
            if (input.has("reason")) view.set("reason", input.path("reason"));
            view.set("draft", command.path("draft"));
            view.set("group", command.path("group"));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view));
        }
        if (group) {
            // 原任务发出的命令只绑定用户明确确认的冻结组；不接客户端来源或授权。
            command.putObject("group").put("groupId", input.path("groupId").textValue())
                    .put("groupHash", input.path("groupHash").textValue());
            command.set("confirmSubmit", input.path("confirmSubmit"));
            var binding = command.deepCopy().put("type", "SUBMIT_TRADE_CONVERSION_IMAGE_GROUP_REVIEW");
            execution.bindSupervisedDraft(actor, "trade-group-submit-" + UUID.randomUUID(), origin.sessionId(), requestId, binding, WRITE);
            var result = transport.submitTradeConversionGroup(command);
            if (!origin.equals(drafts.tradeConversionOrigin(actor, runId, source))) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            ownership.assertOwned(origin.sessionId(), actor);
            entry.session().requirePermission(WRITE);
            entry.session().requirePermission(LISTING);
            var view = mapper.createObjectNode().put("originalRunId", runId)
                    .put("state", result.path("state").textValue())
                    .put("submissionId", result.path("submissionId").textValue()).put("publishable", false);
            view.set("draft", command.path("draft"));
            view.set("group", command.path("group"));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view));
        }
        var binding = command.deepCopy().put("type", image ? "SUBMIT_TRADE_CONVERSION_IMAGE_REVIEW" : "SUBMIT_TRADE_CONVERSION_REVIEW");
        execution.bindSupervisedDraft(actor, "trade-submit-" + UUID.randomUUID(), origin.sessionId(), requestId, binding, WRITE);
        var result = transport.submitTradeConversion(command, image);
        ownership.assertOwned(origin.sessionId(), actor);
        entry.session().requirePermission(WRITE);
        entry.session().requirePermission(LISTING);
        var view = mapper.createObjectNode().put("originalRunId", runId).put("state", result.path("state").textValue());
        String receiptField = image ? "packetId" : "reviewId";
        view.put(receiptField, result.path(receiptField).textValue());
        view.set("draft", command.path("draft"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view));
    }

    private static boolean validGroup(JsonNode input) {
        return input.path("groupId").isTextual()
                && input.path("groupId").textValue().matches("mtg-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                && input.path("groupHash").isTextual() && input.path("groupHash").textValue().matches("[a-f0-9]{64}");
    }

    private static boolean validGroupDecision(JsonNode input) {
        var hashes = input.path("previewSha256");
        if (!input.path("submissionId").isTextual()
                || !input.path("submissionId").textValue().matches("mgs-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || !hashes.isArray() || hashes.size() != 2) return false;
        for (var hash : hashes) if (!hash.isTextual() || !hash.textValue().matches("[a-f0-9]{64}")) return false;
        String decision = input.path("decision").asText("");
        return switch (decision) {
            case "CONFIRM_INTERNAL" -> !input.has("reason") && input.path("humanReviewedDeidentification").isBoolean()
                    && input.path("humanReviewedDeidentification").booleanValue();
            case "REQUEST_CHANGES" -> !input.has("humanReviewedDeidentification") && input.path("reason").isTextual()
                    && GROUP_RETURN_REASONS.contains(input.path("reason").textValue());
            default -> false;
        };
    }

    private static boolean validDecision(JsonNode input) {
        String review = input.path("reviewId").textValue();
        if (review == null || !review.matches("mtr-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) return false;
        String outcome = input.path("decision").textValue();
        if ("APPROVE_INTERNAL".equals(outcome)) return !input.has("reason");
        String reason = input.path("reason").textValue();
        return "REQUEST_CHANGES".equals(outcome) && reason != null && reason.length() <= 1000
                && reason.codePointCount(0, reason.length()) <= 500
                && !reason.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                && reason.codePoints().noneMatch(Character::isISOControl);
    }

    private static boolean validImageReviewReference(JsonNode input) {
        return input.path("packetId").isTextual()
                && input.path("packetId").textValue().matches("mtp-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                && input.path("previewSha256").isTextual() && input.path("previewSha256").textValue().matches("[a-f0-9]{64}");
    }

    private static boolean validImage(JsonNode item) {
        String uuid = "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}";
        return item.isObject() && item.size() == 5
                && item.path("candidateId").isTextual() && item.path("candidateId").textValue().matches("mti-" + uuid)
                && item.path("imageUuid").isTextual() && item.path("imageUuid").textValue().matches(uuid)
                && item.path("imageVersion").isIntegralNumber() && item.path("imageVersion").canConvertToLong()
                && item.path("imageVersion").longValue() > 0
                && item.path("imageHash").isTextual() && item.path("imageHash").textValue().matches("[a-f0-9]{64}")
                && item.path("previewSha256").isTextual() && item.path("previewSha256").textValue().matches("[a-f0-9]{64}");
    }

    private static int bounded(JsonNode value, int max) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1 || value.intValue() > max) {
            throw new IllegalArgumentException("Invalid trade conversion page");
        }
        return value.intValue();
    }

    @ExceptionHandler(AuthzException.class)
    ResponseEntity<ApiResponse<JsonNode>> auth(AuthzException failure) {
        return failure(failure.code().httpStatus(), failure.code().name());
    }

    @ExceptionHandler({JsonProcessingException.class, IllegalArgumentException.class})
    ResponseEntity<ApiResponse<JsonNode>> invalid(Exception ignored) {
        return failure(400, "INVALID_DRAFT_REQUEST");
    }

    @ExceptionHandler(AgentPrincipalException.class)
    ResponseEntity<ApiResponse<JsonNode>> unavailableSession(AgentPrincipalException ignored) {
        return failure(404, "DRAFT_WORKFLOW_NOT_FOUND");
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiResponse<JsonNode>> unavailable(IllegalStateException ignored) {
        return failure(503, "DRAFT_DEPENDENCY_UNAVAILABLE");
    }

    private static ResponseEntity<ApiResponse<JsonNode>> failure(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponse.fail(code, code));
    }
}
