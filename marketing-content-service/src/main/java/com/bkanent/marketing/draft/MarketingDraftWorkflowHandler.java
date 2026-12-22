package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.A2aTerminalAction;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import org.springframework.beans.factory.ObjectProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import com.bkanent.marketing.campaign.DepartmentPublicationHandler;

import java.util.Map;

/** The official SDK authenticates every physical exchange; domain state never relies on SDK task storage. */
@Component
public class MarketingDraftWorkflowHandler implements A2aTerminalAction {
    static final String AGENT = "marketing-agent";
    static final String VERSION = "1.0";
    static final String SAVE = "marketing.draft.save";
    static final String APPLY_PUBLICATION = "marketing.publication.apply-v2";
    static final String SUBMIT = "marketing.draft.submit";
    static final String SUBMIT_WITH_IMAGES = "marketing.draft.submit-with-images";
    static final String SUBMIT_WITH_LICENSED_IMAGES = "marketing.draft.submit-with-licensed-images";
    static final String REFRESH_IMAGES = "marketing.draft.refresh-images";
    static final String REPLACE_IMAGES = "marketing.draft.replace-images";
    static final String TRADE_SOURCE = "marketing.trade-draft.source.read";
    static final String TRADE_REVIEW_READ = "marketing.trade-draft.pending-review.read";
    static final String TRADE_IMAGE_REVIEW_READ = "marketing.trade-draft.pending-image-review.read";
    static final String SALE_SHOWCASE_CREATE = "marketing.trade-draft.sale-showcase.create";
    static final String TRADE_CONVERSION_IMAGE_SUBMIT = "marketing.trade-draft.sale-conversion.submit-image";
    static final String TRADE_CONVERSION_GROUP_SUBMIT = "marketing.trade-draft.sale-conversion.submit-image-group";
    static final String TRADE_CONVERSION_GROUP_DECIDE = "marketing.trade-draft.sale-conversion.decide-image-group";
    static final String TRADE_IMAGE_CONFIRM = "marketing.trade-draft.sale-conversion.confirm-image";
    static final String TRADE_IMAGE_RETURN = "marketing.trade-draft.sale-conversion.return-image";
    static final String TRADE_CONVERSION_DECIDE = "marketing.trade-draft.sale-conversion.decide";
    static final String TRADE_CONVERSION_SUBMIT = "marketing.trade-draft.sale-conversion.submit";
    static final String TRADE_CONVERSION_PENDING = "marketing.trade-draft.sale-conversions.read-with-pending";
    static final String TRADE_CONVERSION_GROUP_PENDING = "marketing.trade-draft.sale-conversions.read-with-group-pending";
    static final String TRADE_CONVERSION_READ = "marketing.trade-draft.sale-conversions.read";
    static final String WRITE = "marketing.draft.write.own";
    static final String REVIEW = "marketing.draft.review.own";

    private final MarketingDraftWorkflowService workflow;
    private final ObjectMapper mapper;
    private final DepartmentPublicationHandler publication;
    private final TradeMarketingDraftService trade;
    private final TradeMarketingImageFindingService tradeImages;
    private final TradeMarketingDraftRecoveryService tradeRecovery;
    private final TradeMarketingImageCandidateService imageCandidates;
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();
    @org.springframework.beans.factory.annotation.Value("${marketing.publication.application-contract-2.enabled:false}")
    private boolean publicationContract2;

    public MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper) {
        this(workflow, mapper, (DepartmentPublicationHandler) null, null, null, null, null);
    }

    @Autowired
    public MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper,
                                          ObjectProvider<DepartmentPublicationHandler> publication, ObjectProvider<TradeMarketingDraftService> trade,
                                          ObjectProvider<TradeMarketingImageFindingService> images,
                                          ObjectProvider<TradeMarketingDraftRecoveryService> recovery,
                                          ObjectProvider<TradeMarketingImageCandidateService> imageCandidates) {
        this(workflow, mapper, publication.getIfAvailable(), trade.getIfAvailable(), images.getIfAvailable(),
                recovery.getIfAvailable(), imageCandidates.getIfAvailable());
    }

    public MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper,
                                          ObjectProvider<DepartmentPublicationHandler> publication,
                                          ObjectProvider<TradeMarketingDraftService> trade,
                                          ObjectProvider<TradeMarketingImageFindingService> images,
                                          ObjectProvider<TradeMarketingDraftRecoveryService> recovery) {
        this(workflow, mapper, publication.getIfAvailable(), trade.getIfAvailable(), images.getIfAvailable(),
                recovery.getIfAvailable(), null);
    }

    public MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper,
                                          ObjectProvider<DepartmentPublicationHandler> publication,
                                          ObjectProvider<TradeMarketingDraftService> trade,
                                          ObjectProvider<TradeMarketingImageFindingService> images) {
        this(workflow, mapper, publication.getIfAvailable(), trade.getIfAvailable(), images.getIfAvailable(), null, null);
    }

    public MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper,
                                          ObjectProvider<DepartmentPublicationHandler> publication,
                                          ObjectProvider<TradeMarketingDraftService> trade) {
        this(workflow, mapper, publication.getIfAvailable(), trade.getIfAvailable(), null, null, null);
    }

    MarketingDraftWorkflowHandler(MarketingDraftWorkflowService workflow, ObjectMapper mapper,
                                  DepartmentPublicationHandler publication, TradeMarketingDraftService trade,
                                  TradeMarketingImageFindingService tradeImages, TradeMarketingDraftRecoveryService tradeRecovery,
                                  TradeMarketingImageCandidateService imageCandidates) {
        this.workflow = workflow;
        this.mapper = mapper;
        this.publication = publication;
        this.trade = trade;
        this.tradeImages = tradeImages;
        this.tradeRecovery = tradeRecovery;
        this.imageCandidates = imageCandidates;
    }

    @Override
    public JsonNode handle(RequestContext context) {
        if (publication != null) {
            JsonNode result = publication.handle(context);
            if (result != null) return result;
        }
        Message message = context.getMessage();
        if (message == null || message.getParts().stream().noneMatch(part -> part instanceof DataPart data
                && workflowData(data.getData()))) return null;
        if (message.getRole() != Message.Role.USER || message.getParts().size() != 1
                || !(message.getParts().get(0) instanceof DataPart data)) throw invalidRequest();
        JsonNode request = mapper.valueToTree(data.getData());
        try {
            String action = request.path("action").textValue();
            if (SALE_SHOWCASE_CREATE.equals(action)) return createShowcase(request);
            if (TRADE_CONVERSION_SUBMIT.equals(action) || TRADE_CONVERSION_IMAGE_SUBMIT.equals(action)
                    || TRADE_CONVERSION_GROUP_SUBMIT.equals(action) || TRADE_CONVERSION_GROUP_DECIDE.equals(action)
                    || TRADE_CONVERSION_DECIDE.equals(action) || TRADE_IMAGE_RETURN.equals(action) || TRADE_IMAGE_CONFIRM.equals(action)) {
                return conversionCommand(request, action);
            }
            return TRADE_SOURCE.equals(action) || TRADE_REVIEW_READ.equals(action) || TRADE_IMAGE_REVIEW_READ.equals(action) || TRADE_CONVERSION_READ.equals(action) || TRADE_CONVERSION_PENDING.equals(action)
                    || TRADE_CONVERSION_GROUP_PENDING.equals(action)
                    ? readTrade(request, action) : dispatch(request);
        } catch (AuthzException failure) {
            throw new A2aInputException(failure.code().name(), "Marketing workflow is not authorized");
        } catch (IllegalArgumentException failure) {
            throw invalidRequest();
        }
    }

    private JsonNode createShowcase(JsonNode request) {
        String action = SALE_SHOWCASE_CREATE;
        contracts.validateRequest(AGENT, action, VERSION, request);
        var result = mapper.createObjectNode().put("schemaVersion", VERSION).put("kind", "RESULT")
                .put("messageId", java.util.UUID.randomUUID().toString()).put("workflowId", request.path("workflowId").textValue())
                .put("inReplyTo", request.path("messageId").textValue()).put("sourceAgent", AGENT)
                .put("targetAgent", "supervisor").put("action", action).put("contractVersion", VERSION)
                .put("sentAt", java.time.Instant.now().toString()).put("status", "SUCCEEDED");
        try {
            if (trade == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            var lease = A2aCredentialContext.required();
            if (!WRITE.equals(lease.requireDelegatedOperation())) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if (!request.path("workflowId").textValue().equals(lease.authorizationContext().runId())) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            var command = request.path("payload");
            var origin = command.path("origin");
            var exact = new TradeMarketingDraftService.SaleOrigin(origin.path("contentId").textValue(),
                    origin.path("revision").longValue(), origin.path("contentHash").textValue());
            var draft = trade.fromSaleShowcaseWorkflow(exact, command.path("originalRunId").textValue(),
                    command.path("requestId").textValue(), lease);
            var payload = result.putObject("payload");
            payload.set("command", command.deepCopy());
            payload.put("state", draft == null ? "NO_SHOWCASE" : "SHOWCASE_DRAFT_SAVED");
            if (draft != null) {
                // 只回私稿引用，不产生送审、旧审批或发布凭证。
                payload.putObject("draft").put("draftId", draft.draftId()).put("revision", draft.revision())
                        .put("contentDigest", draft.contentDigest());
            }
        } catch (AuthzException failure) {
            showcaseFailure(result, failure.code().name());
        } catch (com.bkanent.common.rag.RagException failure) {
            showcaseFailure(result, failure.code().name());
        } catch (org.springframework.dao.DataAccessException failure) {
            showcaseFailure(result, "DEPENDENCY_UNAVAILABLE");
        }
        contracts.validateResponse(AGENT, action, VERSION, request, result);
        return result;
    }

    private JsonNode conversionCommand(JsonNode request, String action) {
        boolean image = TRADE_CONVERSION_IMAGE_SUBMIT.equals(action);
        boolean decide = TRADE_CONVERSION_DECIDE.equals(action);
        contracts.validateRequest(AGENT, action, VERSION, request);
        var result = mapper.createObjectNode().put("schemaVersion", VERSION).put("kind", "RESULT")
                .put("messageId", java.util.UUID.randomUUID().toString()).put("workflowId", request.path("workflowId").textValue())
                .put("inReplyTo", request.path("messageId").textValue()).put("sourceAgent", AGENT)
                .put("targetAgent", "supervisor").put("action", action).put("contractVersion", VERSION)
                .put("sentAt", java.time.Instant.now().toString()).put("status", "SUCCEEDED");
        try {
            if (trade == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            var lease = A2aCredentialContext.required();
            if (!request.path("workflowId").textValue().equals(lease.authorizationContext().runId())) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            var command = request.path("payload");
            var origin = command.path("origin");
            var draft = command.path("draft");
            var exact = new TradeMarketingDraftService.SaleOrigin(origin.path("contentId").textValue(),
                    origin.path("revision").longValue(), origin.path("contentHash").textValue());
            String draftId = draft.path("draftId").textValue();
            long revision = draft.path("revision").longValue();
            String digest = draft.path("contentDigest").textValue();
            String requestId = command.path("requestId").textValue();
            String originalRunId = command.path("originalRunId").textValue();
            var payload = result.putObject("payload");
            if (TRADE_IMAGE_CONFIRM.equals(action)) {
                if (tradeImages == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var input = new TradeMarketingImageFindingService.InternalRequest(requestId, command.path("previewSha256").textValue(),
                        command.path("humanReviewedDeidentification").booleanValue());
                var confirmation = tradeImages.confirmWorkflowInternal(draftId, command.path("packetId").textValue(),
                        revision, digest, input, originalRunId, exact, lease);
                payload.put("confirmationId", confirmation.confirmationId());
            } else if (TRADE_IMAGE_RETURN.equals(action)) {
                if (tradeImages == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var input = new TradeMarketingImageFindingService.FindingRequest(requestId, command.path("previewSha256").textValue(),
                        TradeMarketingImageFindingService.FindingReason.valueOf(command.path("reason").textValue()));
                var finding = tradeImages.requestWorkflowChanges(draftId, command.path("packetId").textValue(),
                        revision, digest, input, originalRunId, exact, lease);
                payload.put("findingId", finding.findingId());
            } else if (decide) {
                var input = new TradeMarketingDraftService.DecisionRequest(requestId, command.path("reviewId").textValue(),
                        revision, digest, TradeMarketingDraftService.DecisionOutcome.valueOf(command.path("decision").textValue()),
                        command.path("reason").textValue());
                var receipt = trade.decideWorkflowConversion(draftId, input, originalRunId, exact, lease);
                payload.put("decisionId", receipt.decisionId());
            } else if (TRADE_CONVERSION_GROUP_DECIDE.equals(action)) {
                if (imageCandidates == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var group = command.path("group");
                var hashes = java.util.List.of(group.path("previewSha256").get(0).textValue(),
                        group.path("previewSha256").get(1).textValue());
                var reason = command.has("reason") ? TradeMarketingImageFindingService.FindingReason.valueOf(
                        command.path("reason").textValue()) : null;
                var handled = imageCandidates.decideWorkflowConversionGroup(draftId, group.path("groupId").textValue(),
                        requestId, group.path("submissionId").textValue(), revision, digest, group.path("groupHash").textValue(),
                        hashes, reason, originalRunId, exact, lease);
                if (handled.finding() != null) {
                    payload.put("state", handled.finding().status()).put("decisionId", handled.finding().findingId());
                } else {
                    payload.put("state", handled.confirmation().status()).put("decisionId", handled.confirmation().confirmationId());
                }
            } else if (TRADE_CONVERSION_GROUP_SUBMIT.equals(action)) {
                if (imageCandidates == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var frozen = command.path("group");
                var input = new TradeMarketingImageCandidateService.GroupSubmissionRequest(requestId, revision, digest,
                        frozen.path("groupHash").textValue(), command.path("confirmSubmit").booleanValue());
                var submitted = imageCandidates.submitWorkflowConversionGroup(draftId, frozen.path("groupId").textValue(),
                        input, originalRunId, exact, lease);
                payload.put("state", submitted.status()).put("submissionId", submitted.submissionId());
            } else if (image) {
                if (imageCandidates == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var selected = command.path("image");
                var input = new TradeMarketingImageCandidateService.PacketRequest(requestId, selected.path("candidateId").textValue(),
                        revision, digest, selected.path("previewSha256").textValue());
                var ref = new TradeMarketingImageCandidateService.SelectedImage(selected.path("imageUuid").textValue(),
                        selected.path("imageVersion").longValue(), selected.path("imageHash").textValue());
                var packet = imageCandidates.submitWorkflowConversionPacket(draftId, input, ref, originalRunId, exact, lease);
                payload.put("state", "IMAGE_REVIEW_SUBMITTED").put("packetId", packet.packetId());
            } else {
                var receipt = trade.submitWorkflowConversion(draftId, revision, digest, requestId, originalRunId, exact, lease);
                payload.put("state", "REVIEW_SUBMITTED").put("reviewId", receipt.reviewId());
            }
            // 历史重放只回原回执，不重新办理，不授予发布权限。
            payload.set("command", command.deepCopy());
        } catch (AuthzException failure) {
            submitFailure(result, failure.code().name());
        } catch (com.bkanent.common.rag.RagException failure) {
            submitFailure(result, failure.code().name());
        } catch (org.springframework.dao.DataAccessException failure) {
            submitFailure(result, "DEPENDENCY_UNAVAILABLE");
        }
        contracts.validateResponse(AGENT, action, VERSION, request, result);
        return result;
    }

    private static void submitFailure(com.fasterxml.jackson.databind.node.ObjectNode result, String code) {
        result.put("status", "FAILED").putObject("payload").put("code", code)
                .put("message", "Trade conversion review command failed").put("recovery", "NONE");
    }

    private static void showcaseFailure(com.fasterxml.jackson.databind.node.ObjectNode result, String code) {
        result.put("status", "FAILED").putObject("payload").put("code", code)
                .put("message", "Showcase could not be saved").put("recovery", "NONE");
    }

    private JsonNode readTrade(JsonNode request, String action) {
        boolean image = TRADE_IMAGE_REVIEW_READ.equals(action);
        boolean groupPending = TRADE_CONVERSION_GROUP_PENDING.equals(action);
        boolean aggregate = groupPending || TRADE_CONVERSION_PENDING.equals(action);
        boolean conversion = aggregate || TRADE_CONVERSION_READ.equals(action);
        boolean pending = image || TRADE_REVIEW_READ.equals(action) || aggregate;
        contracts.validateRequest(AGENT, action, VERSION, request);
        var result = mapper.createObjectNode().put("schemaVersion", VERSION).put("kind", "RESULT")
                .put("messageId", java.util.UUID.randomUUID().toString()).put("workflowId", request.path("workflowId").textValue())
                .put("inReplyTo", request.path("messageId").textValue()).put("sourceAgent", AGENT)
                .put("targetAgent", "supervisor").put("action", action).put("contractVersion", VERSION)
                .put("sentAt", java.time.Instant.now().toString()).put("status", "SUCCEEDED");
        try {
            if (conversion ? tradeRecovery == null : trade == null) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            var lease = A2aCredentialContext.required();
            if (!(pending ? REVIEW : WRITE).equals(lease.requireDelegatedOperation())) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            var signed = lease.authorizationContext();
            if (!request.path("workflowId").textValue().equals(signed.runId())) {
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
            Runnable reauthorize = () -> {
                lease.requireOperation(WRITE);
                lease.requireOperation("listing.read");
                if (pending) lease.requireOperation(REVIEW);
            };
            var draft = request.path("payload");
            String id = draft.path("draftId").textValue();
            long revision = draft.path("revision").longValue();
            String digest = draft.path("contentDigest").textValue();
            long actor = Long.parseLong(signed.actorId());
            var payload = result.putObject("payload");
            if (conversion) {
                var origin = draft.path("origin");
                var exact = new TradeMarketingDraftService.SaleOrigin(origin.path("contentId").textValue(),
                        origin.path("revision").longValue(), origin.path("contentHash").textValue());
                var page = tradeRecovery.readForWorkflow(exact, draft.path("page").intValue(),
                        draft.path("pageSize").intValue(), actor, aggregate,
                        groupPending, reauthorize);
                payload.set("origin", origin.deepCopy());
                payload.put("page", page.page()).put("pageSize", page.pageSize()).put("hasMore", page.hasMore())
                        .put("sourceCurrent", page.sourceCurrent());
                var items = payload.putArray("items");
                // 只给换稿定位和状态，不搬运旧流程的动作链接、退回信息或审批凭证。
                for (var item : page.items()) {
                    var root = items.addObject();
                    var view = aggregate ? root.putObject("conversion") : root;
                    view.put("draftId", item.draftId()).put("revision", item.revision())
                            .put("contentDigest", item.contentDigest()).put("marketingUse", item.marketingUse())
                            .put("status", item.status());
                    if (aggregate) {
                        var queue = root.putArray("pendingReviews");
                        if ("PENDING_REVIEW".equals(item.status())) {
                            queue.addObject().put("kind", "TEXT_REVIEW").put("reviewId", item.reviewId());
                        }
                        if (item.pendingImagePacketId() != null) {
                            queue.addObject().put("kind", "IMAGE_DEIDENTIFICATION_REVIEW").put("packetId", item.pendingImagePacketId());
                        }
                        if (item.pendingImageGroup() != null) {
                            var group = item.pendingImageGroup();
                            queue.addObject().put("kind", "IMAGE_GROUP_DEIDENTIFICATION_REVIEW")
                                    .put("submissionId", group.submissionId()).put("groupId", group.groupId())
                                    .put("groupHash", group.groupHash());
                        }
                    }
                    if (item.reviewId() != null) view.put("tradeReviewId", item.reviewId());
                    if (item.previousReview() != null) {
                        view.putObject("previousReview").put("revision", item.previousReview().revision())
                                .put("status", item.previousReview().status());
                    }
                }
            } else if (image) {
                if (tradeImages == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var verified = trade.readWorkflowSource(id, revision, digest, actor, reauthorize);
                String packet = draft.path("packetId").textValue();
                boolean current = tradeImages.readWorkflowPendingImage(id, revision, digest, packet,
                        draft.path("previewSha256").textValue(), actor, reauthorize);
                if (!verified.equals(trade.readWorkflowSource(id, revision, digest, actor, reauthorize))) {
                    throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                }
                payload.putObject("draft").put("draftId", id).put("revision", revision).put("contentDigest", digest);
                payload.put("state", current ? "PENDING_DEIDENTIFICATION_REVIEW" : "NO_PENDING_IMAGE_REVIEW");
                if (current) payload.put("packetId", packet);
            } else if (pending) {
                payload.set("draft", draft.deepCopy());
                var review = trade.readWorkflowPendingReview(id, revision, digest, actor, reauthorize);
                payload.put("state", review == null ? "NO_PENDING_REVIEW" : "PENDING_REVIEW");
                if (review != null) payload.put("reviewId", review);
            } else {
                payload.set("draft", draft.deepCopy());
                var source = trade.readWorkflowSource(id, revision, digest, actor, reauthorize);
                var exact = payload.putObject("source").put("purpose", "MARKETING_DRAFT_CONFIRM").put("marketingUse", source.marketingUse())
                        .put("expectedListingVersion", source.expectedListingVersion()).put("expectedBasisRef", source.expectedBasisRef());
                exact.set("listingRef", mapper.valueToTree(source.listingRef()));
            }
            reauthorize.run();
        } catch (AuthzException failure) {
            result.put("status", "FAILED").putObject("payload").put("code", failure.code().name())
                    .put("message", "Current trade draft source could not be read").put("recovery", "NONE");
        } catch (com.bkanent.common.rag.RagException failure) {
            result.put("status", "FAILED").putObject("payload").put("code", failure.code().name())
                    .put("message", "Trade draft authorization could not be verified").put("recovery", "NONE");
        } catch (org.springframework.dao.DataAccessException failure) {
            result.put("status", "FAILED").putObject("payload").put("code", "DEPENDENCY_UNAVAILABLE")
                    .put("message", "Current trade draft source could not be verified").put("recovery", "SAFE_RETRY");
        }
        contracts.validateResponse(AGENT, action, VERSION, request, result);
        return result;
    }

    private JsonNode dispatch(JsonNode request) {
        String action = request.path("action").asText();
        String kind = request.path("kind").asText();
        boolean submit = SUBMIT.equals(action) || SUBMIT_WITH_IMAGES.equals(action) || SUBMIT_WITH_LICENSED_IMAGES.equals(action);
        boolean refresh = (REFRESH_IMAGES.equals(action) || REPLACE_IMAGES.equals(action)) && "REQUEST".equals(kind);
        boolean application=APPLY_PUBLICATION.equals(action);
        String version=WorkflowContractRegistry.supervisedVersion(AGENT,action,request);
        if ((!SAVE.equals(action) && !submit && !refresh && !application) || !version.equals(request.path("contractVersion").textValue())
                || (!VERSION.equals(version) && !publicationContract2)
                || !("REQUEST".equals(kind) || "RESUME_DOMAIN".equals(kind)
                || (submit && "RESUME_HUMAN".equals(kind)))) throw invalidRequest();
        String operation = submit && !"REQUEST".equals(kind) ? REVIEW : WRITE;
        var lease = A2aCredentialContext.required();
        Runnable reauthorize = () -> {
            if (!operation.equals(lease.requireDelegatedOperation())) {
                throw new A2aInputException("PERMISSION_DENIED", "Marketing workflow is not authorized");
            }
        };
        reauthorize.run();
        var auth = lease.authorizationContext();
        if (application && !"agent-service".equals(lease.verifiedCallerService())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        // The signed parent is addressed to agent-service; the verified binding, not the parent, is addressed to Marketing.
        if (auth.runId() == null || auth.sessionId() == null) {
            throw new A2aInputException("PERMISSION_DENIED", "Marketing workflow is not authorized");
        }
        // 只在版本化 A2A 验签边界取组织；不从正文、会话所属门店或当前经办档案猜补。
        boolean fromAgent = lease.versioned() && "agent-service".equals(auth.audience());
        var actor = new MarketingDraftWorkflowService.Actor(Long.parseLong(auth.actorId()), auth.runId(), auth.sessionId(),
                fromAgent ? auth.companyId() : null, fromAgent ? auth.departmentId() : null,
                fromAgent ? auth.orgStoreId() : null, fromAgent ? auth.businessIdentities().get("BROKER") : null);
        return refresh ? workflow.applyImageRefresh(request, actor, reauthorize) : workflow.apply(request, actor, reauthorize);
    }

    private static boolean workflowData(Map<String, Object> data) {
        return data != null && (TRADE_SOURCE.equals(data.get("action")) || TRADE_REVIEW_READ.equals(data.get("action"))
                || TRADE_IMAGE_REVIEW_READ.equals(data.get("action")) || TRADE_CONVERSION_READ.equals(data.get("action")) || SAVE.equals(data.get("action")) || SUBMIT.equals(data.get("action"))
                || SUBMIT_WITH_IMAGES.equals(data.get("action")) || data.containsKey("workflowId") || data.containsKey("contractVersion")
                && (data.containsKey("action") || data.containsKey("kind")));
    }

    private static A2aInputException invalidRequest() {
        return new A2aInputException("INVALID_WORKFLOW_REQUEST", "Invalid Marketing workflow request");
    }
}
